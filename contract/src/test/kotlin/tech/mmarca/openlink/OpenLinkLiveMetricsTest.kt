package tech.mmarca.openlink

import android.os.Bundle
import android.os.Parcel
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OpenLinkLiveMetricsTest {

    private fun <T : android.os.Parcelable> roundTrip(value: T, creator: android.os.Parcelable.Creator<T>): T {
        val parcel = Parcel.obtain()
        return try {
            value.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            creator.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private val full = OpenLinkLiveMetrics(
        elapsedSeconds = 1234, heartRateBpm = 152, zone = 3, distanceMeters = 5400, speedDmPerSecond = 28,
        altitudeMeters = 412, stepIndex = 2, stepRemainingSeconds = 45, lapCount = 3, atMillis = 1_800_000_000_000L,
    )

    @Test
    fun `live metrics survive a parcel with every field`() {
        assertThat(roundTrip(full, OpenLinkLiveMetrics.CREATOR)).isEqualTo(full)
    }

    @Test
    fun `a missing figure stays null, not zero`() {
        val sparse = OpenLinkLiveMetrics(elapsedSeconds = 60, heartRateBpm = null, atMillis = 5)
        val back = roundTrip(sparse, OpenLinkLiveMetrics.CREATOR)

        assertThat(back).isEqualTo(sparse)
        assertThat(back.heartRateBpm).isNull()
        assertThat(back.distanceMeters).isNull()
        assertThat(OpenLinkLiveMetrics().isEmpty).isTrue()
    }

    @Test
    fun `a figure outside what a workout reaches is dropped, not clamped`() {
        val wild = full.copy(heartRateBpm = 400, zone = 9, distanceMeters = -1, altitudeMeters = 20_000, speedDmPerSecond = 99_999)
        val valid = wild.valid()

        assertThat(valid.heartRateBpm).isNull()
        assertThat(valid.zone).isNull()
        assertThat(valid.distanceMeters).isNull()
        assertThat(valid.altitudeMeters).isNull()
        assertThat(valid.speedDmPerSecond).isNull()
        assertThat(valid.elapsedSeconds).isEqualTo(1234)
    }

    @Test
    fun `metrics from a newer sender with an unknown key still read`() {
        val bundle = full.toBundle().apply { putInt("futureField", 7) }

        assertThat(OpenLinkLiveMetrics.fromBundle(bundle)).isEqualTo(full)
    }

    @Test
    fun `the new request fields survive a parcel, and an old request has none`() {
        val request = OpenLinkRecordingRequest(
            "s1", deviceId = "w1", mode = OpenLinkRecordingMode.RECORD,
            maxHeartRateBpm = 190, zoneBounds = listOf(100, 120, 140, 160, 175), units = OpenLinkUnits.IMPERIAL,
        )
        val back = roundTrip(request, OpenLinkRecordingRequest.CREATOR)
        assertThat(back.maxHeartRateBpm).isEqualTo(190)
        assertThat(back.zoneBounds).containsExactly(100, 120, 140, 160, 175).inOrder()
        assertThat(back.units).isEqualTo(OpenLinkUnits.IMPERIAL)

        val old = OpenLinkRecordingRequest.fromBundle(Bundle().apply { putString("sessionId", "s2") })
        assertThat(old.maxHeartRateBpm).isNull()
        assertThat(old.zoneBounds).isEmpty()
        assertThat(old.units).isNull()
    }

    @Test
    fun `zone bounds that do not rise, or are implausible, are no bounds at all`() {
        assertThat(OpenLinkRecordingRequest.validZoneBounds(listOf(100, 100, 140))).isEmpty()
        assertThat(OpenLinkRecordingRequest.validZoneBounds(listOf(10, 120))).isEmpty()
        assertThat(OpenLinkRecordingRequest.validZoneBounds(List(7) { 100 + it * 10 })).isEmpty()
        assertThat(OpenLinkRecordingRequest.validZoneBounds(listOf(100, 120))).containsExactly(100, 120).inOrder()
    }

    @Test
    fun `the new features are named, and a feature an old reader does not know is skipped`() {
        val device = OpenLinkDevice(
            "w1", "Watch", OpenLinkDeviceKind.WATCH, OpenLinkIntegration.GARMIN, OpenLinkConnection.CONNECTED,
            recordingFeatures = setOf(OpenLinkRecordingFeature.GPS, OpenLinkRecordingFeature.LIVE_METRICS, OpenLinkRecordingFeature.LAP),
        )
        val back = roundTrip(device, OpenLinkDevice.CREATOR)
        assertThat(back.recordingFeatures).containsExactly(OpenLinkRecordingFeature.GPS, OpenLinkRecordingFeature.LIVE_METRICS, OpenLinkRecordingFeature.LAP)

        // A version 6 reader meets names it does not have: getEnumSet skips them.
        val future = device.toBundle().apply { putStringArrayList("recordingFeatures", arrayListOf("GPS", "TELEPATHY")) }
        assertThat(OpenLinkDevice.fromBundleOrNull(future)!!.recordingFeatures).containsExactly(OpenLinkRecordingFeature.GPS)
    }
}
