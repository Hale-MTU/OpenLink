package tech.mmarca.openlink.host

import android.app.PendingIntent
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.RemoteCallbackList
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import tech.mmarca.openlink.IOpenLinkHost
import tech.mmarca.openlink.IOpenLinkListener
import tech.mmarca.openlink.OpenLink
import tech.mmarca.openlink.OpenLinkDataWritten
import tech.mmarca.openlink.OpenLinkDevice
import tech.mmarca.openlink.OpenLinkEcgRecording
import tech.mmarca.openlink.OpenLinkElevationTiles
import tech.mmarca.openlink.OpenLinkHello
import tech.mmarca.openlink.OpenLinkLiveBatch
import tech.mmarca.openlink.OpenLinkLiveSubscription
import tech.mmarca.openlink.OpenLinkProfile
import tech.mmarca.openlink.OpenLinkRecordingMode
import tech.mmarca.openlink.OpenLinkRecordingPhase
import tech.mmarca.openlink.OpenLinkRecordingProgress
import tech.mmarca.openlink.OpenLinkRecordingRequest
import tech.mmarca.openlink.OpenLinkLiveMetrics
import tech.mmarca.openlink.OpenLinkRecordingState
import tech.mmarca.openlink.OpenLinkRunDynamics
import tech.mmarca.openlink.OpenLinkSettings
import tech.mmarca.openlink.OpenLinkState
import tech.mmarca.openlink.OpenLinkTrust

/**
 * The host's binder and its listeners. One per process: the app builds it once (a
 * singleton) and its OpenLinkHostService returns [binder]. The app publishes events here;
 * each goes only to the clients trusted with its capability, and a session's events only
 * to the client that owns the session.
 */
class OpenLinkHost(
    val core: OpenLinkHostCore,
    private val resolver: OpenLinkCallerResolver,
    private val capabilities: OpenLinkHostCapabilities,
    /** The host's consent screen for a pending client; null if the host has none. */
    private val consentIntent: (packageName: String) -> PendingIntent?,
    /**
     * Where recordings a wearable records itself are kept across a restart of the host's
     * process (it may be the trust store's own storage). Null: in memory only.
     */
    sessionStorage: OpenLinkTrustStorage? = null,
) {
    private val sessions = OpenLinkSessions(sessionStorage)

    /**
     * Held from a session decision to the word it sends, so what a client hears of a recording
     * (a reply to its start, a report from the host app, an end) comes in the order it was decided.
     */
    private val recordingLock = Any()

    private val stopTimer = Handler(Looper.getMainLooper())
    private val checkStops = Runnable { expireStops() }

    private val _connected = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The packages bound now with a listener: "in use". A client leaves it when it clears
     * its listener, dies, or the last binding to the service goes ([onAllUnbound]).
     */
    val connected: StateFlow<Set<String>> = _connected.asStateFlow()

    /** The recording sessions and live subscriptions clients hold now. */
    val activeSessions: StateFlow<List<OpenLinkActiveSession>> = sessions.active

    private val listeners = object : RemoteCallbackList<IOpenLinkListener>() {
        override fun onCallbackDied(callback: IOpenLinkListener, cookie: Any?) {
            // A client that crashed leaves nothing running on its behalf.
            (cookie as? OpenLinkCaller)?.let { left(it.packageName) }
        }
    }

    init {
        core.isConnected = { it in _connected.value }
        core.onTrustChanged = { packageName, _, after ->
            val kept = if (after?.trust == OpenLinkTrust.TRUSTED) after.capabilities else emptySet()
            endSessions(packageName, OpenLinkSessions.SESSION_CAPABILITIES - kept)
            broadcastTo(packageName) { listener, caller -> listener.onStateChanged(stateFor(caller)) }
        }
        // Stopped workouts kept through a restart wait for their end from here.
        scheduleStopCheck()
    }

    val binder: IOpenLinkHost.Stub = object : IOpenLinkHost.Stub() {
        override fun hello(hello: OpenLinkHello?): OpenLinkState {
            val caller = caller() ?: return OpenLinkState(trust = OpenLinkTrust.BLOCKED)
            val decision = core.hello(caller, hello ?: OpenLinkHello())
            return state(decision, caller.packageName)
        }

        override fun setListener(listener: IOpenLinkListener?) {
            val caller = caller() ?: return
            // A listener is for a client the host knows: one that said hello and is not blocked.
            // Clearing one is always allowed.
            if (listener != null && !core.mayListen(caller)) {
                Log.i(TAG, "refused a listener")
                return
            }
            // One listener per client app: a new one replaces the old.
            synchronized(listeners) {
                val count = listeners.registeredCallbackCount
                val stale = (0 until count).mapNotNull { i ->
                    val cookie = listeners.getRegisteredCallbackCookie(i) as? OpenLinkCaller
                    if (cookie?.packageName == caller.packageName) listeners.getRegisteredCallbackItem(i) else null
                }
                stale.forEach(listeners::unregister)
                if (listener != null) listeners.register(listener, caller)
            }
            if (listener != null) {
                _connected.update { it + caller.packageName }
                // What the user decided between this client's hello and now reached no listener:
                // tell it where it stands.
                runCatching { listener.onStateChanged(stateFor(caller)) }
            } else {
                // A client that stops cleanly clears its listener first: it is gone.
                left(caller.packageName)
            }
        }

        override fun setProfile(profile: OpenLinkProfile?) = gated(OpenLink.CAPABILITY_PROFILE) { caller ->
            capabilities.setProfile(caller, profile ?: return@gated)
            core.onProfileReceived(caller.packageName)
        }

        override fun getProfile(): OpenLinkProfile =
            gatedValue(OpenLink.CAPABILITY_PROFILE, OpenLinkProfile.EMPTY) { capabilities.profile() }

        override fun getDevices(): List<OpenLinkDevice> =
            gatedValue(OpenLink.CAPABILITY_DEVICES, emptyList()) { capabilities.devices() }

        override fun requestSync(deviceId: String?) =
            gated(OpenLink.CAPABILITY_DEVICES) { capabilities.requestSync(it, deviceId ?: return@gated) }

        override fun startRecording(request: OpenLinkRecordingRequest?) = gated(OpenLink.CAPABILITY_RECORDING) { caller ->
            request ?: return@gated
            // A workout whose end is overdue frees its place before the start counts places.
            if (request.mode == OpenLinkRecordingMode.RECORD) expireStops()
            val start = synchronized(recordingLock) {
                sessions.startRecording(request, caller.packageName).also { start ->
                    when (start) {
                        OpenLinkStart.Begin, OpenLinkStart.Refused -> Unit
                        // A replay after a reconnect: where the workout stands, if the host app said.
                        is OpenLinkStart.Already -> start.last?.let { tellRecording(caller.packageName, it) }
                        // A replay of a recording that ended while the client was away: start nothing.
                        is OpenLinkStart.Ended -> tellRecording(caller.packageName, start.last)
                        is OpenLinkStart.Failed -> tellRecording(caller.packageName, failed(request, start.reason))
                    }
                }
            }
            if (start != OpenLinkStart.Begin) return@gated
            // Outside the lock: the host app may report from within, on another thread too.
            val handed = runCatching { capabilities.startRecording(caller, request) }
            synchronized(recordingLock) {
                handed.onFailure {
                    Log.w(TAG, "the host app did not take a start", it)
                    // Nothing runs for it: the session is free, and its client hears so.
                    sessions.abandon(request.sessionId, caller.packageName)
                    tellRecording(caller.packageName, failed(request, OpenLinkRecordingState.REASON_NOT_CONNECTED))
                }
            }
            // The caller lost the session while the start was handed on (its capability taken
            // back): the stop that came with the loss may have reached the host app before this
            // start, so the start is followed by a stop.
            if (handed.isSuccess && sessions.owner(OpenLink.CAPABILITY_RECORDING, request.sessionId) == null) {
                runCatching { capabilities.stopRecording(caller, request.sessionId) }.onFailure { Log.w(TAG, "ending a session failed", it) }
            }
        }

        override fun pauseRecording(sessionId: String?, atMillis: Long) = gated(OpenLink.CAPABILITY_RECORDING) { caller ->
            control(caller, sessionId ?: return@gated, pause = true, atMillis)
        }

        override fun resumeRecording(sessionId: String?, atMillis: Long) = gated(OpenLink.CAPABILITY_RECORDING) { caller ->
            control(caller, sessionId ?: return@gated, pause = false, atMillis)
        }

        override fun lapRecording(sessionId: String?) = gated(OpenLink.CAPABILITY_RECORDING) { caller ->
            sessionId ?: return@gated
            // Only the owner of a recorded workout that runs; anyone else's lap is dropped.
            if (sessions.canLap(sessionId, caller.packageName)) capabilities.lapRecording(caller, sessionId)
        }

        override fun stopRecording(sessionId: String?) = gated(OpenLink.CAPABILITY_RECORDING) { caller ->
            sessionId ?: return@gated
            if (sessions.stopRecording(sessionId, caller.packageName)) {
                scheduleStopCheck()
                capabilities.stopRecording(caller, sessionId)
            } else {
                // A stop for a session the caller does not hold still gets an end: its client waits for one.
                synchronized(recordingLock) { sessions.unheldStop(sessionId, caller.packageName)?.let { tellRecording(caller.packageName, it) } }
            }
        }

        override fun subscribeLive(subscription: OpenLinkLiveSubscription?) = gated(OpenLink.CAPABILITY_LIVE) { caller ->
            val sessionId = subscription?.sessionId?.takeIf { it.isNotBlank() } ?: return@gated
            if (sessions.claim(OpenLink.CAPABILITY_LIVE, sessionId, caller.packageName)) {
                capabilities.subscribeLive(caller, subscription)
            }
        }

        override fun unsubscribeLive(sessionId: String?) = gated(OpenLink.CAPABILITY_LIVE) { caller ->
            if (sessionId != null && sessions.release(OpenLink.CAPABILITY_LIVE, sessionId, caller.packageName)) {
                capabilities.unsubscribeLive(caller, sessionId)
            }
        }

        override fun setSettings(settings: OpenLinkSettings?) = gated(OpenLink.CAPABILITY_SETTINGS) { caller ->
            // The host app answers by publishing once it holds the change. When nothing reached it, the library answers.
            val answerHere = handOverSettings(settings ?: OpenLinkSettings.EMPTY, System.currentTimeMillis(), { Log.i(TAG, it) }) {
                capabilities.setSettings(caller, it)
            }
            if (answerHere) broadcastTo(caller.packageName, OpenLink.CAPABILITY_SETTINGS) { listener, _ -> listener.onSettingsChanged(heldSettings()) }
        }

        override fun getSettings(): OpenLinkSettings =
            gatedValue(OpenLink.CAPABILITY_SETTINGS, OpenLinkSettings.EMPTY) { heldSettings() }

        override fun setElevationTiles(tiles: OpenLinkElevationTiles?) {
            val received = tiles ?: OpenLinkElevationTiles.EMPTY
            var taken = false
            gated(OpenLink.CAPABILITY_ELEVATION) { caller ->
                taken = true
                // The host app answers by publishing once it holds the tiles. When it threw, the library answers.
                val answerHere = handOverElevationTiles(received, { Log.i(TAG, it) }) { capabilities.setElevationTiles(caller, it) }
                if (answerHere) {
                    broadcastTo(caller.packageName, OpenLink.CAPABILITY_ELEVATION) { listener, _ -> listener.onElevationTilesChanged(heldElevationTiles()) }
                }
            }
            // A caller without the capability handed over files nobody will read.
            if (!taken) received.closeDescriptors()
        }

        override fun getRunDynamics(sinceMillis: Long): List<OpenLinkRunDynamics> =
            gatedValue(OpenLink.CAPABILITY_DYNAMICS, emptyList()) {
                OpenLinkRunDynamics.page(capabilities.runDynamics(sinceMillis), sinceMillis)
            }

        override fun getEcgRecordings(sinceMillis: Long): List<OpenLinkEcgRecording> =
            gatedValue(OpenLink.CAPABILITY_ECG, emptyList()) {
                OpenLinkEcgRecording.page(capabilities.ecgRecordings(sinceMillis), sinceMillis)
            }

        override fun setRecordingProgress(progress: OpenLinkRecordingProgress?) = gated(OpenLink.CAPABILITY_RECORDING) { caller ->
            progress ?: return@gated
            // Version 6 only, and only for a session that is the caller's: no other app's workout is shown.
            if (core.versionOf(caller.packageName) < OpenLink.PROGRESS_VERSION) return@gated
            if (sessions.owner(OpenLink.CAPABILITY_RECORDING, progress.sessionId) != caller.packageName) return@gated
            runCatching { capabilities.recordingProgress(caller, progress) }.onFailure { Log.w(TAG, "the host app did not take a recording's progress", it) }
        }
    }

    // --- events the host app publishes

    fun publishProfile(profile: OpenLinkProfile) =
        broadcast(OpenLink.CAPABILITY_PROFILE) { it.onProfileChanged(profile) }

    /**
     * The host's settings (version 3), all of them, to every client trusted with settings: after
     * every change, and after every [OpenLinkHostCapabilities.setSettings], whether it changed
     * anything or not, since that is the caller's answer. Only valid ones leave the host.
     */
    fun publishSettings(settings: OpenLinkSettings) {
        val valid = settings.valid(System.currentTimeMillis())
        broadcast(OpenLink.CAPABILITY_SETTINGS) { it.onSettingsChanged(valid) }
    }

    private fun heldSettings(): OpenLinkSettings = capabilities.settings().valid(System.currentTimeMillis())

    /**
     * The elevation tiles the host holds (version 4), all of them, to every client trusted with
     * elevation: after every change, and after every
     * [OpenLinkHostCapabilities.setElevationTiles], whether it changed anything or not, since
     * that is the caller's answer. Only valid ones leave the host, and no descriptor.
     */
    fun publishElevationTiles(tiles: OpenLinkElevationTiles) {
        val held = tiles.withoutDescriptors().valid()
        broadcast(OpenLink.CAPABILITY_ELEVATION) { it.onElevationTilesChanged(held) }
    }

    private fun heldElevationTiles(): OpenLinkElevationTiles = capabilities.elevationTiles().withoutDescriptors().valid()

    fun publishDevices(devices: List<OpenLinkDevice>) =
        broadcast(OpenLink.CAPABILITY_DEVICES) { it.onDevicesChanged(devices) }

    /**
     * The host app reports [state] of the session it was handed for [packageName] (the caller's
     * package in [OpenLinkHostCapabilities.startRecording]). A host app that offers recorded
     * workouts names it: a session id is the client's choice, and another app may take one that
     * ended. Null, as from a version 1 host app: the owner is found by the session id.
     */
    fun publishRecordingState(state: OpenLinkRecordingState, packageName: String? = null) {
        // The session stays the client's until it stops it or loses the capability: a device
        // that dropped out may come back within the same recording.
        // A recorded workout's state is taken over, and its end remembered, in the same step.
        synchronized(recordingLock) {
            val owner = sessions.reported(state, packageName) ?: return
            tellRecording(owner, state)
        }
    }

    /**
     * The host wrote new data to Health Connect (version 2). To every client trusted with
     * devices that speaks version 2; an older one has no such method.
     */
    fun publishDataWritten(written: OpenLinkDataWritten) {
        if (written.recordTypes.isEmpty()) return
        broadcast(OpenLink.CAPABILITY_DEVICES, minVersion = 2) { it.onDataWritten(written) }
    }

    fun publishLive(batch: OpenLinkLiveBatch) {
        if (batch.samples.isEmpty()) return
        val owner = sessions.owner(OpenLink.CAPABILITY_LIVE, batch.sessionId) ?: return
        broadcastTo(owner, OpenLink.CAPABILITY_LIVE) { listener, _ -> listener.onLiveSamples(batch) }
    }

    /**
     * The live figures of the recorded workout [sessionId] (version 7), to the client that owns
     * it, if it trusts the recording capability and speaks version 7: nobody else hears them. A
     * figure out of range is dropped, an empty message not sent. Not logged.
     */
    fun publishRecordingMetrics(sessionId: String, metrics: OpenLinkLiveMetrics) {
        val valid = metrics.valid().takeUnless { it.isEmpty } ?: return
        val owner = sessions.owner(OpenLink.CAPABILITY_RECORDING, sessionId) ?: return
        forEachListener { listener, caller ->
            if (caller.packageName == owner && core.allows(caller, OpenLink.CAPABILITY_RECORDING) && core.versionOf(owner) >= 7) {
                listener.onRecordingMetrics(sessionId, valid)
            }
        }
    }

    /** Ends the stopped workouts whose end is overdue, tells their owners, and waits for the next. */
    private fun expireStops() {
        synchronized(recordingLock) {
            sessions.expireStops().forEach { (owner, end) -> tellRecording(owner, end) }
        }
        scheduleStopCheck()
    }

    private fun scheduleStopCheck() {
        stopTimer.removeCallbacks(checkStops)
        val deadline = sessions.nextStopDeadline() ?: return
        // The handler counts uptime, which stands still in deep sleep, and the deadline is on the
        // wall clock: look again at least every STOP_CHECK_MILLIS, so an end overdue during sleep
        // comes soon after the phone wakes.
        stopTimer.postDelayed(checkStops, (deadline - System.currentTimeMillis()).coerceIn(0L, STOP_CHECK_MILLIS))
    }

    /** A pause or resume from [caller]: handed on if it changes the workout, else answered with where it stands. */
    private fun control(caller: OpenLinkCaller, sessionId: String, pause: Boolean, atMillis: Long) {
        if (sessions.control(sessionId, caller.packageName, pause, atMillis)) {
            if (pause) capabilities.pauseRecording(caller, sessionId, atMillis) else capabilities.resumeRecording(caller, sessionId, atMillis)
        } else {
            synchronized(recordingLock) { sessions.last(sessionId, caller.packageName)?.let { tellRecording(caller.packageName, it) } }
        }
    }

    private fun failed(request: OpenLinkRecordingRequest, reason: String) =
        OpenLinkRecordingState(request.sessionId, request.deviceId.orEmpty(), OpenLinkRecordingPhase.FAILED, reason, System.currentTimeMillis())

    /** To [packageName]; [anyway] also when it no longer has the recording capability (it just lost it). */
    private fun tellRecording(packageName: String, state: OpenLinkRecordingState, anyway: Boolean = false) {
        val sent = state.forVersion(core.versionOf(packageName))
        broadcastTo(packageName, OpenLink.CAPABILITY_RECORDING.takeUnless { anyway }) { listener, _ -> listener.onRecordingStateChanged(sent) }
    }

    /** Whether any client is bound with a listener. */
    fun hasListeners(): Boolean = synchronized(listeners) { listeners.registeredCallbackCount > 0 }

    /**
     * Every binding to the service is gone (OpenLinkHostService.onUnbind). A client that
     * unbound without clearing its listener is still alive, so no death notice comes for it:
     * this is where it leaves.
     */
    fun onAllUnbound() {
        val packages = synchronized(listeners) {
            val count = listeners.registeredCallbackCount
            val items = (0 until count).map { i -> listeners.getRegisteredCallbackItem(i) to listeners.getRegisteredCallbackCookie(i) }
            items.forEach { (item, _) -> listeners.unregister(item) }
            items.mapNotNull { (_, cookie) -> (cookie as? OpenLinkCaller)?.packageName }.toSet()
        }
        (packages + _connected.value).forEach(::left)
    }

    // --- internals

    /** [packageName] went away: nothing keeps running for it, and its "last connected" moves. */
    private fun left(packageName: String) {
        endSessions(packageName, OpenLinkSessions.SESSION_CAPABILITIES, keepDetached = true)
        if (packageName in _connected.getAndUpdate { it - packageName }) core.onDisconnected(packageName)
    }

    private fun caller(): OpenLinkCaller? = resolver.resolve(Binder.getCallingUid())

    private inline fun gated(capability: String, block: (OpenLinkCaller) -> Unit) {
        val caller = caller() ?: return
        if (!core.allows(caller, capability)) {
            Log.i(TAG, "refused a $capability call")
            return
        }
        // The capability methods run under the host's identity, not the caller's.
        val token = Binder.clearCallingIdentity()
        try {
            block(caller)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private inline fun <T> gatedValue(capability: String, empty: T, block: (OpenLinkCaller) -> T): T {
        val caller = caller() ?: return empty
        if (!core.allows(caller, capability)) return empty
        val token = Binder.clearCallingIdentity()
        return try {
            block(caller)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun stateFor(caller: OpenLinkCaller): OpenLinkState = state(core.decision(caller), caller.packageName)

    private fun state(decision: OpenLinkDecision, packageName: String): OpenLinkState = OpenLinkState(
        protocolVersion = decision.protocolVersion,
        trust = decision.trust,
        grantedCapabilities = decision.capabilities,
        consentIntent = if (decision.trust == OpenLinkTrust.PENDING) consentIntent(packageName) else null,
    )

    private fun endSessions(packageName: String, capabilitiesLost: Set<String>, keepDetached: Boolean = false) {
        val caller = OpenLinkCaller(uid = -1, packageName = packageName, signerSha256 = "")
        for (capability in capabilitiesLost) {
            // The end the owner hears is the one remembered, in order with every other word of
            // its recordings; the host app's stops go after, outside the lock.
            val released = synchronized(recordingLock) {
                sessions.releaseAll(packageName, capability, keepDetached).onEach { released ->
                    // To the owner whatever it may still do: it has just lost the capability, and
                    // must hear that its recording ended.
                    released.end?.let { tellRecording(packageName, it, anyway = true) }
                }
            }
            for (session in released.filter { it.stopOwed }) {
                runCatching {
                    when (capability) {
                        OpenLink.CAPABILITY_RECORDING -> capabilities.stopRecording(caller, session.sessionId)
                        OpenLink.CAPABILITY_LIVE -> capabilities.unsubscribeLive(caller, session.sessionId)
                    }
                }.onFailure { Log.w(TAG, "ending a session failed", it) }
            }
        }
    }

    /** To every client trusted with [capability] that negotiated at least [minVersion]. */
    private fun broadcast(capability: String, minVersion: Int = 1, send: (IOpenLinkListener) -> Unit) {
        forEachListener { listener, caller ->
            if (core.allows(caller, capability) && core.versionOf(caller.packageName) >= minVersion) send(listener)
        }
    }

    private fun broadcastTo(packageName: String, capability: String? = null, send: (IOpenLinkListener, OpenLinkCaller) -> Unit) {
        forEachListener { listener, caller ->
            if (caller.packageName == packageName && (capability == null || core.allows(caller, capability))) send(listener, caller)
        }
    }

    private fun forEachListener(action: (IOpenLinkListener, OpenLinkCaller) -> Unit) = synchronized(listeners) {
        val count = listeners.beginBroadcast()
        try {
            for (i in 0 until count) {
                val caller = listeners.getBroadcastCookie(i) as? OpenLinkCaller ?: continue
                // Oneway calls: a slow or dead client costs nothing here, and RemoteCallbackList
                // drops a dead one on its own.
                runCatching { action(listeners.getBroadcastItem(i), caller) }
            }
        } finally {
            listeners.finishBroadcast()
        }
    }

    private companion object {
        const val TAG = "OpenLinkHost"

        /** The longest wait for an overdue stop, in uptime. */
        const val STOP_CHECK_MILLIS = 60_000L
    }
}
