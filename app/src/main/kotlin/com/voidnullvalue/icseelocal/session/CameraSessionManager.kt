package com.voidnullvalue.icseelocal.session

import com.voidnullvalue.icseelocal.diagnostics.BoundedHistory
import com.voidnullvalue.icseelocal.diagnostics.CommandHistoryEntry
import com.voidnullvalue.icseelocal.dvrip.DvripTransport
import com.voidnullvalue.icseelocal.model.ConnectionState
import com.voidnullvalue.icseelocal.model.ConnectionStateMachine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns the connection lifecycle for one camera: state machine transitions and keepalive. Single
 * owner per camera connection -- create one instance per active camera, not shared.
 *
 * **No automatic reconnect.** The session is established once (when a screen that needs it comes
 * into view) and, if the link drops, transitions to Failed and stays there until the user
 * explicitly reconnects. Auto-reconnect was removed deliberately: each reconnect is a real DVRIP
 * login, remote access (e.g. over a VPN) is not a working scenario for this app anyway, and an
 * unattended reconnect loop firing logins at an unreachable/flaky camera is exactly what tripped
 * its Ret:205 login-rate lockout. Live video (RTSP) is independent of this control session and
 * keeps playing across any drop, so there is little cost to waiting for a deliberate reconnect.
 *
 * Login is live-verified end-to-end against the target camera (see [DvripLoginNegotiator] /
 * PROTOCOL_NOTES.md "Login -- LIVE AUTHENTICATION CONFIRMED"): Disconnected -> Connecting ->
 * NegotiatingCrypto -> Authenticating -> Authenticated, with real keepalive/PTZ/OPTalk commands
 * subsequently accepted by the camera in that state.
 */
class CameraSessionManager(
    private val host: String,
    private val port: Int,
    private val loginNegotiator: LoginNegotiator = DvripLoginNegotiator(),
    // Shared, per-camera login budget. Defaults to a private one for standalone use
    // (tests, a manager built directly), but CameraSessionRegistry injects a single
    // instance shared across every manager it builds for the same camera so the
    // Ret:205 rate ceiling survives this manager being torn down and rebuilt.
    private val loginRateLimiter: LoginRateLimiter = LoginRateLimiter(),
) {
    private val lifecycleLock = Any()
    private val attemptMutex = Mutex()
    private var connectionGeneration = 0L
    private val ownerJob = SupervisorJob()
    private val scope = CoroutineScope(ownerJob + Dispatchers.IO)

    /**
     * One monotonic sequence counter for the whole session, shared with every connection that
     * reuses this session (video/talk). DVRIP correlates a media/talk claim to the session by a
     * sequence that continues the session's own progression; a secondary connection using its own
     * counter from 0 gets Ret:100 but no stream. See [DvripTransport]'s `sequence`.
     */
    val sessionSequence = java.util.concurrent.atomic.AtomicLong(0)

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val history = BoundedHistory()
    val commandHistory
        get() = history.snapshot()

    var recordingCommands: com.voidnullvalue.icseelocal.recordings.RecordingCommandBroker? = null
        private set

    private var authenticatedSession: AuthenticatedSession? = null
    private var transport: DvripTransport? = null
    private var keepalive: KeepaliveTask? = null
    private var connectJob: Job? = null

    /**
     * Read-only access to the control connection's transport for diagnostics (byte counters, last
     * message id, etc).
     */
    val controlTransport: DvripTransport?
        get() = transport

    /**
     * The authenticated control connection's command channel -- null until
     * [ConnectionState.Authenticated]. PTZ (and any other control-channel command) reuses this
     * rather than opening a new connection.
     */
    var commandChannel: DvripCommandChannel? = null
        private set

    /** A fresh owned media socket reuses authentication and the session sequence. No login. */
    fun recordingConnection(): com.voidnullvalue.icseelocal.recordings.RecordingConnection =
        synchronized(lifecycleLock) {
            val session = checkNotNull(authenticatedSession) { "Camera session not ready" }
            check(
                transport === session.transport &&
                    session.transport.isConnected &&
                    (state.value is ConnectionState.Authenticated ||
                        state.value is ConnectionState.Streaming)
            ) {
                "Camera disconnected"
            }
            val media =
                DvripTransport(
                    host,
                    port,
                    sequence = sessionSequence,
                    incomingBufferFrames = 2,
                    maxPayloadBytes = 256 * 1024,
                )
            com.voidnullvalue.icseelocal.recordings.RecordingConnection(
                media,
                DvripCommandChannel(media, session.sessionId, session.crypto),
                session.sessionId,
            )
        }

    private fun ensureCurrent(token: Long) {
        if (token != connectionGeneration) throw CancellationException("Obsolete camera connection")
    }

    private fun transition(to: ConnectionState, token: Long) =
        synchronized(lifecycleLock) {
            ensureCurrent(token)
            val from = _state.value
            check(ConnectionStateMachine.canTransition(from, to)) {
                "illegal state transition ${from.label} -> ${to.label}"
            }
            _state.value = to
        }

    /** Manual connect / manual reconnect entry point (also used by the UI's reconnect button). */
    fun connect(credentials: CameraCredentials) =
        synchronized(lifecycleLock) {
            disconnect()
            val token = connectionGeneration
            connectJob =
                scope.launch(start = CoroutineStart.LAZY) {
                    attemptMutex.withLock {
                        currentCoroutineContext().ensureActive()
                        attemptConnect(credentials, token)
                    }
                }
            connectJob!!.start()
            Unit
        }

    fun disconnect() =
        synchronized(lifecycleLock) {
            connectionGeneration++
            connectJob?.cancel()
            keepalive?.stop()
            transport?.close()
            transport = null
            authenticatedSession = null
            commandChannel = null
            recordingCommands = null
            if (ConnectionStateMachine.canTransition(_state.value, ConnectionState.Disconnected)) {
                _state.value = ConnectionState.Disconnected
            }
        }

    private suspend fun attemptConnect(credentials: CameraCredentials, token: Long) {
        fun move(to: ConnectionState) = transition(to, token)
        move(ConnectionState.Connecting)
        if (!loginRateLimiter.tryAcquire()) {
            move(
                ConnectionState.Failed(
                    "Paused to protect the camera: too many or too-frequent logins (usually a flaky " +
                        "connection). Rapid repeated logins trip this camera's own Ret:205 lockout, so the " +
                        "app backs off rather than keep hammering it -- wait a minute, then tap Reconnect."
                )
            )
            return
        }
        // Each attemptConnect establishes a *new* DVRIP session (new login, new
        // SessionID from the camera). Its sequence must therefore start at 0 --
        // the value the very first login is live-confirmed to be accepted at
        // (Ret:100). sessionSequence is shared with (and continued by) the
        // video/talk connections, so it climbs for the whole life of this
        // manager as keepalives and commands consume it; if we DIDN'T reset it
        // here, a reconnect after some uptime would send its login frame with a
        // large, stale sequence continuing the dead session's counter, and the
        // camera rejects a session-0 login that doesn't begin at 0 with Ret:203.
        // That is exactly the "works right after provisioning, then goes Ret:203
        // x minutes later" symptom -- the longer the session ran (more keepalives
        // = higher counter) before the reconnect, the more wrong the login's
        // sequence. Reset to 0 so every reconnect's login matches the confirmed
        // first-login frame; video/talk (rebuilt on Authenticated) then continue
        // from wherever the counter has advanced to by then.
        sessionSequence.set(0)
        val t = DvripTransport(host, port, sequence = sessionSequence)
        try {
            t.connect()
            currentCoroutineContext().ensureActive()
            synchronized(lifecycleLock) {
                ensureCurrent(token)
                transport = t
                move(ConnectionState.NegotiatingCrypto)
            }
            // negotiate() performs both crypto negotiation and credential submission in one
            // call today (see DvripLoginNegotiator); there is no intermediate progress signal
            // to distinguish the two phases yet, so Authenticating covers the whole call.
            move(ConnectionState.Authenticating)
            val session = loginNegotiator.negotiate(t, credentials)
            currentCoroutineContext().ensureActive()
            synchronized(lifecycleLock) {
                ensureCurrent(token)
                authenticatedSession = session
                val channel = DvripCommandChannel(t, session.sessionId, session.crypto)
                commandChannel = channel
                recordingCommands =
                    com.voidnullvalue.icseelocal.recordings.RecordingCommandBroker(
                        t,
                        channel,
                        session.sessionId,
                        scope,
                    )
                keepalive =
                    KeepaliveTask(
                            channel = channel,
                            aliveIntervalSeconds = session.aliveIntervalSeconds,
                            sessionIdHex = "0x%08X".format(session.sessionId.toLong()),
                            // A dropped keepalive means the link is gone. Do NOT relogin -- tear
                            // down and report it, and let the user reconnect on purpose. See the
                            // class doc on why auto-reconnect was removed.
                            onFailure = {
                                onConnectionLost("keepalive failed: ${it.message}", token, t)
                            },
                        )
                        .also { it.start(scope) }
                // Authenticated is an externally-observable StateFlow value. Publish
                // it only after the resources its contract promises are initialized;
                // collectors otherwise race this coroutine and can observe null
                // controlTransport/commandChannel values.
                move(ConnectionState.Authenticated(session.sessionId, session.aliveIntervalSeconds))
            }
        } catch (e: CancellationException) {
            t.close()
            throw e
        } catch (e: Exception) {
            t.close()
            currentCoroutineContext().ensureActive()
            synchronized(lifecycleLock) {
                ensureCurrent(token)
                transport = null
                authenticatedSession = null
                commandChannel = null
                recordingCommands = null
                history.add(
                    CommandHistoryEntry(
                        System.currentTimeMillis(),
                        CommandHistoryEntry.Direction.RECEIVED,
                        0,
                        "connect failed: ${e.message}",
                    )
                )
                val authRejection = e as? LoginNegotiationBlockedException
                if (authRejection?.isAuthRejection == true) {
                    move(ConnectionState.Failed(authFailureReason(authRejection)))
                } else {
                    move(ConnectionState.Failed(e.message ?: e.toString()))
                }
            }
        }
    }

    /** A live session's link dropped. Tear it down and surface it; never auto-relogin. */
    private fun onConnectionLost(reason: String, token: Long, expectedTransport: DvripTransport) =
        synchronized(lifecycleLock) {
            if (token != connectionGeneration || transport !== expectedTransport)
                return@synchronized
            keepalive?.stop()
            transport?.close()
            transport = null
            authenticatedSession = null
            commandChannel = null
            recordingCommands = null
            val failed =
                ConnectionState.Failed(
                    "Connection to the camera was lost ($reason). Tap Reconnect."
                )
            if (ConnectionStateMachine.canTransition(_state.value, failed)) {
                _state.value = failed
            }
        }

    private fun authFailureReason(e: LoginNegotiationBlockedException): String =
        if (e.isAccountLocked) {
            "Login temporarily locked by the camera after repeated attempts (Ret:205). " +
                "Wait a few minutes (or power-cycle the camera) before trying again, then " +
                "reconnect once with the correct credentials."
        } else {
            "Login rejected by the camera (Ret:${e.ret}). Check the username and password."
        }

    /** Releases everything; this manager instance must not be reused after calling shutdown(). */
    fun shutdown() {
        disconnect()
        ownerJob.cancel()
    }
}
