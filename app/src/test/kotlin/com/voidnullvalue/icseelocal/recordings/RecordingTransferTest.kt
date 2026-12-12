package com.voidnullvalue.icseelocal.recordings

import com.voidnullvalue.icseelocal.crypto.NullSessionCrypto
import com.voidnullvalue.icseelocal.dvrip.*
import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic protocol servers on loopback only. These tests prove no firmware claims. */
class RecordingTransferTest {
    private val begin = cameraTime("2026-12-01 12:00:00")!!
    private val activity = begin.plusMinutes(30)
    private val identity = RecordingIdentity("test", 3, "/hour.h264", begin, begin.plusHours(1))

    private fun connection(port: Int): RecordingConnection {
        val transport =
            DvripTransport(
                "127.0.0.1",
                port,
                incomingBufferFrames = 2,
                maxPayloadBytes = 256 * 1024,
            )
        return RecordingConnection(
            transport,
            DvripCommandChannel(transport, 1u, NullSessionCrypto),
            1u,
        )
    }

    private fun read(socket: Socket): DvripFrame {
        val input = java.io.DataInputStream(socket.getInputStream())
        val bytes = ByteArray(20)
        input.readFully(bytes)
        val header = DvripHeader.decode(bytes)
        val payload = ByteArray(header.payloadLength)
        input.readFully(payload)
        return DvripFrame(header, payload)
    }

    private fun send(socket: Socket, id: Int, bytes: ByteArray, fragment: Boolean = false) {
        val encoded = DvripFrame.of(1u, 1u, id, bytes).encode()
        val output = socket.getOutputStream()
        if (fragment)
            for (chunk in encoded.asList().chunked(7)) {
                output.write(chunk.toByteArray())
                output.flush()
            }
        else {
            output.write(encoded)
            output.flush()
        }
    }

    private fun acknowledge(socket: Socket, id: Int) =
        send(socket, id, DvripPayloads.encodeJson("""{"Name":"OPPlayBack","Ret":100}"""))

    private fun packet(second: Int): ByteArray {
        val time = activity.plusSeconds(second.toLong())
        val packed =
            ((time.year - 2000).toLong() shl 26) or
                (time.monthValue.toLong() shl 22) or
                (time.dayOfMonth.toLong() shl 17) or
                (time.hour.toLong() shl 12) or
                (time.minute.toLong() shl 6) or
                time.second.toLong()
        val picture =
            byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1E, 1, 0, 0, 1, 0x68, 1, 0, 0, 1, 0x65, 1)
        return ByteBuffer.allocate(16 + picture.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(0, 0, 1, 0xFC.toByte(), 2, 1, 2, 2))
            .putInt(packed.toInt())
            .putInt(picture.size)
            .put(picture)
            .array()
    }

    @Test
    fun eventInsideHourStartsProgressivelyAndStopsByCoverageWithoutTerminator() = runBlocking {
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val sent = java.util.concurrent.atomic.AtomicInteger()
            val consumed = kotlinx.coroutines.channels.Channel<Unit>(1)
            val serverJob =
                async(Dispatchers.IO) {
                    server.accept().use { client ->
                        client.soTimeout = 2000
                        read(client)
                        acknowledge(client, 1425)
                        val request =
                            Json.parseToJsonElement(
                                    DvripPayloads.decodeJsonOrNull(read(client).payload)!!
                                )
                                .jsonObject["OPPlayBack"]!!
                                .jsonObject
                        assertEquals(
                            activity.wireTime(),
                            request["StartTime"]!!.jsonPrimitive.content,
                        )
                        assertEquals(
                            3,
                            request["Parameter"]!!.jsonObject["Channel"]!!.jsonPrimitive.int,
                        )
                        acknowledge(client, 1421)
                        // EndTime ignored; delivery would continue for the rest of the hour.
                        runCatching {
                            for (second in 0..1800) {
                                send(client, 1426, packet(second), true)
                                sent.incrementAndGet()
                                // Deterministic test-network pacing: do not let tiny
                                // synthetic frames all fit in the host TCP send buffer.
                                if (withTimeout(5000) { consumed.receiveCatching().isClosed }) break
                            }
                        }
                    }
                }
            val coverage = RecordingCoverage(activity, activity.plusSeconds(16))
            val mapper = RecordingTimeMapper(activity)
            val assembler = RecordingVideoAssembler()
            var firstBeforeComplete = false
            var pictures = 0
            val demuxer = XmMediaDemuxer { unit ->
                if (unit is XmMediaUnit.Video) {
                    val position = mapper.video(unit)
                    val sample = assembler.assemble(unit)!!
                    if (pictures++ == 0) firstBeforeComplete = !coverage.satisfied
                    coverage.accept(position, sample.key, unit.fps)
                }
            }
            val session =
                DvripPlaybackSession(
                    connection(server.localPort),
                    PlaybackContext(identity, 1u, 1, activity, activity.plusSeconds(16)),
                    RecordingTransport.DOWNLOAD,
                )
            val outcome =
                try {
                    withTimeout(5000) {
                        session.stream {
                            demuxer.feed(it)
                            consumed.trySend(Unit)
                            !coverage.satisfied
                        }
                    }
                } finally {
                    consumed.close()
                }
            assertEquals(CompletionReason.INTERVAL_SATISFIED, outcome)
            assertTrue(firstBeforeComplete)
            assertEquals(activity.plusSeconds(16), coverage.last)
            serverJob.await()
            assertTrue("Must not retrieve remaining hour", sent.get() < 50)
        }
    }

    @Test
    fun prematureStallIsNeverSuccessfulCoverage() = runBlocking {
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val job =
                async(Dispatchers.IO) {
                    server.accept().use { client ->
                        read(client)
                        acknowledge(client, 1425)
                        read(client)
                        acknowledge(client, 1421)
                        send(client, 1426, packet(0))
                        Thread.sleep(250)
                    }
                }
            val session =
                DvripPlaybackSession(
                    connection(server.localPort),
                    PlaybackContext(identity, 1u, 2, activity, activity.plusSeconds(16)),
                    RecordingTransport.DOWNLOAD,
                    RecordingTimeouts(1000, 100),
                )
            try {
                session.stream { true }
                fail("Stall must fail")
            } catch (e: RecordingTransferException) {
                assertEquals(CompletionReason.IDLE_TIMEOUT, e.reason)
            }
            job.await()
        }
    }

    @Test
    fun budgetDoesNotEstablishIntervalCoverage() = runBlocking {
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val job =
                async(Dispatchers.IO) {
                    server.accept().use { c ->
                        read(c)
                        acknowledge(c, 1425)
                        read(c)
                        acknowledge(c, 1421)
                        send(c, 1426, packet(0))
                        Thread.sleep(50)
                    }
                }
            val session =
                DvripPlaybackSession(
                    connection(server.localPort),
                    PlaybackContext(identity, 1u, 3, activity, activity.plusSeconds(16)),
                    RecordingTransport.DOWNLOAD,
                )
            assertEquals(
                CompletionReason.BYTE_BUDGET,
                session.stream(maxBytes = 1) {
                    fail("Over-budget data must not be consumed")
                    true
                },
            )
            job.await()
        }
    }

    @Test
    fun cancellationDuringClaimClosesOwnedSocketPromptly() = runBlocking {
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val claimed = CompletableDeferred<Unit>()
            val job =
                async(Dispatchers.IO) {
                    server.accept().use { client ->
                        read(client)
                        claimed.complete(Unit)
                        client.soTimeout = 1500
                        assertEquals(-1, client.getInputStream().read())
                    }
                }
            val session =
                DvripPlaybackSession(
                    connection(server.localPort),
                    PlaybackContext(identity, 1u, 4, activity, activity.plusSeconds(16)),
                    RecordingTransport.NATIVE,
                )
            val playback = launch { session.stream { true } }
            claimed.await()
            withTimeout(1000) {
                playback.cancelAndJoin()
                job.await()
            }
        }
    }

    @Test
    fun naturalTerminatorRemainsDistinctFromCoverage() = runBlocking {
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val job =
                async(Dispatchers.IO) {
                    server.accept().use { c ->
                        read(c)
                        acknowledge(c, 1425)
                        read(c)
                        acknowledge(c, 1421)
                        send(c, 1426, packet(0))
                        send(c, 1426, ByteArray(0))
                    }
                }
            val session =
                DvripPlaybackSession(
                    connection(server.localPort),
                    PlaybackContext(identity, 1u, 5, activity, activity.plusSeconds(16)),
                    RecordingTransport.DOWNLOAD,
                )
            assertEquals(CompletionReason.NATURAL_END, session.stream { true })
            job.await()
        }
    }
}
