package com.voidnullvalue.icseelocal.recordings

import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voidnullvalue.icseelocal.crypto.NullSessionCrypto
import com.voidnullvalue.icseelocal.dvrip.*
import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class RecordingPlaybackInstrumentedTest {
    private val begin = cameraTime("2026-12-01 12:30:00")!!
    private val identity =
        RecordingIdentity(
            "synthetic-playback",
            0,
            "/hour.h264",
            begin.minusMinutes(30),
            begin.plusMinutes(30),
        )
    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun rapidSeeksCoalesceAndGapsDoNotClaimPlayback() = runBlocking {
        val calls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var controller: RecordingPlaybackController
        instrumentation.runOnMainSync {
            controller =
                RecordingPlaybackController(instrumentation.targetContext, scope) {
                    calls.incrementAndGet()
                    throw java.io.IOException("Synthetic offline camera")
                }
            controller.catalog(RecordingTimeline(listOf(RecordingSegment(identity, null))))
            controller.setSpeed(2f)
            controller.setVolume(0f)
            repeat(100) { controller.seek(begin.plusSeconds(it.toLong())) }
        }
        try {
            val failed =
                withTimeout(3000) { controller.state.first { it.phase == PlaybackPhase.Error } }
            assertEquals(1, calls.get())
            assertEquals(begin.plusSeconds(99), failed.requested)
            instrumentation.runOnMainSync { controller.seek(identity.end.plusSeconds(10), false) }
            withTimeout(1000) { controller.state.first { it.phase == PlaybackPhase.NoFootage } }
            assertEquals(1, calls.get())
            instrumentation.runOnMainSync { controller.stop() }
            assertEquals(RecordingPlaybackSettings(2f, 0f), controller.settings.value)
        } finally {
            instrumentation.runOnMainSync {
                controller.stop()
                scope.cancel()
            }
        }
    }

    @Test fun firstRenderedFramePrecedesTransferCompletion() = playback()

    @Test fun lateSupportedAudioRemainsPlayable() = playback(lateAudio = true)

    @Test fun gapInsidePhysicalFileBecomesNoFootage() = playback(gap = true)

    @Test fun pauseReleasesOldOperationAndResumeRendersAgain() = playback(lifecycle = true)

    @Test fun footerAfterCoveredIntervalDoesNotBlockPlaybackCompletion() = playback(footer = true)

    @Test
    fun prematureFooterCannotEstablishCompletion() = playback(footer = true, prematureFooter = true)

    @Test fun continuingMetadataCannotHideFrozenVideo() = playback(frozenVideo = true)

    private fun playback(
        lateAudio: Boolean = false,
        gap: Boolean = false,
        lifecycle: Boolean = false,
        footer: Boolean = false,
        prematureFooter: Boolean = false,
        frozenVideo: Boolean = false,
    ): Unit = runBlocking {
        val fixture =
            instrumentation.context.assets.open("synthetic-18s.h264.xm").use { it.readBytes() }
        val content =
            syntheticScenario(
                fixture,
                lateAudio = lateAudio,
                gap = gap,
                maxPictures = if (frozenVideo) 5 else Int.MAX_VALUE,
            )
        val media =
            if (footer)
                content +
                    byteArrayOf(0, 0, 1, 0xF9.toByte(), 14, 0, 8, 0) +
                    ByteArray(8) +
                    ByteArray(32) { 0x53 }
            else content
        val firstRendered = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val reader =
            android.media.ImageReader.newInstance(
                128,
                72,
                android.graphics.ImageFormat.YUV_420_888,
                2,
            )
        reader.setOnImageAvailableListener(
            { it.acquireLatestImage()?.close() },
            android.os.Handler(android.os.Looper.getMainLooper()),
        )
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val camera =
                async(Dispatchers.IO) {
                    repeat(if (lifecycle) 2 else 1) {
                        server.accept().use { client ->
                            client.soTimeout = 15000
                            fun send(id: Int, bytes: ByteArray) {
                                client
                                    .getOutputStream()
                                    .write(DvripFrame.of(1u, 1u, id, bytes).encode())
                                client.getOutputStream().flush()
                            }
                            val ack =
                                DvripPayloads.encodeJson("""{"Name":"OPPlayBack","Ret":100}""")
                            read(client)
                            send(1425, ack)
                            read(client)
                            send(1421, ack)
                            runCatching {
                                var offset = 0
                                var prefixHeld = false
                                while (offset < media.size) {
                                    val end = minOf(offset + 4096, media.size)
                                    send(1422, media.copyOfRange(offset, end))
                                    offset = end
                                    if (!prefixHeld && offset >= minOf(65536, media.size)) {
                                        prefixHeld = true
                                        withTimeout(15000) { firstRendered.await() }
                                    }
                                    Thread.sleep(1)
                                }
                                if (frozenVideo)
                                    repeat(30) {
                                        send(
                                            1422,
                                            byteArrayOf(0, 0, 1, 0xF9.toByte(), 1, 0, 1, 0, 0),
                                        )
                                        delay(500)
                                    }
                                // The operation stays open with no EOS until the test cancels.
                                read(client)
                            }
                        }
                    }
                }
            lateinit var controller: RecordingPlaybackController
            instrumentation.runOnMainSync {
                controller =
                    RecordingPlaybackController(instrumentation.targetContext, scope) {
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
                val sourceIdentity =
                    if (footer)
                        identity.copy(end = begin.plusSeconds(if (prematureFooter) 30 else 18))
                    else identity
                controller.catalog(
                    RecordingTimeline(listOf(RecordingSegment(sourceIdentity, null)))
                )
                if (footer) controller.setSpeed(4f)
                scope.launch { controller.player.collect { it?.setVideoSurface(reader.surface) } }
                controller.seek(begin, false)
            }
            try {
                val ready =
                    withTimeout(12000) {
                        controller.state.first {
                            it.phase == PlaybackPhase.Playing || it.phase == PlaybackPhase.Error
                        }
                    }
                firstRendered.complete(Unit)
                assertEquals(ready.error, PlaybackPhase.Playing, ready.phase)
                assertNotNull(ready.firstFrameMs)
                android.util.Log.i(
                    "RecordingSyntheticTest",
                    "playback lateAudio=$lateAudio gap=$gap firstFrameMs=${ready.firstFrameMs} bytes=${ready.bytes} allocatorBytes=${ready.allocatorBytes}",
                )
                assertTrue(
                    "Playback must not wait for the entire recording",
                    ready.bytes < media.size,
                )
                if (frozenVideo) {
                    val failed =
                        withTimeout(15000) {
                            controller.state.first { it.phase == PlaybackPhase.Error }
                        }
                    assertTrue(
                        failed.error.orEmpty(),
                        failed.error.orEmpty().contains("stopped advancing"),
                    )
                }
                if (footer) {
                    val finished =
                        withTimeout(12000) {
                            controller.state.first {
                                it.phase in setOf(PlaybackPhase.Ended, PlaybackPhase.Error)
                            }
                        }
                    assertEquals(
                        finished.error,
                        if (prematureFooter) PlaybackPhase.Error else PlaybackPhase.Ended,
                        finished.phase,
                    )
                }
                if (lifecycle) {
                    instrumentation.runOnMainSync { controller.pause() }
                    val paused = controller.state.value
                    assertEquals(PlaybackPhase.Paused, paused.phase)
                    assertNull(controller.player.value)
                    delay(300)
                    assertEquals(
                        "Old operation changed paused state",
                        paused,
                        controller.state.value,
                    )
                    instrumentation.runOnMainSync { controller.resume() }
                    val resumed =
                        withTimeout(12000) {
                            controller.state.first {
                                it.phase == PlaybackPhase.Playing || it.phase == PlaybackPhase.Error
                            }
                        }
                    assertEquals(resumed.error, PlaybackPhase.Playing, resumed.phase)
                    assertTrue(resumed.operation > paused.operation)
                }
                if (gap) {
                    val missing =
                        withTimeout(5000) {
                            controller.state.first { it.phase == PlaybackPhase.NoFootage }
                        }
                    assertEquals(begin.plusMinutes(2).plusSeconds(1), missing.nextAvailable)
                }
                if (lateAudio) withTimeout(5000) { controller.audio.first { it == "G.711 A-law" } }
            } finally {
                firstRendered.complete(Unit)
                instrumentation.runOnMainSync {
                    controller.stop()
                    scope.cancel()
                }
                reader.close()
                camera.await()
            }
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
