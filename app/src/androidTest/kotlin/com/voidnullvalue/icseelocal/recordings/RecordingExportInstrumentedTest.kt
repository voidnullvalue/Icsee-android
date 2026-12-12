package com.voidnullvalue.icseelocal.recordings

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voidnullvalue.icseelocal.crypto.NullSessionCrypto
import com.voidnullvalue.icseelocal.dvrip.*
import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only generated test-pattern footage on loopback. No camera credentials or LAN probes. */
@androidx.media3.common.util.UnstableApi
@RunWith(AndroidJUnit4::class)
class RecordingExportInstrumentedTest {
    @Test fun avcWithAlawExportsIncrementallyWithoutTerminator() = export("h264")

    @Test fun hevcWithAlawExportsIncrementallyWithoutTerminator() = export("hevc")

    @Test fun lateSupportedAudioIsPreserved() = export("h264", lateAudio = true)

    private fun export(codec: String, lateAudio: Boolean = false): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val fixture =
            instrumentation.context.assets.open("synthetic-18s.$codec.xm").use { it.readBytes() }
        val media = syntheticScenario(fixture, lateAudio = lateAudio)
        val begin = cameraTime("2026-12-01 12:30:00")!!
        val segment =
            RecordingSegment(
                RecordingIdentity(
                    "synthetic",
                    2,
                    "/hour.$codec",
                    begin.minusMinutes(30),
                    begin.plusMinutes(30),
                ),
                300_000_000,
            )
        val output =
            java.io.File.createTempFile(
                "test_export_",
                ".mp4",
                instrumentation.targetContext.cacheDir,
            )
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val camera =
                async(Dispatchers.IO) {
                    server.accept().use { client ->
                        client.soTimeout = 5000
                        fun ack(id: Int) {
                            client
                                .getOutputStream()
                                .write(
                                    DvripFrame.of(
                                            1u,
                                            1u,
                                            id,
                                            DvripPayloads.encodeJson(
                                                """{"Name":"OPPlayBack","Ret":100}"""
                                            ),
                                        )
                                        .encode()
                                )
                        }
                        read(client)
                        ack(1425)
                        read(client)
                        ack(1421)
                        // EndTime ignored and no zero-length terminator. The receiver
                        // must close early after enough actual media arrives.
                        runCatching {
                            var position = 0
                            while (position < media.size) {
                                val end = minOf(position + 4096, media.size)
                                client
                                    .getOutputStream()
                                    .write(
                                        DvripFrame.of(
                                                1u,
                                                1u,
                                                1426,
                                                media.copyOfRange(position, end),
                                            )
                                            .encode()
                                    )
                                client.getOutputStream().flush()
                                position = end
                                Thread.sleep(1)
                            }
                            read(client)
                        }
                    }
                }
            try {
                val manager = RecordingExportManager {
                    val transport =
                        DvripTransport(
                            "127.0.0.1",
                            server.localPort,
                            incomingBufferFrames = 2,
                            maxPayloadBytes = 256 * 1024,
                        )
                    RecordingConnection(
                        transport,
                        DvripCommandChannel(transport, 1u, NullSessionCrypto),
                        1u,
                    )
                }
                val started = android.os.SystemClock.elapsedRealtime()
                val result =
                    withTimeout(20000) {
                        manager.export(segment, begin, begin.plusSeconds(16), output, 1)
                    }
                assertEquals(CompletionReason.INTERVAL_SATISFIED, result.completion)
                assertTrue(result.bytesReceived < media.size)
                assertEquals(begin, result.actualBegin)
                assertTrue(result.actualEnd >= begin.plusSeconds(16))
                validateRecordingMp4(output)
                try {
                    validateRecordingMp4(output, expectedVideoSpanUs = 1_000_000)
                    fail("A playable container with materially wrong coverage must be rejected")
                } catch (expected: IllegalArgumentException) {
                    assertTrue(expected.message!!.contains("coverage"))
                }
                val extractor = android.media.MediaExtractor()
                try {
                    extractor.setDataSource(output.absolutePath)
                    val formats =
                        (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
                    assertTrue(
                        formats.any {
                            it.getString(android.media.MediaFormat.KEY_MIME) == "audio/mp4a-latm"
                        }
                    )
                    assertTrue(
                        formats.any {
                            it.getString(android.media.MediaFormat.KEY_MIME) ==
                                if (codec == "h264") "video/avc" else "video/hevc"
                        }
                    )
                    if (lateAudio) {
                        val track =
                            (0 until extractor.trackCount).first {
                                extractor
                                    .getTrackFormat(it)
                                    .getString(android.media.MediaFormat.KEY_MIME) ==
                                    "audio/mp4a-latm"
                            }
                        extractor.selectTrack(track)
                        assertTrue(
                            "Late audio must retain its recording-relative offset",
                            extractor.sampleTime >= 2_500_000,
                        )
                    }
                } finally {
                    extractor.release()
                }
                val name = "synthetic_${codec}_${if (lateAudio) "late" else "normal"}.mp4"
                val published =
                    com.voidnullvalue.icseelocal.video.RecordedVideoStore.save(
                        instrumentation.targetContext,
                        output,
                        name,
                    )
                assertTrue(
                    "Generated export publication must succeed",
                    published is com.voidnullvalue.icseelocal.video.SavedVideo.Success,
                )
                android.util.Log.i(
                    "RecordingSyntheticTest",
                    "$codec lateAudio=$lateAudio exportMs=${android.os.SystemClock.elapsedRealtime()-started} bytes=${result.bytesReceived} outputBytes=${output.length()}",
                )
            } finally {
                output.delete()
                camera.await()
            }
        }
    }

    @Test
    fun cancellingPublicationRemovesPendingGalleryEntry() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val source = java.io.File.createTempFile("cancel_publish_", ".mp4", app.cacheDir)
        val name = "icsee_cancel_test_${System.nanoTime()}.mp4"
        try {
            source.writeBytes(ByteArray(256 * 1024))
            var checks = 0
            try {
                com.voidnullvalue.icseelocal.video.RecordedVideoStore.save(app, source, name) {
                    if (++checks >= 3) throw CancellationException("Synthetic cancellation")
                }
                fail("Publication should have been cancelled")
            } catch (_: CancellationException) {}
            app.contentResolver
                .query(
                    android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(android.provider.MediaStore.Video.Media._ID),
                    "${android.provider.MediaStore.Video.Media.DISPLAY_NAME} = ?",
                    arrayOf(name),
                    null,
                )!!
                .use { assertEquals(0, it.count) }
        } finally {
            source.delete()
        }
    }

    private fun read(socket: Socket): DvripFrame {
        val input = java.io.DataInputStream(socket.getInputStream())
        val raw = ByteArray(20)
        input.readFully(raw)
        val header = DvripHeader.decode(raw)
        val payload = ByteArray(header.payloadLength)
        input.readFully(payload)
        return DvripFrame(header, payload)
    }
}
