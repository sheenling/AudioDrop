package io.github.mkckr0.audio_share_app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the shared session write queue used by both RelayClient and DirectClient. */
class PeerSupportTest {

    @Test
    fun mediaQueueDropsOldestWhenFull() {
        val q = SessionWriteQueue(isClosed = { false }, onOverflow = {}, mediaCap = 3)
        val results = (0 until 5).map { q.enqueueMedia(byteArrayOf(it.toByte())) }
        assertEquals(
            listOf(
                RelaySendResult.QUEUED,
                RelaySendResult.QUEUED,
                RelaySendResult.QUEUED,
                RelaySendResult.DROPPED,
                RelaySendResult.DROPPED,
            ),
            results,
        )
        // Only the three newest frames remain, in order.
        val drained = (0 until 3).map { q.takeNext() as ByteArray }
        assertEquals(listOf<Byte>(2, 3, 4), drained.map { it[0] })
        assertEquals(0, q.queuedMs())
    }

    @Test
    fun controlFramesTakePriorityOverMedia() {
        val q = SessionWriteQueue(isClosed = { false }, onOverflow = {})
        q.enqueueMedia(byteArrayOf(1))
        q.enqueueControl(byteArrayOf(9))
        q.enqueueMedia(byteArrayOf(2))
        q.enqueueControl(byteArrayOf(8))
        assertEquals(9.toByte(), (q.takeNext() as ByteArray)[0])
        assertEquals(8.toByte(), (q.takeNext() as ByteArray)[0])
        assertEquals(1.toByte(), (q.takeNext() as ByteArray)[0])
        assertEquals(2.toByte(), (q.takeNext() as ByteArray)[0])
    }

    @Test
    fun queuedMsReflectsTenMsMediaFrames() {
        val q = SessionWriteQueue(isClosed = { false }, onOverflow = {})
        q.enqueueControl(byteArrayOf(1))
        assertEquals(0, q.queuedMs())
        q.enqueueMedia(byteArrayOf(1))
        q.enqueueMedia(byteArrayOf(2))
        assertEquals(20, q.queuedMs())
        q.clearMedia()
        assertEquals(0, q.queuedMs())
        assertEquals(1.toByte(), (q.takeNext() as ByteArray)[0]) // control frame kept
    }

    @Test
    fun clearAllDropsBothQueues() {
        val q = SessionWriteQueue(isClosed = { false }, onOverflow = {})
        q.enqueueControl(byteArrayOf(1))
        q.enqueueMedia(byteArrayOf(2))
        q.clearAll()
        assertEquals(0, q.queuedMs())
        // The next frame taken is the freshly queued one, proving both old queues were dropped.
        q.enqueueControl(byteArrayOf(3))
        assertEquals(3.toByte(), (q.takeNext() as ByteArray)[0])
    }

    @Test
    fun closedSessionRefusesEnqueuesAndWakesReader() {
        var closed = false
        val q = SessionWriteQueue(isClosed = { closed }, onOverflow = {})
        assertTrue(q.enqueueMedia(byteArrayOf(1)).accepted)
        closed = true
        q.wake()
        assertNull(q.takeNext())
        assertEquals(RelaySendResult.CLOSED, q.enqueueMedia(byteArrayOf(2)))
        q.enqueueControl(byteArrayOf(3)) // ignored, no crash
        q.enqueueErrorAndClose(byteArrayOf(4)) // ignored, no crash
        assertNull(q.takeNext())
    }

    @Test
    fun controlQueueOverflowClosesTheSessionInsteadOfGrowingUnbounded() {
        var overflows = 0
        var closed = false
        val q = SessionWriteQueue(
            isClosed = { closed },
            onOverflow = { reason ->
                overflows++
                assertTrue(reason.contains("control"))
                closed = true
            },
            controlCap = 4,
        )
        repeat(4) { q.enqueueControl(byteArrayOf(it.toByte())) }
        assertEquals(0, overflows)
        q.enqueueControl(byteArrayOf(99))
        assertEquals(1, overflows)
        assertTrue(closed)
        assertNull(q.takeNext()) // closed queue wakes readers with null
        q.enqueueControl(byteArrayOf(100))
        assertEquals(1, overflows) // closed sessions stay silent
    }

    @Test
    fun errorAndCloseQueuesErrorBeforeSentinel() {
        val q = SessionWriteQueue(isClosed = { false }, onOverflow = {})
        q.enqueueMedia(byteArrayOf(1))
        q.enqueueControl(byteArrayOf(5))
        q.enqueueErrorAndClose(byteArrayOf(7))
        assertTrue((q.takeNext() as ByteArray).contentEquals(byteArrayOf(5)))
        assertTrue((q.takeNext() as ByteArray).contentEquals(byteArrayOf(7)))
        assertSame(SessionWriteQueue.CLOSE_SENTINEL, q.takeNext())
        // Media stays queued behind the sentinel (a closing session never prioritises it).
        assertTrue((q.takeNext() as ByteArray).contentEquals(byteArrayOf(1)))
    }

    @Test
    fun publishConfigIsSharedBetweenClients() {
        val cfg = PublishConfig(channels = 1, bitrateBps = 32_000, label = "Android", sourceKind = "mic")
        assertEquals(10, cfg.frameMs)
        val same = cfg.copy()
        assertEquals(cfg, same)
        val changed = cfg.copy(sourceKind = "device")
        assertFalse(cfg == changed)
        val action = RelayPublishPolicy.onResult(ok = true, sent = cfg, want = changed)
        assertEquals(RelayPublishAction.STALE_RELEASE_AND_RETRY, action)
        assertEquals(RelayPublishAction.ACCEPT_SUCCESS, RelayPublishPolicy.onResult(true, cfg, cfg))
        assertEquals(RelayPublishAction.REPORT_FAILURE, RelayPublishPolicy.onResult(false, cfg, cfg))
        assertEquals(RelayPublishAction.STALE_RETRY, RelayPublishPolicy.onResult(false, cfg, changed))
        assertEquals(RelayPublishAction.STALE_DROP, RelayPublishPolicy.onResult(false, cfg, null))
        assertEquals(RelayPublishAction.STALE_DROP, RelayPublishPolicy.onResult(true, null, cfg))
    }
}
