package com.parampilot.auto

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * The app's connection journal (Param, 2026-11-19: "App to comma
 * connection has glitches. What is the best way you can get log
 * feedback and fix them").
 *
 * A rolling, timestamped record of connection EVENTS — heartbeat loss
 * and recovery, transport switches, HTTP failures, Cloud re-logins,
 * BLE connect/disconnect — kept in a small in-memory ring and, once
 * [install] has run (from the Application class), appended to
 * `connection_journal.log` in the same ADB-accessible external files
 * directory as the freeze reports (internal filesDir mirror), so the
 * evidence survives the moment and can be pulled later:
 *   adb pull /sdcard/Android/data/com.bogala.paramauto/files/connection_journal.log
 *
 * Why not logcat: it rotates away within hours and cannot be pulled
 * after the fact; a glitch reported at dinner would have no evidence
 * left by the time anyone looked.
 *
 * Recording is transition-based, never per-poll: the heartbeat records
 * only when it is lost and when it recovers (with the outage length),
 * and a [RepeatCollapser] folds consecutive identical events into one
 * "repeated N more times" line, so a long outage produces a handful
 * of lines, not thousands. record() never throws, never touches the
 * network, and never does disk I/O on the caller's thread (it is
 * called from the AA main thread and the render thread): file writes
 * are enqueued to a single background writer, preserving order, and
 * are best-effort and capped (the file is trimmed to whole lines when
 * it outgrows [FILE_CAP_BYTES]). [flush] waits for queued writes when
 * a reader needs the file itself current; in-memory readers
 * ([recentLines]) are always current.
 */
object ConnectionJournal {

    const val CAT_APP = "APP"
    const val CAT_HEARTBEAT = "HEARTBEAT"
    const val CAT_TRANSPORT = "TRANSPORT"
    const val CAT_HTTP = "HTTP"
    const val CAT_BLE = "BLE"
    const val CAT_CLOUD = "CLOUD"
    const val CAT_NAV = "NAV"

    const val JOURNAL_FILE_NAME = "connection_journal.log"
    const val MAX_RING_LINES = 600
    const val FILE_CAP_BYTES = 512 * 1024

    private const val TAG = "ConnectionJournal"

    data class Event(val timeMs: Long, val category: String, val detail: String)

    data class Stats(val events: Long, val lastEventMs: Long, val bufferedLines: Int)

    // ---- Pure core (unit-tested) ----

    fun formatTimestamp(timeMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timeMs))

    fun formatEvent(event: Event): String =
        "${formatTimestamp(event.timeMs)} [${event.category}] ${event.detail}"

    /**
     * Folds consecutive identical events: the first occurrence emits
     * its line; repeats emit nothing until a different event (or a
     * [flush]) closes the streak with one summary line.
     */
    class RepeatCollapser {
        private var last: Event? = null
        private var repeats = 0
        private var lastRepeatMs = 0L

        fun feed(event: Event): List<String> {
            val prev = last
            if (prev != null && prev.category == event.category &&
                prev.detail == event.detail
            ) {
                repeats++
                lastRepeatMs = event.timeMs
                return emptyList()
            }
            val out = mutableListOf<String>()
            if (prev != null && repeats > 0) out += summary(prev)
            out += ConnectionJournal.formatEvent(event)
            last = event
            repeats = 0
            lastRepeatMs = event.timeMs
            return out
        }

        /** The pending repeat summary, if a streak is still open. */
        fun flush(): List<String> {
            val prev = last ?: return emptyList()
            if (repeats == 0) return emptyList()
            val line = summary(prev)
            repeats = 0
            return listOf(line)
        }

        fun reset() {
            last = null
            repeats = 0
            lastRepeatMs = 0L
        }

        private fun summary(prev: Event): String =
            "${ConnectionJournal.formatTimestamp(lastRepeatMs)} " +
                "[${prev.category}] (previous event repeated $repeats more times)"
    }

    /** Drops whole lines from the front until [text] fits [capBytes]. */
    fun trimToCap(text: String, capBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= capBytes) return text
        val lines = text.split("\n")
        val kept = ArrayDeque<String>()
        var size = 0
        for (i in lines.indices.reversed()) {
            val lineBytes = lines[i].toByteArray(Charsets.UTF_8).size + 1
            if (size + lineBytes > capBytes) break
            kept.addFirst(lines[i])
            size += lineBytes
        }
        return kept.joinToString("\n")
    }

    // ---- Runtime ----

    private val lock = Any()
    private val ring = ArrayDeque<String>()
    private val collapser = RepeatCollapser()
    private var sink: FileSink? = null

    @Volatile
    private var eventCount = 0L

    @Volatile
    private var lastEventMs = 0L

    fun record(category: String, detail: String) {
        val event = Event(System.currentTimeMillis(), category, detail)
        synchronized(lock) {
            eventCount++
            lastEventMs = event.timeMs
            val lines = collapser.feed(event)
            for (line in lines) {
                ring.addLast(line)
                while (ring.size > MAX_RING_LINES) ring.removeFirst()
            }
            // Enqueue inside the lock (append only queues to the
            // background writer, never blocks) so file order
            // always matches ring order under concurrent record().
            if (lines.isNotEmpty()) {
                try {
                    sink?.append(lines)
                } catch (_: Exception) {
                    // The journal must never take the connection down.
                }
            }
        }
    }

    /**
     * I-31: the one way a caught failure reaches the journal —
     * key catch sites record through here instead of swallowing
     * the exception (or logging only to logcat, which rotates
     * away before anyone can pull it). [where] names the
     * operation, never payload/credential content. Repeat
     * collapsing in [record] keeps a per-poll failure to one
     * line plus a summary, so this is safe on hot paths.
     */
    fun recordError(category: String, where: String, e: Throwable) {
        record(
            category,
            "$where failed: ${e.javaClass.simpleName}" +
                (e.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
        )
    }

    /** The buffered lines, oldest first, with any open repeat streak
     * summarized at the end. */
    fun recentLines(): List<String> = synchronized(lock) {
        ring.toList() + collapser.flush()
    }

    fun recentText(maxLines: Int = 300): String =
        recentLines().takeLast(maxLines).joinToString("\n")

    fun stats(): Stats = synchronized(lock) {
        Stats(eventCount, lastEventMs, ring.size)
    }

    /** Waits (up to [timeoutMs]) for queued file writes to land.
     *  Only needed before reading the journal FILE; [recentLines]
     *  never waits. Returns false on timeout / no sink backlog
     *  drained in time. */
    fun flush(timeoutMs: Long = 2_000L): Boolean =
        try {
            sink?.flush(timeoutMs) ?: true
        } catch (_: Exception) {
            false
        }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            collapser.reset()
            eventCount = 0
            lastEventMs = 0
            // Queued appends are dropped by the sink's clear
            // (they would only be overwritten); anything recorded
            // after this lands after the clear.
            try {
                sink?.clear()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Installs the file sink (call once, from the Application class).
     * Events recorded before this run are only in the ring; they are
     * dumped to the file here so nothing from process start is lost.
     */
    /** Lifecycle/test hook (r4 high): stop the file sink's writer
     *  (queued writes drain first) and forget it, so a later
     *  [install] re-creates it instead of leaking a blocked
     *  daemon thread per re-init. Ring/recording keep working. */
    fun shutdown() {
        synchronized(lock) {
            try {
                sink?.shutdown()
            } catch (_: Exception) {
            }
            sink = null
        }
    }

    fun install(context: Context) {
        synchronized(lock) {
            if (sink != null) return
            val created = FileSink(context.applicationContext)
            sink = created
            val backlog = ring.toList()
            if (backlog.isNotEmpty()) {
                try {
                    created.append(backlog)
                } catch (_: Exception) {
                }
            }
        }
        record(CAT_APP, "journal started")
    }

    /** Appends journal lines to the external files dir (ADB-pullable)
     * and the internal mirror, trimming to whole lines over the cap.
     * All I/O runs on one background writer thread: [append]/[clear]
     * only enqueue (FIFO, so ordering — including clear-after-append
     * and the install backlog before later events — is preserved),
     * never blocking the UI/render threads that call record(). The
     * queue is bounded; under a pathological I/O stall the OLDEST
     * queued lines are dropped (the in-memory ring still has them)
     * rather than blocking callers, growing memory without bound,
     * or silently discarding the newest event. */
    internal class FileSink(
        private val files: List<File>,
        queueCapacity: Int = QUEUE_CAPACITY,
        // Test seam: runs on the writer thread before each write,
        // so tests can stall the writer deterministically.
        private val onBeforeWrite: (() -> Unit)? = null
    ) {

        constructor(context: Context) : this(buildList {
            try {
                context.getExternalFilesDir(null)?.let { dir ->
                    if (!dir.exists()) dir.mkdirs()
                    add(File(dir, JOURNAL_FILE_NAME))
                }
            } catch (_: Exception) {
            }
            try {
                val dir = context.filesDir
                if (dir != null) {
                    if (!dir.exists()) dir.mkdirs()
                    add(File(dir, JOURNAL_FILE_NAME))
                }
            } catch (_: Exception) {
            }
        })

        /** [protectedOp] ops (clear) are never evicted under queue
         *  pressure — a clear dropped by later appends would let
         *  pre-clear lines survive on disk (r4 high). */
        private class Op(
            val seq: Long,
            val action: () -> Unit,
            val protectedOp: Boolean = false
        )

        private val capacity = queueCapacity.coerceAtLeast(1)
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private val queue = ArrayDeque<Op>()
        private var enqueuedSeq = 0L
        private var inFlightSeq = 0L
        private var stopped = false

        // Writer starts lazily on first enqueue, not in the
        // constructor (r4 high): a sink that is created and
        // shut down before any write leaks no thread.
        private var writer: Thread? = null

        private fun ensureWriterLocked() {
            if (writer == null && !stopped) {
                writer = Thread({ writeLoop() }, "connection-journal-writer")
                    .apply { isDaemon = true; start() }
            }
        }

        fun append(lines: List<String>) {
            if (lines.isEmpty()) return
            val snapshot = lines.toList()
            enqueue { appendSync(snapshot) }
        }

        /** Drops every queued append before enqueuing the clear
         *  (r4 high): under a disk stall the writer otherwise
         *  flushes hundreds of doomed appends only to overwrite
         *  them, and the clear itself could be evicted by later
         *  appends. An already in-flight write stays ordered
         *  ahead of the clear; the clear op is eviction-proof. */
        fun clear() {
            lock.withLock {
                if (stopped) return
                queue.clear()
                queue.addLast(Op(++enqueuedSeq, { clearSync() }, protectedOp = true))
                ensureWriterLocked()
                changed.signalAll()
            }
        }

        /** True once every write queued so far has landed (or been
         *  dropped as stale under queue pressure) AND the write
         *  that was in flight has finished. Sequence numbers make
         *  this exact: flush waits until no queued or in-flight op
         *  has seq <= the last seq enqueued when it was called, so
         *  later appends evicting queued lines — or a concurrent
         *  flush — can never release it early. */
        fun flush(timeoutMs: Long): Boolean = lock.withLock {
            val target = enqueuedSeq
            var remainingNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            while (!drainedThrough(target)) {
                if (remainingNs <= 0L) return false
                remainingNs = try {
                    changed.awaitNanos(remainingNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            true
        }

        /** Test/lifecycle hook: drain queued writes, then stop. */
        internal fun shutdown() {
            lock.withLock {
                stopped = true
                changed.signalAll()
            }
        }

        private fun drainedThrough(target: Long): Boolean =
            (inFlightSeq == 0L || inFlightSeq > target) &&
                (queue.isEmpty() || queue.first().seq > target)

        private fun enqueue(action: () -> Unit) {
            lock.withLock {
                if (stopped) return
                while (queue.size >= capacity) {
                    val idx = queue.indexOfFirst { !it.protectedOp }
                    if (idx >= 0) queue.removeAt(idx) else queue.removeFirst()
                }
                queue.addLast(Op(++enqueuedSeq, action))
                ensureWriterLocked()
                changed.signalAll()
            }
        }

        private fun writeLoop() {
            while (true) {
                val op = lock.withLock {
                    while (queue.isEmpty()) {
                        if (stopped) return
                        try {
                            changed.await()
                        } catch (_: InterruptedException) {
                            // Nobody interrupts the writer; keep waiting.
                        }
                    }
                    queue.removeFirst().also { inFlightSeq = it.seq }
                }
                try {
                    onBeforeWrite?.invoke()
                    op.action()
                } catch (e: Exception) {
                    Log.w(TAG, "journal write failed: ${e.message}")
                } finally {
                    lock.withLock {
                        inFlightSeq = 0L
                        changed.signalAll()
                    }
                }
            }
        }

        private fun appendSync(lines: List<String>) {
            val text = lines.joinToString("\n") + "\n"
            for (file in files) {
                try {
                    file.appendText(text, Charsets.UTF_8)
                    if (file.length() > FILE_CAP_BYTES) {
                        val trimmed = ConnectionJournal.trimToCap(
                            file.readText(Charsets.UTF_8),
                            FILE_CAP_BYTES * 3 / 4
                        )
                        file.writeText(trimmed, Charsets.UTF_8)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "journal append failed: ${e.message}")
                }
            }
        }

        private fun clearSync() {
            for (file in files) {
                try {
                    if (file.exists()) file.writeText("", Charsets.UTF_8)
                } catch (_: Exception) {
                }
            }
        }

        private companion object {
            const val QUEUE_CAPACITY = 512
        }
    }
}
