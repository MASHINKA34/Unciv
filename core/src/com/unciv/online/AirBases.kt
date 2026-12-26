package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, stage 4: improvements with [UniqueType.AirBase] ("Can base up to [4] air units", the Fort) as air bases.
 *
 * - Own air units (aircraft, missiles, drones - all share the places) may land in an unpillaged one in own territory, as in a city.
 *   They are "based" there: [MapUnit.isTransported] is false (air units outside cities are otherwise on a carrier).
 * - An enemy military unit entering the tile destroys them ([onMilitaryUnitEntered]), as when a city is captured.
 * - Pillaged, or the tile is no longer own territory: the based units stay and may fly off, new ones cannot land.
 * - The AI does nothing special, its air units may land in forts through the normal movement.
 *
 * Decisions of the user 2026-11-29. Logged with the tag `UncivArmy`.
 */
object AirBases {

    /** How many air units the improvement of [tile] can base, 0 if none (no improvement, pillaged, a city center) */
    @Readonly
    fun getCapacity(tile: Tile): Int {
        if (tile.isCityCenter()) return 0
        val improvement = tile.getUnpillagedTileImprovement() ?: return 0
        return improvement.getMatchingUniques(UniqueType.AirBase, tile.stateThisTile)
            .maxOfOrNull { it.params[0].toInt() } ?: 0
    }

    /** `true` if [tile] is an air base [civ] may land in: an unpillaged improvement with the unique in its own territory */
    @Readonly
    fun isAirBaseOf(tile: Tile, civ: Civilization): Boolean = getCapacity(tile) > 0 && tile.getOwner() == civ

    /** Air units based (not carried) on a tile outside cities */
    @Readonly
    fun getBasedUnits(tile: Tile): List<MapUnit> =
        if (tile.isCityCenter()) emptyList() else tile.airUnits.filter { !it.isTransported }

    /** `true` if [unit] may land at the air base [tile]: own base with a free place ([unit] itself is not counted) */
    @Readonly
    fun canBaseAt(unit: MapUnit, tile: Tile): Boolean {
        if (!isAirBaseOf(tile, unit.civ)) return false
        return getBasedUnits(tile).count { it != unit } < getCapacity(tile)
    }

    /** Called when [unit] has just been put into [tile]'s air units: based there if it may be, else carried as before */
    fun onAirUnitPutInTile(unit: MapUnit, tile: Tile): Boolean {
        if (!canBaseAt(unit, tile)) return false
        unit.isTransported = false
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) based at the %s at %s (%d/%d)",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, tile.improvement, tile.position,
            getBasedUnits(tile).size, getCapacity(tile))
        return true
    }

    /** A military unit of [enteringUnit]'s civ entered [tile]: the air units based there of civs at war with it are destroyed */
    fun onMilitaryUnitEntered(enteringUnit: MapUnit, tile: Tile) {
        if (!enteringUnit.isMilitary() || tile.isCityCenter()) return
        val enemyAirUnits = getBasedUnits(tile).filter { it.civ != enteringUnit.civ && it.civ.isAtWarWith(enteringUnit.civ) }
        if (enemyAirUnits.isEmpty()) return
        for (airUnit in enemyAirUnits) {
            Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) of %s based at %s destroyed by entering %s (id %d)",
                enteringUnit.civ.gameInfo.turns, enteringUnit.civ.civID, airUnit.name, airUnit.id, airUnit.civ.civID,
                tile.position, enteringUnit.name, enteringUnit.id)
            airUnit.civ.addNotification("Our [${airUnit.name}] based at the [${tile.improvement}] was destroyed by an enemy [${enteringUnit.name}]",
                LocationAction(tile.position), NotificationCategory.War, airUnit.name, NotificationIcon.Death, enteringUnit.name)
            enteringUnit.civ.addNotification("Our [${enteringUnit.name}] destroyed an enemy [${airUnit.name}] at the [${tile.improvement}]",
                LocationAction(tile.position), NotificationCategory.War, enteringUnit.name, NotificationIcon.Death, airUnit.name)
            DeathScience.destroy(airUnit, "airbase overrun")
        }
    }
}
