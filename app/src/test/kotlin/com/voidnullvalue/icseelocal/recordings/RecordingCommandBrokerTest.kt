package com.voidnullvalue.icseelocal.recordings

import com.voidnullvalue.icseelocal.crypto.NullSessionCrypto
import com.voidnullvalue.icseelocal.dvrip.*
import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RecordingCommandBrokerTest {
    private fun read(socket: Socket): DvripFrame {
        val input = java.io.DataInputStream(socket.getInputStream())
        val bytes = ByteArray(20); input.readFully(bytes)
        val header = DvripHeader.decode(bytes)
        val payload = ByteArray(header.payloadLength); input.readFully(payload)
        return DvripFrame(header, payload)
    }
    private fun response(socket: Socket, channel: Int) {
        val body = """{"Name":"OPFileQuery","Ret":100,"OPFileQuery":[{"FileName":"channel$channel"}]}"""
        // Deliberately not an echoed request sequence: that behavior is unverified.
        socket.getOutputStream().write(DvripFrame.of(1u, 999u, 1441, DvripPayloads.encodeJson(body)).encode())
        socket.getOutputStream().flush()
    }
    private fun channel(frame: DvripFrame) = Json.parseToJsonElement(DvripPayloads.decodeJsonOrNull(frame.payload)!!).jsonObject["OPFileQuery"]!!.jsonObject["Channel"]!!.jsonPrimitive.int
    private suspend fun query(broker: RecordingCommandBroker, channel: Int) = broker.query("OPFileQuery", 1440, buildJsonObject { put("Channel", channel) })

    @Test fun bareCameraTimeResponseDoesNotBlockRecordingBootstrap() = runBlocking {
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val camera = async(Dispatchers.IO) {
                server.accept().use { client ->
                    client.soTimeout = 3000
                    assertEquals(1452, read(client).header.messageId)
                    val body = """{"Ret":100,"OPTimeQuery":"2026-12-11 22:00:00"}"""
                    client.getOutputStream().write(DvripFrame.of(1u, 9u, 1453, DvripPayloads.encodeJson(body)).encode())
                    client.getOutputStream().flush()
                    read(client) // Keep the connection open until the next query.
                    val empty = """{"Name":"","Ret":119}"""
                    client.getOutputStream().write(DvripFrame.of(1u, 10u, 1441, DvripPayloads.encodeJson(empty)).encode())
                    client.getOutputStream().flush()
                }
            }
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val transport = DvripTransport("127.0.0.1", server.localPort)
            try {
                transport.connect()
                val broker = RecordingCommandBroker(transport, DvripCommandChannel(transport, 1u, NullSessionCrypto), 1u, owner, 2000)
                assertTrue(broker.query("OPTimeQuery", 1452, null)!!.contains("2026-12-11"))
                assertTrue(query(broker, 0)!!.contains("119"))
                camera.await()
            } finally { transport.close(); owner.cancel() }
        }
    }

    @Test fun cancelledSentQueryIsDrainedBeforeNextChannelCanReceiveAReply() = runBlocking {
        ServerSocket(0,50,java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout=5000
            val received = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            val camera = async(Dispatchers.IO) {
                server.accept().use { client ->
                    client.soTimeout=3000
                    assertEquals(0,channel(read(client)));received.complete(Unit)
                    reply.await();response(client,0)
                    assertEquals(1,channel(read(client)));response(client,1)
                }
            }
            val owner=CoroutineScope(SupervisorJob()+Dispatchers.IO)
            val transport=DvripTransport("127.0.0.1",server.localPort)
            try {
                transport.connect()
                val broker=RecordingCommandBroker(transport,DvripCommandChannel(transport,1u,NullSessionCrypto),1u,owner,2000)
                val first=launch(start=CoroutineStart.UNDISPATCHED) { query(broker,0) }
                received.await();first.cancelAndJoin()
                val second=async(start=CoroutineStart.UNDISPATCHED) { query(broker,1) }
                delay(50);reply.complete(Unit)
                val result=withTimeout(3000) { second.await() }
                assertTrue(result!!.contains("channel1"))
                assertFalse(result.contains("channel0"))
                camera.await()
            } finally { transport.close();owner.cancel() }
        }
    }
    @Test fun cancelledQueuedQueryNeverReachesTheCamera() = runBlocking {
        ServerSocket(0,50,java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout=5000
            val received=CompletableDeferred<Unit>();val reply=CompletableDeferred<Unit>()
            val camera=async(Dispatchers.IO) {
                server.accept().use { c ->
                    c.soTimeout=3000
                    assertEquals(0,channel(read(c)));received.complete(Unit)
                    reply.await();response(c,0)
                    assertEquals(2,channel(read(c)));response(c,2)
                }
            }
            val owner=CoroutineScope(SupervisorJob()+Dispatchers.IO)
            val transport=DvripTransport("127.0.0.1",server.localPort)
            try {
                transport.connect()
                val broker=RecordingCommandBroker(transport,DvripCommandChannel(transport,1u,NullSessionCrypto),1u,owner,2000)
                val first=async(start=CoroutineStart.UNDISPATCHED) { query(broker,0) }
                received.await()
                val cancelled=launch(start=CoroutineStart.UNDISPATCHED) { query(broker,1) }
                cancelled.cancelAndJoin()
                val last=async(start=CoroutineStart.UNDISPATCHED) { query(broker,2) }
                reply.complete(Unit)
                first.await();assertTrue(last.await()!!.contains("channel2"));camera.await()
            } finally { transport.close();owner.cancel() }
        }
    }
    @Test fun timeoutPoisonsOnlyRecordingQueriesUntilAnExplicitReconnect() = runBlocking {
        ServerSocket(0,50,java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout=5000
            val late=CompletableDeferred<Unit>()
            val camera=async(Dispatchers.IO) {
                server.accept().use { c ->
                    c.soTimeout=3000;read(c);delay(700);response(c,0);late.complete(Unit)
                    assertEquals("No second request may consume the delayed reply",-1,c.getInputStream().read())
                }
            }
            val owner=CoroutineScope(SupervisorJob()+Dispatchers.IO)
            val transport=DvripTransport("127.0.0.1",server.localPort)
            try {
                transport.connect()
                val broker=RecordingCommandBroker(transport,DvripCommandChannel(transport,1u,NullSessionCrypto),1u,owner,500)
                try { query(broker,0);fail("Timeout must fail") } catch(e:java.io.IOException) { assertTrue(e.message!!.contains("reconnect")) }
                late.await()
                try { query(broker,1);fail("Unsafe connection reused") } catch(e:IllegalStateException) { assertTrue(e.message!!.contains("reconnect")) }
                transport.close();camera.await()
            } finally { transport.close();owner.cancel() }
        }
    }
}
