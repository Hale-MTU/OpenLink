package tech.mmarca.openlink

import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable

/**
 * One ECG recorded on a wearable (version 5, capability [OpenLink.CAPABILITY_ECG]): its trace and
 * what the wearable read from it. Health Connect has no record type for an ECG.
 *
 * A wrist ECG is one lead, finger to wrist. [rhythm] is the wearable's own description of the
 * trace, not checked against clinical recordings and not a finding; a client shows it as such.
 *
 * The trace is microvolts as 16-bit integers, [MISSING] for a sample not got: 30 seconds at
 * 500 Hz are 30 KB. Its shape and timing are the recording's, its height is not calibrated: the
 * host may scale each recording, so no amplitude is read off it, nor compared between recordings.
 */
data class OpenLinkEcgRecording(
    val startMillis: Long,
    /** The device that recorded it, as [OpenLinkDevice.id]; null if unknown. */
    val deviceId: String?,
    val sampleRateHz: Int,
    val microvolts: ShortArray,
    /** The heart rate the wearable counted on the trace; null when it found too few beats. */
    val bpm: Int?,
    /** One of [RHYTHMS], or null when the wearable gave none or one this version does not know. */
    val rhythm: String?,
) : Parcelable {

    fun toBundle(): Bundle = Bundle().apply {
        putLong(KEY_START, startMillis)
        if (deviceId != null) putString(KEY_DEVICE, deviceId)
        putInt(KEY_RATE, sampleRateHz)
        putShortArray(KEY_TRACE, if (microvolts.size > MAX_SAMPLES) microvolts.copyOf(MAX_SAMPLES) else microvolts)
        if (bpm != null) putInt(KEY_BPM, bpm)
        if (rhythm != null) putString(KEY_RHYTHM, rhythm)
    }

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeFields(toBundle())

    override fun equals(other: Any?): Boolean = other is OpenLinkEcgRecording && startMillis == other.startMillis &&
        deviceId == other.deviceId && sampleRateHz == other.sampleRateHz && microvolts.contentEquals(other.microvolts) &&
        bpm == other.bpm && rhythm == other.rhythm

    override fun hashCode(): Int = (startMillis.hashCode() * 31 + (deviceId?.hashCode() ?: 0)) * 31 + microvolts.contentHashCode()

    companion object {
        /** A sample not got. */
        const val MISSING: Short = Short.MIN_VALUE

        /** Even beats with a P wave made out before them, as in a sinus rhythm. */
        const val RHYTHM_SINUS_LIKE: String = "SINUS_LIKE"

        /** Even beats, no P wave made out. */
        const val RHYTHM_REGULAR: String = "REGULAR"

        /** The time between beats jumps. */
        const val RHYTHM_IRREGULAR: String = "IRREGULAR"

        /** Too few clean beats to say. */
        const val RHYTHM_UNCLEAR: String = "UNCLEAR"

        val RHYTHMS: Set<String> = setOf(RHYTHM_SINUS_LIKE, RHYTHM_REGULAR, RHYTHM_IRREGULAR, RHYTHM_UNCLEAR)

        /** The most samples one recording carries: two minutes at 500 Hz. */
        const val MAX_SAMPLES: Int = 60_000

        /**
         * The most samples one answer carries, across its recordings: 120 KB, well under the
         * binder's transaction limit, and room for the longest recording on its own.
         */
        const val MAX_SAMPLES_PER_ANSWER: Int = MAX_SAMPLES

        private const val KEY_START = "startMillis"
        private const val KEY_DEVICE = "deviceId"
        private const val KEY_RATE = "sampleRateHz"
        private const val KEY_TRACE = "microvolts"
        private const val KEY_BPM = "bpm"
        private const val KEY_RHYTHM = "rhythm"

        /**
         * The answer to `getEcgRecordings(sinceMillis)`: the recordings that started after
         * [sinceMillis], oldest first, until [MAX_SAMPLES_PER_ANSWER] samples are in. The first
         * always goes in, and so does every one that started with the last one in (two
         * wearables at once), since the next question starts after that time. Empty when nothing
         * is left: that ends a client's reading.
         */
        fun page(recordings: List<OpenLinkEcgRecording>, sinceMillis: Long): List<OpenLinkEcgRecording> {
            val answer = ArrayList<OpenLinkEcgRecording>()
            var samples = 0
            for (recording in recordings.filter { it.startMillis > sinceMillis }.sortedBy { it.startMillis }) {
                val size = minOf(recording.microvolts.size, MAX_SAMPLES)
                val sameStart = answer.lastOrNull()?.startMillis == recording.startMillis
                if (answer.isNotEmpty() && !sameStart && samples + size > MAX_SAMPLES_PER_ANSWER) break
                answer += recording
                samples += size
            }
            return answer
        }

        /** Reads what a writer one version apart sent too: a rhythm this version does not know is none. */
        fun fromBundle(bundle: Bundle): OpenLinkEcgRecording {
            val trace = bundle.getShortArray(KEY_TRACE) ?: ShortArray(0)
            return OpenLinkEcgRecording(
                startMillis = bundle.getLong(KEY_START, 0L),
                deviceId = bundle.getString(KEY_DEVICE),
                sampleRateHz = bundle.getInt(KEY_RATE, 0),
                microvolts = if (trace.size > MAX_SAMPLES) trace.copyOf(MAX_SAMPLES) else trace,
                bpm = if (bundle.containsKey(KEY_BPM)) bundle.getInt(KEY_BPM) else null,
                rhythm = knownRhythm(bundle.getString(KEY_RHYTHM)),
            )
        }

        /** [rhythm] if this version knows it, else null: a later version's description is none here. */
        fun knownRhythm(rhythm: String?): String? = rhythm?.takeIf { it in RHYTHMS }

        @JvmField
        val CREATOR: Parcelable.Creator<OpenLinkEcgRecording> = parcelableCreator(::fromBundle) { arrayOfNulls(it) }
    }
}
