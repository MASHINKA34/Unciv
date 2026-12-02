package com.unciv.online

import com.unciv.logic.automation.unit.BattleHelper
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import com.unciv.view.MapUnitView
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, stage 6: the AI side of the strike units - the unmanned boat ("Unmanned Boat", a self-destructing naval melee unit:
 * ships, units on water and coastal cities, [UniqueType.DamageDealtPercent] -50% vs cities, no capture) and the Shahed drone
 * ("Shahed", a missile with [UniqueType.DestroyedWhenIntercepted] that interceptors may shoot down).
 * Their combat rules are uniques in the G&K JSON; the Shahed is flown by the usual missile automation.
 *
 * - The AI builds them only while at war and keeps at most [AI_MAX_BOATS] boats and [AI_MAX_DRONES] drones (counting those being built).
 * - An automated boat rams a target in reach this turn, else waits in (or heads to) the nearest own coastal city.
 *
 * Decisions of the user 2026-12-01. Logged with the tag `UncivMines`.
 */
object StrikeUnits {
    const val AI_MAX_BOATS = 2
    const val AI_MAX_DRONES = 3

    /** A self-destructing unit that is not a nuke and may be intercepted - the unmanned boat and the Shahed, not the Guided Missile */
    @Readonly
    fun isStrikeUnit(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.SelfDestructs)
        && !baseUnit.hasUnique(UniqueType.NuclearWeapon) && !baseUnit.hasUnique(UniqueType.CannotBeIntercepted)

    /** A self-destructing naval unit - the unmanned boat */
    @Readonly
    fun isStrikeBoat(unit: MapUnit): Boolean = unit.baseUnit.isWaterUnit && unit.hasUnique(UniqueType.SelfDestructs)

    /** `true` if the AI of [civ] should not build [baseUnit] now: a strike unit at peace, or the limit of its kind is reached */
    @Readonly
    fun aiShouldAvoid(baseUnit: BaseUnit, civ: Civilization): Boolean {
        if (!isStrikeUnit(baseUnit)) return false
        if (!civ.isAtWar()) return true
        val limit = if (baseUnit.isWaterUnit) AI_MAX_BOATS else AI_MAX_DRONES
        val existing = civ.units.getCivUnits().count { it.baseUnit.name == baseUnit.name }
        val inProduction = civ.cities.count { it.cityConstructions.currentConstructionName() == baseUnit.name }
        return existing + inProduction >= limit
    }

    /** An AI or automated unmanned boat: rams the best target in reach, else waits in the nearest own coastal city */
    fun automateBoat(unitView: MapUnitView) {
        val unit = unitView.getUnit()
        val civ = unit.civ
        val from = unit.getTile().position
        if (BattleHelper.tryAttackNearbyEnemy(unitView)) {
            Log.info(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) from %s attacked a target in reach (destroyed itself: %b)",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, from, unit.isDestroyed)
            return
        }
        val tile = unit.getTile()
        if (tile.isCityCenter() && tile.getOwner() == civ) return
        val port = civ.cities
            .filter { it.isCoastal() && unit.movement.canReach(it.getCenterTile()) }
            .minByOrNull { it.getCenterTile().aerialDistanceTo(tile) }
        if (port == null) {
            Log.debug(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) at %s has no target and no reachable port",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, from)
            return
        }
        val reached = unit.movement.headTowards(port.getCenterTile())
        Log.debug(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) has no target, heads to the port %s, now at %s",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, port.name, reached.position)
    }
}
