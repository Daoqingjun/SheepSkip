package com.sheepskip.app.engine

import kotlinx.coroutines.Job
import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind

internal data class GkdServiceEventScope(val windowId: Int, val displayId: Int)

/** Transfer the existing clone to a closeable source, never clone it again. */
internal class GkdEventAdmission(val eventId: Long? = null, private val current: () -> Boolean) : () -> Boolean {
    override fun invoke() = current()
    class Source(val owner: AutoCloseable, val start: () -> Job)
    var source: Source? = null
        private set

    fun defer(owner: AutoCloseable, start: () -> Job) {
        check(source == null)
        source = Source(owner, start)
    }
}

/** One bounded deque: a prefix awaiting serial source reads, then unprocessed service events. */
internal class GkdServiceEventQueue<T : Any>(
    private val capacity: Int,
    private val key: (T) -> MatchEventKey,
    private val discard: (T) -> Unit,
    private val post: (Runnable) -> Boolean,
    private val consume: (T, GkdEventAdmission) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val contentScope: (T) -> GkdServiceEventScope? = { null },
    // Metadata only: callbacks must not read nodes or acquire the execution-host lock.
    private val onTrace: ((T, Long, String, Long?) -> Unit)? = null,
) {
    companion object {
        private val eventIds = java.util.concurrent.atomic.AtomicLong()
        fun nextEventId(): Long = eventIds.incrementAndGet()
    }
    private class Entry<T>(val value: T, val epoch: Any, val key: MatchEventKey,
        val scope: GkdServiceEventScope?, val sequence: Long, val eventId: Long?) {
        var firstSequence = sequence
        var source: GkdEventAdmission.Source? = null
    }
    private val queue = ArrayDeque<Entry<T>>()
    private var ready = 0
    private var reading = false
    private var sequence = 0L
    @Volatile private var epoch = Any()
    private var closed = false
    private var posted = false

    init { require(capacity > 0) }

    private fun trace(entry: Entry<T>, reason: String, replacement: Long? = null) {
        entry.eventId?.let { onTrace?.invoke(entry.value, it, reason, replacement) }
    }

    private fun sameContent(a: Entry<T>, b: Entry<T>) = a.key.kind == MatchEventKind.Content &&
        a.scope != null && a.scope.windowId >= 0 && a.scope.displayId >= 0 &&
        a.key == b.key && a.scope == b.scope && a.epoch === b.epoch

    private fun release(entry: Entry<T>) {
        val source = entry.source
        if (source == null) discard(entry.value) else source.owner.close()
    }

    private fun drop(index: Int, reason: String, replacement: Long? = null) {
        if (index < ready) ready--
        val entry = queue.removeAt(index)
        trace(entry, reason, replacement)
        release(entry)
    }

    /** Clone creation and admission share the pause lock, so an old clone cannot acquire a new epoch. */
    @Synchronized fun offer(accept: () -> Boolean = { true }, callbackId: Long? = null, create: () -> T): String? {
        // Only pre-clone refusals lack a queue trace. Later drops already record their own reason.
        if (closed) return "queue_closed"
        if (!accept()) return "queue_gate_changed"
        val value = create()
        val entry = Entry(value, epoch, key(value), contentScope(value), ++sequence,
            callbackId ?: if (onTrace == null) null else nextEventId())
        trace(entry, "event_received")
        // An unfiltered replacement must not evict an already admitted source.
        if (queue.size > ready && sameContent(queue.last(), entry)) {
            entry.firstSequence = queue.last().firstSequence
            drop(queue.lastIndex, "content_merged", entry.eventId)
        }
        if (queue.size == capacity) {
            val content = queue.indexOfFirst { it.key.kind == MatchEventKind.Content }
            if (content >= 0) drop(content, "event_overflow")
            else if (entry.key.kind == MatchEventKind.Content) {
                trace(entry, "event_overflow")
                discard(value)
                return null
            } else drop(0, "event_overflow")
        }
        queue.addLast(entry)
        if (!posted) {
            posted = true
            postDrain()
        }
        return null
    }

    private fun postDrain() {
        if (!post(Runnable { drain() })) {
            posted = false
            clear("handler_rejected")
        }
    }

    private fun clear(reason: String) {
        queue.forEach { trace(it, reason); release(it) }
        queue.clear()
        ready = 0
    }

    @Synchronized fun invalidate() {
        epoch = Any()
        clear("event_invalidated")
    }

    @Synchronized fun close() {
        closed = true
        invalidate()
    }

    private fun current(entry: Entry<T>) = epoch === entry.epoch

    private fun consumeEntry(entry: Entry<T>) {
        val admission = GkdEventAdmission(entry.eventId) { current(entry) }
        try {
            if (admission()) consume(entry.value, admission)
            else trace(entry, "event_invalidated")
        } catch (error: Exception) {
            onFailure(error)
        } finally {
            entry.source = admission.source
            if (entry.source == null) discard(entry.value) else scheduleSource(entry)
        }
    }

    private fun scheduleSource(entry: Entry<T>) {
        synchronized(this) {
            if (!current(entry)) { trace(entry, "event_invalidated"); release(entry); return }
            if (reading) {
                val previous = queue.getOrNull(ready - 1)
                if (previous != null && previous.sequence + 1 == entry.firstSequence && sameContent(previous, entry))
                    drop(ready - 1, "content_merged", entry.eventId)
                // A concurrent offer can refill the slot during admission. Preserve control priority.
                if (queue.size == capacity) {
                    val content = queue.indexOfFirst { it.key.kind == MatchEventKind.Content }
                    when {
                        content in 0 until ready -> drop(content, "event_overflow")
                        entry.key.kind == MatchEventKind.Content -> { trace(entry, "event_overflow"); release(entry); return }
                        content >= 0 -> drop(content, "event_overflow")
                        ready > 0 -> drop(0, "event_overflow")
                        else -> { trace(entry, "event_overflow"); release(entry); return }
                    }
                }
                queue.add(ready++, entry)
                return
            }
            reading = true
        }
        startSource(entry)
    }

    // Never launch or wait for a Binder call under the admission lock or on the Handler.
    private fun startSource(entry: Entry<T>) {
        val job = try {
            if (current(entry)) checkNotNull(entry.source).start() else { trace(entry, "event_invalidated"); null }
        } catch (error: Exception) {
            onFailure(error)
            null
        }
        if (job == null) finishSource(entry) else job.invokeOnCompletion { finishSource(entry) }
    }

    private fun finishSource(entry: Entry<T>) {
        release(entry)
        val next = synchronized(this) {
            if (ready == 0) { reading = false; return }
            ready--
            queue.removeFirst()
        }
        startSource(next)
    }

    /** Recording finish takes only the unprocessed suffix; admitted sources already have an owner. */
    fun takePending(): Runnable {
        val batch = synchronized(this) { List(queue.size - ready) { queue.removeAt(ready) } }
        return Runnable { batch.forEach(::consumeEntry) }
    }

    private fun drain() {
        // A continuing producer must not monopolize the Handler (screen/config/recording controls share it).
        repeat(16) {
            val entry = synchronized(this) {
                if (queue.size == ready) { posted = false; return }
                queue.removeAt(ready)
            }
            consumeEntry(entry)
        }
        synchronized(this) {
            if (queue.size == ready) posted = false else postDrain()
        }
    }
}
