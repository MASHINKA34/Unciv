package com.unciv.online

import com.unciv.logic.city.City
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.stats.Stats
import com.unciv.models.translations.tr
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, stage 4: "Work on production" ([UniqueType.WorksOnCityProduction]).
 *
 * A unit with the unique standing in the center of one of its own cities (captured cities and puppets too) may start
 * working on the production: its [MapUnit.action] becomes [UnitActionType.WorkOnProduction] and the city gets the flat
 * Production of the unique in [getBaseStats] ("Worker on production" among the base stats of the city's breakdown, so the
 * city's percentage bonuses apply to it). Any other order or a move ends it. One civilian per tile, so at most one bonus
 * per city. The unit still counts for the unit supply.
 *
 * Decisions of the user 2026-11-29; flat instead of a percentage since pack 6 of the edits after stage 8 (2026-12-07):
 * the Worker +3, the swarms of the Mechanites +2/+4/+6. Logged with the tag `UncivArmy`.
 */
object ProductionWorkers {

    /** Name of the source in the city's Production breakdown */
    const val BONUS_SOURCE = "Worker on production"

    @Readonly
    fun isWorkingOnProduction(unit: MapUnit): Boolean = unit.action == UnitActionType.WorkOnProduction.value

    /** The flat Production [unit] adds to a city it works in, 0 if it cannot work on production at all */
    @Readonly
    fun getBonusProduction(unit: MapUnit): Float = unit.getMatchingUniques(UniqueType.WorksOnCityProduction)
        .sumOf { it.params[0].toDouble() }.toFloat()

    /** Why [unit] cannot work on the production where it stands, `null` if it can */
    @Readonly
    fun getCannotWorkReason(unit: MapUnit): String? {
        val tile = unit.getTile()
        return when {
            getBonusProduction(unit) == 0f -> "This unit cannot work on production"
            !tile.isCityCenter() -> "Only in a city center"
            tile.getCity()!!.civ != unit.civ -> "Only in your own city"
            else -> null
        }
    }

    /** The unit working on the production of [city], if any: the civilian in its center, owned by the city's civ */
    @Readonly
    fun getWorker(city: City): MapUnit? {
        val unit = city.getCenterTile().civilianUnit ?: return null
        if (unit.civ != city.civ || !isWorkingOnProduction(unit)) return null
        return unit
    }

    /** The flat Production [city] gets from a unit working on its production, for the city's base stats */
    @Readonly
    fun getBaseStats(city: City): Stats? {
        val worker = getWorker(city) ?: return null
        val production = getBonusProduction(worker)
        if (production == 0f) return null
        return Stats(production = production)
    }

    /** "Work on production" for a unit that may work where it stands; shown as the current action while it works */
    fun getWorkOnProductionAction(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): UnitAction? {
        if (getBonusProduction(unit) == 0f) return null
        if (getCannotWorkReason(unit) != null) return null
        val production = getBonusProduction(unit).toInt()
        if (isWorkingOnProduction(unit))
            return UnitAction(UnitActionType.WorkOnProduction,
                title = "On production: [+$production] Production".tr(), isCurrentAction = true)
        return UnitAction(UnitActionType.WorkOnProduction,
            title = "{${UnitActionType.WorkOnProduction.value}} (+$production)".tr(),
            action = { startWorking(unit); Unit }.takeIf { unit.hasMovement() })
    }

    /** Starts working on the production of the city [unit] stands in and updates the city's stats */
    fun startWorking(unit: MapUnit): Boolean {
        val reason = getCannotWorkReason(unit)
        val civ = unit.civ
        if (reason != null) {
            Log.warn(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s cannot work on production - %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, reason)
            return false
        }
        val city = unit.getTile().getCity()!!
        unit.action = UnitActionType.WorkOnProduction.value
        city.cityStats.update()
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) works on the production of %s (+%.0f Production), city production now %.1f",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, city.name, getBonusProduction(unit), city.cityStats.currentCityStats.production)
        return true
    }

    /**
     * Before the city's end of turn: the stats of [city] were computed when the worker started; if it has left since
     * (moved away, another order, gone) or started without a stats update, recompute so the production is right.
     */
    fun refreshCityStatsIfChanged(city: City) {
        val hadBonus = city.cityStats.baseStatTree.children.containsKey(BONUS_SOURCE)
        val hasBonus = getBaseStats(city) != null
        if (hadBonus == hasBonus) return
        city.cityStats.update()
        Log.info(OnlineLogTags.army, "Turn %d, %s: worker on production of %s %s, city stats updated, production now %.1f",
            city.civ.gameInfo.turns, city.civ.civID, city.name, if (hasBonus) "started" else "stopped",
            city.cityStats.currentCityStats.production)
    }

    /** At the start of the unit's turn: a worker no longer in its own city center (city lost, teleported) stops working */
    fun checkAtTurnStart(unit: MapUnit) {
        if (!isWorkingOnProduction(unit)) return
        val reason = getCannotWorkReason(unit) ?: return
        unit.action = null
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s stopped working on production - %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, reason)
    }
}
