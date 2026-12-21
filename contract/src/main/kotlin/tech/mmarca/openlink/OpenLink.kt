package tech.mmarca.openlink

/** The constants both sides of the channel agree on. See docs/spec.md. */
object OpenLink {
    /** The protocol this library speaks. Both sides send theirs in hello and use the lower. */
    const val PROTOCOL_VERSION: Int = 7

    /** The intent action a host's service answers to; the client also names the host's package. */
    const val ACTION_HOST: String = "tech.mmarca.openlink.action.HOST"

    /** The permission a host declares is `<its package>` + this suffix. */
    const val PERMISSION_SUFFIX: String = ".permission.OPENLINK"

    /** The capabilities a client can ask for. Unknown names are ignored by an older host. */
    const val CAPABILITY_PROFILE: String = "profile"
    const val CAPABILITY_DEVICES: String = "devices"
    const val CAPABILITY_RECORDING: String = "recording"
    const val CAPABILITY_LIVE: String = "live"

    /** Version 3: the user's goals and limits ([OpenLinkSettings]), both ways. */
    const val CAPABILITY_SETTINGS: String = "settings"

    /** The first protocol version that carries [CAPABILITY_SETTINGS]. */
    const val SETTINGS_VERSION: Int = 3

    /** Version 4: the client's elevation tiles ([OpenLinkElevationTiles]), handed to the host. */
    const val CAPABILITY_ELEVATION: String = "elevation"

    /** The first protocol version that carries [CAPABILITY_ELEVATION]. */
    const val ELEVATION_VERSION: Int = 4

    /** Version 4: each run's dynamics from the watch's motion sensors ([OpenLinkRunDynamics]), host to client. */
    const val CAPABILITY_DYNAMICS: String = "dynamics"

    /** The first protocol version that carries [CAPABILITY_DYNAMICS]. */
    const val DYNAMICS_VERSION: Int = 4

    /** Version 5: the ECGs recorded on a wearable, with their traces ([OpenLinkEcgRecording]), host to client. */
    const val CAPABILITY_ECG: String = "ecg"

    /** The first protocol version that carries [CAPABILITY_ECG]. */
    const val ECG_VERSION: Int = 5

    /**
     * Version 6: where a recording the client runs stands ([OpenLinkRecordingProgress]), client
     * to host, under [CAPABILITY_RECORDING]: no capability of its own, as it only shows on the
     * wearable what the client records. Sent only by a pair that negotiated this version.
     */
    const val PROGRESS_VERSION: Int = 6

    val ALL_CAPABILITIES: Set<String> = setOf(
        CAPABILITY_PROFILE,
        CAPABILITY_DEVICES,
        CAPABILITY_RECORDING,
        CAPABILITY_LIVE,
        CAPABILITY_SETTINGS,
        CAPABILITY_ELEVATION,
        CAPABILITY_DYNAMICS,
        CAPABILITY_ECG,
    )

    /** The first protocol version that carries a capability; one not named here is in version 1. */
    val CAPABILITY_SINCE: Map<String, Int> =
        mapOf(
            CAPABILITY_SETTINGS to SETTINGS_VERSION,
            CAPABILITY_ELEVATION to ELEVATION_VERSION,
            CAPABILITY_DYNAMICS to DYNAMICS_VERSION,
            CAPABILITY_ECG to ECG_VERSION,
        )

    /** The part of [capabilities] that a pair speaking [version] may use. */
    fun usableAt(capabilities: Set<String>, version: Int): Set<String> =
        capabilities.filterTo(linkedSetOf()) { (CAPABILITY_SINCE[it] ?: 1) <= version }

    fun permissionFor(hostPackage: String): String = hostPackage + PERMISSION_SUFFIX
}

/** The trust a host has in a caller. */
enum class OpenLinkTrust { PENDING, TRUSTED, BLOCKED }

/** Biological sex as the body profile carries it. Null in the profile means not declared. */
enum class OpenLinkSex { FEMALE, MALE }

/**
 * What a device is. An open set: a host may name a kind this library has no constant for, and
 * a reader keeps the device. A reader on a library before open sets drops such a device, as it
 * always did; the known names cross as they always did.
 */
@JvmInline
value class OpenLinkDeviceKind(val name: String) {
    override fun toString(): String = name

    companion object {
        val WATCH = OpenLinkDeviceKind("WATCH")
        val BIKE_COMPUTER = OpenLinkDeviceKind("BIKE_COMPUTER")
        val SCALE = OpenLinkDeviceKind("SCALE")

        /** [name] as a kind, or null when it is not a name: see [isOpenSetName]. */
        fun of(name: String?): OpenLinkDeviceKind? = name?.takeIf(::isOpenSetName)?.let(::OpenLinkDeviceKind)
    }
}

/** Which of the host's integrations owns a device. An open set, like [OpenLinkDeviceKind]. */
@JvmInline
value class OpenLinkIntegration(val name: String) {
    override fun toString(): String = name

    companion object {
        val GARMIN = OpenLinkIntegration("GARMIN")
        val WEAROS = OpenLinkIntegration("WEAROS")
        val XIAOMI = OpenLinkIntegration("XIAOMI")

        /** [name] as an integration, or null when it is not a name: see [isOpenSetName]. */
        fun of(name: String?): OpenLinkIntegration? = name?.takeIf(::isOpenSetName)?.let(::OpenLinkIntegration)
    }
}

/** A name in an open set: an upper-case letter, then up to 31 upper-case letters, digits or underscores. */
fun isOpenSetName(name: String): Boolean = OpenSetName.matches(name)

private val OpenSetName = Regex("[A-Z][A-Z0-9_]{0,31}")

enum class OpenLinkConnection { CONNECTED, DISCONNECTED, UNKNOWN }

/**
 * The states a recording session on a wearable goes through. [PAUSED] exists from version 2;
 * a host never reports it to a client that negotiated version 1, which would read it as a failure.
 */
enum class OpenLinkRecordingPhase {
    STARTING, RECORDING, PAUSED, STOPPED, FAILED;

    /** The session is over: nothing follows but, for a recorded workout, a fuller end. */
    val isOver: Boolean get() = this == STOPPED || this == FAILED
}

/**
 * What a recording session does on the host (version 2). [STREAM] keeps the wearable's live
 * readings flowing while the client records; [RECORD] has the wearable record the workout and
 * the host save it to Health Connect, with the client only controlling it.
 */
enum class OpenLinkRecordingMode { STREAM, RECORD }

/** What a device can do when it records a workout of its own (version 2). */
enum class OpenLinkRecordingFeature {
    GPS, HEART_RATE, PAUSE, AUTO_PAUSE,

    /** Version 7: the device reports live figures of the workout it records ([OpenLinkLiveMetrics]). */
    LIVE_METRICS,

    /** Version 7: the device takes a lap (or the next step of a plan) on request. */
    LAP,
}

/** The units a wearable shows its figures in (version 7). */
enum class OpenLinkUnits { METRIC, IMPERIAL }

/** What a device measures and its host writes to Health Connect (version 2). */
enum class OpenLinkMeasurement { HEART_RATE, HRV, SPO2, SKIN_TEMPERATURE }

/**
 * How a device's last sync ended (version 2). [lastSyncedAtMillis][OpenLinkDevice.lastSyncedAtMillis]
 * stays the last one that succeeded.
 */
enum class OpenLinkSyncResult { SUCCEEDED, INTERRUPTED, PERMISSION_MISSING, DISCONNECTED, FAILED }

/**
 * The sample types a live subscription can ask for. A host answers the ones its devices
 * produce and leaves the others out; version 1 hosts produce heart rate and steps. A type is
 * added without a version: a side that does not know one drops it.
 */
enum class OpenLinkSampleType {
    /** Beats a minute. */
    HEART_RATE,

    /** Steps. */
    STEPS,

    /** Steps a minute: a band's or a foot pod's. */
    CADENCE,

    /** Watts, from a power meter. */
    POWER,

    /** Crank revolutions a minute, from a cadence sensor or a power meter. */
    CYCLING_CADENCE,

    /** Metres a second, from a wheel's speed sensor. */
    CYCLING_SPEED,

    /** Metres the wheel turned since the device's previous one of these: the client adds them up. */
    CYCLING_DISTANCE,

    /** Metres a second, from a foot pod. */
    RUNNING_SPEED,
}
