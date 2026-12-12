package com.voidnullvalue.icseelocal.recordings

import java.time.LocalDateTime

/** Length-delimited XM framing described by OpenIPC/python-dvr. No packet/frame equivalence. */
class XmMediaDemuxer(
    private val allowLeadingPartial: Boolean = false,
    private val emit: (XmMediaUnit) -> Unit,
) {
    private var synchronized = !allowLeadingPartial
    var discardedPrefixBytes = 0L
        private set

    private var pending = ByteArray(0)
    private var stopped = false

    fun stop() {
        stopped = true
    }

    private var codec: RecordingCodec? = null
    private var lastUnit = "none"
    private var consumedBytes = 0L
    private var fps = 0
    private var width = 0
    private var height = 0
    val bufferedBytes
        get() = pending.size

    fun feed(bytes: ByteArray) {
        if (stopped) return
        require(bytes.size <= MAX_UNIT_BYTES) { "Oversized network media payload" }
        require(pending.size.toLong() + bytes.size <= MAX_UNIT_BYTES + 65536L) {
            "Media buffer limit exceeded"
        }
        pending += bytes
        if (!synchronized) {
            var start = -1
            for (i in 0..(pending.size - 16)) {
                fun u(n: Int) = pending[i + n].toInt() and 255
                if (u(0) != 0 || u(1) != 0 || u(2) != 1 || u(3) != 0xFC) continue
                fun le(n: Int) = (0..3).fold(0L) { v, k -> v or (u(n + k).toLong() shl (8 * k)) }
                if (
                    (u(4) and 15) !in 2..3 ||
                        (u(5) and 31) !in 1..30 ||
                        (u(6) or ((u(4) and 0x30) shl 4)) == 0 ||
                        (u(7) or ((u(4) and 0xC0) shl 2)) == 0 ||
                        le(12) !in 1..MAX_UNIT_BYTES.toLong() ||
                        unpackTime(le(8)) == null
                )
                    continue
                start = i
                break
            }
            val skip = if (start >= 0) start else (pending.size - 15).coerceAtLeast(0)
            discardedPrefixBytes += skip
            require(discardedPrefixBytes <= 4L * 1024 * 1024) {
                "No XM video configuration within startup byte budget"
            }
            pending = pending.copyOfRange(skip, pending.size)
            if (start < 0) return
            synchronized = true
        }
        var offset = 0
        while (pending.size - offset >= 8) {
            // Some streams use four-byte Annex-B prefixes for their XM markers.
            if (
                pending[offset] == 0.toByte() &&
                    pending[offset + 1] == 0.toByte() &&
                    pending[offset + 2] == 0.toByte() &&
                    pending[offset + 3] == 1.toByte()
            )
                offset++
            require(
                pending[offset] == 0.toByte() &&
                    pending[offset + 1] == 0.toByte() &&
                    pending[offset + 2] == 1.toByte()
            ) {
                "Unsupported recording framing at offset $offset; expected XM media (consumed=$consumedBytes, previous=$lastUnit)"
            }
            val marker = pending[offset + 3].toInt() and 255
            val header =
                when (marker) {
                    0xFC -> 16
                    0xFD,
                    0xFA,
                    0xF9 -> 8
                    else -> error("Unsupported XM marker")
                }
            if (pending.size - offset < header) break
            fun u(i: Int) = pending[offset + i].toInt() and 255
            fun le(i: Int) =
                u(i).toLong() or
                    (u(i + 1).toLong() shl 8) or
                    (u(i + 2).toLong() shl 16) or
                    (u(i + 3).toLong() shl 24)
            val length =
                if (marker == 0xFA || marker == 0xF9) (u(6) or (u(7) shl 8)).toLong()
                else le(if (marker == 0xFC) 12 else 4)
            require(length in 1..MAX_UNIT_BYTES.toLong()) { "Invalid or oversized XM unit" }
            if (pending.size - offset < header + length) break
            lastUnit =
                "marker=${marker.toString(16)}, header=$header, length=$length, T=${u(4)}, N=${u(5)}"
            consumedBytes += header + length
            val payload = pending.copyOfRange(offset + header, offset + header + length.toInt())
            when (marker) {
                0xFC -> {
                    codec =
                        when (u(4) and 15) {
                            2 -> RecordingCodec.AVC
                            3 -> RecordingCodec.HEVC
                            else -> error("Unsupported recording video codec")
                        }
                    fps = u(5) and 31
                    width = (u(6) or ((u(4) and 0x30) shl 4)) * 8
                    height = (u(7) or ((u(4) and 0xC0) shl 2)) * 8
                    require(fps in 1..120 && width in 8..8192 && height in 8..8192) {
                        "Invalid XM video configuration"
                    }
                    val time = unpackTime(le(8)) ?: error("Invalid XM recording timestamp")
                    emit(XmMediaUnit.Video(payload, codec!!, fps, width, height, time))
                }
                0xFD ->
                    emit(
                        XmMediaUnit.Video(
                            payload,
                            codec ?: error("Video before XM configuration"),
                            fps,
                            width,
                            height,
                            null,
                        )
                    )
                0xFA -> {
                    if (u(4) == 0x0E && u(5) == 2) emit(XmMediaUnit.Alaw(payload))
                    else emit(XmMediaUnit.UnsupportedAudio)
                }
                0xF9 -> emit(XmMediaUnit.Metadata(u(4), payload))
            // Metadata wrapper is intentionally not fed to a codec.
            }
            if (stopped) {
                pending = ByteArray(0)
                return
            }
            offset += header + length.toInt()
        }
        if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
    }

    fun finish() {
        require(pending.isEmpty()) {
            "Incomplete XM media unit at end of stream (pending=${pending.size}, consumed=$consumedBytes, previous=$lastUnit)"
        }
    }

    companion object {
        const val MAX_UNIT_BYTES = 2 * 1024 * 1024

        fun unpackTime(value: Long): LocalDateTime? = runCatching {
            LocalDateTime.of(
                2000 + ((value ushr 26) and 63).toInt(),
                ((value ushr 22) and 15).toInt(),
                ((value ushr 17) and 31).toInt(),
                ((value ushr 12) and 31).toInt(),
                ((value ushr 6) and 63).toInt(),
                (value and 63).toInt(),
            )
        }
            .getOrNull()
    }
}

enum class RecordingCodec(val mime: String) {
    AVC("video/avc"),
    HEVC("video/hevc"),
}

sealed interface XmMediaUnit {
    data class Video(
        val bytes: ByteArray,
        val codec: RecordingCodec,
        val fps: Int,
        val width: Int,
        val height: Int,
        val cameraTime: LocalDateTime?,
    ) : XmMediaUnit

    data class Alaw(val bytes: ByteArray) : XmMediaUnit

    data class Metadata(val type: Int, val bytes: ByteArray) : XmMediaUnit

    data object UnsupportedAudio : XmMediaUnit
}

/** A wrapper defines a complete picture, including every slice. Codec is fixed by its header. */
class RecordingVideoAssembler {
    private var codec: RecordingCodec? = null
    private val parameters = linkedMapOf<Int, ByteArray>()
    private var started = false
    private var droppingRasl = false
    private var configuration = emptyList<ByteArray>()

    fun assemble(unit: XmMediaUnit.Video): RecordingVideoSample? {
        if (codec != unit.codec) {
            codec = unit.codec
            parameters.clear()
            started = false
            configuration = emptyList()
        }
        val nals = splitNals(unit.bytes)
        val needed = if (unit.codec == RecordingCodec.AVC) setOf(7, 8) else setOf(32, 33, 34)
        fun type(n: ByteArray) =
            if (unit.codec == RecordingCodec.AVC) n[0].toInt() and 31
            else (n[0].toInt() ushr 1) and 63
        for (nal in nals) {
            val t = type(nal)
            if (t in needed) {
                if (parameters[t]?.contentEquals(nal) == false) started = false
                parameters[t] = nal
            }
        }
        if (!parameters.keys.containsAll(needed)) return null
        val video = nals.filter {
            val t = type(it)
            if (unit.codec == RecordingCodec.AVC) t in 1..5 else t in 0..31
        }
        if (video.isEmpty()) return null
        val firstType = type(video.first())
        val key = if (unit.codec == RecordingCodec.AVC) firstType == 5 else firstType in 16..21
        if (!started && !key) return null
        if (unit.codec == RecordingCodec.HEVC && droppingRasl && firstType in 8..9) return null
        droppingRasl = unit.codec == RecordingCodec.HEVC && key && firstType !in 19..20
        val nextConfiguration = needed.sorted().map { parameters.getValue(it) }
        val changed =
            configuration.size != nextConfiguration.size ||
                configuration.zip(nextConfiguration).any { !it.first.contentEquals(it.second) }
        configuration = nextConfiguration
        started = true
        // Exclude every proprietary wrapper; retain configuration and codec NALs.
        val clean = nals.filter {
            val t = type(it)
            if (unit.codec == RecordingCodec.AVC) t in 1..12 else t in 0..40
        }
        val total = clean.sumOf { it.size.toLong() + 4 }
        require(total <= XmMediaDemuxer.MAX_UNIT_BYTES) { "Video access unit exceeds limit" }
        val output = java.io.ByteArrayOutputStream(total.toInt())
        clean.forEach {
            output.write(START_CODE)
            output.write(it)
        }
        return RecordingVideoSample(
            output.toByteArray(),
            unit.codec,
            unit.width,
            unit.height,
            configuration.map { START_CODE + it },
            key,
            changed,
        )
    }

    companion object {
        val START_CODE = byteArrayOf(0, 0, 0, 1)

        fun splitNals(bytes: ByteArray): List<ByteArray> {
            val ranges = mutableListOf<Pair<Int, Int>>()
            var start = -1
            var i = 0
            while (i + 3 <= bytes.size) {
                val prefix =
                    when {
                        i + 4 <= bytes.size &&
                            bytes[i] == 0.toByte() &&
                            bytes[i + 1] == 0.toByte() &&
                            bytes[i + 2] == 0.toByte() &&
                            bytes[i + 3] == 1.toByte() -> 4
                        bytes[i] == 0.toByte() &&
                            bytes[i + 1] == 0.toByte() &&
                            bytes[i + 2] == 1.toByte() -> 3
                        else -> 0
                    }
                if (prefix > 0) {
                    if (start >= 0 && i > start) ranges += start to i
                    start = i + prefix
                    i += prefix
                } else i++
            }
            if (start >= 0 && start < bytes.size) ranges += start to bytes.size
            require(ranges.isNotEmpty() && ranges.size <= 4096) { "Invalid Annex-B picture" }
            return ranges
                .map { bytes.copyOfRange(it.first, it.second) }
                .onEach {
                    require(it.isNotEmpty() && it[0].toInt() and 128 == 0) { "Invalid codec NAL" }
                }
        }
    }
}

data class RecordingVideoSample(
    val bytes: ByteArray,
    val codec: RecordingCodec,
    val width: Int,
    val height: Int,
    val configuration: List<ByteArray>,
    val key: Boolean,
    val configurationChanged: Boolean,
)
