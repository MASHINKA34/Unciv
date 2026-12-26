package com.unciv.online

import com.unciv.logic.city.City
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

object SpiritWorkers {
    @Readonly
    fun cityFor(unit: MapUnit): City? {
        if (unit.name != Gravediggers.NAME || !unit.hasMovement() || !unit.civ.tech.isResearched("Theology")) return null
        val tile = unit.getTile()
        return tile.getCity()?.takeIf { tile.isCityCenter() && it.civ == unit.civ && tile.civilianUnit === unit }
    }

    @Readonly
    fun available(city: City, tile: Tile) = tile in city.getWorkableTiles() &&
        !tile.providesYield() && !tile.isBlockaded() && !tile.stats.getTileStats(city, city.civ).isEmpty()

    @Readonly
    fun hasSpace(city: City) = city.getWorkableTiles().count { available(city, it) } >
        city.spiritSlots - city.spiritTiles.size

    fun assign(city: City, target: Tile, sacrifice: Int? = null, from: Tile? = null): Boolean {
        val unit = city.getCenterTile().civilianUnit
        val reason = when {
            !available(city, target) -> "target unavailable"
            sacrifice != null && (unit == null || unit.id != sacrifice || cityFor(unit) != city) -> "worker unavailable"
            sacrifice != null && !hasSpace(city) -> "no additional slot"
            from != null && from.position !in city.spiritTiles -> "assignment changed"
            from == null && sacrifice == null && city.spiritSlots <= city.spiritTiles.size -> "no free slot"
            else -> null
        }
        if (reason != null) {
            Log.warn(OnlineLogTags.army, "Turn %d city %s worker %s target %s refused: %s",
                city.civ.gameInfo.turns, city.id, sacrifice, target.position, reason)
            return false
        }
        if (sacrifice != null) {
            unit!!.destroy()
            city.spiritSlots++
        } else if (from != null) city.spiritTiles.remove(from.position)
        city.spiritTiles.add(target.position)
        city.cityStats.update()
        Log.info(OnlineLogTags.army, "Turn %d city %s worker %s spirit %s -> %s assigned %d/%d",
            city.civ.gameInfo.turns, city.id, sacrifice, from?.position, target.position, city.spiritTiles.size, city.spiritSlots)
        return true
    }

    fun clear(city: City) {
        if (city.spiritSlots == 0) return
        Log.info(OnlineLogTags.army, "Turn %d city %s transferred, removing %d spirit slots",
            city.civ.gameInfo.turns, city.id, city.spiritSlots)
        city.spiritSlots = 0
        city.spiritTiles.clear()
    }
}
