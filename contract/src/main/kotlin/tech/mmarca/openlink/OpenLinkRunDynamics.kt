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
 *
 * On the wire the minutes are columns, an array per figure, so a long run stays small: about
 * 90 bytes a minute. An unknown figure is NaN in its column.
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
    )

    fun toBundle(): Bundle = Bundle().apply {
        val kept = minutes.take(MAX_MINUTES)
        putLong(KEY_WORKOUT, workoutStartMillis)
        if (deviceId != null) putString(KEY_DEVICE, deviceId)
        putLongArray(KEY_START, LongArray(kept.size) { kept[it].startMillis })
        putIntArray(KEY_STEPS, IntArray(kept.size) { kept[it].steps })
        putDoubleArray(KEY_CADENCE, kept.column { it.cadenceSpm })
        putDoubleArray(KEY_CV, kept.column { it.stepTimeCvPercent })
        putDoubleArray(KEY_CONTACT, kept.column { it.contactMs })
        putDoubleArray(KEY_FLIGHT, kept.column { it.flightMs })
        putDoubleArray(KEY_IMPACT, kept.column { it.impactG })
        putDoubleArray(KEY_SWING, kept.column { it.swingDeg })
        putDoubleArray(KEY_TILT, kept.column { it.forearmTiltDeg })
        putDoubleArray(KEY_IMPACT_ASYM, kept.column { it.impactAsymmetryPercent })
        putDoubleArray(KEY_CONTACT_ASYM, kept.column { it.contactAsymmetryPercent })
    }

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeFields(toBundle())

    companion object {
        /** The most minutes one run carries: a day. */
        const val MAX_MINUTES: Int = 24 * 60

        /**
         * The most minutes one answer carries, across its runs: about 130 KB, well under the
         * binder's transaction limit, and room for the longest run on its own.
         */
        const val MAX_MINUTES_PER_ANSWER: Int = MAX_MINUTES

        private const val KEY_WORKOUT = "workoutStartMillis"
        private const val KEY_DEVICE = "deviceId"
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

        /**
         * The answer to `getRunDynamics(sinceMillis)`: the runs that started after [sinceMillis],
         * oldest first, each cut to [MAX_MINUTES], until [MAX_MINUTES_PER_ANSWER] minutes are in.
         * The first run always goes in, and so does every run that started with the last one in
         * (two watches on one run), since the next question starts after that time. Empty when
         * nothing is left: that ends a client's reading.
         */
        fun page(runs: List<OpenLinkRunDynamics>, sinceMillis: Long): List<OpenLinkRunDynamics> {
            val answer = ArrayList<OpenLinkRunDynamics>()
            var minutes = 0
            for (run in runs.filter { it.workoutStartMillis > sinceMillis }.sortedBy { it.workoutStartMillis }) {
                val cut = if (run.minutes.size > MAX_MINUTES) run.copy(minutes = run.minutes.take(MAX_MINUTES)) else run
                val sameStart = answer.lastOrNull()?.workoutStartMillis == run.workoutStartMillis
                if (answer.isNotEmpty() && !sameStart && minutes + cut.minutes.size > MAX_MINUTES_PER_ANSWER) break
                answer += cut
                minutes += cut.minutes.size
            }
            return answer
        }

        /** Reads what a writer one version apart sent too: a missing column is zero, or unknown where a figure may be. */
        fun fromBundle(bundle: Bundle): OpenLinkRunDynamics {
            val starts = bundle.getLongArray(KEY_START) ?: LongArray(0)
            val steps = bundle.getIntArray(KEY_STEPS)
            val cadence = bundle.getDoubleArray(KEY_CADENCE)
            val cv = bundle.getDoubleArray(KEY_CV)
            val contact = bundle.getDoubleArray(KEY_CONTACT)
            val flight = bundle.getDoubleArray(KEY_FLIGHT)
            val impact = bundle.getDoubleArray(KEY_IMPACT)
            val swing = bundle.getDoubleArray(KEY_SWING)
            val tilt = bundle.getDoubleArray(KEY_TILT)
            val impactAsym = bundle.getDoubleArray(KEY_IMPACT_ASYM)
            val contactAsym = bundle.getDoubleArray(KEY_CONTACT_ASYM)
            return OpenLinkRunDynamics(
                workoutStartMillis = bundle.getLong(KEY_WORKOUT, 0L),
                deviceId = bundle.getString(KEY_DEVICE),
                minutes = List(minOf(starts.size, MAX_MINUTES)) { i ->
                    Minute(
                        startMillis = starts[i],
                        steps = steps?.getOrNull(i) ?: 0,
                        cadenceSpm = cadence.known(i) ?: 0.0,
                        stepTimeCvPercent = cv.known(i) ?: 0.0,
                        contactMs = contact.known(i),
                        flightMs = flight.known(i),
                        impactG = impact.known(i) ?: 0.0,
                        swingDeg = swing.known(i),
                        forearmTiltDeg = tilt.known(i),
                        impactAsymmetryPercent = impactAsym.known(i),
                        contactAsymmetryPercent = contactAsym.known(i),
                    )
                },
            )
        }

        @JvmField
        val CREATOR: Parcelable.Creator<OpenLinkRunDynamics> = parcelableCreator(::fromBundle) { arrayOfNulls(it) }

        private fun List<Minute>.column(value: (Minute) -> Double?): DoubleArray =
            DoubleArray(size) { value(this[it]) ?: Double.NaN }

        private fun DoubleArray?.known(i: Int): Double? = this?.getOrNull(i)?.takeUnless { it.isNaN() }
    }
}
