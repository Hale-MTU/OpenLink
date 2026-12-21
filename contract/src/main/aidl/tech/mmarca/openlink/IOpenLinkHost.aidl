package tech.mmarca.openlink;

import tech.mmarca.openlink.IOpenLinkListener;
import tech.mmarca.openlink.OpenLinkHello;
import tech.mmarca.openlink.OpenLinkState;
import tech.mmarca.openlink.OpenLinkProfile;
import tech.mmarca.openlink.OpenLinkDevice;
import tech.mmarca.openlink.OpenLinkRecordingRequest;
import tech.mmarca.openlink.OpenLinkLiveSubscription;
import tech.mmarca.openlink.OpenLinkSettings;
import tech.mmarca.openlink.OpenLinkElevationTiles;
import tech.mmarca.openlink.OpenLinkRunDynamics;
import tech.mmarca.openlink.OpenLinkEcgRecording;
import tech.mmarca.openlink.OpenLinkRecordingProgress;

/**
 * The host's side of the channel. The caller's identity comes from the binder, never from
 * an argument. A call under a capability the caller lacks is a no-op; the synchronous ones
 * then return an empty value. Nothing here throws across the binder for a permission
 * question. See docs/spec.md.
 */
interface IOpenLinkHost {
    /** First call on every binding. Returns the caller's trust state and granted capabilities. */
    OpenLinkState hello(in OpenLinkHello hello);
    /** The one listener of this binding; null clears it. Events need a trusted caller. */
    void setListener(IOpenLinkListener listener);

    // profile
    oneway void setProfile(in OpenLinkProfile profile);
    OpenLinkProfile getProfile();

    // devices
    List<OpenLinkDevice> getDevices();
    oneway void requestSync(String deviceId);

    // recording
    oneway void startRecording(in OpenLinkRecordingRequest request);
    oneway void stopRecording(String sessionId);

    // live
    oneway void subscribeLive(in OpenLinkLiveSubscription subscription);
    oneway void unsubscribeLive(String sessionId);

    // recording, version 2. Appended last so the transaction codes of version 1 stay.
    /** Pauses the session's workout; [atMillis] is the client's clock. A repeat changes nothing. */
    oneway void pauseRecording(String sessionId, long atMillis);
    oneway void resumeRecording(String sessionId, long atMillis);

    // settings, version 3. Appended last so the transaction codes of versions 1 and 2 stay.
    /**
     * The settings the caller changed, each with its time; the host keeps the newer per key and
     * answers with onSettingsChanged to the caller, its settings as it then holds them.
     */
    oneway void setSettings(in OpenLinkSettings settings);
    OpenLinkSettings getSettings();

    // elevation, version 4. Appended last so the transaction codes of versions 1 to 3 stay.
    /**
     * Every elevation tile the caller holds, a descriptor on the ones it hands over now. The
     * host copies those, keeps the ones it already holds, drops the ones not named, and answers
     * with onElevationTilesChanged: the tiles it then holds.
     */
    oneway void setElevationTiles(in OpenLinkElevationTiles tiles);
    // dynamics, version 4 (appended last). The runs that started after sinceMillis, oldest
    // first, a page of at most OpenLinkRunDynamics.MAX_MINUTES_PER_ANSWER minutes; empty at the end.
    List<OpenLinkRunDynamics> getRunDynamics(long sinceMillis);
    // ecg, version 5 (appended last). The ECGs recorded after sinceMillis, oldest first, a page
    // of at most OpenLinkEcgRecording.MAX_SAMPLES_PER_ANSWER samples; empty at the end.
    List<OpenLinkEcgRecording> getEcgRecordings(long sinceMillis);
    // progress, version 6 (appended last). Where a STREAM recording the caller owns stands,
    // about once a second, for the host to show on the session's wearable; under recording.
    oneway void setRecordingProgress(in OpenLinkRecordingProgress progress);
    // lap, version 7 (appended last). A lap of the recorded workout (or the next step of its plan),
    // for a device that offers OpenLinkRecordingFeature.LAP; the owner's session only.
    oneway void lapRecording(String sessionId);
}
