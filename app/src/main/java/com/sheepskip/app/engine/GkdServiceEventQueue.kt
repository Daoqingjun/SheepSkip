package com.sheepskip.app.engine

import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind

internal data class GkdServiceEventScope(val windowId: Int, val displayId: Int)

/** Owns service event clones until the engine consumes them; a pause invalidates taken batches too. */
internal class GkdServiceEventQueue<T : Any>(
    private val capacity: Int,
    private val key: (T) -> MatchEventKey,
    private val discard: (T) -> Unit,
    private val post: (Runnable) -> Boolean,
    private val consume: (T, () -> Boolean) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val contentScope: (T) -> GkdServiceEventScope? = { null },
) {
    private class Entry<T>(val value: T, val epoch: Any, val key: MatchEventKey,
        val scope: GkdServiceEventScope?)
    private val queue = ArrayDeque<Entry<T>>()
    private var epoch = Any()
    private var closed = false
    private var posted = false

    init { require(capacity > 0) }

    /** Clone creation and admission share the pause lock, so an old clone cannot acquire a new epoch. */
    @Synchronized fun offer(accept: () -> Boolean = { true }, create: () -> T) {
        if (closed || !accept()) return
        val value = create()
        val entry = Entry(value, epoch, key(value), contentScope(value))
        val tail = queue.lastOrNull()
        // Only the immediately preceding, known-window content may be replaced. Never cross a control event.
        if (entry.key.kind == MatchEventKind.Content && entry.scope != null &&
            entry.scope.windowId >= 0 && entry.scope.displayId >= 0 &&
            tail?.key == entry.key && tail.scope == entry.scope && tail.epoch === entry.epoch) {
            discard(queue.removeLast().value)
        }
        if (queue.size == capacity) {
            val content = queue.firstOrNull { it.key.kind == MatchEventKind.Content }
            if (content != null) {
                queue.remove(content)
                discard(content.value)
            } else if (entry.key.kind == MatchEventKind.Content) {
                discard(value)
                return
            } else {
                // All-control overflow remains bounded FIFO; never reorder surviving state/click evidence.
                discard(queue.removeFirst().value)
            }
        }
        queue.addLast(entry)
        if (posted) return
        posted = true
        postDrain()
    }

    /** Caller holds the admission lock, including when a finite drain posts its continuation. */
    private fun postDrain() {
        if (!post(Runnable { drain() })) {
            posted = false
            clear()
        }
    }

    private fun clear() {
        queue.forEach { discard(it.value) }
        queue.clear()
    }

    @Synchronized fun invalidate() {
        epoch = Any()
        clear()
    }

    @Synchronized fun close() {
        closed = true
        invalidate()
    }

    @Synchronized private fun current(entry: Entry<T>) = !closed && epoch === entry.epoch

    private fun consumeEntry(entry: Entry<T>) {
        try {
            if (current(entry)) {
                try { consume(entry.value) { current(entry) } }
                catch (error: Exception) { onFailure(error) }
            }
        } finally { discard(entry.value) }
    }

    /** Take under the caller's session lock; run exactly once on the Handler, outside that lock. */
    fun takePending(): Runnable {
        val batch = synchronized(this) { queue.toList().also { queue.clear() } }
        return Runnable {
            try {
                for (entry in batch) {
                    if (!current(entry)) continue
                    try { consume(entry.value) { current(entry) } }
                    catch (error: Exception) { onFailure(error) }
                }
            } finally { batch.forEach { discard(it.value) } }
        }
    }

    private fun drain() {
        // A continuing producer must not monopolize the Handler (screen/config/recording controls share it).
        repeat(16) {
            val entry = synchronized(this) {
                if (queue.isEmpty()) { posted = false; return }
                queue.removeFirst()
            }
            consumeEntry(entry)
        }
        synchronized(this) {
            if (queue.isEmpty()) posted = false else postDrain()
        }
    }
}
