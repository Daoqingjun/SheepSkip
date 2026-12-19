package com.sheepskip.app.data

/** Includes deep sleep on Android; plain JVM tests use their monotonic clock. */
internal fun logElapsedMs(): Long = try { android.os.SystemClock.elapsedRealtime() }
    catch (_: RuntimeException) { System.nanoTime() / 1_000_000 }

/** No timer, I/O or serialization. The owner synchronizes admission and snapshots. */
internal class RollingLogBuffer<T>(
    val capacity: Int,
    val byteBudget: Int,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    val windowMs: Long = 300_000L,
) {
    private data class Entry<T>(val value: T, val elapsed: Long, val bytes: Int)
    private val entries = ArrayDeque<Entry<T>>()
    var bytes = 0
        private set
    var dropped = 0L
        private set
    var expired = 0L
        private set

    fun add(value: T, estimatedBytes: Int) {
        trim()
        val size = estimatedBytes.coerceAtLeast(1)
        if (size > byteBudget) { dropped++; return }
        while (entries.size >= capacity || bytes + size > byteBudget) remove(false)
        entries.addLast(Entry(value, now(), size))
        bytes += size
    }

    private fun remove(age: Boolean) {
        bytes -= entries.removeFirst().bytes
        if (age) expired++ else dropped++
    }

    private fun trim() {
        val cutoff = now() - windowMs
        while (entries.firstOrNull()?.elapsed?.let { it < cutoff } == true) remove(true)
    }

    fun values(): List<T> { trim(); return entries.map { it.value } }
    fun ageMs(): Long { trim(); return entries.firstOrNull()?.let { (now() - it.elapsed).coerceAtLeast(0) } ?: 0 }
    fun clear() { entries.clear(); bytes = 0; dropped = 0; expired = 0 }
}
