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
        } finally {
            instrumentation.runOnMainSync {
                controller.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun firstRenderedFramePrecedesTransferCompletion() = runBlocking {
        val fixture =
            instrumentation.context.assets.open("synthetic-18s.h264.xm").use { it.readBytes() }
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
        ServerSocket(0).use { server ->
            val camera =
                async(Dispatchers.IO) {
                    server.accept().use { client ->
                        client.soTimeout = 15000
                        fun send(id: Int, bytes: ByteArray) {
                            client
                                .getOutputStream()
                                .write(DvripFrame.of(1u, 1u, id, bytes).encode())
                            client.getOutputStream().flush()
                        }
                        val ack = DvripPayloads.encodeJson("""{"Name":"OPPlayBack","Ret":100}""")
                        read(client)
                        send(1425, ack)
                        read(client)
                        send(1421, ack)
                        runCatching {
                            var offset = 0
                            while (offset < fixture.size) {
                                val end = minOf(offset + 4096, fixture.size)
                                send(1422, fixture.copyOfRange(offset, end))
                                offset = end
                                Thread.sleep(1)
                            }
                            // The operation stays open with no EOS until the test cancels.
                            read(client)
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
                controller.catalog(RecordingTimeline(listOf(RecordingSegment(identity, null))))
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
                assertEquals(ready.error, PlaybackPhase.Playing, ready.phase)
                assertNotNull(ready.firstFrameMs)
                assertTrue(
                    "Playback must not wait for the entire recording",
                    ready.bytes < fixture.size,
                )
            } finally {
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
