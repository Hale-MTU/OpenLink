package tech.mmarca.openlink

import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable

/**
 * Where a recording the client runs stands (version 6), for the host to show on the session's
 * wearable while it goes: a band that can show a phone's workout shows its time, distance, speed
 * and calories, and adds its own heart rate. The owner of a `STREAM` session sends it about once
 * a second and at once on a change of [phase], under the session's id; the host shows what its
 * device can show and ignores the rest, and ignores it for a session that is not the caller's.
 * Every figure is optional: a client sends what it measures. [phase] is `RECORDING`, `PAUSED`
 * or `STOPPED`, as the client sees its recording.
 */
data class OpenLinkRecordingProgress(
    val sessionId: String,
    /** The client's clock. */
    val atMillis: Long,
    val phase: OpenLinkRecordingPhase,
    /** The time recorded, pauses left out. */
    val elapsedSeconds: Long,
    val distanceMetres: Double? = null,
    /** The speed now. */
    val speedMetresPerSecond: Double? = null,
    /** The distance over [elapsedSeconds]. */
    val averageSpeedMetresPerSecond: Double? = null,
    val maxSpeedMetresPerSecond: Double? = null,
    /** The energy the workout burned, the body's resting energy left out. */
    val activeKcal: Double? = null,
    /** The energy over the workout's time, the resting energy included. */
    val totalKcal: Double? = null,
    val ascentMetres: Double? = null,
    val descentMetres: Double? = null,
) : Parcelable {
    fun toBundle(): Bundle = Bundle().apply {
        putString(KEY_SESSION, sessionId)
        putLong(KEY_AT, atMillis)
        putString(KEY_PHASE, phase.name)
        putLong(KEY_ELAPSED, elapsedSeconds)
        putNullableDouble(KEY_DISTANCE, distanceMetres)
        putNullableDouble(KEY_SPEED, speedMetresPerSecond)
        putNullableDouble(KEY_AVERAGE_SPEED, averageSpeedMetresPerSecond)
        putNullableDouble(KEY_MAX_SPEED, maxSpeedMetresPerSecond)
        putNullableDouble(KEY_ACTIVE_KCAL, activeKcal)
        putNullableDouble(KEY_TOTAL_KCAL, totalKcal)
        putNullableDouble(KEY_ASCENT, ascentMetres)
        putNullableDouble(KEY_DESCENT, descentMetres)
    }

    /** This progress with every figure no sensor gives (not a number, below zero, beyond any workout) dropped. */
    fun valid(): OpenLinkRecordingProgress = copy(
        elapsedSeconds = elapsedSeconds.coerceAtLeast(0L),
        distanceMetres = distanceMetres.within(MAX_METRES),
        speedMetresPerSecond = speedMetresPerSecond.within(MAX_SPEED),
        averageSpeedMetresPerSecond = averageSpeedMetresPerSecond.within(MAX_SPEED),
        maxSpeedMetresPerSecond = maxSpeedMetresPerSecond.within(MAX_SPEED),
        activeKcal = activeKcal.within(MAX_KCAL),
        totalKcal = totalKcal.within(MAX_KCAL),
        ascentMetres = ascentMetres.within(MAX_METRES),
        descentMetres = descentMetres.within(MAX_METRES),
    )

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeFields(toBundle())

    companion object {
        private const val KEY_SESSION = "sessionId"
        private const val KEY_AT = "atMillis"
        private const val KEY_PHASE = "phase"
        private const val KEY_ELAPSED = "elapsedSeconds"
        private const val KEY_DISTANCE = "distanceMetres"
        private const val KEY_SPEED = "speedMetresPerSecond"
        private const val KEY_AVERAGE_SPEED = "averageSpeedMetresPerSecond"
        private const val KEY_MAX_SPEED = "maxSpeedMetresPerSecond"
        private const val KEY_ACTIVE_KCAL = "activeKcal"
        private const val KEY_TOTAL_KCAL = "totalKcal"
        private const val KEY_ASCENT = "ascentMetres"
        private const val KEY_DESCENT = "descentMetres"

        /** A figure outside these, or not a number, is dropped where it is read: no sensor measures it. */
        private const val MAX_METRES = 10_000_000.0
        private const val MAX_SPEED = 200.0
        private const val MAX_KCAL = 100_000.0

        fun fromBundle(bundle: Bundle): OpenLinkRecordingProgress = OpenLinkRecordingProgress(
            sessionId = bundle.getString(KEY_SESSION) ?: "",
            atMillis = bundle.getLong(KEY_AT, 0L),
            phase = bundle.getEnumOrNull<OpenLinkRecordingPhase>(KEY_PHASE) ?: OpenLinkRecordingPhase.RECORDING,
            elapsedSeconds = bundle.getLong(KEY_ELAPSED, 0L),
            distanceMetres = bundle.getNullableDouble(KEY_DISTANCE),
            speedMetresPerSecond = bundle.getNullableDouble(KEY_SPEED),
            averageSpeedMetresPerSecond = bundle.getNullableDouble(KEY_AVERAGE_SPEED),
            maxSpeedMetresPerSecond = bundle.getNullableDouble(KEY_MAX_SPEED),
            activeKcal = bundle.getNullableDouble(KEY_ACTIVE_KCAL),
            totalKcal = bundle.getNullableDouble(KEY_TOTAL_KCAL),
            ascentMetres = bundle.getNullableDouble(KEY_ASCENT),
            descentMetres = bundle.getNullableDouble(KEY_DESCENT),
        ).valid()

        private fun Double?.within(max: Double): Double? = this?.takeIf { it.isFinite() && it in 0.0..max }

        @JvmField
        val CREATOR: Parcelable.Creator<OpenLinkRecordingProgress> = parcelableCreator(::fromBundle) { arrayOfNulls(it) }
    }
}
