package com.voidnullvalue.icseelocal.ui.live

import com.voidnullvalue.icseelocal.model.CameraDescriptor
import org.junit.Assert.assertEquals
import org.junit.Test

class PagerEntriesTest {
    private fun camera(id: String, channel: Int = 0, channelCount: Int = 1) = CameraDescriptor(
        id = id,
        displayName = "Dev $id",
        host = "192.168.1.60",
        channel = channel,
        channelCount = channelCount,
    )

    @Test
    fun `single-channel camera yields exactly one page`() {
        val entries = buildPagerEntries(listOf(camera("cam")))
        assertEquals(1, entries.size)
        assertEquals(0, entries[0].channelIndex)
        assertEquals("Dev cam", entries[0].label)
        assertEquals(1, entries[0].rtspChannel)
    }

    @Test
    fun `multi-channel device expands into one page per channel`() {
        val entries = buildPagerEntries(listOf(camera("nvr", channelCount = 4)))
        assertEquals(4, entries.size)
        assertEquals((1..4).toList(), entries.map { it.rtspChannel })
        assertEquals((0..3).toList(), entries.map { it.channelIndex })
        assertEquals(
            listOf("Dev nvr CH1", "Dev nvr CH2", "Dev nvr CH3", "Dev nvr CH4"),
            entries.map { it.label },
        )
    }

    @Test
    fun `descriptor channel offsets the rtsp channel range`() {
        val entries = buildPagerEntries(listOf(camera("nvr", channel = 4, channelCount = 2)))
        assertEquals(listOf(5, 6), entries.map { it.rtspChannel })
    }

    @Test
    fun `camera order and grouping are preserved`() {
        val entries = buildPagerEntries(listOf(camera("a"), camera("nvr", channelCount = 2), camera("b")))
        assertEquals(listOf("a", "nvr", "nvr", "b"), entries.map { it.camera.id })
    }

    @Test
    fun `non-positive channelCount degrades to a single page`() {
        val entries = buildPagerEntries(listOf(camera("cam", channelCount = 0)))
        assertEquals(1, entries.size)
    }

    @Test
    fun `oversized stored channel count is bounded`() {
        assertEquals(64, buildPagerEntries(listOf(camera("bad", channelCount = Int.MAX_VALUE))).size)
    }

    @Test
    fun `device channel names replace the synthetic CHn labels`() {
        val nvr = camera("nvr", channelCount = 3).copy(channelNames = listOf("CAM-01", "Front door", "D03"))
        val entries = buildPagerEntries(listOf(nvr))
        assertEquals(
            listOf("Dev nvr CAM-01", "Dev nvr Front door", "Dev nvr D03"),
            entries.map { it.label },
        )
    }

    @Test
    fun `blank device name falls back to CHn for that page only`() {
        val nvr = camera("nvr", channelCount = 2).copy(channelNames = listOf("CAM-01", ""))
        val entries = buildPagerEntries(listOf(nvr))
        assertEquals(listOf("Dev nvr CAM-01", "Dev nvr CH2"), entries.map { it.label })
    }

    @Test
    fun `name index follows the descriptor channel offset`() {
        // camera.channel = 4 -> pages stream RTSP channels 5..6 and must read
        // the same offset into the device-wide name array.
        val nvr = camera("nvr", channel = 4, channelCount = 2)
            .copy(channelNames = listOf("A", "B", "C", "D", "Front door", "Backyard"))
        val entries = buildPagerEntries(listOf(nvr))
        assertEquals(listOf("Dev nvr Front door", "Dev nvr Backyard"), entries.map { it.label })
    }

    @Test
    fun `single-channel camera ignores channel names`() {
        val cam = camera("cam").copy(channelNames = listOf("CAM-01"))
        val entries = buildPagerEntries(listOf(cam))
        assertEquals("Dev cam", entries[0].label)
    }
}
