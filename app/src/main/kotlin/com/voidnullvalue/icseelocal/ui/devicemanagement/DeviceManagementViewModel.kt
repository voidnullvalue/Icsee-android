package com.voidnullvalue.icseelocal.ui.devicemanagement

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import com.voidnullvalue.icseelocal.app.IcseeApplication
import com.voidnullvalue.icseelocal.config.ChangeRandomUserClient
import com.voidnullvalue.icseelocal.config.ConfigResult
import com.voidnullvalue.icseelocal.config.DvripConfigChannel
import com.voidnullvalue.icseelocal.config.SystemInfo
import com.voidnullvalue.icseelocal.crypto.SofiaHash
import com.voidnullvalue.icseelocal.dvrip.DvripFrame
import com.voidnullvalue.icseelocal.dvrip.DvripMessageIds
import com.voidnullvalue.icseelocal.dvrip.DvripTransport
import com.voidnullvalue.icseelocal.model.CameraDescriptor
import com.voidnullvalue.icseelocal.model.ConnectionState
import com.voidnullvalue.icseelocal.session.CameraCredentials
import com.voidnullvalue.icseelocal.session.CameraSessionManager
import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import com.voidnullvalue.icseelocal.storage.CameraStore
import com.voidnullvalue.icseelocal.storage.DownloadedClipRecord
import com.voidnullvalue.icseelocal.storage.RecordingDownloadIndex
import com.voidnullvalue.icseelocal.video.ClipThumbnailExtractor
import com.voidnullvalue.icseelocal.video.RecordedClipExporter
import com.voidnullvalue.icseelocal.video.RecordedVideoStore
import com.voidnullvalue.icseelocal.video.SavedVideo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/** Named configs this screen offers as generic advanced editors -- each answers on [DvripConfigChannel.getConfig]/[DvripConfigChannel.setConfig]. */
enum class AdvancedConfig(val configName: String, val label: String) {
    CAMERA_PARAM("Camera.Param", "Image settings"),
    CAMERA_PARAM_EX("Camera.ParamEx", "Image settings (extended)"),
    MOTION_DETECT("Detect.MotionDetect", "Motion detection"),
    GENERAL("General.General", "General"),
    NET_COMMON("NetWork.NetCommon", "Network"),
    RECORD("Record", "Recording schedule"),
}

/** One recorded clip returned by OPFileQuery (msg 1440). */
data class RecordedFile(
    val beginTime: String,
    val endTime: String,
    val fileName: String,
    val sizeText: String,
    val localUri: String? = null,
    val thumbPath: String? = null,
) {
    val isDownloaded: Boolean get() = !localUri.isNullOrBlank()
    val dayKey: String get() = beginTime.substringBefore(' ', beginTime)

    /**
     * XM firmware embeds the trigger in the file name:
     * `[M]` motion, `[A]` alarm, `[R]` scheduled/continuous.
     */
    val hasActivity: Boolean
        get() = "[M]" in fileName || "[A]" in fileName || "[H]" in fileName

    val activityLabel: String
        get() = when {
            "[M]" in fileName || "[H]" in fileName -> "Activity"
            "[A]" in fileName -> "Alarm"
            "[R]" in fileName -> "Continuous"
            else -> "Recording"
        }
}

enum class ClipLocalState { Remote, Downloading, Local }

/**
 * One account as reported by `GetAllUser` (msg 1472). [memo] is the telling field
 * on this firmware: the blank-password `admin` backdoor carries `"factory test
 * account"`, while the real per-device admin (a random name like `xkfu`) carries
 * `"admin 's account"`. [hasPassword]/[hasPasswordV2] show whether a real
 * credential is set without exposing it. Used to check whether the login we're
 * using is the transient factory account rather than a real one.
 */
data class DeviceAccount(
    val name: String,
    val group: String,
    val memo: String,
    val reserved: Boolean,
    val sharable: Boolean,
    val hasPassword: Boolean,
    val hasPasswordV2: Boolean,
)

/**
 * Parses a `GetAllUser` (msg 1473) response body into accounts. Tolerant of missing
 * fields and non-object entries. Pure/standalone so it's unit-testable without the
 * Android ViewModel.
 */
fun parseDeviceAccounts(responseText: String): List<DeviceAccount> {
    val root = runCatching { Json.parseToJsonElement(responseText) as? JsonObject }.getOrNull() ?: return emptyList()
    val arr = root["Users"]?.jsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        fun s(k: String) = o[k]?.jsonPrimitive?.contentOrNull ?: ""
        fun b(k: String) = o[k]?.jsonPrimitive?.booleanOrNull ?: false
        DeviceAccount(
            name = s("Name"),
            group = s("Group"),
            memo = s("Memo"),
            reserved = b("Reserved"),
            sharable = b("Sharable"),
            hasPassword = s("Password").isNotEmpty(),
            hasPasswordV2 = s("PasswordV2").isNotEmpty(),
        )
    }
}

data class DeviceManagementUiState(
    val connectionState: ConnectionState = ConnectionState.Disconnected,
    val systemInfo: SystemInfo? = null,
    val storageInfo: JsonElement? = null,
    val deviceTime: String? = null,
    val configValues: Map<String, JsonElement> = emptyMap(),
    val busy: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val rebootRequested: Boolean = false,
    val passwordChangeInFlight: Boolean = false,
    val formatRequested: Boolean = false,
    val recordings: List<RecordedFile>? = null,
    val recordingsQuerying: Boolean = false,
    val selectedRecordingDay: String? = null,
    val downloadingClip: String? = null,
    val downloadProgressBytes: Long = 0,
    val savedVideoUri: String? = null,
    val savedVideoLabel: String? = null,
    /** Local or cache file URI currently open in the in-app player. */
    val playUri: String? = null,
    /** True while streaming a remote clip into the player (not a gallery download). */
    val playBuffering: Boolean = false,
    val playProgressBytes: Long = 0,
    val playTitle: String? = null,
    val playError: String? = null,
    val accounts: List<DeviceAccount>? = null,
    val accountsQuerying: Boolean = false,
)

class DeviceManagementViewModel(application: Application) : AndroidViewModel(application), DefaultLifecycleObserver {
    private val store = CameraStore(application)
    private val recordingIndex = RecordingDownloadIndex(application)
    // Shared session owner -- this ViewModel no longer builds or shuts down managers;
    // it acquires the registry's single session for the camera (shared with live
    // view, for zero extra logins when both are used) and releases it. See
    // [CameraSessionRegistry].
    private val registry = (application as IcseeApplication).sessionRegistry
    private var sessionManager: CameraSessionManager? = null
    private var camera: CameraDescriptor? = null
    private var credentials: CameraCredentials? = null
    private var configChannel: DvripConfigChannel? = null

    // The coroutine observing the shared manager's state. Held so it can be cancelled
    // when we release the session (on re-load or navigation away).
    private var stateJob: Job? = null
    private var loadJob: Job? = null
    private var recordingsJob: Job? = null
    private var requestedCameraId: String? = null
    private var requestedChannelIndex = 0
    private var focusGeneration = 0
    private fun cancelFocusWork() {
        focusGeneration++
        loadJob?.cancel()
        recordingsJob?.cancel()
        thumbPrefetchJob?.cancel()
        streamPlayJob?.cancel()
    }

    // The camera we currently hold a registry acquire for (null = not holding).
    // Makes releaseSession idempotent so leaveFocus and onStop can't double-release.
    private var held: CameraDescriptor? = null

    /**
     * True while MainActivity says a device-mgmt-family screen (including Live's
     * recordings tab) is on screen. Survives [onStop] so [onStart] can re-attach
     * after backgrounding — without this, Live re-acquires but we stay detached
     * and play/download show "session not ready".
     */
    private var inFocus: Boolean = false

    /** Channel override from the swipe pager (0 = the descriptor's own channel). */
    private var activeChannelIndex: Int = 0

    /** 0-based DVRIP channel the current focus targets. */
    private val focusedChannel: Int get() = (camera?.channel ?: 0) + activeChannelIndex

    private data class ReadySession(
        val transport: DvripTransport,
        val channel: DvripCommandChannel,
        val sessionId: UInt,
    )
    /** Serializes SD-card Claim/Download so thumb prefetch never races a full download. */
    private val sdDownloadMutex = Mutex()
    private var thumbPrefetchJob: Job? = null
    private var streamPlayJob: Job? = null
    private var playCacheFile: File? = null

    private val _state = MutableStateFlow(DeviceManagementUiState())
    val state: StateFlow<DeviceManagementUiState> = _state.asStateFlow()

    // This ViewModel is Activity-scoped and outlives any individual screen --
    // navigating back to Live Control does NOT clear it. A camera's firmware in
    // this class (Xiongmai/XM-derived DVRIP) is known to be touchy about login
    // *rate*, not just failed passwords, so this app only ever logs in while a
    // screen that needs the session is actually the one in view (enterFocus/
    // leaveFocus below, driven by MainActivity) -- never as a standing background
    // service that reconnects on its own schedule.

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    /**
     * Called by MainActivity exactly when a device-management-family screen becomes
     * the one on screen (includes Live Control, which hosts the recordings tab).
     * Fires only on a real transition into the family (see MainActivity's
     * `LaunchedEffect` keyed on the family's camera id), not on every
     * recomposition, so bouncing between DeviceManagement and its sub-screens
     * (ConfigEditor, ImageSettings, PlaybackBrowser) for the same camera does not
     * re-acquire.
     */
    fun enterFocus(cameraId: String, channelIndex: Int = 0) {
        inFocus = true
        load(cameraId, channelIndex)
    }

    /**
     * Called by MainActivity exactly when navigation leaves the device-management
     * family. Releases the shared session back to the registry (which lingers
     * briefly then tears it down).
     */
    fun leaveFocus() {
        inFocus = false
        cancelFocusWork()
        releaseSession()
    }

    fun load(cameraId: String, channelIndex: Int = 0) {
        if (requestedCameraId == cameraId && requestedChannelIndex == channelIndex &&
            (held?.id == cameraId || loadJob?.isActive == true)) return
        cancelFocusWork()
        requestedCameraId = cameraId
        requestedChannelIndex = channelIndex
        val generation = focusGeneration
        releaseSession()
        _state.value = DeviceManagementUiState()
        camera = null
        credentials = null
        loadJob = viewModelScope.launch {
            val found = store.cameras.first().firstOrNull { it.id == cameraId } ?: return@launch
            val creds = store.credentialsFor(cameraId) ?: CameraCredentials("", "")
            if (generation != focusGeneration) return@launch
            activeChannelIndex = channelIndex
            camera = found
            credentials = creds
            acquireSession(found, creds)
        }
    }

    /**
     * Acquires the shared session for [found] from the registry (connecting it if
     * it isn't already up -- possibly reusing one live view is holding, for zero
     * extra logins) and observes its state to build the config channel.
     * Idempotent while already holding the same camera (safe for onStart + play).
     */
    private fun acquireSession(found: CameraDescriptor, creds: CameraCredentials) {
        if (held?.id == found.id && sessionManager != null) {
            credentials = creds
            return
        }
        val manager = registry.acquire(found.host, found.dvripPort, creds)
        sessionManager = manager
        held = found
        stateJob?.cancel()
        stateJob = viewModelScope.launch {
            manager.state.collect { connState ->
                _state.value = _state.value.copy(connectionState = connState)
                if (connState is ConnectionState.Authenticated) {
                    configChannel = DvripConfigChannel(manager.controlTransport!!, manager.commandChannel!!, connState.sessionId, getApplication())
                    // Read-only time query so the recordings screen shows the
                    // device clock immediately. Deliberately NO automatic clock
                    // sync: OPTimeSetting overwrites the device clock with the
                    // phone's time, which is wrong when timezones differ or the
                    // NVR clock is NTP-managed. "Set clock" stays a manual button.
                    refreshTime()
                    refreshAll()
                }
            }
        }
    }

    /** Releases the shared session back to the registry. Idempotent. */
    private fun releaseSession() {
        val h = held ?: return
        held = null
        stateJob?.cancel()
        stateJob = null
        configChannel = null
        sessionManager = null
        registry.release(h.host, h.dvripPort)
    }

    override fun onStop(owner: LifecycleOwner) {
        // App backgrounded: release our registry ref. Live does the same; both
        // re-acquire on onStart while still inFocus. Deliberately NOT clearing
        // inFocus so onStart knows to come back.
        cancelFocusWork()
        releaseSession()
    }

    override fun onStart(owner: LifecycleOwner) {
        if (!inFocus || held != null) return
        val id = requestedCameraId ?: return
        load(id, requestedChannelIndex)
    }

    /**
     * Ensures we hold a live authenticated control session suitable for
     * SD-card Claim/Download. Re-attaches after backgrounding and waits briefly
     * if login is still in flight instead of failing immediately.
     */
    private suspend fun ensurePlaybackSession(timeoutMs: Long = 20_000L): ReadySession? {
        val found = camera ?: return null
        val creds = credentials
            ?: store.credentialsFor(found.id)
            ?: CameraCredentials("", "")
        credentials = creds

        if (held == null || sessionManager == null) {
            acquireSession(found, creds)
        }
        val manager = sessionManager ?: return null

        when (manager.state.value) {
            is ConnectionState.Failed, is ConnectionState.Disconnected -> {
                registry.reconnect(found.host, found.dvripPort, creds)
            }
            else -> Unit
        }

        val settled = withTimeoutOrNull(timeoutMs) {
            manager.state.first {
                it is ConnectionState.Authenticated ||
                    it is ConnectionState.Streaming ||
                    it is ConnectionState.Failed
            }
        }
        val sid = when (settled) {
            is ConnectionState.Authenticated -> settled.sessionId
            is ConnectionState.Streaming -> settled.sessionId
            else -> return null
        }
        val transport = manager.controlTransport ?: return null
        val channel = manager.commandChannel ?: return null
        return ReadySession(transport, channel, sid)
    }

    private fun withChannel(action: suspend (DvripConfigChannel) -> Unit) {
        val channel = configChannel
        if (channel == null) {
            _state.value = _state.value.copy(errorMessage = "Not connected yet")
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, errorMessage = null)
            runCatching { action(channel) }
                .onFailure { _state.value = _state.value.copy(errorMessage = it.message ?: "Request failed") }
            _state.value = _state.value.copy(busy = false)
        }
    }

    fun refreshAll() {
        withChannel { channel ->
            when (val r = channel.getInfo("SystemInfo")) {
                is ConfigResult.Success -> _state.value = _state.value.copy(systemInfo = SystemInfo.fromJson(r.value))
                is ConfigResult.Failure -> _state.value = _state.value.copy(errorMessage = "SystemInfo failed: Ret=${r.ret}")
            }
            when (val r = channel.getInfo("StorageInfo")) {
                is ConfigResult.Success -> _state.value = _state.value.copy(storageInfo = r.value)
                is ConfigResult.Failure -> { /* SD card may not be present -- not an error worth surfacing */ }
            }
            AdvancedConfig.entries.forEach { cfg ->
                when (val r = channel.getConfig(cfg.configName)) {
                    is ConfigResult.Success -> _state.value = _state.value.copy(
                        configValues = _state.value.configValues + (cfg.configName to r.value),
                    )
                    is ConfigResult.Failure -> { /* this camera may not support every config name -- skip silently, editor won't offer it */ }
                }
            }
        }
    }

    /**
     * Sends a raw (non-`{"Name":X,"X":{...}}`-catalog) command and awaits its
     * reply by message id, matching the same race-avoidance pattern
     * [DvripConfigChannel] and [com.voidnullvalue.icseelocal.session.DvripLoginNegotiator]
     * use: [DvripCommandChannel.sendJson] only sends -- it never waits for or
     * returns the camera's reply -- so the response must be subscribed to on
     * [DvripTransport.incomingFrames] *before* sending.
     */
    private suspend fun sendAndAwait(
        transport: DvripTransport,
        channel: DvripCommandChannel,
        requestMessageId: Int,
        responseMessageId: Int,
        json: String,
        timeoutMillis: Long = 8000,
    ): String? = withTimeoutOrNull(timeoutMillis) {
        coroutineScope {
            val responseDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                transport.incomingFrames.filter { it.header.messageId == responseMessageId }.first()
            }
            channel.sendJson(requestMessageId, json)
            val frame: DvripFrame = responseDeferred.await()
            channel.decodeResponse(frame)
        }
    }

    /**
     * OPTimeQuery returns a bare string (`"OPTimeQuery":"2026-07-03 05:04:51"`),
     * not the `{"Name":X,"X":{...}}` per-config envelope, so it goes through
     * the command channel directly rather than [DvripConfigChannel].
     */
    fun refreshTime() {
        val manager = sessionManager ?: return
        val transport = manager.controlTransport ?: return
        val channel = manager.commandChannel ?: return
        val sid = (manager.state.value as? ConnectionState.Authenticated)?.sessionId ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            runCatching {
                val json = """{"Name":"OPTimeQuery","SessionID":"0x%08x"}""".format(sid.toLong())
                val text = sendAndAwait(transport, channel, DvripMessageIds.TIME_QUERY, DvripMessageIds.TIME_QUERY + 1, json)
                val time = text?.let { Regex("\"OPTimeQuery\"\\s*:\\s*\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
                _state.value = _state.value.copy(deviceTime = time ?: _state.value.deviceTime, errorMessage = if (time == null) "No time in response" else null)
            }.onFailure { _state.value = _state.value.copy(errorMessage = it.message ?: "Time query failed") }
            _state.value = _state.value.copy(busy = false)
        }
    }

    fun saveConfig(name: String, updated: JsonElement) {
        withChannel { channel ->
            when (val r = channel.setConfig(name, updated)) {
                is ConfigResult.Success -> _state.value = _state.value.copy(
                    statusMessage = "Saved",
                    configValues = _state.value.configValues + (name to updated),
                )
                is ConfigResult.Failure -> {
                    if (r.ret == 100) {
                        _state.value = _state.value.copy(
                            statusMessage = "Saved",
                            configValues = _state.value.configValues + (name to updated),
                        )
                    } else {
                        _state.value = _state.value.copy(errorMessage = "Save failed: Ret=${r.ret}")
                    }
                }
            }
        }
    }

    /**
     * `{"Name":"OPMachine","OPMachine":{"Action":"Reboot"},"SessionID":"0x..."}`
     * on [DvripMessageIds.MACHINE_CONTROL]. The `{"Action":"Reboot"}` body is
     * confirmed from the vendor app's `DevAboutSettingActivity` (its reboot
     * button handler); the outer `{"Name":X,"X":{...},"SessionID":...}`
     * envelope matches every other confirmed-live named command in this app,
     * but this specific command has not itself been sent live (rebooting the
     * camera mid-development would interrupt further testing) -- see
     * PROTOCOL_STATUS.md. The camera drops the connection as it reboots, so a
     * response timeout here is treated as expected, not an error.
     */
    fun reboot() {
        val manager = sessionManager ?: return
        val transport = manager.controlTransport ?: return
        val channel = manager.commandChannel ?: return
        val sid = (manager.state.value as? ConnectionState.Authenticated)?.sessionId ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, rebootRequested = false)
            runCatching {
                val json = """{"Name":"OPMachine","OPMachine":{"Action":"Reboot"},"SessionID":"0x%08x"}""".format(sid.toLong())
                sendAndAwait(transport, channel, DvripMessageIds.MACHINE_CONTROL, DvripMessageIds.MACHINE_CONTROL + 1, json, timeoutMillis = 3000)
                _state.value = _state.value.copy(statusMessage = "Reboot sent -- the camera will be unreachable for about a minute")
            }.onFailure { _state.value = _state.value.copy(statusMessage = "Reboot sent -- the camera will be unreachable for about a minute") }
            _state.value = _state.value.copy(busy = false)
        }
    }

    fun requestReboot() {
        _state.value = _state.value.copy(rebootRequested = true)
    }

    fun cancelReboot() {
        _state.value = _state.value.copy(rebootRequested = false)
    }

    /**
     * `ChangeRandomUser` (msg 1660/1661) -- the vendor's `SetDevPsdActivity`
     * mechanism, sent over a throwaway **session-less** connection (no login,
     * no `SessionID`; see `ChangeRandomUserClient`). Two earlier approaches
     * were tried and both confirmed NOT to work against a real (non-`admin`)
     * account: legacy `ModifyPassword` alone, and `ModifyPassword` + a
     * `System.ExUserMap` read-modify-write with the vendor's `u()` password
     * obfuscation (both ACK `Ret:100` but the resulting `PasswordV2` never
     * authenticates the new password -- see PASSWORD_CHANGE_RE.md "live-tested
     * against xkfu"). `ChangeRandomUser` is the one that's **live-verified
     * working** (2026-07-07): old password rejected, new password
     * authenticates, immediately, no factory reset needed. Because it doesn't
     * use the shared session at all, it also doesn't touch the per-camera
     * Ret:205 login-rate budget.
     */
    fun changePassword(newPassword: String) {
        val cam = camera ?: return
        val creds = credentials ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, passwordChangeInFlight = true)
            runCatching {
                val result = ChangeRandomUserClient.changeUser(
                    host = cam.host,
                    port = cam.dvripPort,
                    currentRandomName = creds.username,
                    currentRandomPassword = creds.password,
                    newUsername = creds.username,
                    newPassword = newPassword,
                )
                if (result !is ChangeRandomUserClient.Result.Success) {
                    val detail = (result as? ChangeRandomUserClient.Result.Failure)?.detail
                    val ret = (result as? ChangeRandomUserClient.Result.Failure)?.ret
                    _state.value = _state.value.copy(errorMessage = "Password change rejected by the camera (Ret=$ret${detail?.let { ": $it" } ?: ""})")
                    return@runCatching
                }

                // Ret:100 alone is not proof enough given this firmware's history --
                // verify by actually re-authenticating with the new password before
                // persisting or reporting success.
                val newCreds = CameraCredentials(creds.username, newPassword)
                if (reconnectAndAwait(cam, newCreds)) {
                    store.save(cam, newCreds)
                    credentials = newCreds
                    _state.value = _state.value.copy(statusMessage = "Password changed")
                } else {
                    // New password doesn't actually authenticate -- restore the live
                    // session under the still-working old credentials.
                    reconnectAndAwait(cam, creds)
                    _state.value = _state.value.copy(
                        errorMessage = "The camera accepted the change but the new password still does not " +
                            "authenticate. Password left as-is in local storage.",
                    )
                }
            }.onFailure { _state.value = _state.value.copy(errorMessage = it.message ?: "Password change failed") }
            _state.value = _state.value.copy(busy = false, passwordChangeInFlight = false)
        }
    }

    /**
     * Changes the device account's username via `ModifyUser` (msg 1484):
     * fetches the full account object with `GetAllUser` (msg 1472), rewrites
     * its `Name`, and submits it back. Live-confirmed working 2026-07-03.
     * The password is unaffected (it rides along in the object unchanged).
     *
     * Renaming invalidates the current control session, so on success we
     * verify a fresh login under the new name, persist the new credentials,
     * and reconnect the live session under the new identity.
     */
    fun changeUsername(newUsername: String) {
        val manager = sessionManager ?: return
        val transport = manager.controlTransport ?: return
        val channel = manager.commandChannel ?: return
        val sid = (manager.state.value as? ConnectionState.Authenticated)?.sessionId ?: return
        val cam = camera ?: return
        val creds = credentials ?: return
        if (newUsername.isBlank() || newUsername == creds.username) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            runCatching {
                val sidHex = "0x%08x".format(sid.toLong())
                val listText = sendAndAwait(
                    transport, channel,
                    DvripMessageIds.USER_GET_ALL, DvripMessageIds.USER_GET_ALL_RESPONSE,
                    buildJsonObject { put("Name", "GetAllUser"); put("SessionID", sidHex) }.toString(),
                )
                val users = listText?.let { Json.parseToJsonElement(it) as? JsonObject }
                    ?.get("Users")?.jsonArray
                    ?: run {
                        _state.value = _state.value.copy(errorMessage = "Could not read the account list from the camera")
                        return@runCatching
                    }
                val currentUser = users.map { it as JsonObject }
                    .firstOrNull { it["Name"]?.jsonPrimitive?.content == creds.username }
                    ?: run {
                        _state.value = _state.value.copy(errorMessage = "Account '${creds.username}' not found on the camera")
                        return@runCatching
                    }
                val renamed = JsonObject(currentUser.toMutableMap().apply { put("Name", JsonPrimitive(newUsername)) })
                val request = buildJsonObject {
                    put("Name", "ModifyUser")
                    put("UserName", creds.username)
                    put("User", renamed)
                    put("SessionID", sidHex)
                }.toString()
                val text = sendAndAwait(transport, channel, DvripMessageIds.USER_MODIFY, DvripMessageIds.USER_MODIFY_RESPONSE, request)
                val ret = text?.let { Regex("\"Ret\"\\s*:\\s*(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                if (ret != 100) {
                    _state.value = _state.value.copy(errorMessage = "Username change rejected by the camera (Ret=$ret)")
                    return@runCatching
                }
                val newCreds = CameraCredentials(newUsername, creds.password)
                if (reconnectAndAwait(cam, newCreds)) {
                    store.save(cam, newCreds)
                    credentials = newCreds
                    _state.value = _state.value.copy(statusMessage = "Username changed to '$newUsername'")
                } else {
                    // Restore the live session under the old identity.
                    reconnectAndAwait(cam, creds)
                    _state.value = _state.value.copy(
                        errorMessage = "The camera accepted the request but login under '$newUsername' failed. " +
                            "Username may be unchanged.",
                    )
                }
            }.onFailure { _state.value = _state.value.copy(errorMessage = it.message ?: "Username change failed") }
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * Reconnects the shared session under [creds] and waits for it to settle,
     * returning true iff it authenticated. This both re-establishes the live session
     * (mandatory after a credential change, which invalidates the old one) and serves
     * as the honest verification that the new credentials actually work -- one login
     * instead of the old throwaway-verify-then-reconnect pair. Routed through the
     * registry so the shared session and its stored credentials update for every
     * consumer, and so it stays under the per-camera login-rate ceiling.
     *
     * connect() tears the old session down synchronously before launching the new
     * attempt, so by the time this awaits, state has already left Authenticated --
     * no risk of reading the pre-reconnect success as if it were the new one.
     */
    private suspend fun reconnectAndAwait(cam: CameraDescriptor, creds: CameraCredentials): Boolean {
        registry.reconnect(cam.host, cam.dvripPort, creds)
        val manager = sessionManager ?: return false
        return withTimeoutOrNull(12_000) {
            manager.state.first {
                it is ConnectionState.Authenticated || it is ConnectionState.Failed
            } is ConnectionState.Authenticated
        } ?: false
    }

    fun clearStatus() {
        _state.value = _state.value.copy(statusMessage = null, errorMessage = null)
    }

    fun requestFormat() { _state.value = _state.value.copy(formatRequested = true) }
    fun cancelFormat() { _state.value = _state.value.copy(formatRequested = false) }

    /**
     * Formats the SD card via `OPStorageManager` (msg 1460). Body taken verbatim
     * from the vendor's `DevStorageSettingActivity.U1()`
     * (`Action:"Clear", Type:"Data"`). SerialNo/PartNo identify the disk/partition;
     * 0/0 targets the (single) card on an IPC. Destructive -- gated behind a
     * confirm dialog in the UI. Built from decompiled spec; not yet run live.
     */
    fun formatSdCard() {
        val manager = sessionManager ?: return
        val transport = manager.controlTransport ?: return
        val channel = manager.commandChannel ?: return
        val sid = (manager.state.value as? ConnectionState.Authenticated)?.sessionId ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, formatRequested = false)
            runCatching {
                val json = buildJsonObject {
                    put("Name", "OPStorageManager")
                    put("OPStorageManager", buildJsonObject {
                        put("Action", "Clear")
                        put("Type", "Data")
                        put("SerialNo", 0)
                        put("PartNo", 0)
                    })
                    put("SessionID", "0x%08x".format(sid.toLong()))
                }.toString()
                val text = sendAndAwait(transport, channel, DvripMessageIds.STORAGE_MANAGER, DvripMessageIds.STORAGE_MANAGER + 1, json, timeoutMillis = 60000)
                val ret = text?.let { Regex("\"Ret\"\\s*:\\s*(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                if (ret == 100) _state.value = _state.value.copy(statusMessage = "SD card formatted")
                else _state.value = _state.value.copy(errorMessage = "Format failed: Ret=$ret")
            }.onFailure { _state.value = _state.value.copy(errorMessage = it.message ?: "Format failed") }
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * Loads EVERY recorded clip on the SD card as one flat list (no day picker).
     * The camera rejects a wide multi-year `OPFileQuery` range (Ret:119), so we
     * read the recorded span from `StorageInfo` and query each day in it, then
     * merge. Live-confirmed 2026-07-09.
     */
    fun loadAllRecordings() {
        recordingsJob?.cancel()
        val generation = focusGeneration
        recordingsJob = viewModelScope.launch {
            _state.value = _state.value.copy(recordingsQuerying = true, recordings = null, errorMessage = null)
            runCatching {
                // Cold open (recordings straight from the swipe pager): the
                // DVRIP session may still be connecting. Wait for it instead of
                // silently returning -- otherwise the list stays empty until
                // the user presses Refresh manually.
                val deadline = System.currentTimeMillis() + 15_000
                val manager = run {
                    var m = sessionManager
                    while ((m == null || m.state.value !is ConnectionState.Authenticated) &&
                        System.currentTimeMillis() < deadline
                    ) {
                        delay(250)
                        m = sessionManager
                    }
                    m
                } ?: run {
                    _state.value = _state.value.copy(recordingsQuerying = false, errorMessage = "Couldn't reach camera.")
                    return@launch
                }
                val transport = manager.controlTransport ?: return@launch
                val channel = manager.commandChannel ?: return@launch
                val sid = (manager.state.value as? ConnectionState.Authenticated)?.sessionId
                    ?: run {
                        _state.value = _state.value.copy(recordingsQuerying = false, errorMessage = "Couldn't reach camera.")
                        return@launch
                    }
                if (generation != focusGeneration) return@launch
                val ch = focusedChannel
                val storageJson = "{\"Name\":\"StorageInfo\",\"StorageInfo\":{},\"SessionID\":\"0x%08x\"}".format(sid.toLong())
                val storageText = sendAndAwait(transport, channel, DvripMessageIds.INFO_GET, DvripMessageIds.INFO_GET_RESPONSE, storageJson)
                val storageDays = recordedDays(storageText)
                val all = ArrayList<RecordedFile>()
                var lastDiag: String? = null
                for (day in storageDays) {
                    val (files, diag) = queryDay(transport, channel, sid, ch, day)
                    all += files
                    if (diag != null) lastDiag = diag
                }
                all.sortByDescending { it.endTime.ifBlank { it.beginTime } }
                val cameraId = camera?.id ?: ""
                val local = recordingIndex.all().filter { it.cameraId == cameraId }
                val merged = all.map { clip ->
                    val hit = local.firstOrNull { it.fileName == clip.fileName && it.beginTime == clip.beginTime }
                    clip.copy(
                        localUri = hit?.uri?.takeIf { it.isNotBlank() },
                        thumbPath = hit?.thumbPath?.takeIf { path -> File(path).exists() },
                    )
                }
                if (generation != focusGeneration) return@launch
                val dayKeys = merged.map { it.dayKey }.distinct().sortedDescending()
                val selected = _state.value.selectedRecordingDay?.takeIf { it in dayKeys } ?: dayKeys.firstOrNull()
                val diag = when {
                    merged.isNotEmpty() -> null
                    lastDiag != null -> lastDiag
                    storageDays.isEmpty() -> "SD card reports no recorded time span."
                    else -> "No recordings on the SD card."
                }
                _state.value = _state.value.copy(
                    recordings = merged,
                    selectedRecordingDay = selected,
                    errorMessage = diag,
                )
                prefetchThumbsForDay(selected)
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                if (generation == focusGeneration) _state.value = _state.value.copy(errorMessage = it.message ?: "Query failed", recordings = emptyList())
            }
            if (generation == focusGeneration) _state.value = _state.value.copy(recordingsQuerying = false)
        }
    }

    /** Runs one day's OPFileQuery (msg 1440); returns (clips, diagnostic-or-null). */
    private suspend fun queryDay(
        transport: DvripTransport,
        channel: DvripCommandChannel,
        sid: UInt,
        ch: Int,
        date: String,
    ): Pair<List<RecordedFile>, String?> {
        // Prefer h264 (this firmware's Type label); fall back to h265 if empty.
        val (h264, diag264) = queryDayPaged(transport, channel, sid, ch, date, type = "h264")
        if (h264.isNotEmpty()) return h264 to diag264
        val (h265, diag265) = queryDayPaged(transport, channel, sid, ch, date, type = "h265")
        if (h265.isNotEmpty()) return h265 to diag265
        return emptyList<RecordedFile>() to (diag264 ?: diag265)
    }

    /**
     * OPFileQuery returns at most 64 clips per response (OpenIPC/python-dvr).
     * Continuous recording often packs ~64 clips into ~12 hours, which looked
     * like the timeline was truncated — page by bumping BeginTime to the last
     * clip until a short page arrives.
     */
    private suspend fun queryDayPaged(
        transport: DvripTransport,
        channel: DvripCommandChannel,
        sid: UInt,
        ch: Int,
        date: String,
        type: String,
    ): Pair<List<RecordedFile>, String?> {
        val dayEnd = "$date 23:59:59"
        var begin = "$date 00:00:00"
        val all = ArrayList<RecordedFile>()
        val seen = HashSet<String>()
        var lastDiag: String? = null
        var pages = 0
        while (pages < MAX_FILE_QUERY_PAGES) {
            pages++
            val json = buildJsonObject {
                put("Name", "OPFileQuery")
                put("OPFileQuery", buildJsonObject {
                    put("BeginTime", begin)
                    put("EndTime", dayEnd)
                    put("Channel", ch)
                    put("DriverTypeMask", "0x0000FFFF")
                    // Event="*" is REQUIRED -- omitting it returns Ret:119 (live-confirmed).
                    put("Event", "*")
                    put("Type", type)
                    put("StreamType", "0x00000000")
                })
                put("SessionID", "0x%08x".format(sid.toLong()))
            }.toString()
            val text = sendAndAwait(transport, channel, DvripMessageIds.FILE_QUERY, DvripMessageIds.FILE_QUERY + 1, json, timeoutMillis = 15000)
            val page = text?.let { parseRecordings(it) } ?: emptyList()
            val ret = text?.let { Regex("\"Ret\"\\s*:\\s*(\\d+)").find(it)?.groupValues?.get(1) }
            if (text == null) {
                lastDiag = "No response from camera (timeout)."
                break
            }
            if (page.isEmpty()) {
                if (ret != null && ret != "100" && all.isEmpty()) {
                    lastDiag = "Camera rejected the query (Ret=$ret)."
                }
                break
            }
            var added = 0
            for (clip in page) {
                val key = clip.fileName + "|" + clip.beginTime
                if (seen.add(key)) {
                    all += clip
                    added++
                }
            }
            // Full page → more clips likely exist after the last BeginTime.
            if (page.size < FILE_QUERY_PAGE_SIZE) break
            val nextBegin = page.last().beginTime
            if (nextBegin.isBlank() || nextBegin <= begin) break
            // Avoid a tight loop if the camera keeps returning the same page.
            if (added == 0) break
            begin = nextBegin
        }
        return all to lastDiag
    }

    companion object {
        /** Firmware hard limit per OPFileQuery response (OpenIPC/python-dvr). */
        private const val FILE_QUERY_PAGE_SIZE = 64
        /** Safety cap: 64 × 40 ≈ 2560 clips/day. */
        private const val MAX_FILE_QUERY_PAGES = 40
    }

    /** Extracts the list of days ("yyyy-MM-dd") spanned by the recorded data in a StorageInfo reply. */
    private fun recordedDays(storageText: String?): List<String> {
        if (storageText == null) return emptyList()
        val dates = Regex("\"(?:Old|New)(?:Start|End)Time\"\\s*:\\s*\"(\\d{4}-\\d{2}-\\d{2}) ")
            .findAll(storageText)
            .map { it.groupValues[1] }
            .filter { it != "0000-00-00" }
            .toSortedSet()
        if (dates.isEmpty()) return emptyList()
        return try {
            val start = java.time.LocalDate.parse(dates.first())
            val end = java.time.LocalDate.parse(dates.last())
            generateSequence(start) { if (it < end) it.plusDays(1) else null }
                .map { it.toString() }
                .toList()
        } catch (e: Exception) {
            dates.toList()
        }
    }

    private fun parseRecordings(responseText: String): List<RecordedFile> {
        val root = runCatching { Json.parseToJsonElement(responseText) as? JsonObject }.getOrNull() ?: return emptyList()
        val arr = (root["OPFileQuery"] as? kotlinx.serialization.json.JsonArray) ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = o[k]?.jsonPrimitive?.content ?: ""
            android.util.Log.d(
                "ClipExport",
                "OPFileQuery: FileName=${s("FileName")} BeginTime=${s("BeginTime")} FileLength=${s("FileLength")} raw=${o["FileLength"]}",
            )
            RecordedFile(
                beginTime = s("BeginTime"),
                endTime = s("EndTime"),
                fileName = s("FileName"),
                sizeText = s("FileLength"),
            )
        }
    }

    fun selectRecordingDay(day: String) {
        _state.value = _state.value.copy(selectedRecordingDay = day)
        prefetchThumbsForDay(day)
    }

    /**
     * Background: fill missing first-frame JPEGs for [day]'s clips. Uses the
     * local MP4 when already downloaded; otherwise pulls a short SD-card prefix,
     * remuxes a tiny MP4, extracts frame 0, and caches the JPEG on disk.
     */
    private fun prefetchThumbsForDay(day: String?) {
        if (day.isNullOrBlank()) return
        thumbPrefetchJob?.cancel()
        thumbPrefetchJob = viewModelScope.launch(Dispatchers.IO) {
            val cameraId = camera?.id ?: return@launch
            val pending = _state.value.recordings.orEmpty()
                .filter { it.dayKey == day && it.thumbPath.isNullOrBlank() }
                .sortedByDescending { it.endTime.ifBlank { it.beginTime } }
                .take(24)
            for (clip in pending) {
                ensureActive()
                if (_state.value.downloadingClip != null) break
                runCatching { cacheThumbFor(clip, cameraId) }
            }
        }
    }

    private suspend fun cacheThumbFor(clip: RecordedFile, cameraId: String) {
        val app = getApplication<Application>()
        val thumb = recordingIndex.thumbFile(cameraId, clip.beginTime)
        if (thumb.exists() && thumb.length() > 0) {
            recordingIndex.put(
                DownloadedClipRecord(
                    cameraId = cameraId,
                    fileName = clip.fileName,
                    beginTime = clip.beginTime,
                    uri = clip.localUri.orEmpty(),
                    thumbPath = thumb.absolutePath,
                ),
            )
            patchClipThumb(clip, thumb.absolutePath)
            return
        }

        val localUri = clip.localUri
        if (!localUri.isNullOrBlank()) {
            if (ClipThumbnailExtractor.extractToFile(app, localUri, thumb)) {
                recordingIndex.put(
                    DownloadedClipRecord(
                        cameraId = cameraId,
                        fileName = clip.fileName,
                        beginTime = clip.beginTime,
                        uri = localUri,
                        thumbPath = thumb.absolutePath,
                    ),
                )
                patchClipThumb(clip, thumb.absolutePath)
            }
            return
        }

        val manager = sessionManager ?: return
        val transport = manager.controlTransport ?: return
        val channel = manager.commandChannel ?: return
        val sid = (manager.state.value as? ConnectionState.Authenticated)?.sessionId ?: return
        if (clip.fileName.isBlank()) return

        sdDownloadMutex.withLock {
            coroutineContext.ensureActive()
            if (_state.value.downloadingClip != null) return
            // Another pass may have filled it while we waited.
            if (_state.value.recordings.orEmpty().any {
                    it.fileName == clip.fileName && it.beginTime == clip.beginTime && !it.thumbPath.isNullOrBlank()
                }
            ) return

            val temp = File(app.cacheDir, "thumb_${System.currentTimeMillis()}.mp4")
            try {
                val exporter = RecordedClipExporter(transport, channel, sid)
                exporter.exportThumbMp4(clip.fileName, clip.beginTime, clip.endTime, temp)
                val ok = ClipThumbnailExtractor.extractToFile(app, temp.absolutePath, thumb)
                if (ok) {
                    recordingIndex.put(
                        DownloadedClipRecord(
                            cameraId = cameraId,
                            fileName = clip.fileName,
                            beginTime = clip.beginTime,
                            uri = "",
                            thumbPath = thumb.absolutePath,
                        ),
                    )
                    patchClipThumb(clip, thumb.absolutePath)
                }
            } finally {
                runCatching { temp.delete() }
            }
        }
    }

    private fun patchClipThumb(clip: RecordedFile, thumbPath: String) {
        val updated = _state.value.recordings?.map {
            if (it.fileName == clip.fileName && it.beginTime == clip.beginTime) it.copy(thumbPath = thumbPath)
            else it
        }
        _state.value = _state.value.copy(recordings = updated)
    }

    fun openLocalClip(clip: RecordedFile) {
        val uri = clip.localUri ?: return
        _state.value = _state.value.copy(
            playUri = uri,
            playBuffering = false,
            playProgressBytes = 0,
            playTitle = clip.beginTime + if (RecordedClipExporter.dropsAudio(clip.beginTime, clip.endTime, RecordedClipExporter.parseFileLengthKb(clip.sizeText))) " (video only)" else "",
            playError = null,
        )
    }

    /**
     * Opens the in-app player. Uses a local file when already downloaded; otherwise
     * streams from the SD card into a cache MP4 (does **not** save to the gallery).
     */
    fun playClip(clip: RecordedFile) {
        if (clip.isDownloaded) {
            openLocalClip(clip)
            return
        }
        if (clip.fileName.isBlank()) {
            _state.value = _state.value.copy(playError = "Clip has no file name")
            return
        }
        if (_state.value.downloadingClip != null) {
            _state.value = _state.value.copy(playError = "Wait for the download to finish, then play.")
            return
        }

        thumbPrefetchJob?.cancel()
        streamPlayJob?.cancel()
        playCacheFile = null

        _state.value = _state.value.copy(
            playUri = null,
            playBuffering = true,
            playProgressBytes = 0,
            playTitle = clip.beginTime,
            playError = null,
        )

        streamPlayJob = viewModelScope.launch {
            try {
                val ready = ensurePlaybackSession()
                if (ready == null) {
                    _state.value = _state.value.copy(
                        playBuffering = false,
                        playError = "Couldn't reach the camera — check Wi‑Fi and tap Reconnect, then try again.",
                    )
                    return@launch
                }
                val finalFile = withContext(Dispatchers.IO) {
                    sdDownloadMutex.withLock {
                        val app = getApplication<Application>()
                        val cache = File(app.cacheDir, "clip_stream").also { it.mkdirs() }
                        cache.listFiles()?.forEach { runCatching { it.delete() } }
                        val exporter = RecordedClipExporter(ready.transport, ready.channel, ready.sessionId)
                        exporter.streamForPlayback(
                            fileName = clip.fileName,
                            begin = clip.beginTime,
                            end = clip.endTime,
                            cacheDir = cache,
                            fileSizeKb = RecordedClipExporter.parseFileLengthKb(clip.sizeText),
                            onProgress = { bytes ->
                                _state.value = _state.value.copy(playProgressBytes = bytes)
                            },
                        )
                    }
                }
                playCacheFile = finalFile
                // Only open the player after the full remux is ready — avoids the
                // early→full restart (double play + green flash).
                _state.value = _state.value.copy(
                    playUri = android.net.Uri.fromFile(finalFile).toString(),
                    playBuffering = false,
                    playError = null,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    playBuffering = false,
                    playError = e.message ?: "Playback failed",
                )
            }
            prefetchThumbsForDay(_state.value.selectedRecordingDay)
        }
    }

    fun clearPlayUri() {
        streamPlayJob?.cancel()
        streamPlayJob = null
        // Keep playCacheFile on disk until the next play clears the cache dir —
        // deleting here races ExoPlayer still releasing the previous MediaItem.
        playCacheFile = null
        _state.value = _state.value.copy(
            playUri = null,
            playBuffering = false,
            playProgressBytes = 0,
            playTitle = null,
            playError = null,
        )
    }

    /**
     * Stream/play all clips that overlap [date] between [startTime] and [endTime].
     * Queries matching clips then downloads+concatenates them into one playable MP4.
     *
     * @param date "yyyy-MM-dd"
     * @param startTime "HH:mm" (e.g. "08:30")
     * @param endTime "HH:mm" (e.g. "14:00")
     */
    fun playTimeRange(date: String, startTime: String, endTime: String) {
        val begin = "$date $startTime:00"
        val end = "$date $endTime:59"
        if (_state.value.downloadingClip != null) {
            _state.value = _state.value.copy(playError = "Wait for the download to finish first.")
            return
        }
        thumbPrefetchJob?.cancel()
        streamPlayJob?.cancel()
        playCacheFile = null
        _state.value = _state.value.copy(
            playUri = null,
            playBuffering = true,
            playProgressBytes = 0,
            playTitle = "$date $startTime–$endTime",
            playError = null,
        )
        streamPlayJob = viewModelScope.launch {
            try {
                val ready = ensurePlaybackSession()
                if (ready == null) {
                    _state.value = _state.value.copy(playBuffering = false, playError = "Couldn't reach camera.")
                    return@launch
                }
                val sid = ready.sessionId
                val ch = focusedChannel
                val clips = queryTimeRange(ready.transport, ready.channel, sid, ch, begin, end)
                if (clips.isEmpty()) {
                    _state.value = _state.value.copy(playBuffering = false, playError = "No recordings in $startTime–$endTime on $date.")
                    return@launch
                }
                val videoOnly = clips.any {
                    RecordedClipExporter.dropsAudio(it.beginTime, it.endTime, RecordedClipExporter.parseFileLengthKb(it.sizeText))
                }
                val finalFile = withContext(Dispatchers.IO) {
                    sdDownloadMutex.withLock {
                        val app = getApplication<Application>()
                        val cache = File(app.cacheDir, "range_stream").also { it.mkdirs() }
                        cache.listFiles()?.forEach { runCatching { it.delete() } }
                        val exporter = RecordedClipExporter(ready.transport, ready.channel, ready.sessionId)
                        downloadAndConcatClips(exporter, clips, cache, begin, end) { bytes ->
                            _state.value = _state.value.copy(playProgressBytes = bytes)
                        }
                    }
                }
                playCacheFile = finalFile
                _state.value = _state.value.copy(
                    playUri = android.net.Uri.fromFile(finalFile).toString(),
                    playBuffering = false,
                    playError = null,
                    playTitle = "$date $startTime–$endTime (approximate range)" + if (videoOnly) " (video only)" else "",
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(playBuffering = false, playError = e.message ?: "Playback failed")
            }
        }
    }

    /**
     * Download all clips overlapping [date] between [startTime] and [endTime]
     * into the device gallery as a single MP4.
     */
    fun downloadTimeRange(date: String, startTime: String, endTime: String) {
        val begin = "$date $startTime:00"
        val end = "$date $endTime:59"
        if (_state.value.downloadingClip != null || _state.value.playBuffering) {
            _state.value = _state.value.copy(errorMessage = "Another operation is in progress.")
            return
        }
        val cameraId = camera?.id ?: return
        thumbPrefetchJob?.cancel()
        streamPlayJob?.cancel()
        _state.value = _state.value.copy(
            downloadingClip = "range", downloadProgressBytes = 0,
            errorMessage = null, statusMessage = null, savedVideoUri = null, savedVideoLabel = null,
        )
        viewModelScope.launch {
            try {
                val ready = ensurePlaybackSession()
                if (ready == null) {
                    _state.value = _state.value.copy(downloadingClip = null, errorMessage = "Couldn't reach camera.")
                    return@launch
                }
                val sid = ready.sessionId
                val ch = focusedChannel
                val clips = queryTimeRange(ready.transport, ready.channel, sid, ch, begin, end)
                if (clips.isEmpty()) {
                    _state.value = _state.value.copy(downloadingClip = null, errorMessage = "No recordings in that range.")
                    return@launch
                }
                val videoOnly = clips.any {
                    RecordedClipExporter.dropsAudio(it.beginTime, it.endTime, RecordedClipExporter.parseFileLengthKb(it.sizeText))
                }
                val result = withContext(Dispatchers.IO) {
                    sdDownloadMutex.withLock {
                        val app = getApplication<Application>()
                        val cache = File(app.cacheDir, "range_download").also { it.mkdirs() }
                        cache.listFiles()?.forEach { runCatching { it.delete() } }
                        val exporter = RecordedClipExporter(ready.transport, ready.channel, ready.sessionId)
                        val mp4 = downloadAndConcatClips(exporter, clips, cache, begin, end) { bytes ->
                            _state.value = _state.value.copy(downloadProgressBytes = bytes)
                        }
                        val name = "icsee_${date.replace("-", "")}_${startTime.replace(":", "")}-${endTime.replace(":", "")}.mp4"
                        val saved = RecordedVideoStore.save(getApplication(), mp4, name)
                        runCatching { mp4.delete() }
                        saved
                    }
                }
                when (result) {
                    is SavedVideo.Success -> _state.value = _state.value.copy(
                        savedVideoUri = result.uri, savedVideoLabel = result.label,
                        statusMessage = "Saved ${date} ${startTime}–${endTime} (approximate range)" +
                            if (videoOnly) " (video only — audio is not included in long exports)" else "",
                    )
                    is SavedVideo.Failure -> _state.value = _state.value.copy(errorMessage = result.reason)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(errorMessage = e.message ?: "Download failed")
            }
            _state.value = _state.value.copy(downloadingClip = null)
        }
    }

    private suspend fun queryTimeRange(
        transport: DvripTransport,
        channel: DvripCommandChannel,
        sid: UInt,
        ch: Int,
        begin: String,
        end: String,
    ): List<RecordedFile> {
        val date = begin.substringBefore(' ')
        val (h264, _) = queryDayPaged(transport, channel, sid, ch, date, type = "h264")
        val clips = h264.ifEmpty {
            val (h265, _) = queryDayPaged(transport, channel, sid, ch, date, type = "h265")
            h265
        }
        return clips.filter { clip ->
            clip.endTime >= begin && clip.beginTime <= end
        }.sortedBy { it.beginTime }
    }

    private suspend fun downloadAndConcatClips(
        exporter: RecordedClipExporter,
        clips: List<RecordedFile>,
        cacheDir: File,
        rangeBegin: String,
        rangeEnd: String,
        onProgress: (Long) -> Unit,
    ): File {
        var totalBytes = 0L
        val partFiles = ArrayList<File>()
        for (clip in clips.distinctBy { it.beginTime to it.endTime }) {
            val part = File(cacheDir, "part_${partFiles.size}.mp4")
            // Hourly storage segments overlap the requested range. The device
            // ignores time bounds in downloads (streams from the window start
            // to the segment's end), so the requested window is applied on the
            // remux side, and the transfer is bounded by the segment's
            // FileLength-scaled budget. Duplicate query entries (same times,
            // different stream tags) are deduped above.
            val dlBegin = maxOf(clip.beginTime, rangeBegin)
            val dlEnd = minOf(clip.endTime, rangeEnd)
            exporter.exportToMp4(
                fileName = clip.fileName,
                fileBegin = clip.beginTime,
                fileEnd = clip.endTime,
                outFile = part,
                onProgress = { bytes -> onProgress(totalBytes + bytes) },
                trimBegin = dlBegin,
                trimEnd = dlEnd,
                fileSizeKb = RecordedClipExporter.parseFileLengthKb(clip.sizeText),
            )
            totalBytes += part.length()
            onProgress(totalBytes)
            partFiles += part
        }
        if (partFiles.size == 1) return partFiles.first()
        val concat = File(cacheDir, "range_${System.currentTimeMillis()}.mp4")
        concatMp4Files(partFiles, concat)
        partFiles.forEach { runCatching { it.delete() } }
        return concat
    }

    private fun concatMp4Files(inputs: List<File>, output: File) {
        // Simple append: since all clips share codec config, we re-mux all samples
        // with adjusted timestamps. This works because all clips are from the same
        // camera with identical codec settings.
        val reader = android.media.MediaExtractor()
        val muxer = android.media.MediaMuxer(output.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            // Use the first file to set up tracks
            reader.setDataSource(inputs.first().absolutePath)
            val trackMap = IntArray(reader.trackCount)
            for (i in 0 until reader.trackCount) {
                trackMap[i] = muxer.addTrack(reader.getTrackFormat(i))
            }
            muxer.start()
            reader.release()

            var timeOffsetUs = 0L
            val buf = java.nio.ByteBuffer.allocate(2 * 1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()

            for (file in inputs) {
                val ext = android.media.MediaExtractor()
                ext.setDataSource(file.absolutePath)
                var maxPtsUs = 0L
                for (t in 0 until ext.trackCount) {
                    ext.selectTrack(t)
                }
                while (true) {
                    val size = ext.readSampleData(buf, 0)
                    if (size < 0) break
                    val trackIdx = ext.sampleTrackIndex
                    val pts = ext.sampleTime + timeOffsetUs
                    if (pts > maxPtsUs) maxPtsUs = pts
                    info.set(0, size, pts, extractorSampleFlagsToCodecFlags(ext.sampleFlags))
                    muxer.writeSampleData(trackMap[trackIdx], buf, info)
                    ext.advance()
                }
                ext.release()
                timeOffsetUs = maxPtsUs + 33_333 // ~1 frame gap
            }
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
        }
    }

    /**
     * MediaExtractor sample flags and MediaCodec buffer flags are different namespaces
     * (e.g. SAMPLE_FLAG_PARTIAL_FRAME=4 vs BUFFER_FLAG_END_OF_STREAM=4).
     */
    private fun extractorSampleFlagsToCodecFlags(sampleFlags: Int): Int {
        var codecFlags = 0
        if (sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            codecFlags = codecFlags or android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if (sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
            codecFlags = codecFlags or android.media.MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return codecFlags
    }

    /**
     * Downloads [clip] off the SD card into the device Movies collection.
     * Does not open the player — use [playClip] for that.
     */
    fun downloadClip(clip: RecordedFile) {
        if (clip.isDownloaded) {
            _state.value = _state.value.copy(statusMessage = "Already saved on this device")
            return
        }
        if (clip.fileName.isBlank()) return
        val cameraId = camera?.id ?: return
        if (_state.value.playBuffering) {
            _state.value = _state.value.copy(errorMessage = "Stop playback first, then download.")
            return
        }
        thumbPrefetchJob?.cancel()
        streamPlayJob?.cancel()
        viewModelScope.launch {
            _state.value = _state.value.copy(
                downloadingClip = clip.fileName, downloadProgressBytes = 0,
                errorMessage = null, statusMessage = null, savedVideoUri = null, savedVideoLabel = null,
            )
            val ready = ensurePlaybackSession()
            if (ready == null) {
                _state.value = _state.value.copy(
                    downloadingClip = null,
                    errorMessage = "Couldn't reach the camera — check Wi‑Fi and tap Reconnect, then try again.",
                )
                return@launch
            }
            runCatching {
                withContext(Dispatchers.IO) {
                    sdDownloadMutex.withLock {
                        val app = getApplication<Application>()
                        val exporter = RecordedClipExporter(ready.transport, ready.channel, ready.sessionId)
                        val temp = File(app.cacheDir, "recording_${System.currentTimeMillis()}.mp4")
                        exporter.exportToMp4(
                            fileName = clip.fileName,
                            fileBegin = clip.beginTime,
                            fileEnd = clip.endTime,
                            outFile = temp,
                            fileSizeKb = RecordedClipExporter.parseFileLengthKb(clip.sizeText),
                            onProgress = { bytes ->
                                _state.value = _state.value.copy(downloadProgressBytes = bytes)
                            },
                        )
                        val name = "icsee_${clip.beginTime.replace(Regex("[^0-9]"), "")}.mp4"
                        val saved = RecordedVideoStore.save(app, temp, name)
                        runCatching { temp.delete() }
                        if (saved is SavedVideo.Success) {
                            val thumb = recordingIndex.thumbFile(cameraId, clip.beginTime)
                            val ok = ClipThumbnailExtractor.extractToFile(app, saved.uri, thumb)
                            recordingIndex.put(
                                DownloadedClipRecord(
                                    cameraId = cameraId,
                                    fileName = clip.fileName,
                                    beginTime = clip.beginTime,
                                    uri = saved.uri,
                                    thumbPath = if (ok) thumb.absolutePath else null,
                                ),
                            )
                            Triple(saved, if (ok) thumb.absolutePath else null, saved.uri)
                        } else {
                            Triple(saved, null, null)
                        }
                    }
                }
            }.onSuccess { (saved, thumbPath, uri) ->
                when (saved) {
                    is SavedVideo.Success -> {
                        val updated = _state.value.recordings?.map {
                            if (it.fileName == clip.fileName && it.beginTime == clip.beginTime) {
                                it.copy(localUri = uri, thumbPath = thumbPath ?: it.thumbPath)
                            } else it
                        }
                        _state.value = _state.value.copy(
                            recordings = updated,
                            savedVideoUri = saved.uri,
                            savedVideoLabel = saved.label,
                            statusMessage = "Saved to ${saved.label}" + if (RecordedClipExporter.dropsAudio(clip.beginTime, clip.endTime, RecordedClipExporter.parseFileLengthKb(clip.sizeText))) " (video only)" else "",
                        )
                    }
                    is SavedVideo.Failure -> _state.value = _state.value.copy(errorMessage = saved.reason)
                }
            }.onFailure {
                _state.value = _state.value.copy(errorMessage = it.message ?: "Download failed")
            }
            _state.value = _state.value.copy(downloadingClip = null)
            prefetchThumbsForDay(_state.value.selectedRecordingDay)
        }
    }

    fun clearSavedVideo() {
        _state.value = _state.value.copy(savedVideoUri = null, savedVideoLabel = null, statusMessage = null)
    }

    /**
     * Reads the camera's account list (`GetAllUser`, msg 1472) so we can see whether
     * the login we're using is the transient blank-password `admin` "factory test
     * account" versus a real per-device account (random name, memo "admin 's
     * account"). This is a diagnostic for the "the factory account idles out after
     * provisioning, which is why login dies after a while" theory -- see [DeviceAccount].
     */
    fun loadAccounts() {
        val manager = sessionManager ?: return
        val transport = manager.controlTransport ?: return
        val channel = manager.commandChannel ?: return
        val sid = (manager.state.value as? ConnectionState.Authenticated)?.sessionId ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(accountsQuerying = true, errorMessage = null)
            runCatching {
                val sidHex = "0x%08x".format(sid.toLong())
                val text = sendAndAwait(
                    transport, channel,
                    DvripMessageIds.USER_GET_ALL, DvripMessageIds.USER_GET_ALL_RESPONSE,
                    buildJsonObject { put("Name", "GetAllUser"); put("SessionID", sidHex) }.toString(),
                )
                _state.value = _state.value.copy(accounts = text?.let { parseAccounts(it) } ?: emptyList())
            }.onFailure { _state.value = _state.value.copy(errorMessage = it.message ?: "Account query failed", accounts = emptyList()) }
            _state.value = _state.value.copy(accountsQuerying = false)
        }
    }

    private fun parseAccounts(responseText: String): List<DeviceAccount> = parseDeviceAccounts(responseText)

    suspend fun getConfigMetadata(configName: String) = configChannel?.getCachedMetadata(configName)

    override fun onCleared() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
        cancelFocusWork()
        releaseSession()
    }
}
