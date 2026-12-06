package tech.mmarca.openlink

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OpenLinkRunDynamicsTest {

    private fun run(start: Long, minutes: Int, device: String = "w1") = OpenLinkRunDynamics(
        start,
        device,
        List(minutes) { OpenLinkRunDynamics.Minute(start + it * 60_000L, 150, 150.0, 3.0, null, null, 5.0, null, null, null, null) },
    )

    @Test
    fun `a page holds the runs after the time asked, oldest first, up to its minutes`() {
        val runs = listOf(run(5_000, 700), run(1_000, 30), run(3_000, 700), run(9_000, 50))

        val page = OpenLinkRunDynamics.page(runs, sinceMillis = 1_000)

        // 700 + 700 fit in a day's minutes; the third would not.
        assertThat(page.map { it.workoutStartMillis }).containsExactly(3_000L, 5_000L).inOrder()
        assertThat(OpenLinkRunDynamics.page(runs, sinceMillis = 9_000)).isEmpty()
    }

    @Test
    fun `the first run always goes in, cut to a day`() {
        val page = OpenLinkRunDynamics.page(listOf(run(1_000, OpenLinkRunDynamics.MAX_MINUTES + 30), run(2_000, 1)), sinceMillis = 0)

        assertThat(page.map { it.minutes.size }).containsExactly(OpenLinkRunDynamics.MAX_MINUTES)
    }

    @Test
    fun `two watches on one run stay in one page, since the next starts after it`() {
        val runs = listOf(run(1_000, 1_000), run(2_000, 400, "w1"), run(2_000, 400, "w2"), run(3_000, 1))

        val page = OpenLinkRunDynamics.page(runs, sinceMillis = 0)

        assertThat(page.map { it.workoutStartMillis to it.deviceId }).containsExactly(1_000L to "w1", 2_000L to "w1", 2_000L to "w2").inOrder()
    }
}
