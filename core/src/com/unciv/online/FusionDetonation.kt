package com.unciv.online

import com.unciv.logic.battle.Nuke
import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.RoadStatus
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.utils.Log

/**
 * Unciv Online, stage 7: a city with a Fusion Reactor, or with a Thermonuclear Missile in its center, blows up when it is
 * captured or destroyed ([UniqueType.ExplodesOnCityLoss]): every unit within the radius - of any civilization, the conqueror's
 * too - takes the damage, improvements there are pillaged and get fallout (city centers are spared, as by nukes), the
 * exploding buildings are removed and the exploding units destroyed. No diplomatic penalty, no declaration of war.
 *
 * Hooks: [com.unciv.logic.battle.Battle] (capture, before the conquered city is handed over) and [City.destroyCity].
 * A capture removes the explosives, so razing the city later does not explode it a second time.
 */
object FusionDetonation {
    private val tag = OnlineLogTags.nuclear

    /** Damage and radius used by the developer panel for a city without explosives */
    const val DEFAULT_DAMAGE = 50
    const val DEFAULT_RADIUS = 1

    enum class Reason { Captured, Destroyed, DeveloperPanel }

    /** What would explode in a city: the strongest damage and the largest radius of all its explosives */
    data class Charge(val damage: Int, val radius: Int, val buildings: List<Building>, val units: List<MapUnit>) {
        val sourceName: String get() = buildings.firstOrNull()?.name ?: units.firstOrNull()?.name ?: ""
    }

    /** Result of an explosion, for logs, the developer panel and tests */
    data class Result(val damage: Int, val radius: Int, val unitsHit: Int, val unitsKilled: Int, val tilesPillaged: Int, val source: String)

    /** The explosives of [city] (buildings, and units with the unique on its center tile), null when there are none */
    fun chargeOf(city: City): Charge? {
        val buildings = city.cityConstructions.getBuiltBuildings().filter { it.hasUnique(UniqueType.ExplodesOnCityLoss) }.toList()
        val units = city.getCenterTile().getUnits().filter { it.hasUnique(UniqueType.ExplodesOnCityLoss) }.toList()
        if (buildings.isEmpty() && units.isEmpty()) return null
        val uniques = buildings.flatMap { it.getMatchingUniques(UniqueType.ExplodesOnCityLoss) } +
            units.flatMap { it.getMatchingUniques(UniqueType.ExplodesOnCityLoss) }
        return Charge(
            damage = uniques.maxOf { it.params[0].toInt() },
            radius = uniques.maxOf { it.params[1].toInt() },
            buildings = buildings,
            units = units,
        )
    }

    /** [conqueror] takes [city]; called before the city changes hands and before the units in it are removed */
    fun onCityCaptured(city: City, conqueror: Civilization) {
        val charge = chargeOf(city) ?: return
        detonate(city, charge, Reason.Captured, conqueror)
    }

    /** [city] is about to be destroyed (razed, nuked, destroyed by a unit or by the developer panel) */
    fun onCityDestroyed(city: City) {
        val charge = chargeOf(city) ?: return
        detonate(city, charge, Reason.Destroyed, null)
    }

    /** Blows [city] up with its own [charge], or with [DEFAULT_DAMAGE] / [DEFAULT_RADIUS] when it has no explosives */
    fun detonateForDeveloperPanel(city: City): Result {
        val charge = chargeOf(city) ?: Charge(DEFAULT_DAMAGE, DEFAULT_RADIUS, emptyList(), emptyList())
        return detonate(city, charge, Reason.DeveloperPanel, null)
    }

    private fun detonate(city: City, charge: Charge, reason: Reason, conqueror: Civilization?): Result {
        val owner = city.civ
        val center = city.getCenterTile()
        val turn = owner.gameInfo.turns
        val source = charge.sourceName.ifEmpty { "Fusion Reactor" }
        Log.info(tag, "Turn %d: %s of %s %s - detonation of %s (buildings %s, units %s): %d damage within %d tiles, conqueror %s",
            turn, city.name, owner.civID, reason, source, charge.buildings.map { it.name }, charge.units.map { "${it.name}#${it.id}" },
            charge.damage, charge.radius, conqueror?.civID ?: "-")

        // The explosives go first: they blow up, they are not hit by their own blast
        for (building in charge.buildings) city.cityConstructions.removeBuilding(building)
        for (unit in charge.units) unit.destroy()

        val affectedCivs = linkedSetOf(owner)
        if (conqueror != null) affectedCivs += conqueror
        var unitsHit = 0
        var unitsKilled = 0
        var tilesPillaged = 0
        for (tile in center.getTilesInDistance(charge.radius).toList()) {
            for (unit in tile.getUnits().toList()) {
                val before = unit.health
                Packs.takeAreaDamage(unit, charge.damage, "detonation of ${city.name}", conqueror) // stage 9: every member of a pack
                unitsHit++
                affectedCivs += unit.civ
                val killed = unit.health <= 0
                if (killed) unitsKilled++
                Log.info(tag, "Turn %d: detonation of %s hit %s#%d of %s at %s: %d -> %d HP%s", turn, city.name, unit.name, unit.id,
                    unit.civ.civID, tile.position, before, unit.health, if (killed) " (destroyed)" else "")
            }
            if (tile.isCityCenter()) continue // city centers are spared, as by nukes
            val hadImprovement = tile.getUnpillagedTileImprovement() != null || tile.getUnpillagedRoad() != RoadStatus.None
            Nuke.applyPillageAndFallout(tile)
            if (hadImprovement) tilesPillaged++
        }

        val result = Result(charge.damage, charge.radius, unitsHit, unitsKilled, tilesPillaged, source)
        val text = when (reason) {
            Reason.Captured -> "[${city.name}] was captured and its [$source] exploded: [${charge.damage}] damage to every unit within [${charge.radius}] tiles"
            Reason.Destroyed -> "[${city.name}] was destroyed and its [$source] exploded: [${charge.damage}] damage to every unit within [${charge.radius}] tiles"
            Reason.DeveloperPanel -> "[${city.name}] exploded: [${charge.damage}] damage to every unit within [${charge.radius}] tiles"
        }
        for (civ in affectedCivs) {
            if (civ.isBarbarian || civ.isSpectator) continue
            civ.addNotification(text, LocationAction(center.position), NotificationCategory.War, NotificationIcon.War)
        }
        Log.info(tag, "Turn %d: detonation of %s done - %d units hit, %d destroyed, %d tiles pillaged; notified %s",
            turn, city.name, unitsHit, unitsKilled, tilesPillaged, affectedCivs.map { it.civID })
        return result
    }
}
