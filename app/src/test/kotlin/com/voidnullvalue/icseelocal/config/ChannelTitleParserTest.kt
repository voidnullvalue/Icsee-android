package com.voidnullvalue.icseelocal.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Parser tests for the CONFIG_GET_EX (1048) "ChannelTitle" catalog. The
 * fixture is byte-accurate from the live Partizan client capture on an
 * NBD88X16S-KL-V3 hybrid NVR (V4.03.R11) -- that firmware answers Ret 607
 * for "ChannelTitle" on the classic 1042 but Ret 100 on 1048.
 */
class ChannelTitleParserTest {
    @Test
    fun `real fixture from NBD88X16S-KL-V3 capture parses to 10 names`() {
        val json = """
            { "ChannelTitle" : [ "CAM-01", "CAM-02", "CAM-03", "CAM-04", "D05",
                                 "D06", "D07", "D08", "D09", "D10" ],
              "Name" : "ChannelTitle", "Ret" : 100, "SessionID" : "0x000001C9" }
        """.trimIndent()
        assertEquals(
            listOf("CAM-01", "CAM-02", "CAM-03", "CAM-04", "D05", "D06", "D07", "D08", "D09", "D10"),
            parseChannelTitleNames(json),
        )
    }

    @Test
    fun `missing array key is null`() {
        assertNull(parseChannelTitleNames("""{"Name":"ChannelTitle","Ret":100}"""))
    }

    @Test
    fun `malformed json is null not thrown`() {
        assertNull(parseChannelTitleNames("""{"ChannelTitle": ["""))
    }

    @Test
    fun `null entries degrade to empty strings keeping index alignment`() {
        val json = """{"ChannelTitle":["Front", 5, null, "Back"],"Ret":100}"""
        assertEquals(listOf("Front", "5", "", "Back"), parseChannelTitleNames(json))
    }

    @Test
    fun `blank names are preserved in the list`() {
        // Index alignment matters: trimming blanks would shift every later label.
        val json = """{"ChannelTitle":["A","","C"],"Ret":100}"""
        assertEquals(listOf("A", "", "C"), parseChannelTitleNames(json))
    }
}
