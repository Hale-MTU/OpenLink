package tech.mmarca.openlink

import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable

/**
 * One elevation tile (version 4, capability `elevation`): an SRTM `.hgt` grid of heights over
 * the one-degree cell whose south-west corner is [latitude], [longitude], so 45, 7 is the cell
 * from 45 to 46 N and 7 to 8 E. [sizeBytes] is one of the two grids' sizes and tells them
 * apart; [modifiedAtMillis] is when its holder got the file, which changes when it is replaced.
 *
 * [descriptor] is the file itself, open for reading, on a tile a client hands over. Whoever
 * holds a tile with a descriptor closes it.
 */
data class OpenLinkElevationTile(
    val latitude: Int,
    val longitude: Int,
    val sizeBytes: Long,
    val modifiedAtMillis: Long,
    val descriptor: ParcelFileDescriptor? = null,
) {
    /** A cell on the globe, a size that is one of the two grids, and a time that is set. */
    val isValid: Boolean
        get() = latitude in MIN_LATITUDE..MAX_LATITUDE &&
            longitude in MIN_LONGITUDE..MAX_LONGITUDE &&
            (sizeBytes == SIZE_ONE_ARC_SECOND || sizeBytes == SIZE_THREE_ARC_SECONDS) &&
            modifiedAtMillis > 0L

    /** Whether [other] covers the same cell. */
    fun sameCellAs(other: OpenLinkElevationTile): Boolean =
        latitude == other.latitude && longitude == other.longitude

    /**
     * Whether [other] is this file: the same cell and size, and the same time to the second,
     * since a file system may keep a file's time no finer than that.
     */
    fun sameFileAs(other: OpenLinkElevationTile): Boolean =
        sameCellAs(other) && sizeBytes == other.sizeBytes &&
            modifiedAtMillis / MILLIS_PER_SECOND == other.modifiedAtMillis / MILLIS_PER_SECOND

    fun withoutDescriptor(): OpenLinkElevationTile = if (descriptor == null) this else copy(descriptor = null)

    companion object {
        const val MIN_LATITUDE = -90
        const val MAX_LATITUDE = 89
        const val MIN_LONGITUDE = -180
        const val MAX_LONGITUDE = 179

        /** 3601 x 3601 samples of two bytes: the 1 arc-second grid, about 30 m. */
        const val SIZE_ONE_ARC_SECOND: Long = 3601L * 3601L * 2L

        /** 1201 x 1201 samples of two bytes: the 3 arc-second grid, about 90 m. */
        const val SIZE_THREE_ARC_SECONDS: Long = 1201L * 1201L * 2L

        private const val MILLIS_PER_SECOND = 1000L
    }
}

/**
 * A set of elevation tiles (version 4, capability `elevation`). From a client it is every tile
 * the client holds, a descriptor on the ones it hands over now; from a host it is every tile the
 * host holds, without descriptors. See "Elevation tiles" in docs/spec.md.
 *
 * What crosses the binder is checked with [valid] on both sides before anything uses it.
 */
data class OpenLinkElevationTiles(val tiles: List<OpenLinkElevationTile> = emptyList()) : Parcelable {

    /**
     * Only what may cross: valid tiles, one per cell (the first named), at most [MAX_TILES], and
     * at most [MAX_DESCRIPTORS] descriptors. A tile over the descriptor limit stays named,
     * without its descriptor, so a later call hands it over. Every descriptor left out is closed.
     */
    fun valid(): OpenLinkElevationTiles {
        val kept = ArrayList<OpenLinkElevationTile>()
        val cells = HashSet<Pair<Int, Int>>()
        var descriptors = 0
        for (tile in tiles) {
            val keep = tile.isValid && kept.size < MAX_TILES && cells.add(tile.latitude to tile.longitude)
            if (!keep) {
                tile.closeQuietly()
            } else if (tile.descriptor != null && descriptors >= MAX_DESCRIPTORS) {
                tile.closeQuietly()
                kept += tile.withoutDescriptor()
            } else {
                if (tile.descriptor != null) descriptors++
                kept += tile
            }
        }
        return OpenLinkElevationTiles(kept)
    }

    fun withoutDescriptors(): OpenLinkElevationTiles = OpenLinkElevationTiles(tiles.map { it.withoutDescriptor() })

    /** Closes every descriptor. A descriptor that fails to close is as closed as it gets. */
    fun closeDescriptors() = tiles.forEach { it.closeQuietly() }

    fun toBundle(): Bundle = Bundle().apply {
        putParcelableArrayList(
            KEY_TILES,
            tiles.mapTo(ArrayList()) { tile ->
                Bundle().apply {
                    putInt(KEY_LATITUDE, tile.latitude)
                    putInt(KEY_LONGITUDE, tile.longitude)
                    putLong(KEY_SIZE, tile.sizeBytes)
                    putLong(KEY_MODIFIED_AT, tile.modifiedAtMillis)
                    tile.descriptor?.let { putParcelable(KEY_DESCRIPTOR, it) }
                }
            },
        )
    }

    override fun describeContents(): Int =
        if (tiles.any { it.descriptor != null }) Parcelable.CONTENTS_FILE_DESCRIPTOR else 0

    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeFields(toBundle())

    companion object {
        private const val KEY_TILES = "tiles"
        private const val KEY_LATITUDE = "latitude"
        private const val KEY_LONGITUDE = "longitude"
        private const val KEY_SIZE = "sizeBytes"
        private const val KEY_MODIFIED_AT = "modifiedAtMillis"
        private const val KEY_DESCRIPTOR = "descriptor"

        /** How many tiles a set may name: 256 one-degree cells cover a mountain range several times over. */
        const val MAX_TILES: Int = 256

        /** How many files one call may hand over: each is copied, and a 1 arc-second tile is 26 MB. */
        const val MAX_DESCRIPTORS: Int = 4

        val EMPTY = OpenLinkElevationTiles()

        /** Reads every tile, invalid ones too, so [valid] drops them and closes what they carry. */
        @Suppress("DEPRECATION") // The typed getters are API 33; the library runs from API 26.
        fun fromBundle(bundle: Bundle): OpenLinkElevationTiles = OpenLinkElevationTiles(
            bundle.getParcelableArrayList<Bundle>(KEY_TILES).orEmpty().map { tile ->
                OpenLinkElevationTile(
                    latitude = tile.getInt(KEY_LATITUDE, Int.MIN_VALUE),
                    longitude = tile.getInt(KEY_LONGITUDE, Int.MIN_VALUE),
                    sizeBytes = tile.getLong(KEY_SIZE, 0L),
                    modifiedAtMillis = tile.getLong(KEY_MODIFIED_AT, 0L),
                    descriptor = tile.getParcelable(KEY_DESCRIPTOR) as? ParcelFileDescriptor,
                )
            },
        )

        @JvmField
        val CREATOR: Parcelable.Creator<OpenLinkElevationTiles> = parcelableCreator(::fromBundle) { arrayOfNulls(it) }
    }
}

private fun OpenLinkElevationTile.closeQuietly() {
    runCatching { descriptor?.close() }
}
