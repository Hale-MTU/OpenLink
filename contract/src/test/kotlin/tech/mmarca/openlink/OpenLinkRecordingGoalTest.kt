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
    fun `text of another shape is no goal`() {
        for (text in listOf(null, "", "TIME:1800", "time:", "time:-5", "time:1800 ", "time:1234567", "a:1:2:3:4", "time;1800")) {
            assertThat(OpenLinkRecordingRequest.isGoal(text)).isFalse()
        }
    }
}
