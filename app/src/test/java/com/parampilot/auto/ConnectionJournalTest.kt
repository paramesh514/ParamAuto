package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Journal file writes are async (background writer) so record()
 * never blocks the AA main/render threads; ordering and flush
 * semantics are what callers rely on.
 */
class ConnectionJournalTest {

    @Test fun fileSinkWritesInOrderAndFlushes() {
        val dir = Files.createTempDirectory("journal-test").toFile()
        try {
            val file = File(dir, ConnectionJournal.JOURNAL_FILE_NAME)
            val sink = ConnectionJournal.FileSink(listOf(file))
            val lines = (1..200).map { "line-$it" }
            // Enqueue in batches like record() does.
            lines.chunked(17).forEach { sink.append(it) }
            assertTrue(sink.flush(5_000L))
            assertEquals(lines, file.readLines())
            sink.shutdown()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun fileSinkClearOrdersAfterQueuedAppends() {
        val dir = Files.createTempDirectory("journal-test").toFile()
        try {
            val file = File(dir, ConnectionJournal.JOURNAL_FILE_NAME)
            val sink = ConnectionJournal.FileSink(listOf(file))
            sink.append(listOf("before"))
            sink.clear()
            sink.append(listOf("after"))
            assertTrue(sink.flush(5_000L))
            assertEquals(listOf("after"), file.readLines())
            sink.shutdown()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun fileSinkFlushWaitsForInFlightWriteUnderFullQueue() {
        // Writer stalled inside its first write; queue (cap 2)
        // fills and later appends evict the oldest queued lines.
        // flush must NOT return true early — neither from eviction
        // nor from a concurrent flush — until the in-flight write
        // actually lands.
        val dir = Files.createTempDirectory("journal-test").toFile()
        val enteredWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val firstWrite = AtomicBoolean(true)
        try {
            val file = File(dir, ConnectionJournal.JOURNAL_FILE_NAME)
            val sink = ConnectionJournal.FileSink(
                listOf(file),
                queueCapacity = 2,
                onBeforeWrite = {
                    if (firstWrite.compareAndSet(true, false)) {
                        enteredWrite.countDown()
                        releaseWrite.await()
                    }
                }
            )
            try {
                sink.append(listOf("blocked"))
                assertTrue(enteredWrite.await(5, TimeUnit.SECONDS))
                repeat(10) { sink.append(listOf("queued-$it")) }
                // In-flight write has not landed: flush times out
                // honestly instead of claiming success.
                assertEquals(false, sink.flush(200L))
                val results = arrayOfNulls<Boolean>(2)
                val flushers = (0..1).map { i ->
                    Thread { results[i] = sink.flush(5_000L) }
                        .apply { isDaemon = true; start() }
                }
                Thread.sleep(300L)
                assertTrue(
                    "flush returned before in-flight write landed",
                    flushers.all { it.isAlive }
                )
                releaseWrite.countDown()
                flushers.forEach { it.join(4_000L) }
                assertTrue(flushers.none { it.isAlive })
                assertEquals(listOf(true, true), results.toList())
                // Oldest queued lines were dropped under pressure;
                // the in-flight and newest lines landed, in order.
                assertEquals(
                    listOf("blocked", "queued-8", "queued-9"),
                    file.readLines()
                )
            } finally {
                releaseWrite.countDown()
                sink.shutdown()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun fileSinkClearDropsQueuedAndSurvivesEviction() {
        // r4 high: clear() drops queued appends (no flushing doomed
        // lines) and is itself never evicted by later appends
        // under a stalled writer.
        val dir = Files.createTempDirectory("journal-test").toFile()
        val enteredWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val firstWrite = AtomicBoolean(true)
        try {
            val file = File(dir, ConnectionJournal.JOURNAL_FILE_NAME)
            val sink = ConnectionJournal.FileSink(
                listOf(file),
                queueCapacity = 2,
                onBeforeWrite = {
                    if (firstWrite.compareAndSet(true, false)) {
                        enteredWrite.countDown()
                        releaseWrite.await()
                    }
                }
            )
            try {
                sink.append(listOf("blocked"))
                assertTrue(enteredWrite.await(5, TimeUnit.SECONDS))
                sink.append(listOf("queued-1"))
                sink.append(listOf("queued-2"))
                sink.clear()
                // Later appends evict each other, never the clear.
                sink.append(listOf("after-1"))
                sink.append(listOf("after-2"))
                sink.append(listOf("after-3"))
                releaseWrite.countDown()
                assertTrue(sink.flush(5_000L))
                // In-flight line landed, clear wiped it and the
                // dropped queue; only the newest post-clear line.
                assertEquals(listOf("after-3"), file.readLines())
            } finally {
                releaseWrite.countDown()
                sink.shutdown()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun fileSinkShutdownDrainsAndStopsAccepting() {
        val dir = Files.createTempDirectory("journal-test").toFile()
        try {
            val file = File(dir, ConnectionJournal.JOURNAL_FILE_NAME)
            val sink = ConnectionJournal.FileSink(listOf(file))
            sink.append(listOf("kept"))
            sink.shutdown()
            assertTrue(sink.flush(5_000L))
            sink.append(listOf("dropped"))
            assertEquals(listOf("kept"), file.readLines())
            // Shutdown before any write: no thread, no file.
            val idleFile = File(dir, "idle.log")
            val idle = ConnectionJournal.FileSink(listOf(idleFile))
            idle.shutdown()
            idle.append(listOf("never"))
            assertEquals(false, idleFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
