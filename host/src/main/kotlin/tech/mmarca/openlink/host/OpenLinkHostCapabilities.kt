package tech.mmarca.openlink.host

import tech.mmarca.openlink.OpenLinkDevice
import tech.mmarca.openlink.OpenLinkEcgRecording
import tech.mmarca.openlink.OpenLinkElevationTiles
import tech.mmarca.openlink.OpenLinkLiveSubscription
import tech.mmarca.openlink.OpenLinkProfile
import tech.mmarca.openlink.OpenLinkRecordingProgress
import tech.mmarca.openlink.OpenLinkRecordingRequest
import tech.mmarca.openlink.OpenLinkRunDynamics
import tech.mmarca.openlink.OpenLinkSettings

/**
 * What the host app implements. Every method is called on a binder thread, only for a
 * caller trusted with the capability the method belongs to. They must return at once:
 * read from memory, and hand anything slow (Bluetooth, Health Connect) to the app's own
 * scope. Events go back through [OpenLinkHost]'s publish methods.
 */
interface OpenLinkHostCapabilities {
    // profile
    fun profile(): OpenLinkProfile
    fun setProfile(caller: OpenLinkCaller, profile: OpenLinkProfile)

    // devices
    fun devices(): List<OpenLinkDevice>
    fun requestSync(caller: OpenLinkCaller, deviceId: String)

    // recording
    fun startRecording(caller: OpenLinkCaller, request: OpenLinkRecordingRequest)
    fun stopRecording(caller: OpenLinkCaller, sessionId: String)

    /**
     * Version 2, for a recorded workout only. The library passes on only what changes the
     * workout: from its owner, not repeated, not older ([atMillis], the phone's clock) than the
     * last change, which a pause or resume the host app reported counts as. The library takes a
     * pause or resume it hands on as done: the host app reports the state the workout is in
     * after each (`PAUSED` or `RECORDING`, at the time it learns it), also when the device did not
     * take it, so a request that failed can be made again. A start for a
     * recorded workout comes with a device id, once, unless the host app has reported nothing of
     * it when the client replays it (then it comes again); a stop comes once, and the session stays
     * the owner's until the host app reports `STOPPED` or `FAILED`: the host app must report one
     * for every stop it is handed, also when the device is gone (`FAILED`, `not_connected`).
     * Without it the library takes the workout as stopped by the host after 30 minutes and tells
     * the owner; an end reported later still reaches the owner. Every report names the owner
     * (`OpenLinkHost.publishRecordingState(state, caller.packageName)`). One workout per device
     * (`busy`) is the host app's to check: only it knows its devices.
     *
     * Empty by default: a host app that offers no recorded workout has none to pause.
     */
    fun pauseRecording(caller: OpenLinkCaller, sessionId: String, atMillis: Long) = Unit
    fun resumeRecording(caller: OpenLinkCaller, sessionId: String, atMillis: Long) = Unit

    /**
     * The owner asks for a lap of [sessionId] (version 7), or the next step of its plan. Handed
     * on only for a recorded workout the caller owns that is not being stopped; the host app
     * takes it if the device offers [tech.mmarca.openlink.OpenLinkRecordingFeature.LAP].
     * Empty by default.
     */
    fun lapRecording(caller: OpenLinkCaller, sessionId: String) = Unit

    // live
    fun subscribeLive(caller: OpenLinkCaller, subscription: OpenLinkLiveSubscription)
    fun unsubscribeLive(caller: OpenLinkCaller, sessionId: String)

    // settings, version 3. A host that keeps none leaves both as they are.
    /** The host's settings, each with its time. The library sends only valid ones. */
    fun settings(): OpenLinkSettings = OpenLinkSettings.EMPTY

    /**
     * Settings the caller changed, already checked ([OpenLinkSettings.valid]) and never empty.
     * The host app keeps the newer per key ([OpenLinkSettings.merge], what it holds passed
     * through [OpenLinkSettings.valid] first) and then calls [OpenLinkHost.publishSettings] once
     * it holds the result, even when nothing changed: that publish is the caller's answer. It may
     * store and publish later, off the binder thread. If this throws, the library answers with
     * [settings] as they are.
     */
    fun setSettings(caller: OpenLinkCaller, settings: OpenLinkSettings) = Unit

    // elevation, version 4. A host that keeps no tiles leaves both as they are.
    /** The elevation tiles the host holds, from memory. The library sends them without descriptors. */
    fun elevationTiles(): OpenLinkElevationTiles = OpenLinkElevationTiles.EMPTY

    /**
     * Every tile the caller holds, already checked ([OpenLinkElevationTiles.valid]); empty when
     * it holds none. The descriptors are the host app's from here: off the binder thread it
     * copies each tile that carries one, closes every descriptor, keeps the tiles it already
     * holds that are named without one, deletes the ones not named, and then calls
     * [OpenLinkHost.publishElevationTiles] with what it holds, even when nothing changed: that
     * publish is the caller's answer, and tells it which tiles to hand over next. The host holds
     * one set, the last caller's. If this throws, the library closes the descriptors and
     * answers with [elevationTiles] as they are.
     *
     * By default nothing is kept: the descriptors are closed and no answer goes out.
     */
    fun setElevationTiles(caller: OpenLinkCaller, tiles: OpenLinkElevationTiles) = tiles.closeDescriptors()
    // dynamics, version 4
    /**
     * The runs whose dynamics the host holds that started after [sinceMillis], in any order. It
     * answers from memory, at once; the library sorts them and answers a page
     * ([OpenLinkRunDynamics.page]). A host that keeps none leaves it empty.
     */
    fun runDynamics(sinceMillis: Long): List<OpenLinkRunDynamics> = emptyList()

    // ecg, version 5
    /**
     * The ECGs the host holds that started after [sinceMillis], in any order. It answers from
     * memory, at once; the library sorts them and answers a page ([OpenLinkEcgRecording.page]).
     * A host that keeps none leaves it empty.
     */
    fun ecgRecordings(sinceMillis: Long): List<OpenLinkEcgRecording> = emptyList()

    // progress, version 6
    /**
     * Where a `STREAM` recording the caller owns stands, about once a second: the library hands
     * it on only from the session's owner that negotiated version 6. The host app shows it on
     * the session's device where it can (a band that shows a phone's workout) and returns at
     * once. A host that shows none leaves it empty.
     */
    fun recordingProgress(caller: OpenLinkCaller, progress: OpenLinkRecordingProgress) = Unit
}
