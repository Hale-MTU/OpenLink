package tech.mmarca.openlink

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** A recording's progress keeps only figures a sensor could give. */
class OpenLinkRecordingProgressTest {

    @Test
    fun `a figure not a number, below zero or beyond any workout is dropped, the rest kept`() {
        val progress = OpenLinkRecordingProgress(
            "s", 1, OpenLinkRecordingPhase.RECORDING, elapsedSeconds = -3,
            distanceMetres = Double.NaN, speedMetresPerSecond = -1.0, averageSpeedMetresPerSecond = 0.55,
            activeKcal = 1e9, totalKcal = 17.1, ascentMetres = Double.POSITIVE_INFINITY, descentMetres = 4.0,
        )

        val valid = progress.valid()

        assertThat(valid.elapsedSeconds).isEqualTo(0)
        assertThat(valid.distanceMetres).isNull()
        assertThat(valid.speedMetresPerSecond).isNull()
        assertThat(valid.activeKcal).isNull()
        assertThat(valid.ascentMetres).isNull()
        assertThat(valid.averageSpeedMetresPerSecond).isEqualTo(0.55)
        assertThat(valid.totalKcal).isEqualTo(17.1)
        assertThat(valid.descentMetres).isEqualTo(4.0)
    }
}
