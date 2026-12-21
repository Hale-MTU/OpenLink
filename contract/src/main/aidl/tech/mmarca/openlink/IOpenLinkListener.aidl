package tech.mmarca.openlink;

import tech.mmarca.openlink.OpenLinkState;
import tech.mmarca.openlink.OpenLinkProfile;
import tech.mmarca.openlink.OpenLinkDevice;
import tech.mmarca.openlink.OpenLinkRecordingState;
import tech.mmarca.openlink.OpenLinkLiveBatch;
import tech.mmarca.openlink.OpenLinkDataWritten;
import tech.mmarca.openlink.OpenLinkSettings;
import tech.mmarca.openlink.OpenLinkElevationTiles;
import tech.mmarca.openlink.OpenLinkLiveMetrics;

/**
 * What a host tells a bound client. Every method is oneway: the host never waits on a
 * client, and a slow client never holds the host's binder thread.
 */
oneway interface IOpenLinkListener {
    /** The caller's trust or granted capabilities changed. */
    void onStateChanged(in OpenLinkState state);
    /** The host's body profile changed (capability profile). */
    void onProfileChanged(in OpenLinkProfile profile);
    /** A device was added, removed or changed (capability devices). */
    void onDevicesChanged(in List<OpenLinkDevice> devices);
    /** A recording session the caller started changed state (capability recording). */
    void onRecordingStateChanged(in OpenLinkRecordingState state);
    /** Samples for a live subscription (capability live). */
    void onLiveSamples(in OpenLinkLiveBatch batch);

    // version 2. Appended last so the transaction codes of version 1 stay; the host sends it
    // only to a client that negotiated version 2.
    /** The host wrote new data to Health Connect; no values (capability devices). */
    void onDataWritten(in OpenLinkDataWritten written);

    // version 3. Appended last; the host sends it only to a client that negotiated version 3.
    /**
     * The host's settings, all of them, each with its time (capability settings): when they
     * changed, and as the answer to the caller's setSettings.
     */
    void onSettingsChanged(in OpenLinkSettings settings);

    // version 4. Appended last; the host sends it only to a client that negotiated version 4.
    /**
     * The elevation tiles the host holds, all of them, without descriptors (capability
     * elevation): when they changed, and as the answer to the caller's setElevationTiles.
     */
    void onElevationTilesChanged(in OpenLinkElevationTiles tiles);

    // version 7. Appended last; the host sends it only to the client that owns the session and
    // negotiated version 7.
    /**
     * The live figures of a recorded workout the caller started (capability recording), a few a
     * minute while it runs; never a record, never logged.
     */
    void onRecordingMetrics(String sessionId, in OpenLinkLiveMetrics metrics);
}
