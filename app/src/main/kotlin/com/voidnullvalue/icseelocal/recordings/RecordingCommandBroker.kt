package com.voidnullvalue.icseelocal.recordings

import com.voidnullvalue.icseelocal.dvrip.DvripTransport
import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/**
 * One broker per authenticated control connection. A sent query is drained even when its UI caller
 * is cancelled; a timed-out connection cannot serve another recording query until explicitly
 * reconnected. No unverified sequence echo is assumed.
 */
class RecordingCommandBroker(
    private val transport: DvripTransport,
    private val commands: DvripCommandChannel,
    private val sessionId: UInt,
    private val owner: CoroutineScope,
    private val timeoutMs: Long = 8000,
) {
    private val mutex = Mutex()
    private var poisoned = false

    suspend fun query(name: String, messageId: Int, value: JsonElement?): String? {
        val caller = currentCoroutineContext()[Job]
        val phase = AtomicInteger(0) // queued, committed-to-send, cancelled-before-send
        val body = buildJsonObject {
            put("Name", name)
            put("SessionID", "0x%08x".format(sessionId.toLong()))
            if (value != null) put(name, value)
        }
            .toString()
        var observed = "no response"
        val request = owner.async {
            mutex.withLock {
                if (caller?.isActive == false || !phase.compareAndSet(0, 1)) return@withLock null
                check(!poisoned) { "Recording query timed out; reconnect before querying again" }
                try {
                    withTimeout(timeoutMs) {
                        coroutineScope {
                            val response =
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    transport.incomingFrames
                                        .mapNotNull { frame ->
                                            if (frame.header.messageId != messageId + 1)
                                                return@mapNotNull null
                                            observed =
                                                "reply=${frame.header.messageId}, sessionMatches=${frame.header.session == sessionId}"
                                            if (frame.header.session != sessionId)
                                                return@mapNotNull null
                                            require(frame.payload.size <= 1024 * 1024) {
                                                "Recording response exceeds metadata budget"
                                            }
                                            val text =
                                                commands.decodeResponse(frame)
                                                    ?: return@mapNotNull null
                                            val root =
                                                runCatching {
                                                        Json.parseToJsonElement(text).jsonObject
                                                    }
                                                    .getOrNull() ?: return@mapNotNull null
                                            val actual = root["Name"]?.jsonPrimitive?.content
                                            observed +=
                                                ", name=${actual?.take(40)}, nameMatches=${actual == name}, ret=${root["Ret"]?.jsonPrimitive?.intOrNull}"
                                            val noFiles =
                                                messageId == 1440 &&
                                                    actual.isNullOrBlank() &&
                                                    root["Ret"]?.jsonPrimitive?.intOrNull in
                                                        setOf(109, 119)
                                            val bareTime =
                                                name == "OPTimeQuery" &&
                                                    messageId == 1452 &&
                                                    actual.isNullOrBlank() &&
                                                    runCatching {
                                                            cameraTime(
                                                                root["OPTimeQuery"]!!
                                                                    .jsonPrimitive
                                                                    .content
                                                            )
                                                        }
                                                        .isSuccess
                                            if (
                                                actual != name &&
                                                    !(name == "OPFileQuery" &&
                                                        actual == "FileList") &&
                                                    !noFiles &&
                                                    !bareTime
                                            )
                                                return@mapNotNull null
                                            text
                                        }
                                        .first()
                                }
                            commands.sendJson(messageId, body)
                            response.await()
                        }
                    }
                } catch (e: CancellationException) {
                    poisoned = true
                    if (e is TimeoutCancellationException)
                        throw IOException(
                            "$name timed out ($observed); reconnect before retrying",
                            e,
                        )
                    throw e
                } catch (e: Exception) {
                    poisoned = true
                    throw e
                }
            }
        }
        try {
            return request.await()
        } catch (e: CancellationException) {
            if (caller?.isActive == true)
                throw IOException("Camera control session disconnected", e)
            throw e
        } finally {
            // Only unsent work may be cancelled. Sent work retains its receiver
            // and mutex until its response is drained or its connection is poisoned.
            if (phase.compareAndSet(0, 2)) request.cancel()
        }
    }
}
