package tech.mmarca.openlink.client

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import tech.mmarca.openlink.IOpenLinkHost
import tech.mmarca.openlink.IOpenLinkListener
import tech.mmarca.openlink.OpenLink
import tech.mmarca.openlink.OpenLinkDataWritten
import tech.mmarca.openlink.OpenLinkDevice
import tech.mmarca.openlink.OpenLinkEcgRecording
import tech.mmarca.openlink.OpenLinkElevationTile
import tech.mmarca.openlink.OpenLinkElevationTiles
import tech.mmarca.openlink.OpenLinkHello
import tech.mmarca.openlink.OpenLinkLiveBatch
import tech.mmarca.openlink.OpenLinkLiveSubscription
import tech.mmarca.openlink.OpenLinkProfile
import tech.mmarca.openlink.OpenLinkRecordingMode
import tech.mmarca.openlink.OpenLinkLiveMetrics
import tech.mmarca.openlink.OpenLinkRecordingFeature
import tech.mmarca.openlink.OpenLinkRecordingPhase
import tech.mmarca.openlink.OpenLinkRecordingProgress
import tech.mmarca.openlink.OpenLinkRecordingRequest
import tech.mmarca.openlink.OpenLinkRecordingState
import tech.mmarca.openlink.OpenLinkRunDynamics
import tech.mmarca.openlink.OpenLinkSettings
import tech.mmarca.openlink.OpenLinkSigners
import tech.mmarca.openlink.OpenLinkState

/**
 * Whether a client may bind a host signed by [signers]: under one of the keys the app ships
 * as its first-party host's ([known]), or under the key the user approved ([approved]). A key
 * rotated from either counts, since the platform proves the lineage.
 */
fun hostTrusted(signers: OpenLinkSigners, known: Set<String>, approved: String?): Boolean =
    signers.carriesAny(known) || (approved != null && signers.carries(approved))

/** Where the client stands with its host. */
sealed interface OpenLinkStatus {
    /** The client is not started, or was stopped. */
    data object Stopped : OpenLinkStatus

    /** The host app is not installed, or exports no OpenLink service. */
    data object HostMissing : OpenLinkStatus

    /**
     * The host is installed but Android refused the binding: an older host that guards its
     * service with a permission this app was not granted (installed before the host).
     */
    data object Unreachable : OpenLinkStatus

    /**
     * The host is installed, but under a key this app does not know and the user has not
     * approved: [signerSha256] is its current signing certificate. Nothing is bound and
     * nothing is sent. The app shows the user what it found and, on a yes, calls
     * `OpenLinkClient.trustHost(signerSha256)`. Empty if the key could not be read: there is
     * then nothing to approve, and the host stays unbound.
     */
    data class HostUntrusted(val signerSha256: String) : OpenLinkStatus

    /** Binding, or the host went away and a rebind is pending. */
    data object Connecting : OpenLinkStatus

    /** Bound; [state] is what the host decided about this client. */
    data class Connected(val state: OpenLinkState) : OpenLinkStatus
}

/**
 * The client's state machine, with the binding left outside: [OpenLinkClient] binds and
 * hands over the host's interface; this keeps what the app asked for (the profile to push,
 * the recording sessions and live subscriptions it holds) and replays it on every
 * (re)connection and trust change. Every call into the host may throw; a throw means the
 * host is gone, and the binding side reconnects.
 *
 * Not thread-safe by itself: [OpenLinkClient] calls it from one serial dispatcher.
 */
/** The live figures of one recorded workout, as the client hands them to the app. */
data class OpenLinkSessionMetrics(val sessionId: String, val metrics: OpenLinkLiveMetrics)

class OpenLinkClientCore(
    private val requestedCapabilities: Set<String>,
    private val appVersion: String,
    private val clock: () -> Long = System::currentTimeMillis,
    /** A line for the log: counts and names of capabilities, never a value. */
    private val log: (String) -> Unit = {},
) {
    private val _status = MutableStateFlow<OpenLinkStatus>(OpenLinkStatus.Stopped)
    val status: StateFlow<OpenLinkStatus> = _status.asStateFlow()

    private val _devices = MutableStateFlow<List<OpenLinkDevice>>(emptyList())
    val devices: StateFlow<List<OpenLinkDevice>> = _devices.asStateFlow()

    private val _hostProfile = MutableStateFlow<OpenLinkProfile?>(null)
    val hostProfile: StateFlow<OpenLinkProfile?> = _hostProfile.asStateFlow()

    private val _hostSettings = MutableStateFlow(OpenLinkSettings.EMPTY)

    /**
     * The host's settings (version 3, capability settings), checked: only keys OpenLink knows,
     * with values that fit them. Empty without the capability or on an older host.
     */
    val hostSettings: StateFlow<OpenLinkSettings> = _hostSettings.asStateFlow()

    private val _hostElevationTiles = MutableStateFlow<List<OpenLinkElevationTile>?>(null)

    /**
     * The elevation tiles the host holds, as it last said (version 4, capability elevation).
     * Null until it has said: without the capability, on an older host, or before its answer.
     */
    val hostElevationTiles: StateFlow<List<OpenLinkElevationTile>?> = _hostElevationTiles.asStateFlow()

    private val _recordingStates = MutableSharedFlow<OpenLinkRecordingState>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /**
     * The states of the app's recording sessions, as the host reports them, and the failures the
     * library reports itself (a recorded workout a version 1 host cannot take). No replay: an app
     * collects it for as long as it holds a session.
     */
    val recordingStates: SharedFlow<OpenLinkRecordingState> = _recordingStates.asSharedFlow()

    /** The live figures of the app's recorded workouts (version 7), newest kept; never logged. */
    private val _recordingMetrics = MutableSharedFlow<OpenLinkSessionMetrics>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val recordingMetrics: SharedFlow<OpenLinkSessionMetrics> = _recordingMetrics.asSharedFlow()

    private val _liveBatches = MutableSharedFlow<OpenLinkLiveBatch>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val liveBatches: SharedFlow<OpenLinkLiveBatch> = _liveBatches.asSharedFlow()

    private val _dataWritten = MutableSharedFlow<OpenLinkDataWritten>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The host wrote new data to Health Connect: read it again for these types and times. */
    val dataWritten: SharedFlow<OpenLinkDataWritten> = _dataWritten.asSharedFlow()

    private val _profileExchangedAtMillis = MutableStateFlow(0L)

    /** When a body profile last went to the host or came from it on this run; 0 if not yet. */
    val profileExchangedAtMillis: StateFlow<Long> = _profileExchangedAtMillis.asStateFlow()

    private var host: IOpenLinkHost? = null
    private var pendingProfile: OpenLinkProfile? = null

    /** Settings the app changed that the host has not taken yet; the newer per key wins. */
    private var pendingSettings = OpenLinkSettings.EMPTY

    /** The elevation tiles the app shares. Null: it never said, so the host is told nothing. */
    private var sharedTiles: List<OpenLinkElevationTile>? = null
    private var openTile: (OpenLinkElevationTile) -> ParcelFileDescriptor? = { null }

    /** The tiles offered to the host on this connection: one it did not keep is not offered again. */
    private val offeredTiles = mutableSetOf<OpenLinkElevationTile>()

    /** Where a recording session stands with the host. */
    private enum class Phase {
        /** No host has been sent it (the capability is pending, or not connected). */
        WAITING,

        /** A host has been sent the start. */
        SENT,

        /**
         * The app stopped a recorded workout a host had; its end, with the summary, is still to
         * come. The stop is sent on every connection until the end comes: a host that has it
         * already ignores it, and one whose workout ended meanwhile answers with that end.
         */
        STOPPING,
    }

    private class Recording(
        val request: OpenLinkRecordingRequest,
        var phase: Phase = Phase.WAITING,
        /**
         * The last pause or resume the app asked for (true: paused), with its time, sent again
         * after a reconnect: the host keeps a recorded workout's state through the gap.
         */
        var wish: Pair<Boolean, Long>? = null,
    ) {
        val records get() = request.mode == OpenLinkRecordingMode.RECORD
    }

    /** The app's recording sessions, by session id. A stream session is dropped when it is stopped. */
    private val recordings = linkedMapOf<String, Recording>()

    /** Recorded workouts the host ended lately, whose fuller end (a later summary) still counts. */
    private val ended = linkedSetOf<String>()
    private val subscriptions = linkedMapOf<String, OpenLinkLiveSubscription>()

    /** What [listener] (the binder side's stub) forwards here. */
    val events: Events = Events()

    fun onStarting() {
        val now = _status.value
        if (now == OpenLinkStatus.Stopped || now == OpenLinkStatus.HostMissing || now == OpenLinkStatus.Unreachable || now is OpenLinkStatus.HostUntrusted) {
            _status.value = OpenLinkStatus.Connecting
        }
    }

    /** Binding failed: [installed] says whether the host app is there and refused, or absent. */
    fun onHostMissing(installed: Boolean = false) {
        host = null
        _status.value = if (installed) OpenLinkStatus.Unreachable else OpenLinkStatus.HostMissing
        _devices.value = emptyList()
        _hostSettings.value = OpenLinkSettings.EMPTY
        _hostElevationTiles.value = null
    }

    /** The host package is there, but its key is neither known nor approved: stay away from it. */
    fun onHostUntrusted(signerSha256: String) {
        // A host bound until now (its approval was taken back) is told, as on a stop.
        runCatching { host?.setListener(null) }
        host = null
        _status.value = OpenLinkStatus.HostUntrusted(signerSha256)
        _devices.value = emptyList()
        _hostProfile.value = null
        _hostSettings.value = OpenLinkSettings.EMPTY
        _hostElevationTiles.value = null
    }

    fun onStopped() {
        // Tell the host first, so it shows this app as gone now, not when the service unbinds.
        runCatching { host?.setListener(null) }
        host = null
        _status.value = OpenLinkStatus.Stopped
        _devices.value = emptyList()
        _hostSettings.value = OpenLinkSettings.EMPTY
        _hostElevationTiles.value = null
    }

    /** The binding broke; keep the wishes for the next connection. */
    fun onDisconnected() {
        host = null
        if (_status.value != OpenLinkStatus.Stopped) _status.value = OpenLinkStatus.Connecting
    }

    /** Bound: say hello, register [listener], and catch up. Throws if the host died meanwhile. */
    fun onConnected(host: IOpenLinkHost, listener: IOpenLinkListener) {
        this.host = host
        val state = host.hello(OpenLinkHello(OpenLink.PROTOCOL_VERSION, appVersion, requestedCapabilities))
        host.setListener(listener)
        applyState(state)
    }

    // --- what the app asks for

    /** Pushes [profile] now if allowed, else when the host next allows it. The latest wins. */
    fun setProfile(profile: OpenLinkProfile) {
        pendingProfile = profile
        flushProfile()
    }

    /**
     * Sends the settings the app changed now if allowed, else when the host next allows it
     * (version 3, capability settings). Send only what changed, each with the time the user
     * changed it; keys OpenLink does not know and values that do not fit are dropped here.
     */
    fun setSettings(settings: OpenLinkSettings) {
        // The app's later call wins a tie: it is the user's last choice.
        pendingSettings = settings.checked().merge(pendingSettings)
        flushSettings()
    }

    /**
     * Shares the app's elevation tiles with the host (version 4, capability elevation): [tiles]
     * is every tile the app holds, without descriptors, and replaces what it said before; empty
     * means it holds none, and the host drops the ones it kept. The host is told now if allowed,
     * else when it next allows it, and again on every connection.
     *
     * The host answers with the tiles it holds, and the ones it lacks are handed over a few at
     * a time: [open] opens one for reading (null if it is gone) and is called from the client's
     * own thread; the library closes what it opened once the call is made.
     */
    fun setElevationTiles(tiles: List<OpenLinkElevationTile>, open: (OpenLinkElevationTile) -> ParcelFileDescriptor?) {
        val named = OpenLinkElevationTiles(tiles).withoutDescriptors()
        val valid = named.valid()
        val dropped = named.tiles.size - valid.tiles.size
        if (dropped > 0) log("dropped $dropped elevation tiles")
        sharedTiles = valid.tiles
        openTile = open
        sendElevationTiles(always = true)
    }

    /**
     * The runs' dynamics the host holds that started after [sinceMillis], oldest first, read page
     * by page until an empty one; empty without the grant or a host. A throw means the host is gone.
     */
    fun runDynamics(sinceMillis: Long): List<OpenLinkRunDynamics> {
        if (!granted(OpenLink.CAPABILITY_DYNAMICS)) return emptyList()
        val host = host ?: return emptyList()
        val runs = mutableListOf<OpenLinkRunDynamics>()
        var since = sinceMillis
        while (true) {
            // Each page moves the time forward, so a host that answers the same runs again ends the reading.
            val page = host.getRunDynamics(since).orEmpty().filter { it.workoutStartMillis > since }
            if (page.isEmpty()) return runs
            runs += page
            since = page.maxOf { it.workoutStartMillis }
        }
    }

    /**
     * The ECGs the host holds that started after [sinceMillis] (version 5), oldest first, read page
     * by page until an empty one; empty without the grant or a host. A throw means the host is gone.
     */
    fun ecgRecordings(sinceMillis: Long): List<OpenLinkEcgRecording> {
        if (!granted(OpenLink.CAPABILITY_ECG)) return emptyList()
        val host = host ?: return emptyList()
        val recordings = mutableListOf<OpenLinkEcgRecording>()
        var since = sinceMillis
        while (true) {
            // Each page moves the time forward, so a host that answers the same recordings again ends the reading.
            val page = host.getEcgRecordings(since).orEmpty().filter { it.startMillis > since }
            if (page.isEmpty()) return recordings
            recordings += page
            since = page.maxOf { it.startMillis }
        }
    }

    fun requestSync(deviceId: String) {
        if (granted(OpenLink.CAPABILITY_DEVICES)) host?.requestSync(deviceId)
    }

    fun startRecording(request: OpenLinkRecordingRequest) {
        val held = recordings[request.sessionId]
        if (held != null && (held.request.mode != request.mode || held.phase == Phase.STOPPING)) {
            // The id is taken by another of the app's sessions, which stays: as the host would
            // answer, without forgetting the one held.
            _recordingStates.tryEmit(
                OpenLinkRecordingState(request.sessionId, request.deviceId.orEmpty(), OpenLinkRecordingPhase.FAILED, OpenLinkRecordingState.REASON_BUSY, clock()),
            )
            return
        }
        // A repeat replaces the request and is sent again: the host answers where it stands.
        val recording = Recording(request, phase = held?.phase ?: Phase.WAITING, wish = held?.wish)
        recordings[request.sessionId] = recording
        val host = host
        if (host != null && granted(OpenLink.CAPABILITY_RECORDING)) begin(host, recording)
    }

    fun stopRecording(sessionId: String) {
        val recording = recordings[sessionId] ?: return
        if (recording.phase == Phase.STOPPING) return
        recording.wish = null
        if (recording.records && recording.phase == Phase.SENT) {
            // Its end comes after the stop, with the workout's summary. Kept until then: a throw
            // (the host died) leaves the stop for the reconnect.
            recording.phase = Phase.STOPPING
            if (granted(OpenLink.CAPABILITY_RECORDING)) host?.stopRecording(sessionId)
            return
        }
        recordings.remove(sessionId)
        if (recording.records) {
            // No host has it (the capability is still pending): no workout ran, and no end would
            // come. It ends here.
            _recordingStates.tryEmit(
                OpenLinkRecordingState(sessionId, recording.request.deviceId.orEmpty(), OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_STOPPED_BY_CLIENT, clock()),
            )
        } else if (granted(OpenLink.CAPABILITY_RECORDING)) {
            host?.stopRecording(sessionId)
        }
    }

    /**
     * Pauses a recorded workout this app started (version 2). A repeat asks again; the host
     * ignores it. A stream session has no pause.
     */
    fun pauseRecording(sessionId: String, atMillis: Long = clock()) = control(sessionId, pause = true, atMillis)

    fun resumeRecording(sessionId: String, atMillis: Long = clock()) = control(sessionId, pause = false, atMillis)

    /**
     * A lap of the recorded workout [sessionId] (version 7), or the next step of its plan. Sent
     * only when the host speaks version 7 and the workout's device offers
     * [OpenLinkRecordingFeature.LAP]; false when it was not sent. Not kept for a reconnect: a
     * lap is a moment.
     */
    fun lapRecording(sessionId: String): Boolean {
        val recording = recordings[sessionId]?.takeIf { it.records && it.phase == Phase.SENT } ?: return false
        if (!granted(OpenLink.CAPABILITY_RECORDING) || (state()?.protocolVersion ?: 1) < 7) return false
        val deviceId = recording.request.deviceId
        val offered = _devices.value.any { (deviceId == null || it.id == deviceId) && OpenLinkRecordingFeature.LAP in it.recordingFeatures }
        if (!offered) return false
        val host = host ?: return false
        host.lapRecording(sessionId)
        return true
    }

    fun subscribeLive(subscription: OpenLinkLiveSubscription) {
        subscriptions[subscription.sessionId] = subscription
        if (granted(OpenLink.CAPABILITY_LIVE)) host?.subscribeLive(subscription)
    }

    fun unsubscribeLive(sessionId: String) {
        if (subscriptions.remove(sessionId) == null) return
        if (granted(OpenLink.CAPABILITY_LIVE)) host?.unsubscribeLive(sessionId)
    }

    /** The sessions and subscriptions the app holds, for its own bookkeeping and tests. */
    fun activeRecordings(): Set<String> = recordings.filterValues { it.phase != Phase.STOPPING }.keys

    fun activeSubscriptions(): Set<String> = subscriptions.keys.toSet()

    // --- internals

    private fun state(): OpenLinkState? = (_status.value as? OpenLinkStatus.Connected)?.state

    private fun granted(capability: String): Boolean = state()?.has(capability) == true

    /**
     * Where one of the app's `STREAM` recordings stands (version 6), for the host to show on its
     * wearable: sent to a host that negotiated version 6 and grants recording, for a session the
     * app started and has not stopped; dropped otherwise, and never kept, since the next one comes
     * a second later. Returns whether it went.
     */
    fun setRecordingProgress(progress: OpenLinkRecordingProgress): Boolean {
        recordings[progress.sessionId]?.takeIf { !it.records && it.phase != Phase.STOPPING } ?: return false
        if (!granted(OpenLink.CAPABILITY_RECORDING) || (state()?.protocolVersion ?: 1) < OpenLink.PROGRESS_VERSION) return false
        val host = host ?: return false
        host.setRecordingProgress(progress.valid())
        return true
    }

    private fun control(sessionId: String, pause: Boolean, atMillis: Long) {
        val recording = recordings[sessionId]?.takeIf { it.records && it.phase != Phase.STOPPING } ?: return
        recording.wish = pause to atMillis
        if (recording.phase != Phase.SENT || !granted(OpenLink.CAPABILITY_RECORDING)) return
        if (pause) host?.pauseRecording(sessionId, atMillis) else host?.resumeRecording(sessionId, atMillis)
    }

    /** [valid], with a count in the log of what it dropped. */
    private fun OpenLinkSettings.checked(): OpenLinkSettings {
        val valid = valid(clock())
        val dropped = entries.size - valid.entries.size
        if (dropped > 0) log("dropped $dropped settings")
        return valid
    }

    private fun applyState(state: OpenLinkState) {
        val before = state()
        // The host repeats the state when the listener registers; nothing to catch up on then.
        if (state == before) return
        _status.value = OpenLinkStatus.Connected(state)
        val host = host ?: return
        if (state.has(OpenLink.CAPABILITY_DEVICES)) _devices.value = host.devices.orEmpty().real() else _devices.value = emptyList()
        if (state.has(OpenLink.CAPABILITY_PROFILE)) {
            _hostProfile.value = host.profile?.takeUnless { it.isEmpty }
            if (_hostProfile.value != null) _profileExchangedAtMillis.value = clock()
            flushProfile()
        } else {
            _hostProfile.value = null
        }
        // The host grants settings only to a pair that speaks version 3. The host's settings are read when
        // the grant is newly there; after that its publishes keep them current.
        if (state.has(OpenLink.CAPABILITY_SETTINGS)) {
            if (before?.has(OpenLink.CAPABILITY_SETTINGS) != true) _hostSettings.value = host.settings?.checked() ?: OpenLinkSettings.EMPTY
            flushSettings()
        } else {
            _hostSettings.value = OpenLinkSettings.EMPTY
        }
        // The host grants elevation only to a pair that speaks version 4. What the app shares is said
        // when the grant is newly there; the host's answer says which files it still lacks.
        if (state.has(OpenLink.CAPABILITY_ELEVATION)) {
            if (before?.has(OpenLink.CAPABILITY_ELEVATION) != true) {
                _hostElevationTiles.value = null
                offeredTiles.clear()
                sendElevationTiles(always = true)
            }
        } else {
            _hostElevationTiles.value = null
        }
        // Replay what the app holds whenever the capability is newly there: after a reconnect
        // (before is null) or a grant. The host ignores a session it already has.
        // Without the capability the host has ended every session of this app: no stop is owed,
        // and a recorded workout it had is over. Replaying its start on a later grant would begin
        // a new one. One that only waited for the grant is still to send.
        if (!state.has(OpenLink.CAPABILITY_RECORDING)) {
            // One the app stopped already, whose end it missed, ends here too.
            for ((sessionId, recording) in recordings.filterValues { it.records && it.phase != Phase.WAITING }) {
                recordings.remove(sessionId)
                remember(sessionId)
                _recordingStates.tryEmit(
                    OpenLinkRecordingState(sessionId, recording.request.deviceId.orEmpty(), OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_HOST_STOPPED, clock()),
                )
            }
        }
        if (state.has(OpenLink.CAPABILITY_RECORDING) && before?.has(OpenLink.CAPABILITY_RECORDING) != true) {
            // A copy: a request this host cannot take is dropped from the map as it is replayed.
            for ((sessionId, recording) in recordings.toList()) {
                // The stop again, whether or not it was delivered: its end may have come while
                // this client was away, and the host answers with it.
                if (recording.phase == Phase.STOPPING) host.stopRecording(sessionId) else begin(host, recording)
            }
        }
        if (state.has(OpenLink.CAPABILITY_LIVE) && before?.has(OpenLink.CAPABILITY_LIVE) != true) {
            subscriptions.values.forEach(host::subscribeLive)
        }
    }

    /**
     * Sends a start, then the pause or resume the app last asked for, with the time it asked:
     * the host ignores it if the workout changed since (on the watch). A host that negotiated version 1
     * would stream instead of record, so a [OpenLinkRecordingMode.RECORD] request it cannot take
     * fails here, reported like any other failure, instead of being sent.
     */
    private fun begin(host: IOpenLinkHost, recording: Recording) {
        val request = recording.request
        val version = state()?.protocolVersion ?: 1
        if (recording.records && version < 2) {
            recordings.remove(request.sessionId)
            _recordingStates.tryEmit(
                OpenLinkRecordingState(
                    request.sessionId,
                    request.deviceId.orEmpty(),
                    OpenLinkRecordingPhase.FAILED,
                    OpenLinkRecordingState.REASON_UNSUPPORTED,
                    clock(),
                ),
            )
            return
        }
        host.startRecording(request)
        recording.phase = Phase.SENT
        recording.wish?.let { (paused, at) ->
            if (paused) host.pauseRecording(request.sessionId, at) else host.resumeRecording(request.sessionId, at)
        }
    }

    private fun remember(sessionId: String) {
        ended.remove(sessionId)
        ended += sessionId
        if (ended.size > MAX_ENDED) ended.remove(ended.first())
    }

    private fun flushProfile() {
        val profile = pendingProfile ?: return
        if (!granted(OpenLink.CAPABILITY_PROFILE)) return
        host?.setProfile(profile) ?: return
        pendingProfile = null
        _profileExchangedAtMillis.value = clock()
    }

    private fun flushSettings() {
        if (pendingSettings.isEmpty || !granted(OpenLink.CAPABILITY_SETTINGS)) return
        host?.setSettings(pendingSettings) ?: return
        pendingSettings = OpenLinkSettings.EMPTY
    }

    /**
     * Tells the host every tile the app shares, with the files of up to
     * [OpenLinkElevationTiles.MAX_DESCRIPTORS] tiles the host lacks. Before the host has said
     * what it holds, no file goes: its answer comes first. With [always] false the call is made
     * only when there is a file to hand over, which is what ends the exchange.
     */
    private fun sendElevationTiles(always: Boolean) {
        val shared = sharedTiles ?: return
        if (!granted(OpenLink.CAPABILITY_ELEVATION)) return
        val host = host ?: return
        val held = _hostElevationTiles.value
        val lacking = if (held == null) {
            emptyList()
        } else {
            shared.filter { tile -> tile !in offeredTiles && held.none(tile::sameFileAs) }.take(OpenLinkElevationTiles.MAX_DESCRIPTORS)
        }
        if (!always && lacking.isEmpty()) return
        // Also one that does not open: asking again on this connection would not open it either.
        offeredTiles += lacking
        val opened = lacking.mapNotNull { tile -> runCatching { openTile(tile) }.getOrNull()?.let { tile to it } }.toMap()
        if (opened.size < lacking.size) log("${lacking.size - opened.size} elevation tiles did not open")
        val message = OpenLinkElevationTiles(shared.map { tile -> opened[tile]?.let { tile.copy(descriptor = it) } ?: tile })
        try {
            host.setElevationTiles(message)
        } finally {
            // The binder sent its own copy of each descriptor.
            message.closeDescriptors()
        }
    }

    private fun List<OpenLinkDevice>.real(): List<OpenLinkDevice> = filter { it.id.isNotEmpty() }

    /** The listener's callbacks, forwarded by the binder side's stub. */
    inner class Events {
        fun onStateChanged(state: OpenLinkState) {
            if (state() != null) applyState(state)
        }

        fun onProfileChanged(profile: OpenLinkProfile) {
            if (!granted(OpenLink.CAPABILITY_PROFILE)) return
            _hostProfile.value = profile.takeUnless { it.isEmpty }
            if (!profile.isEmpty) _profileExchangedAtMillis.value = clock()
        }

        fun onSettingsChanged(settings: OpenLinkSettings) {
            // All of the host's settings, as it holds them: they replace what came before.
            if (granted(OpenLink.CAPABILITY_SETTINGS)) _hostSettings.value = settings.checked()
        }

        fun onElevationTilesChanged(tiles: OpenLinkElevationTiles) {
            // A host sends no file; one that did is not left holding this app's descriptors.
            tiles.closeDescriptors()
            if (!granted(OpenLink.CAPABILITY_ELEVATION)) return
            // All the tiles the host holds: they replace what it said before, and say what to hand over next.
            _hostElevationTiles.value = tiles.withoutDescriptors().valid().tiles
            sendElevationTiles(always = false)
        }

        fun onDevicesChanged(devices: List<OpenLinkDevice>) {
            if (granted(OpenLink.CAPABILITY_DEVICES)) _devices.value = devices.real()
        }

        fun onRecordingStateChanged(state: OpenLinkRecordingState) {
            if (state() == null) return
            val over = state.phase.isOver
            val recording = recordings[state.sessionId]
            if (recording == null) {
                // A fuller end of one that already ended (its summary, two minutes on).
                if (over && state.sessionId in ended) _recordingStates.tryEmit(state)
                return
            }
            // A workout the wearable recorded is over once the host says so: replaying its start
            // after a reconnect would begin a new one. A stream session stays until the app stops
            // it, since its device may come back.
            if (recording.records) {
                if (over) {
                    recordings.remove(state.sessionId)
                    remember(state.sessionId)
                } else if (recording.phase == Phase.STOPPING) {
                    // Stopped: only its end is news to the app.
                    return
                } else if (state.phase == OpenLinkRecordingPhase.PAUSED || state.phase == OpenLinkRecordingPhase.RECORDING) {
                    // The host's word is newer than the app's last wish (a press on the watch), or
                    // the workout is as wished: nothing is left to send again.
                    val wish = recording.wish
                    if (wish != null && (state.atMillis >= wish.second || (state.phase == OpenLinkRecordingPhase.PAUSED) == wish.first)) {
                        recording.wish = null
                    }
                }
            }
            _recordingStates.tryEmit(state)
        }

        /** Figures of a recorded workout; dropped for a session the app does not hold or without the grant. */
        fun onRecordingMetrics(sessionId: String, metrics: OpenLinkLiveMetrics) {
            if (!granted(OpenLink.CAPABILITY_RECORDING)) return
            if (recordings[sessionId]?.records != true) return
            _recordingMetrics.tryEmit(OpenLinkSessionMetrics(sessionId, metrics.valid()))
        }

        fun onDataWritten(written: OpenLinkDataWritten) {
            if (granted(OpenLink.CAPABILITY_DEVICES)) _dataWritten.tryEmit(written)
        }

        fun onLiveSamples(batch: OpenLinkLiveBatch) {
            // Only from the host this client is connected to: one it left may still be calling.
            if (state() != null && batch.sessionId in subscriptions) _liveBatches.tryEmit(batch)
        }
    }

    private companion object {
        /** How many ended recorded workouts are remembered for a later, fuller end. */
        const val MAX_ENDED = 16
    }
}
