package com.voidnullvalue.icseelocal.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChannelCountParserTest {
    @Test
    fun `ChannelTitle array length is the channel count`() {
        val json = """
            {"Name":"ChannelTitle","ChannelTitle":[
              {"Name":"Front door","Type":0},
              {"Name":"Backyard","Type":0},
              {"Name":"Garage","Type":0}
            ],"Ret":100,"SessionID":"0x1"}
        """.trimIndent()
        assertEquals(3, parseChannelCount(json))
    }

    @Test
    fun `Camera Param array length is the channel count`() {
        val json = """
            {"Name":"Camera.Param","Camera.Param":[
              {"Channel":0,"EncodeMode":"Main"},
              {"Channel":1,"EncodeMode":"Main"}
            ],"Ret":100,"SessionID":"0x1"}
        """.trimIndent()
        assertEquals(2, parseChannelCount(json))
    }

    @Test
    fun `response with no array-valued key is null`() {
        val json = """{"Name":"SystemInfo","SystemInfo":{"SerialNo":"abc"},"Ret":100}"""
        assertNull(parseChannelCount(json))
    }

    @Test
    fun `empty array counts as no data not zero`() {
        val json = """{"Name":"ChannelTitle","ChannelTitle":[],"Ret":100}"""
        assertNull(parseChannelCount(json))
    }

    @Test
    fun `error response is null`() {
        val json = """{"Name":"ChannelTitle","Ret":119,"SessionID":"0x1"}"""
        assertNull(parseChannelCount(json))
    }

    @Test
    fun `malformed json is null`() {
        assertNull(parseChannelCount("not json at all"))
        assertNull(parseChannelCount(""))
    }

    @Test
    fun `reserved keys are never treated as channels`() {
        // SessionID is a string, Name/Ret scalars -- none of them arrays.
        val json = """{"Name":"X","Ret":100,"SessionID":"0x1"}"""
        assertNull(parseChannelCount(json))
    }
}

class SystemInfoChannelCountTest {
    @Test
    fun `DigChannel counts digital channels on hybrid NVR firmware`() {
        // Live-probed from an NBD88X16S-KL-V3 (V4.03.R11.C6380251) where all
        // Camera.*/ChannelTitle config catalogs answer Ret 607.
        val json = """
            {"Name":"SystemInfo","Ret":100,"SessionID":"0x12d","SystemInfo":{
              "AlarmInChannel":0,"AlarmOutChannel":0,"AudioInChannel":0,
              "DigChannel":10,"ExtraChannel":0,
              "HardWare":"NBD88X16S-KL-V3","SerialNo":"f20bf1450e8c3b2cpaa4",
              "TalkInChannel":1,"TalkOutChannel":1
            }}
        """.trimIndent()
        assertEquals(10, parseChannelCountFromSystemInfo(json))
    }

    @Test
    fun `VideoInChannel and DigChannel sum on hybrid devices`() {
        val json = """
            {"SystemInfo":{"VideoInChannel":6,"DigChannel":10}}
        """.trimIndent()
        assertEquals(16, parseChannelCountFromSystemInfo(json))
    }

    @Test
    fun `zero channels is no data`() {
        assertNull(parseChannelCountFromSystemInfo("""{"SystemInfo":{"DigChannel":0}}"""))
    }

    @Test
    fun `missing SystemInfo is null`() {
        assertNull(parseChannelCountFromSystemInfo("""{"Name":"SystemInfo","Ret":100}"""))
        assertNull(parseChannelCountFromSystemInfo("garbage"))
    }

    @Test
    fun `invalid or oversized SystemInfo channel counts are rejected`() {
        assertNull(parseChannelCountFromSystemInfo("""{"SystemInfo":{"DigChannel":2147483647}}"""))
        assertNull(parseChannelCountFromSystemInfo("""{"SystemInfo":{"DigChannel":5,"VideoInChannel":-1}}"""))
    }
}
