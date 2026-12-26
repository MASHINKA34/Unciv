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
 * Unciv Online, stage 4: "Work on production" ([UniqueType.WorksOnCityProduction], the Worker has +10%).
 *
 * A unit with the unique standing in the center of one of its own cities (captured cities and puppets too) may start
 * working on the production: its [MapUnit.action] becomes [UnitActionType.WorkOnProduction] and the city gets the bonus
 * of the unique in [getStatPercentBonus] ("Worker on production" in the city's breakdown). Any other order or a move ends it.
 * Gravediggers may also choose a city adjacent to their tile. The unit still counts for the unit supply.
 *
 * Decisions of the user 2026-11-29. Logged with the tag `UncivArmy`.
 */
object ProductionWorkers {

    /** Name of the source in the city's Production breakdown */
    const val BONUS_SOURCE = "Worker on production"

    @Readonly
    fun isWorkingOnProduction(unit: MapUnit): Boolean = unit.action == UnitActionType.WorkOnProduction.value

    /** The Production bonus in percent [unit] gives a city it works in, 0 if it cannot work on production at all */
    @Readonly
    fun getBonusPercent(unit: MapUnit): Float = unit.getMatchingUniques(UniqueType.WorksOnCityProduction)
        .sumOf { it.params[0].toDouble() }.toFloat()

    /** Why [unit] cannot work on the production where it stands, `null` if it can */
    @Readonly
    fun getCannotWorkReason(unit: MapUnit): String? {
        val tile = unit.getTile()
        return when {
            getBonusPercent(unit) == 0f -> "This unit cannot work on production"
            unit.name == Gravediggers.NAME -> if (eligible(unit).isEmpty()) "Only next to your city" else null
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
        if (unit.productionCityId != null && unit.productionCityId != city.id) return null
        return unit
    }

    /** The percent bonus of [city] from a unit working on its production, for the city's stat percent bonus list */
    @Readonly
    fun getStatPercentBonus(city: City): Stats? {
        var percent = getWorker(city)?.let { getBonusPercent(it) } ?: 0f
        for (tile in city.getCenterTile().neighbors) {
            val worker = tile.civilianUnit ?: continue
            if (worker.name == Gravediggers.NAME && worker.productionCityId == city.id &&
                worker.civ == city.civ && tile.getOwner() == city.civ && isWorkingOnProduction(worker))
                percent += getBonusPercent(worker)
        }
        if (percent == 0f) return null
        return Stats(production = percent)
    }

    @Readonly
    fun eligible(unit: MapUnit): List<City> {
        val tile = unit.getTile()
        if (tile.getOwner() != unit.civ) return emptyList()
        return unit.civ.cities.filter {
            it.getCenterTile() == tile || unit.name == Gravediggers.NAME && tile.aerialDistanceTo(it.getCenterTile()) == 1
        }
    }

    fun actions(unit: MapUnit, tile: Tile): Sequence<UnitAction> = sequence {
        if (unit.name != Gravediggers.NAME) {
            getWorkOnProductionAction(unit, tile)?.let { yield(it) }
            return@sequence
        }
        for (city in eligible(unit)) {
            val working = isWorkingOnProduction(unit) &&
                (unit.productionCityId == city.id || unit.productionCityId == null && tile == city.getCenterTile())
            val command = if (working) "Stop production work" else UnitActionType.WorkOnProduction.value
            yield(UnitAction(UnitActionType.WorkOnProduction, id = city.id,
                title = command.tr() + " - " + city.name.tr() + " (+10%)", isCurrentAction = working,
                action = {
                    if (working) {
                        unit.action = null
                        city.cityStats.update()
                    } else startWorking(unit, city)
                    Unit
                }.takeIf { working || unit.hasMovement() }))
        }
    }

    fun release(unit: MapUnit) {
        val id = unit.productionCityId ?: return
        unit.productionCityId = null
        unit.civ.cities.firstOrNull { it.id == id }?.cityStats?.update()
        Log.info(OnlineLogTags.army, "Turn %d, %s id=%d stopped production in city %s",
            unit.civ.gameInfo.turns, unit.owner, unit.id, id)
    }

    fun onCityLost(city: City) {
        for (tile in city.getTiles()) {
            if (Gravediggers.active(tile)) Gravediggers.pause(tile, "city transferred")
            tile.civilianUnit?.takeIf { it.productionCityId != null }?.action = null
        }
        for (unit in city.civ.units.getCivUnits())
            if (unit.productionCityId == city.id) unit.action = null
    }

    /** "Work on production" for a unit that may work where it stands; shown as the current action while it works */
    fun getWorkOnProductionAction(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): UnitAction? {
        if (getBonusPercent(unit) == 0f) return null
        if (getCannotWorkReason(unit) != null) return null
        val percent = getBonusPercent(unit).toInt()
        if (isWorkingOnProduction(unit))
            return UnitAction(UnitActionType.WorkOnProduction,
                title = "On production: [+$percent]% Production".tr(), isCurrentAction = true)
        return UnitAction(UnitActionType.WorkOnProduction,
            title = "{${UnitActionType.WorkOnProduction.value}} (+$percent%)".tr(),
            action = { startWorking(unit); Unit }.takeIf { unit.hasMovement() })
    }

    /** Starts working on the production of the city [unit] stands in and updates the city's stats */
    fun startWorking(unit: MapUnit, target: City? = null): Boolean {
        val reason = getCannotWorkReason(unit)
        val civ = unit.civ
        if (reason != null) {
            Log.warn(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s cannot work on production - %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, reason)
            return false
        }
        val choices = eligible(unit)
        val city = target ?: choices.singleOrNull() ?: return false
        if (city !in choices) return false
        if (unit.name == Gravediggers.NAME) {
            if (unit.productionCityId != null) unit.action = null
            unit.productionCityId = city.id
        }
        unit.action = UnitActionType.WorkOnProduction.value
        city.cityStats.update()
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) works on the production of %s (+%.0f%%), city production now %.1f",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, city.name, getBonusPercent(unit), city.cityStats.currentCityStats.production)
        return true
    }

    /**
     * Before the city's end of turn: the stats of [city] were computed when the worker started; if it has left since
     * (moved away, another order, gone) or started without a stats update, recompute so the production is right.
     */
    fun refreshCityStatsIfChanged(city: City) {
        val before = city.cityStats.statPercentBonusTree.children[BONUS_SOURCE]?.totalStats?.production ?: 0f
        val after = getStatPercentBonus(city)?.production ?: 0f
        if (before == after) return
        city.cityStats.update()
        Log.info(OnlineLogTags.army, "Turn %d, %s: production workers in %s %.0f%% -> %.0f%%",
            city.civ.gameInfo.turns, city.civ.civID, city.name, before, after)
    }

    /** At the start of the unit's turn: a worker no longer in its own city center (city lost, teleported) stops working */
    fun checkAtTurnStart(unit: MapUnit) {
        if (!isWorkingOnProduction(unit)) return
        val reason = getCannotWorkReason(unit) ?: if (unit.productionCityId != null &&
            eligible(unit).none { it.id == unit.productionCityId }) "assignment no longer valid" else return
        unit.action = null
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s stopped working on production - %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, reason)
    }
}
