package tech.mmarca.openlink.host

import tech.mmarca.openlink.OpenLinkElevationTiles

/**
 * Hands a caller's elevation tiles to the host app (version 4): only the valid ones, and an
 * empty set too, since a client that holds none says so. Returns whether the library must
 * answer the caller itself, which it must when the app threw; its descriptors are closed then.
 * Otherwise the app's publish is the answer, and the descriptors are the app's to close.
 * [log] gets counts and an exception's class, never a cell.
 */
internal fun handOverElevationTiles(
    received: OpenLinkElevationTiles,
    log: (String) -> Unit,
    handOver: (OpenLinkElevationTiles) -> Unit,
): Boolean {
    val valid = received.valid()
    val dropped = received.tiles.size - valid.tiles.size
    if (dropped > 0) log("dropped $dropped elevation tiles")
    return runCatching { handOver(valid) }
        .onFailure {
            valid.closeDescriptors()
            log("the host app refused elevation tiles: ${it.javaClass.simpleName}")
        }
        .isFailure
}
