package tech.mmarca.openlink

import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable

/**
 * One run's dynamics, minute by minute (version 4, capability [OpenLink.CAPABILITY_DYNAMICS]):
 * what the watch worked out from its accelerometer and gyroscope after the run. Health Connect
 * has no record type for these; the run itself, its cadence and its heart rate are in Health
 * Connect, and [workoutStartMillis] is the start of that run's exercise session.
 *
 * Contact and flight are estimates from the wrist, meaningful as a trend over runs rather than
 * as absolute values; see health-calculations' `RunningDynamics`.
 */
data class OpenLinkRunDynamics(
    val workoutStartMillis: Long,
    /** The device that recorded the run, as [OpenLinkDevice.id]; null if unknown. */
    val deviceId: String?,
    val minutes: List<Minute>,
) : Parcelable {

    /** One minute of running. A null figure is one the minute had too few readings for. */
    data class Minute(
        val startMillis: Long,
        val steps: Int,
        val cadenceSpm: Double,
        val stepTimeCvPercent: Double,
        val contactMs: Double?,
        val flightMs: Double?,
        val impactG: Double,
        val swingDeg: Double?,
        val forearmTiltDeg: Double?,
        val impactAsymmetryPercent: Double?,
        val contactAsymmetryPercent: Double?,
    ) {
        fun toBundle(): Bundle = Bundle().apply {
            putLong(KEY_START, startMillis)
            putInt(KEY_STEPS, steps)
            putDouble(KEY_CADENCE, cadenceSpm)
            putDouble(KEY_CV, stepTimeCvPercent)
            putNullableDouble(KEY_CONTACT, contactMs)
            putNullableDouble(KEY_FLIGHT, flightMs)
            putDouble(KEY_IMPACT, impactG)
            putNullableDouble(KEY_SWING, swingDeg)
            putNullableDouble(KEY_TILT, forearmTiltDeg)
            putNullableDouble(KEY_IMPACT_ASYM, impactAsymmetryPercent)
            putNullableDouble(KEY_CONTACT_ASYM, contactAsymmetryPercent)
        }

        companion object {
            private const val KEY_START = "startMillis"
            private const val KEY_STEPS = "steps"
            private const val KEY_CADENCE = "cadenceSpm"
            private const val KEY_CV = "stepTimeCvPercent"
            private const val KEY_CONTACT = "contactMs"
            private const val KEY_FLIGHT = "flightMs"
            private const val KEY_IMPACT = "impactG"
            private const val KEY_SWING = "swingDeg"
            private const val KEY_TILT = "forearmTiltDeg"
            private const val KEY_IMPACT_ASYM = "impactAsymmetryPercent"
            private const val KEY_CONTACT_ASYM = "contactAsymmetryPercent"

            fun fromBundle(bundle: Bundle): Minute = Minute(
                startMillis = bundle.getLong(KEY_START, 0L),
                steps = bundle.getInt(KEY_STEPS, 0),
                cadenceSpm = bundle.getDouble(KEY_CADENCE, 0.0),
                stepTimeCvPercent = bundle.getDouble(KEY_CV, 0.0),
                contactMs = bundle.getNullableDouble(KEY_CONTACT),
                flightMs = bundle.getNullableDouble(KEY_FLIGHT),
                impactG = bundle.getDouble(KEY_IMPACT, 0.0),
                swingDeg = bundle.getNullableDouble(KEY_SWING),
                forearmTiltDeg = bundle.getNullableDouble(KEY_TILT),
                impactAsymmetryPercent = bundle.getNullableDouble(KEY_IMPACT_ASYM),
                contactAsymmetryPercent = bundle.getNullableDouble(KEY_CONTACT_ASYM),
            )
        }
    }

    fun toBundle(): Bundle = Bundle().apply {
        putLong(KEY_WORKOUT, workoutStartMillis)
        if (deviceId != null) putString(KEY_DEVICE, deviceId)
        putParcelableArrayList(KEY_MINUTES, ArrayList(minutes.map(Minute::toBundle)))
    }

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeFields(toBundle())

    companion object {
        /**
         * The most runs one answer carries, so it stays well under the binder's transaction
         * limit: a run of a few hours is a few hundred minutes of eleven numbers. A client that
         * gets this many asks again after the last one's start.
         */
        const val MAX_PER_ANSWER: Int = 20

        /** The most minutes one run carries: a day. */
        const val MAX_MINUTES: Int = 24 * 60

        private const val KEY_WORKOUT = "workoutStartMillis"
        private const val KEY_DEVICE = "deviceId"
        private const val KEY_MINUTES = "minutes"

        @Suppress("DEPRECATION")
        fun fromBundle(bundle: Bundle): OpenLinkRunDynamics = OpenLinkRunDynamics(
            workoutStartMillis = bundle.getLong(KEY_WORKOUT, 0L),
            deviceId = bundle.getString(KEY_DEVICE),
            minutes = bundle.getParcelableArrayList<Bundle>(KEY_MINUTES).orEmpty().take(MAX_MINUTES).map(Minute::fromBundle),
        )

        @JvmField
        val CREATOR: Parcelable.Creator<OpenLinkRunDynamics> = parcelableCreator(::fromBundle) { arrayOfNulls(it) }
    }
}
