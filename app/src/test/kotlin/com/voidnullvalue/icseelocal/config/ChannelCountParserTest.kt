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
