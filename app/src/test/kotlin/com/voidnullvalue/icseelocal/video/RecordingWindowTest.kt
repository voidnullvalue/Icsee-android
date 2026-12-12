package com.voidnullvalue.icseelocal.video

import org.junit.Assert.*
import org.junit.Test

class RecordingWindowTest {
    private val begin = "2026-12-10 09:00:00"
    private val end = "2026-12-10 10:00:00"

    @Test fun `null trim bounds select full recording`() {
        assertEquals(RecordingWindow(3600000000L, 0L, 3600000000L),
            recordingWindow(begin, end, null, null))
    }

    @Test fun `nonzero range is relative to file start`() {
        assertEquals(RecordingWindow(3600000000L, 600000000L, 720000000L),
            recordingWindow(begin, end, "2026-12-10 09:10:00", "2026-12-10 09:12:00"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `out of bounds range fails`() {
        recordingWindow(begin, end, "2026-12-10 08:59:00", end)
    }

    @Test fun `only explicit termination accepts full download`() {
        assertTrue(transferAccepted(TransferOutcome.TERMINATED, 1L, false))
        assertFalse(transferAccepted(TransferOutcome.TERMINATED, 0L, false))
        assertFalse(transferAccepted(TransferOutcome.INTERRUPTED, Long.MAX_VALUE, false))
        assertFalse(transferAccepted(TransferOutcome.BUDGET, Long.MAX_VALUE, false))
        assertTrue(transferAccepted(TransferOutcome.BUDGET, 1024L, true))
    }

    @Test fun `short large and unknown size recordings stream`() {
        val shortEnd = "2026-12-10 09:01:00"
        assertFalse(RecordedClipExporter.dropsAudio(begin, shortEnd, 100))
        assertTrue(RecordedClipExporter.dropsAudio(begin, shortEnd, 65536))
        assertTrue(RecordedClipExporter.dropsAudio(begin, shortEnd, 0))
        assertTrue(RecordedClipExporter.dropsAudio(begin, end, 100))
    }
}
