package dev.monet.app.core.data.lines

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Every line translated so far, in two tiers: a memory one limited by approximate size, where the
 * lines of the screen ([pin]) are never dropped, over [disk]. All disk work runs on [io], one call
 * at a time, and writes are grouped. Safe to use from several threads.
 */
class LineIndex(
    private val disk: LineDisk,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxMemoryBytes: Long = MAX_MEMORY_BYTES,
    private val freshForMs: Long = FRESH_FOR_MS,
) {
    private class Cached(val value: LineValue, var usedAt: Long)

    private val lock = Any()

    /** In access order: the first entry is the least recently used. */
    private val memory = LinkedHashMap<LineKey, Cached>(256, 0.75f, true)
    private var pinned: Set<LineKey> = emptySet()

    /** Looked up and not on disk, so the same screen is not queried twice. */
    private val absent = HashSet<LineKey>()
    private val unwritten = LinkedHashMap<LineKey, LineValue>()
    private val touched = HashSet<LineKey>()
    private var flushJob: Job? = null

    var memoryBytes = 0L
        private set
    val memoryCount: Int get() = synchronized(lock) { memory.size }

    /** Goes up on every [clear]; an answer asked for before one must not be stored after it. */
    @Volatile
    var generation = 0
        private set

    /** The line if it is in memory. Never touches the disk. */
    fun peek(key: LineKey): LineValue? = synchronized(lock) { memory[key]?.value }

    fun isFresh(value: LineValue): Boolean = clock() - value.storedAt <= freshForMs

    /** The lines on screen now; they stay in memory until the next call. */
    fun pin(keys: Set<LineKey>) = synchronized(lock) {
        pinned = keys
        trim()
    }

    /** Brings the lines of [keys] that are on disk into memory, with one query. */
    suspend fun load(keys: Collection<LineKey>) {
        val started: Int
        val wanted: List<LineKey>
        synchronized(lock) {
            started = generation
            val now = clock()
            wanted = keys.distinct().filter { key ->
                val hit = memory[key]
                if (hit != null) {
                    touch(key, hit, now)
                    false
                } else {
                    val waiting = unwritten[key]
                    if (waiting != null) remember(key, waiting, now)
                    waiting == null && key !in absent
                }
            }
        }
        if (wanted.isNotEmpty()) {
            val found = withContext(io) { disk.read(wanted) }
            synchronized(lock) {
                if (generation != started) return
                val now = clock()
                if (absent.size > MAX_ABSENT) absent.clear()
                wanted.forEach { key ->
                    val stored = found[key]
                    when {
                        // Stored again while we were reading: what we have is newer.
                        memory.containsKey(key) || unwritten.containsKey(key) -> Unit
                        stored == null -> absent.add(key)
                        else -> {
                            remember(key, stored.value, stored.usedAt)
                            memory[key]?.let { touch(key, it, now) }
                        }
                    }
                }
            }
        }
        synchronized(lock) { if (touched.isNotEmpty()) scheduleFlush() }
    }

    /** Stores a translation. A blank one is a failure and is ignored, as is one from before a [clear]. */
    fun put(key: LineKey, value: LineValue, asked: Int = generation) {
        if (value.translation.isBlank()) return
        synchronized(lock) {
            if (asked != generation) return
            absent.remove(key)
            unwritten[key] = value
            remember(key, value, clock())
            scheduleFlush()
        }
    }

    /** Writes what is waiting. */
    suspend fun flush() = withContext(io) {
        val values: Map<LineKey, LineValue>
        val used: List<LineKey>
        synchronized(lock) {
            values = LinkedHashMap(unwritten)
            unwritten.clear()
            used = touched.toList()
            touched.clear()
        }
        if (values.isNotEmpty() || used.isNotEmpty()) disk.write(values, used, clock())
    }

    /** Forgets everything, in memory and on disk (sign out). */
    suspend fun clear() {
        synchronized(lock) {
            generation++
            memory.clear()
            memoryBytes = 0
            pinned = emptySet()
            absent.clear()
            unwritten.clear()
            touched.clear()
        }
        withContext(io) { disk.clear() }
    }

    /** "Last used" is only written when it has grown old, so reading does not mean writing. */
    private fun touch(key: LineKey, entry: Cached, now: Long) {
        if (now - entry.usedAt < TOUCH_AFTER_MS) return
        entry.usedAt = now
        touched.add(key)
    }

    private fun remember(key: LineKey, value: LineValue, usedAt: Long) {
        memory.put(key, Cached(value, usedAt))?.let { memoryBytes -= sizeOf(it.value) }
        memoryBytes += sizeOf(value)
        trim()
    }

    private fun trim() {
        if (memoryBytes <= maxMemoryBytes) return
        val oldest = memory.entries.iterator()
        while (memoryBytes > maxMemoryBytes && oldest.hasNext()) {
            val entry = oldest.next()
            if (entry.key in pinned) continue
            memoryBytes -= sizeOf(entry.value.value)
            oldest.remove()
        }
    }

    private fun scheduleFlush() {
        if (flushJob?.isActive == true) return
        flushJob = scope.launch {
            delay(WRITE_DELAY_MS)
            // Cleared first, so a line stored during the write gets its own.
            synchronized(lock) { flushJob = null }
            flush()
        }
    }

    companion object {
        const val MAX_MEMORY_BYTES = 3L * 1024 * 1024
        const val FRESH_FOR_MS = 7L * 24 * 60 * 60 * 1000
        const val TOUCH_AFTER_MS = 60L * 60 * 1000
        const val WRITE_DELAY_MS = 500L
        private const val MAX_ABSENT = 5_000

        /** Key, map entry, value and string headers, plus two bytes per character. */
        private const val ENTRY_OVERHEAD = 220

        /** The packed details' own object and string headers. */
        private const val DETAILS_OVERHEAD = 60

        fun sizeOf(value: LineValue): Long = ENTRY_OVERHEAD + value.translation.length * 2L +
            (value.details?.let { DETAILS_OVERHEAD + it.encoded.length * 2L } ?: 0L)
    }
}
