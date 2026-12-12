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
    fun `orphan children without a parent are preserved as standalone entries`() {
        // The parent entry was never saved (or deleted) -- the children are
        // real configured cameras and must not be silently discarded.
        val merged = listOf(camera("nvr#ch2"), camera("nvr#ch3")).mergeChannelChildren()
        assertEquals(2, merged.size)
        assertEquals(listOf("nvr#ch2", "nvr#ch3"), merged.map { it.id })
    }

    @Test
    fun `child credentials are inherited when the parent has none`() {
        val child = camera("nvr#ch2", channel = 1).copy(
            credentialIvBase64 = "iv",
            credentialCiphertextBase64 = "ct",
        )
        val merged = listOf(camera("nvr"), child).mergeChannelChildren()
        assertEquals(1, merged.size)
        assertEquals("iv", merged[0].credentialIvBase64)
        assertEquals("ct", merged[0].credentialCiphertextBase64)
    }

    @Test
    fun `parent credentials are never overwritten by children`() {
        val child = camera("nvr#ch2", channel = 1).copy(
            credentialIvBase64 = "child-iv",
            credentialCiphertextBase64 = "child-ct",
        )
        val merged = listOf(camera("nvr").copy(credentialIvBase64 = "p-iv", credentialCiphertextBase64 = "p-ct"), child).mergeChannelChildren()
        assertEquals("p-iv", merged[0].credentialIvBase64)
        assertEquals("p-ct", merged[0].credentialCiphertextBase64)
    }

    @Test
    fun `existing channelCount is only ever raised`() {
        val merged = listOf(camera("nvr", channelCount = 8), camera("nvr#ch2")).mergeChannelChildren()
        assertEquals(8, merged[0].channelCount)
    }
    @Test
    fun `credentials are inherited without increasing channel count`() {
        val parent = camera("nvr", channelCount = 8)
        val child = camera("nvr#ch2", channel = 1).copy(
            credentialIvBase64 = "child-iv", credentialCiphertextBase64 = "child-ct",
        )
        val merged = listOf(parent, child).mergeChannelChildren().single()
        assertEquals(8, merged.channelCount)
        assertEquals("child-iv", merged.credentialIvBase64)
        assertEquals("child-ct", merged.credentialCiphertextBase64)
    }

    @Test
    fun `incomplete credential pairs are never mixed`() {
        val parent = camera("nvr", channelCount = 4).copy(credentialIvBase64 = "old-iv")
        val child = camera("nvr#ch2", channel = 1).copy(
            credentialIvBase64 = "new-iv", credentialCiphertextBase64 = "new-ct",
        )
        val merged = listOf(parent, child).mergeChannelChildren().single()
        assertEquals("new-iv", merged.credentialIvBase64)
        assertEquals("new-ct", merged.credentialCiphertextBase64)
    }
}
