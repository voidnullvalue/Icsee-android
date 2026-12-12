package com.voidnullvalue.icseelocal.video

import org.junit.Assert.assertEquals
import org.junit.Test

class AnnexBStreamSplitterTest {
    private fun nal(vararg bytes: Int) = bytes.map { it.toByte() }.toByteArray()
    private val sc3 = nal(0, 0, 1)
    private val sc4 = nal(0, 0, 0, 1)

    @Test
    fun `splits NALs fed in one chunk`() {
        val s = AnnexBStreamSplitter()
        val data = sc3 + nal(0x65) + sc3 + nal(0x41)
        val out = (s.feed(data) + s.finish()).map { it.second }
        assertEquals(2, out.size)
        assertEquals(nal(0x65).toList(), out[0].toList())
        assertEquals(nal(0x41).toList(), out[1].toList())
    }

    @Test
    fun `handles chunk boundaries in every position`() {
        val s = AnnexBStreamSplitter()
        val data = sc3 + nal(0x65) + sc3 + nal(0x41) + sc3 + nal(0x26)
        val results = mutableListOf<List<ByteArray>>()
        // Feed byte-by-byte: any boundary position must produce identical NALs.
        for (b in data) results += s.feed(byteArrayOf(b)).map { it.second }
        results += s.finish().map { it.second }
        val out = results.flatten()
        assertEquals(3, out.size)
        assertEquals(nal(0x65).toList(), out[0].toList())
        assertEquals(nal(0x41).toList(), out[1].toList())
        assertEquals(nal(0x26).toList(), out[2].toList())
    }

    @Test
    fun `four-byte start codes leave no zero on the previous NAL`() {
        val s = AnnexBStreamSplitter()
        val data = sc3 + nal(0x65) + sc4 + nal(0x41)
        val out = (s.feed(data) + s.finish()).map { it.second }
        assertEquals(2, out.size)
        assertEquals(nal(0x65).toList(), out[0].toList())
    }

    @Test
    fun `net behavior matches XmClipParser splitAnnexB on random-ish data`() {
        // Deterministic byte soup with 3- and 4-byte codes and zero tails.
        val data = byteArrayOf(0, 0, 1, 0x67, 1, 2, 0, 0, 0, 1, 0x68, 3, 0, 0, 1, 0x65, 9, 9, 0)
        val expected = XmClipParser.splitAnnexB(data)
        val s = AnnexBStreamSplitter()
        val streamed = mutableListOf<ByteArray>()
        // Split at odd boundaries.
        var i = 0
        while (i < data.size) {
            val n = minOf(3, data.size - i)
            streamed += s.feed(data.copyOfRange(i, i + n)).map { it.second }
            i += n
        }
        streamed += s.finish().map { it.second }
        assertEquals(expected.size, streamed.size)
        expected.forEachIndexed { idx, n ->
            org.junit.Assert.assertArrayEquals("NAL #$idx", n, streamed[idx])
        }
    }

    @Test
    fun `empty input yields nothing`() {
        val s = AnnexBStreamSplitter()
        assertEquals(0, s.feed(ByteArray(0)).size)
        assertEquals(0, s.finish().size)
        // A stream of only zeros yields no NAL.
        val s2 = AnnexBStreamSplitter()
        assertEquals(0, s2.feed(nal(0, 0, 0, 0)).size)
        assertEquals(0, s2.finish().size)
    }
    @Test
    fun `offsets point to the NAL payload not the following start code`() {
        val s = AnnexBStreamSplitter()
        val data = sc3 + nal(0x65, 0, 4) + sc4 + nal(0x41)
        val out = data.flatMap { s.feed(byteArrayOf(it)) } + s.finish()
        assertEquals(listOf(3L, 10L), out.map { it.first })
    }
}
