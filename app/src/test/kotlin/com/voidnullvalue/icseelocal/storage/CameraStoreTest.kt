package com.voidnullvalue.icseelocal.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraStoreTest {
    @Test
    fun `duplicate camera ids keep the newest stored entry`() {
        val old = storedCamera(id = "same", displayName = "Old")
        val other = storedCamera(id = "other", displayName = "Other")
        val newest = storedCamera(id = "same", displayName = "Newest")

        val repaired = listOf(old, other, newest).deduplicateByIdKeepingNewest()

        assertEquals(listOf("other", "same"), repaired.map { it.id })
        assertEquals("Newest", repaired.last().displayName)
    }

    @Test
    fun `channel names round-trip through toDescriptor`() {
        val stored = storedCamera(id = "nvr", displayName = "NVR")
            .copy(channelCount = 3, channelNames = listOf("CAM-01", "Front door", "D03"))
        assertEquals(listOf("CAM-01", "Front door", "D03"), stored.toDescriptor().channelNames)
    }

    @Test
    fun `stored names longer than channelCount are trimmed to the pager range`() {
        val stored = storedCamera(id = "nvr", displayName = "NVR")
            .copy(channelCount = 2, channelNames = listOf("A", "B", "C"))
        assertEquals(listOf("A", "B"), stored.toDescriptor().channelNames)
    }

    @Test
    fun `stored names shorter than channelCount are dropped`() {
        val stored = storedCamera(id = "nvr", displayName = "NVR")
            .copy(channelCount = 4, channelNames = listOf("A", "B"))
        assertNull(stored.toDescriptor().channelNames)
    }

    @Test
    fun `null channel names survive the mapping`() {
        val stored = storedCamera(id = "cam", displayName = "Cam")
        assertNull(stored.toDescriptor().channelNames)
    }

    private fun storedCamera(id: String, displayName: String) = StoredCamera(
        id = id,
        displayName = displayName,
        host = "192.0.2.1",
        dvripPort = 34567,
        channel = 0,
        streamType = "MAIN",
        rtspFallbackEnabled = true,
        rtspPort = 554,
    )
}
