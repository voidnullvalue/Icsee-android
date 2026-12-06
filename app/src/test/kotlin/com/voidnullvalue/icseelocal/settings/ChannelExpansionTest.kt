package com.voidnullvalue.icseelocal.settings

import com.voidnullvalue.icseelocal.model.CameraDescriptor
import com.voidnullvalue.icseelocal.ui.settings.expandChannelDescriptors
import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelExpansionTest {
    private val base = CameraDescriptor(
        id = "aa:bb:cc:dd:ee:ff",
        displayName = "Garage NVR",
        host = "192.168.1.60",
        channel = 0,
    )

    @Test
    fun `count of one keeps the base entry untouched`() {
        val expanded = expandChannelDescriptors(base, 1)
        assertEquals(listOf(base), expanded)
   }

    @Test
    fun `multi-channel expansion suffixes ids and names and sets channels`() {
        val expanded = expandChannelDescriptors(base, 3)
        assertEquals(3, expanded.size)
        assertEquals("aa:bb:cc:dd:ee:ff", expanded[0].id)
        assertEquals(0, expanded[0].channel)
        assertEquals("aa:bb:cc:dd:ee:ff#ch2", expanded[1].id)
        assertEquals("Garage NVR CH2", expanded[1].displayName)
        assertEquals(1, expanded[1].channel)
        assertEquals("aa:bb:cc:dd:ee:ff#ch3", expanded[2].id)
        assertEquals("Garage NVR CH3", expanded[2].displayName)
        assertEquals(2, expanded[2].channel)
    }

    @Test
    fun `other fields are preserved on every entry`() {
        val base = base.copy(rtspPort = 8554, mac = "aa:bb:cc:dd:ee:ff", serialNumber = "SN123")
        for (entry in expandChannelDescriptors(base, 4)) {
            assertEquals("192.168.1.60", entry.host)
            assertEquals(8554, entry.rtspPort)
            assertEquals("aa:bb:cc:dd:ee:ff", entry.mac)
            assertEquals("SN123", entry.serialNumber)
        }
    }

    @Test
    fun `non-positive counts still yield the base entry`() {
        assertEquals(listOf(base), expandChannelDescriptors(base, 0))
        assertEquals(listOf(base), expandChannelDescriptors(base, -5))
    }

    @Test
    fun `expanded ids never collide with the base id`() {
        val ids = expandChannelDescriptors(base, 5).map { it.id }
        assertEquals(ids.size, ids.distinct().size)
    }
}
