package tech.mmarca.openlink

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** A recorded workout's goal crosses only in its shape: a name and up to three numbers. */
class OpenLinkRecordingGoalTest {

    @Test
    fun `every goal the wearable knows has the shape`() {
        for (goal in listOf("time:1800", "distance:5000", "calories:400", "zone:2", "pace:10000:3300", "interval:60:60:8")) {
            assertThat(OpenLinkRecordingRequest.isGoal(goal)).isTrue()
        }
    }

    @Test
    fun `a plan of steps has the shape`() {
        assertThat(OpenLinkRecordingRequest.isGoal("steps:d2000:d3000p240-299:d2000:d3000p240-299:d2000")).isTrue()
        assertThat(OpenLinkRecordingRequest.isGoal("steps:t600p300-300")).isTrue()
        for (text in listOf("steps:", "steps:x100", "steps:d2000p240", "steps:d2000p24-29", "steps:d2000p299-240", "steps:d1234567", "steps:d100:")) {
            assertThat(OpenLinkRecordingRequest.isGoal(text)).isFalse()
        }
        assertThat(OpenLinkRecordingRequest.isGoal("steps" + ":t60".repeat(21))).isFalse()
    }

    @Test
    fun `text of another shape is no goal`() {
        for (text in listOf(null, "", "TIME:1800", "time:", "time:-5", "time:1800 ", "time:1234567", "a:1:2:3:4", "time;1800")) {
            assertThat(OpenLinkRecordingRequest.isGoal(text)).isFalse()
        }
    }
}
