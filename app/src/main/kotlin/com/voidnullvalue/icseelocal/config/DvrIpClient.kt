package com.voidnullvalue.icseelocal.config

import android.util.Log
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject

data class UserAccount(
    val name: String,
    val passwordV2: String?,
)

/**
 * Channel catalog of a multi-channel NVR/PVR: the resolved channel count and
 * optionally the device-side channel names ("CAM-01", "D05", ...).
 */
data class ChannelCatalog(
    val count: Int,
    val names: List<String>?,
)

/**
 * Extracts the channel count from a CONFIG_GET response body. Accepts either
 * a per-channel array under the config's own key ("ChannelTitle", numbered
 * "Camera.Param" blocks, etc. -- a config key mapping to a JSON array) or the
 * config envelope itself. A config key present with an EMPTY array counts as
 * "no data" (null), not zero channels.
 *
 * Pure (kotlinx.serialization, no org.json) so it is unit-testable on the
 * plain JVM like the other parsers in this codebase.
 */
fun parseChannelCount(jsonText: String): Int? {
    return runCatching {
        val json = Json.parseToJsonElement(jsonText).jsonObject
        // Response convention (see PROTOCOL_STATUS.md): {"Name":"<config>",
        // "<config>":<value>,"Ret":100,...}. Look for any config key whose
        // value is a JSON array; that array's length is the channel count.
        val reserved = setOf("Name", "Ret", "SessionID")
        json.entries.asSequence()
            .filter { it.key !in reserved }
            .mapNotNull { (_, value) ->
                (value as? JsonArray)?.takeIf { it.size in 1..64 }?.size
            }
            .firstOrNull()
    }.getOrNull()
}

/**
 * Channel count from the INFO_GET "SystemInfo" catalog: analog video inputs
 * (`VideoInChannel`, absent on IP-only firmware) plus digital channels
 * (`DigChannel`). Probed live on an NBD88X16S-KL-V3 hybrid NVR
 * (V4.03.R11.C6380251) where every ChannelTitle/Camera.* config catalog
 * answers Ret 607 -- SystemInfo's DigChannel=10 was the only channel-count
 * source (see tools/live/probe_channels.py).
 */
fun parseChannelCountFromSystemInfo(jsonText: String): Int? {
    return runCatching {
        val info = Json.parseToJsonElement(jsonText).jsonObject["SystemInfo"]?.jsonObject
            ?: return@runCatching null
        fun intField(name: String): Int =
            (info[name] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        val analog = intField("VideoInChannel")
        val digital = intField("DigChannel")
        if (analog !in 0..64 || digital !in 0..64) return@runCatching null
        (analog + digital).takeIf { it in 1..64 }
    }.getOrNull()
}

/**
 * Channel names from the CONFIG_GET_EX (1048) "ChannelTitle" response.
 * Live-confirmed against a Partizan (XM) Windows client capture on an
 * NBD88X16S-KL-V3 hybrid NVR (V4.03.R11): the "ChannelTitle" catalog answers
 * Ret 607 on the classic CONFIG_GET (1042) but succeeds on 1048, replying
 * {"ChannelTitle": ["CAM-01", ...], "Name": "ChannelTitle", "Ret": 100} --
 * one display name per channel, index i = channel number i+1. Returns null
 * when the array is absent; empty-string entries are kept so that index
 * alignment with the channel number is preserved.
 *
 * Pure (kotlinx.serialization) for plain-JVM unit tests.
 */
fun parseChannelTitleNames(jsonText: String): List<String>? {
    return runCatching {
        val json = Json.parseToJsonElement(jsonText).jsonObject
        val array = json["ChannelTitle"] as? JsonArray ?: return@runCatching null
        array.map { value ->
            // JsonNull (explicit JSON null in the array) renders as the empty
            // string; other primitives keep their textual content so index
            // alignment with the channel number never shifts.
            when {
                value is kotlinx.serialization.json.JsonNull -> ""
                value is JsonPrimitive -> value.content
                else -> ""
            }
        }
    }.getOrNull()
}

class DvrIpClient(private val host: String, private val port: Int = 34567) {
    private companion object {
        const val TAG = "DvrIpClient"
        const val SOFIA_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        const val MSG_LOGIN = 1000
        const val MSG_INFO_GET = 1020
        const val MSG_INFO_GET_RESPONSE = 1021
        const val MSG_CONFIG_GET = 1042
        const val MSG_CONFIG_GET_RESPONSE = 1043
        const val MSG_CONFIG_GET_EX = 1048
        const val MSG_CONFIG_GET_EX_RESPONSE = 1049
        const val MSG_OP_TIME_SETTING = 1450
        const val MSG_GET_RANDOM_USER = 1660
    }

    /**
     * Retrieves the real provisioned account (username + plaintext password) by
     * replaying the factory app's own recovery path: query the device's serial
     * number, then GetRandomUser, then decrypt its "Info"/"InfoUser" field with
     * the serial-derived AES key. See [[project-icsee-ble-pairing]] and
     * XiongmaiCrypto for how this was reverse-engineered from libFunSDK.so.
     */
    suspend fun queryRandomUserCredentials(adminUsername: String, adminPassword: String): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            try {
                val socket = Socket(host, port)
                socket.soTimeout = 8000

                val session = login(socket, adminUsername, adminPassword)
                if (session == null) {
                    socket.close()
                    return@withContext null
                }
                val sessionId = session.sessionIdStr

                val serialNumber = querySerialNumber(socket, sessionId)
                if (serialNumber == null) {
                    Log.e(TAG, "Failed to retrieve serial number")
                    socket.close()
                    return@withContext null
                }

                val infoBase64 = queryRandomUserInfo(socket, sessionId)
                socket.close()

                if (infoBase64 == null) {
                    Log.e(TAG, "Failed to retrieve GetRandomUser Info field")
                    return@withContext null
                }

                XiongmaiCrypto.decryptRandomUserInfo(infoBase64, serialNumber)
            } catch (e: Exception) {
                Log.e(TAG, "Exception retrieving random user credentials: ${e.message}", e)
                null
            }
        }

    suspend fun queryUserMap(username: String, password: String): List<UserAccount>? = withContext(Dispatchers.IO) {
        try {
            val socket = Socket(host, port)
            socket.soTimeout = 8000

            val session = login(socket, username, password)
            if (session == null) {
                socket.close()
                return@withContext null
            }
            val sessionIdStr = session.sessionIdStr
            val sid = sessionIdStr.removePrefix("0x").toLong(16).toInt()

            val queryJson = JSONObject().apply {
                put("Name", "System.ExUserMap")
                put("SessionID", sessionIdStr)
            }
            socket.getOutputStream().write(encodeFrame(sid, 1, MSG_CONFIG_GET, queryJson.toString().toByteArray() + byteArrayOf(0x0a, 0x00)))
            socket.getOutputStream().flush()

            val userMapResp = decodeFrame(socket)
            socket.close()
            if (userMapResp == null) return@withContext null

            val userMapJson = JSONObject(userMapResp.payload)
            val users = mutableListOf<UserAccount>()
            userMapJson.optJSONObject("System.ExUserMap")?.optJSONArray("User")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val user = arr.getJSONObject(i)
                    users.add(UserAccount(name = user.optString("Name", ""), passwordV2 = user.optString("PasswordV2", null)))
                }
            }
            users.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.e(TAG, "Exception querying user map: ${e.message}", e)
            null
        }
    }

    /**
     * Asks the device for its channel catalog: the channel count and, when the
     * firmware provides it, the per-channel display names. Count priority
     * (agreed 2026-12-26): login ChannelNum -> CONFIG_GET_EX (1048)
     * "ChannelTitle" -> CONFIG_GET (1042) "ChannelTitle"/"Camera.Param" ->
     * SystemInfo (VideoInChannel + DigChannel). Names come only from the
     * 1048 "ChannelTitle" array.
     *
     * The 1048 message id is live-confirmed via a Partizan client traffic
     * capture on NBD88X16S-KL-V3 (V4.03.R11) where 1042 answers Ret 607 for
     * "ChannelTitle" and 1048 answers Ret 100. Callers must tolerate a null
     * result and fall back to manual entry.
     */
    suspend fun queryChannelCatalog(username: String, password: String): ChannelCatalog? = withContext(Dispatchers.IO) {
        try {
            val socket = Socket(host, port)
            socket.soTimeout = 8000
            try {
                val session = login(socket, username, password) ?: return@withContext null
                val sessionIdStr = session.sessionIdStr
                val sid = sessionIdStr.removePrefix("0x").toLong(16).toInt()

                var names: List<String>? = null
                val configEx = configGet(socket, sid, sessionIdStr, "ChannelTitle", MSG_CONFIG_GET_EX, MSG_CONFIG_GET_EX_RESPONSE)
                if (configEx != null) names = parseChannelTitleNames(configEx)

                var count: Int? = session.channelNum.takeIf { it in 1..64 }
                if (count == null && names != null && names.size in 1..64) count = names.size
                if (count == null) {
                    // Legacy catalogs (classic CONFIG_GET 1042) still work for
                    // some config names on older firmware.
                    for (configName in listOf("ChannelTitle", "Camera.Param")) {
                        val response = configGet(socket, sid, sessionIdStr, configName) ?: continue
                        parseChannelCount(response)?.let { count = it; break }
                    }
                }
                if (count == null) {
                    // Hybrid NVR firmware without the Camera.*/ChannelTitle config
                    // catalogs (they all answer Ret 607) still exposes the channel
                    // count in the SystemInfo info catalog (VideoInChannel +
                    // DigChannel).
                    val sysInfo = infoGet(socket, sid, sessionIdStr, "SystemInfo") ?: return@withContext null
                    count = parseChannelCountFromSystemInfo(sysInfo)
                }
                count?.let { resolved ->
                    ChannelCatalog(
                        count = resolved,
                        // Trim or null out names that do not match the resolved count.
                        names = names?.takeIf { it.size == resolved }?.take(resolved),
                    )
                }
            } finally {
                socket.close()
                // Same teardown courtesy as the settings screen's testConnection.
                delay(500)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception querying channel catalog: ${e.message}", e)
            null
        }
    }

    /**
     * Sets the device clock to the phone's current local time (`OPTimeSetting`,
     * msg 1450, standalone connection). Returns the time string that was set,
     * or null on login/command failure. Deliberately explicit-only: callers
     * must never run this automatically (overwriting an NTP-managed NVR clock
     * is a user-visible surprise).
     */
    suspend fun setDeviceTime(username: String, password: String): String? = withContext(Dispatchers.IO) {
        try {
            val socket = Socket(host, port)
            socket.soTimeout = 8000
            try {
                val session = login(socket, username, password)
                    ?: return@withContext null
                val sessionIdStr = session.sessionIdStr
                val sid = sessionIdStr.removePrefix("0x").toLong(16).toInt()
                val now = java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss", java.util.Locale.US,
                ).format(java.util.Date())
                val json = "{\"Name\":\"OPTimeSetting\",\"OPTimeSetting\":\"$now\",\"SessionID\":\"$sessionIdStr\"}"
                socket.getOutputStream().write(
                    encodeFrame(sid, 1, MSG_OP_TIME_SETTING, json.toByteArray() + byteArrayOf(0x0a, 0x00)),
                )
                socket.getOutputStream().flush()
                val frame = decodeFrame(socket) ?: return@withContext null
                val ret = JSONObject(frame.payload).optInt("Ret", -1)
                if (ret == 100) now else null
            } finally {
                socket.close()
                delay(500)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception setting device time: ${e.message}", e)
            null
        }
    }

    /**
     * One CONFIG_GET round-trip; returns the response payload text or null.
     * `msgId`/`responseMsgId` allow the extended 1048/1049 variant used by the
     * vendor client for the "ChannelTitle" catalog on newer firmware.
     */
    private fun configGet(
        socket: Socket,
        sid: Int,
        sessionIdStr: String,
        name: String,
        msgId: Int = MSG_CONFIG_GET,
        responseMsgId: Int = MSG_CONFIG_GET_RESPONSE,
    ): String? {
        val queryJson = JSONObject().apply {
            put("Name", name)
            put("SessionID", sessionIdStr)
        }
        socket.getOutputStream().write(
            encodeFrame(sid, 1, msgId, queryJson.toString().toByteArray() + byteArrayOf(0x0a, 0x00)),
        )
        socket.getOutputStream().flush()
        val frame = decodeFrame(socket) ?: return null
        // Configuration responses can contain private device data. Do not log payloads.
        // Anything but the matching response id (e.g. an error frame) is not a config body.
        if (frame.msgId != responseMsgId) return null
        val response = JSONObject(frame.payload)
        return frame.payload.takeIf { response.optString("Name") == name && response.optInt("Ret", -1) == 100 }
    }

    /** One INFO_GET round-trip; returns the response payload text or null. */
    private fun infoGet(socket: Socket, sid: Int, sessionIdStr: String, name: String): String? {
        val queryJson = JSONObject().apply {
            put("Name", name)
            put("SessionID", sessionIdStr)
        }
        socket.getOutputStream().write(
            encodeFrame(sid, 1, MSG_INFO_GET, queryJson.toString().toByteArray() + byteArrayOf(0x0a, 0x00)),
        )
        socket.getOutputStream().flush()
        val frame = decodeFrame(socket) ?: return null
        if (frame.msgId != MSG_INFO_GET_RESPONSE) return null
        val response = JSONObject(frame.payload)
        return frame.payload.takeIf { response.optString("Name") == name && response.optInt("Ret", -1) == 100 }
    }

    /** Login result: session id string plus the device-reported channel count. */
    private class LoginResult(val sessionIdStr: String, val channelNum: Int)

    /**
     * Logs in and returns the SessionID string (e.g. "0x00000010") with the
     * login response's ChannelNum (live-confirmed to carry the true channel
     * count on NBD88X16S-KL-V3), or null on failure. */
    private fun login(socket: Socket, username: String, password: String): LoginResult? {
        val loginRequestJson = JSONObject().apply {
            put("EncryptType", "MD5")
            put("LoginType", "DVRIP-Web")
            put("UserName", username)
            put("PassWord", sofiaHash(password))
        }
        socket.getOutputStream().write(encodeFrame(0, 0, MSG_LOGIN, loginRequestJson.toString().toByteArray() + byteArrayOf(0x0a, 0x00)))
        socket.getOutputStream().flush()

        val loginResp = decodeFrame(socket) ?: run {
            Log.e(TAG, "Failed to receive login response")
            return null
        }
        val loginResponseJson = JSONObject(loginResp.payload)
        if (loginResponseJson.optInt("Ret", -1) != 100) {
            Log.e(TAG, "Login failed: Ret=${loginResponseJson.optInt("Ret", -1)}")
            return null
        }
        return LoginResult(
            sessionIdStr = loginResponseJson.optString("SessionID", ""),
            channelNum = loginResponseJson.optInt("ChannelNum", 0),
        )
    }

    private fun querySerialNumber(socket: Socket, sessionId: String): String? {
        val sid = sessionId.removePrefix("0x").toLong(16).toInt()
        val queryJson = JSONObject().apply {
            put("Name", "SystemInfo")
            put("SessionID", sessionId)
        }
        socket.getOutputStream().write(encodeFrame(sid, 1, MSG_INFO_GET, queryJson.toString().toByteArray() + byteArrayOf(0x0a, 0x00)))
        socket.getOutputStream().flush()

        val resp = decodeFrame(socket) ?: return null
        val json = JSONObject(resp.payload)
        return json.optJSONObject("SystemInfo")?.optString("SerialNo")
    }

    private fun queryRandomUserInfo(socket: Socket, sessionId: String): String? {
        val sid = sessionId.removePrefix("0x").toLong(16).toInt()
        val queryJson = JSONObject().apply {
            put("Name", "GetRandomUser")
            put("SessionID", sessionId)
        }
        socket.getOutputStream().write(encodeFrame(sid, 2, MSG_GET_RANDOM_USER, queryJson.toString().toByteArray() + byteArrayOf(0x0a, 0x00)))
        socket.getOutputStream().flush()

        val resp = decodeFrame(socket) ?: return null
        val json = JSONObject(resp.payload)
        val randomUser = json.optJSONObject("GetRandomUser") ?: return null
        return randomUser.optString("Info").ifBlank { null } ?: randomUser.optString("InfoUser").ifBlank { null }
    }

    private fun sofiaHash(password: String): String {
        val digest = java.security.MessageDigest.getInstance("MD5").digest(password.toByteArray())
        return (0 until 8).map { i ->
            SOFIA_CHARS[((digest[i * 2].toInt() and 0xFF) + (digest[i * 2 + 1].toInt() and 0xFF)) % 62]
        }.joinToString("")
    }

    private fun encodeFrame(sessionId: Int, seq: Int, msgId: Int, payload: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(20).apply {
            order(ByteOrder.LITTLE_ENDIAN)
            put(0xFF.toByte())
            put(0x01.toByte())
            putShort(0)
            putInt(sessionId)
            putInt(seq)
            putShort(0)
            putShort(msgId.toShort())
            putInt(payload.size)
        }
        return header.array() + payload
    }

    private data class DvrFrame(val msgId: Int, val payload: String)

    private fun decodeFrame(socket: Socket): DvrFrame? {
        val input = java.io.DataInputStream(socket.getInputStream())
        val header = ByteArray(20)
        try { input.readFully(header) } catch (_: java.io.EOFException) { return null }
        if (header[0] != 0xFF.toByte()) return null

        val buffer = ByteBuffer.wrap(header).apply { order(ByteOrder.LITTLE_ENDIAN) }
        buffer.position(14) // Skip to msgId (offset 14-15)
        val msgId = buffer.short.toInt() and 0xFFFF
        val payloadLen = buffer.int

        if (payloadLen !in 0..com.voidnullvalue.icseelocal.dvrip.DvripHeader.MAX_PAYLOAD_LEN) return null
        val payload = ByteArray(payloadLen)
        try { input.readFully(payload) } catch (_: java.io.EOFException) { return null }

        return DvrFrame(msgId, String(payload.dropLastWhile { it == 0.toByte() }.toByteArray()))
    }
}
