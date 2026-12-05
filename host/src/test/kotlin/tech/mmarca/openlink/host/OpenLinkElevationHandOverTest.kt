package tech.mmarca.openlink.host

import android.os.ParcelFileDescriptor
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import tech.mmarca.openlink.OpenLinkElevationTile
import tech.mmarca.openlink.OpenLinkElevationTiles

class OpenLinkElevationHandOverTest {

    private val at = 1_800_000_000_000L
    private val log = mutableListOf<String>()
    private val handedOver = mutableListOf<OpenLinkElevationTiles>()

    private class FakeDescriptor : ParcelFileDescriptor(null as ParcelFileDescriptor?) {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private fun tile(latitude: Int, longitude: Int, descriptor: ParcelFileDescriptor? = null) =
        OpenLinkElevationTile(latitude, longitude, OpenLinkElevationTile.SIZE_THREE_ARC_SECONDS, at, descriptor)

    private fun handOver(received: OpenLinkElevationTiles, fails: Boolean = false) =
        handOverElevationTiles(received, { log += it }) {
            if (fails) error("storage not ready")
            handedOver += it
        }

    @Test
    fun `the tiles go to the host app with their files, and its publish is the answer`() {
        val descriptor = FakeDescriptor()
        val tiles = OpenLinkElevationTiles(listOf(tile(45, 7, descriptor), tile(45, 8)))

        assertThat(handOver(tiles)).isFalse()
        assertThat(handedOver).containsExactly(tiles)
        assertThat(descriptor.closed).isFalse()
        assertThat(log).isEmpty()
    }

    @Test
    fun `an empty set goes over too, since a client that holds none says so`() {
        assertThat(handOver(OpenLinkElevationTiles.EMPTY)).isFalse()
        assertThat(handedOver).containsExactly(OpenLinkElevationTiles.EMPTY)
    }

    @Test
    fun `only the valid ones go over, and the dropped ones are counted, not named`() {
        val received = OpenLinkElevationTiles(listOf(tile(45, 7), tile(95, 7), tile(45, 7)))

        assertThat(handOver(received)).isFalse()
        assertThat(handedOver.single().tiles).containsExactly(tile(45, 7))
        assertThat(log).containsExactly("dropped 2 elevation tiles")
    }

    @Test
    fun `when the host app throws the files are closed and the library answers`() {
        val descriptor = FakeDescriptor()

        assertThat(handOver(OpenLinkElevationTiles(listOf(tile(45, 7, descriptor))), fails = true)).isTrue()
        assertThat(descriptor.closed).isTrue()
        assertThat(log).containsExactly("the host app refused elevation tiles: IllegalStateException")
    }
}
