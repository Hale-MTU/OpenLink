package tech.mmarca.openlink

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OpenLinkEcgRecordingTest {

    private fun ecg(start: Long, samples: Int, device: String = "w1") =
        OpenLinkEcgRecording(start, device, 500, ShortArray(samples) { (it % 300).toShort() }, 62, OpenLinkEcgRecording.RHYTHM_REGULAR)

    @Test
    fun `a page holds the recordings after the time asked, oldest first, up to its samples`() {
        val all = listOf(ecg(5_000, 15_000), ecg(1_000, 15_000), ecg(3_000, 15_000), ecg(7_000, 15_000), ecg(9_000, 15_000))

        val page = OpenLinkEcgRecording.page(all, sinceMillis = 1_000)

        // Four half-minute recordings fill the page's samples; the fifth would not fit.
        assertThat(page.map { it.startMillis }).containsExactly(3_000L, 5_000L, 7_000L, 9_000L).inOrder()
        assertThat(OpenLinkEcgRecording.page(all + ecg(11_000, 15_000), sinceMillis = 1_000).map { it.startMillis })
            .containsExactly(3_000L, 5_000L, 7_000L, 9_000L).inOrder()
        assertThat(OpenLinkEcgRecording.page(all, sinceMillis = 9_000)).isEmpty()
    }

    @Test
    fun `the first recording always goes in, and two wearables at one time stay together`() {
        val long = ecg(1_000, OpenLinkEcgRecording.MAX_SAMPLES)
        assertThat(OpenLinkEcgRecording.page(listOf(long, ecg(2_000, 10)), 0).map { it.startMillis }).containsExactly(1_000L)
        assertThat(OpenLinkEcgRecording.page(listOf(long, ecg(1_000, 10, device = "w2")), 0)).hasSize(2)
    }

    @Test
    fun `a rhythm this version does not know reads as none`() {
        assertThat(OpenLinkEcgRecording.knownRhythm(OpenLinkEcgRecording.RHYTHM_IRREGULAR)).isEqualTo("IRREGULAR")
        assertThat(OpenLinkEcgRecording.knownRhythm("FLUTTER")).isNull()
        assertThat(OpenLinkEcgRecording.knownRhythm(null)).isNull()
    }
}
