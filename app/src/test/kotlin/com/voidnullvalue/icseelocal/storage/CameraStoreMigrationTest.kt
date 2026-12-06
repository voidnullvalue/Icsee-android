package com.voidnullvalue.icseelocal.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraStoreMigrationTest {
    private fun camera(
        id: String,
        channel: Int = 0,
        channelCount: Int = 1,
        displayName: String = id,
    ) = StoredCamera(
        id = id,
        displayName = displayName,
        host = "192.168.1.60",
        dvripPort = 34567,
        channel = channel,
        channelCount = channelCount,
        streamType = "MAIN",
        rtspFallbackEnabled = false,
        rtspPort = 554,
    )

    @Test
    fun `per-channel children fold into the parent channelCount`() {
        val merged = listOf(
            camera("nvr", displayName = "Garage NVR"),
            camera("nvr#ch2", channel = 1, displayName = "Garage NVR CH2"),
            camera("nvr#ch3", channel = 2, displayName = "Garage NVR CH3"),
            camera("nvr#ch4", channel = 3, displayName = "Garage NVR CH4"),
        ).mergeChannelChildren()

        assertEquals(1, merged.size)
        assertEquals("nvr", merged[0].id)
        assertEquals(4, merged[0].channelCount)
        assertEquals("Garage NVR", merged[0].displayName)
        assertEquals(0, merged[0].channel)
    }

    @Test
    fun `parent without children is untouched`() {
        val original = listOf(camera("cam1"), camera("cam2", channel = 3))
        assertEquals(original, original.mergeChannelChildren())
    }

    @Test
    fun `list without children is returned unchanged`() {
        val original = listOf(camera("a"), camera("b"))
        assertTrue(original === original.mergeChannelChildren())
    }

    @Test
    fun `order of parents is preserved`() {
        val merged = listOf(camera("first"), camera("nvr"), camera("last"), camera("nvr#ch2")).mergeChannelChildren()
        assertEquals(listOf("first", "nvr", "last"), merged.map { it.id })
    }

    @Test
    fun `orphan children without a parent are dropped`() {
        val merged = listOf(camera("nvr#ch2"), camera("nvr#ch3")).mergeChannelChildren()
        assertTrue(merged.isEmpty())
    }

    @Test
    fun `existing channelCount is only ever raised`() {
        val merged = listOf(camera("nvr", channelCount = 8), camera("nvr#ch2")).mergeChannelChildren()
        assertEquals(8, merged[0].channelCount)
    }
}
