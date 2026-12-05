package tech.mmarca.openlink

import android.os.ParcelFileDescriptor
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OpenLinkElevationTilesTest {

    private val small = OpenLinkElevationTile.SIZE_THREE_ARC_SECONDS
    private val large = OpenLinkElevationTile.SIZE_ONE_ARC_SECOND
    private val at = 1_800_000_000_000L

    /** A descriptor that only remembers whether it was closed: the JVM has no real one. */
    private class FakeDescriptor : ParcelFileDescriptor(null as ParcelFileDescriptor?) {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private fun tile(latitude: Int, longitude: Int, descriptor: ParcelFileDescriptor? = null) =
        OpenLinkElevationTile(latitude, longitude, small, at, descriptor)

    @Test
    fun `only a cell on the globe with one of the two grid sizes and a time crosses`() {
        val tiles = OpenLinkElevationTiles(
            listOf(
                tile(45, 7),
                OpenLinkElevationTile(-90, -180, large, at),
                tile(90, 7),
                tile(45, 180),
                OpenLinkElevationTile(45, 8, small + 1, at),
                OpenLinkElevationTile(45, 9, small, 0),
            ),
        )

        assertThat(tiles.valid().tiles).containsExactly(tile(45, 7), OpenLinkElevationTile(-90, -180, large, at)).inOrder()
    }

    @Test
    fun `a cell is named once, the first time, and the other's file is closed`() {
        val second = FakeDescriptor()
        val tiles = OpenLinkElevationTiles(listOf(tile(45, 7), OpenLinkElevationTile(45, 7, large, at, second)))

        assertThat(tiles.valid().tiles).containsExactly(tile(45, 7))
        assertThat(second.closed).isTrue()
    }

    @Test
    fun `a set names no more tiles than the limit`() {
        val many = OpenLinkElevationTiles((0 until OpenLinkElevationTiles.MAX_TILES + 5).map { tile(it % 90, it / 90) })

        assertThat(many.valid().tiles).hasSize(OpenLinkElevationTiles.MAX_TILES)
    }

    @Test
    fun `a call hands over no more files than the limit, and the rest stay named`() {
        val descriptors = List(OpenLinkElevationTiles.MAX_DESCRIPTORS + 2) { FakeDescriptor() }
        val tiles = OpenLinkElevationTiles(descriptors.mapIndexed { index, descriptor -> tile(45, index, descriptor) })

        val valid = tiles.valid()

        assertThat(valid.tiles).hasSize(descriptors.size)
        assertThat(valid.tiles.count { it.descriptor != null }).isEqualTo(OpenLinkElevationTiles.MAX_DESCRIPTORS)
        assertThat(descriptors.map { it.closed }).isEqualTo(List(OpenLinkElevationTiles.MAX_DESCRIPTORS) { false } + listOf(true, true))
    }

    @Test
    fun `an invalid tile's file is closed`() {
        val descriptor = FakeDescriptor()

        assertThat(OpenLinkElevationTiles(listOf(tile(91, 7, descriptor))).valid().tiles).isEmpty()
        assertThat(descriptor.closed).isTrue()
    }

    @Test
    fun `a file is the same by its cell, its size and its time to the second`() {
        val held = tile(45, 7)

        assertThat(held.sameFileAs(held.copy(modifiedAtMillis = at + 999))).isTrue()
        assertThat(held.sameFileAs(held.copy(modifiedAtMillis = at + 1_000))).isFalse()
        assertThat(held.sameFileAs(held.copy(sizeBytes = large))).isFalse()
        assertThat(held.sameFileAs(tile(45, 8))).isFalse()
    }

    @Test
    fun `closing closes every file, and a set without descriptors names the same tiles`() {
        val descriptor = FakeDescriptor()
        val tiles = OpenLinkElevationTiles(listOf(tile(45, 7, descriptor), tile(45, 8)))

        assertThat(tiles.withoutDescriptors().tiles).containsExactly(tile(45, 7), tile(45, 8)).inOrder()
        tiles.closeDescriptors()
        assertThat(descriptor.closed).isTrue()
    }
}
