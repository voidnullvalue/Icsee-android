package com.voidnullvalue.icseelocal.recordings

import com.voidnullvalue.icseelocal.dvrip.*
import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

data class RecordingConnection(
    val transport: DvripTransport,
    val commands: DvripCommandChannel,
    val sessionId: UInt,
)

enum class RecordingTransport {
    NATIVE,
    DOWNLOAD,
}

class RecordingTransferException(val reason: CompletionReason, message: String) :
    java.io.IOException(message)

data class RecordingTimeouts(val commandMs: Long = 5000, val dataMs: Long = 8000)

class PlaybackRejected(val ret: Int) : java.io.IOException("Camera rejected playback (Ret=$ret)")

/** One socket per immutable operation; closing it invalidates every late response. */
class DvripPlaybackSession(
    val connection: RecordingConnection,
    val context: PlaybackContext,
    val mode: RecordingTransport,
    private val timeouts: RecordingTimeouts = RecordingTimeouts(),
) {
    private val closed = AtomicBoolean()

    fun close() {
        if (closed.compareAndSet(false, true)) connection.transport.close()
    }

    private fun body(action: String) = buildJsonObject {
        put("Name", "OPPlayBack")
        put("SessionID", "0x%08x".format(context.sessionId.toLong()))
        put(
            "OPPlayBack",
            buildJsonObject {
                put("Action", action)
                put("StartTime", context.requested.wireTime())
                put("EndTime", context.end.wireTime())
                put(
                    "Parameter",
                    buildJsonObject {
                        put("PlayMode", "ByName")
                        put("FileName", context.identity.fileName)
                        put("Channel", context.identity.channel)
                        put("StreamType", context.identity.stream)
                        put("Value", 0)
                        put("TransMode", "TCP")
                    },
                )
            },
        )
    }
        .toString()

    suspend fun stream(
        maxBytes: Long = 4L * 1024 * 1024 * 1024,
        onBytes: (Long) -> Unit = {},
        consume: suspend (ByteArray) -> Boolean,
    ): CompletionReason = coroutineScope {
        require(
            connection.sessionId == context.sessionId &&
                context.requested >= context.identity.begin &&
                context.end <= context.identity.end &&
                context.end > context.requested
        )
        val frames = Channel<DvripFrame>(2)
        val collector =
            launch(start = CoroutineStart.UNDISPATCHED) {
                connection.transport.incomingFrames.collect { frame ->
                    if (frame.header.session == context.sessionId) frames.send(frame)
                }
            }
        var bytes = 0L
        var started = false
        val start = if (mode == RecordingTransport.NATIVE) "Start" else "DownloadStart"
        val stop = if (mode == RecordingTransport.NATIVE) "Stop" else "DownloadStop"
        try {
            connection.transport.connect()
            connection.commands.sendJson(1424, body("Claim"))
            withTimeout(timeouts.commandMs) {
                while (true) {
                    val frame = frames.receive()
                    if (frame.header.messageId != 1425) continue
                    val json =
                        connection.commands.decodeResponse(frame)?.let {
                            Json.parseToJsonElement(it).jsonObject
                        }
                    val ret =
                        json?.get("Ret")?.jsonPrimitive?.intOrNull
                            ?: error("Invalid playback Claim response")
                    if (ret != 100) throw PlaybackRejected(ret)
                    break
                }
            }
            connection.commands.sendJson(1420, body(start))
            var acknowledged = false
            while (true) {
                currentCoroutineContext().ensureActive()
                val frame =
                    withTimeoutOrNull(timeouts.dataMs) { frames.receive() }
                        ?: throw RecordingTransferException(
                            if (connection.transport.stats.value.lastError != null)
                                CompletionReason.CONNECTION_LOST
                            else CompletionReason.IDLE_TIMEOUT,
                            if (bytes == 0L) "No recording media received before startup deadline"
                            else "Recording transfer stalled before completion",
                        )
                val id = frame.header.messageId
                if (id == 1421) {
                    val json =
                        connection.commands.decodeResponse(frame)?.let {
                            Json.parseToJsonElement(it).jsonObject
                        }
                    val ret =
                        json?.get("Ret")?.jsonPrimitive?.intOrNull
                            ?: error("Invalid playback Start response")
                    if (ret != 100) throw PlaybackRejected(ret)
                    acknowledged = true
                    started = true
                    continue
                }
                if (id == 1423 && acknowledged) return@coroutineScope CompletionReason.NATURAL_END
                val expected = if (mode == RecordingTransport.NATIVE) 1422 else 1426
                if (id != expected) continue
                // Media is accepted only on this operation's owned socket and known media ID.
                started = true
                if (frame.payload.isEmpty() && bytes > 0)
                    return@coroutineScope CompletionReason.NATURAL_END
                if (frame.payload.isEmpty()) continue
                if (frame.payload.size > maxBytes - bytes)
                    return@coroutineScope CompletionReason.BYTE_BUDGET
                bytes += frame.payload.size
                onBytes(bytes)
                if (!consume(frame.payload))
                    return@coroutineScope CompletionReason.INTERVAL_SATISFIED
            }
            @Suppress("UNREACHABLE_CODE") CompletionReason.CONNECTION_LOST
        } finally {
            // Close immediately on cancellation: never wait on a stuck writer in
            // NonCancellable. Socket closure is authoritative operation invalidation.
            if (currentCoroutineContext().isActive && started)
                withTimeoutOrNull(300) {
                    runCatching { connection.commands.sendJson(1420, body(stop)) }
                }
            close()
            collector.cancel()
            frames.cancel()
        }
    }
}
