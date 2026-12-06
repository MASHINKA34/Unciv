package com.unciv.online

import com.unciv.logic.map.tile.Tile
import yairm210.purity.annotations.Readonly
import kotlin.math.sqrt

/**
 * Unciv Online (edits after stage 8, pack 5): "the 4-tile zone" of Kirill's "2×2" area attacks - the B-4 salvo, the grenade of
 * the Guards, the high-explosive shell of the KV-2. A hex map has no squares, so the zone is a rhombus of 4 tiles along the line
 * of the strike (decision of the user 2026-12-06): the target tile and the 3 tiles nearest to a point [DEPTH] tiles behind the
 * target on the line from the striking unit. Struck straight along a row of tiles this is the target, the two tiles behind it
 * and the one behind those; struck between two rows - the target, the two tiles behind it and the one farther behind both.
 */
object AreaStrikes {
    /** Where the zone is centred, in tiles behind the target. Below 1, so the tiles straight behind and at the sides never tie */
    const val DEPTH = 0.9f
    const val ZONE_SIZE = 4

    /** The 4-tile zone of a strike from [from] at [target] (see [AreaStrikes]); just [target] if both are the same tile */
    @Readonly
    fun getZone(from: Tile, target: Tile): List<Tile> {
        val line = RocketVolleys.getOffset(from, target)
        val length = sqrt(line.x * line.x + line.y * line.y)
        if (length == 0f) return listOf(target)
        val centreX = line.x / length * DEPTH
        val centreY = line.y / length * DEPTH
        val behind = target.getTilesInDistance(2)
            .filter { it != target }
            .map { tile ->
                val offset = RocketVolleys.getOffset(target, tile)
                val dx = offset.x - centreX
                val dy = offset.y - centreY
                tile to dx * dx + dy * dy
            }
            .sortedWith(compareBy<Pair<Tile, Float>> { it.second }.thenBy { it.first.position.x }.thenBy { it.first.position.y })
            .take(ZONE_SIZE - 1)
            .map { it.first }
        return listOf(target) + behind
    }
}
