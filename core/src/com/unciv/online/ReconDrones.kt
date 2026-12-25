package com.unciv.online

import com.unciv.logic.IsPartOfGameInfoSerialization
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.random.Random

/**
 * Unciv Online, stage 4: the recon drone ([UniqueType.ReconFlight], unit "Recon Drone").
 *
 * - Once per turn the drone may scout any tile within its range ([scout]) without leaving its base: the tiles within the radius
 *   of the unique around the target (hills and forests do not block it) become visible to the owner for this and the next turn -
 *   a [ReconSpot] in [Civilization.reconSpots], added to the viewable tiles by [getTilesVisibleViaRecon], dropped by [startTurn].
 * - Every civ at war with the owner may intercept it over the target: its interceptor with the best chance whose interception range
 *   covers the target takes the shot; any success destroys the drone, but the scouting has happened. Over foreign territory
 *   without a war nobody can intercept. Each player whose territory or visible units were scouted gets one alert.
 * - It has no strength (a civilian air unit), bases like an aircraft (city, fort, carrier), the AI does not build it.
 *
 * Decisions of the user 2026-11-29. Logged with the tag `UncivArmy`.
 */
object ReconDrones {

    /** An area revealed to a civ: tiles within [radius] of [position] stay visible while the game turn is at most [lastTurn] */
    class ReconSpot() : IsPartOfGameInfoSerialization {
        constructor(position: HexCoord, radius: Int, lastTurn: Int) : this() {
            this.position = position
            this.radius = radius
            this.lastTurn = lastTurn
        }
        var position: HexCoord = HexCoord.Zero
        var radius: Int = 0
        var lastTurn: Int = 0
        @Readonly fun clone() = ReconSpot(position, radius, lastTurn)
        override fun toString() = "ReconSpot($position, r=$radius, until turn $lastTurn)"
    }

    /** What one scouting did: how many tiles were revealed, how many foreign military units are in the area, who shot the drone down */
    class ReconResult(val target: Tile, val revealedTiles: Int, val enemyUnitsSeen: Int, val interceptedBy: MapUnit?) {
        val droneDestroyed get() = interceptedBy != null
    }

    /** Thrown by [scout] when it is refused; the message is translatable */
    class ReconException(message: String) : Exception(message)

    @Readonly
    fun isReconDrone(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.ReconFlight)

    @Readonly
    fun isReconDrone(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.ReconFlight)

    /** The radius revealed around the target, 0 if [unit] is not a recon drone */
    @Readonly
    fun getRadius(unit: MapUnit): Int = unit.getMatchingUniques(UniqueType.ReconFlight)
        .maxOfOrNull { it.params[0].toInt() } ?: 0

    /** Why [unit] cannot scout [target] now, `null` if it can */
    @Readonly
    fun getCannotScoutReason(unit: MapUnit, target: Tile): String? = when {
        !isReconDrone(unit) -> "This unit cannot scout"
        unit.getTile().aerialDistanceTo(target) > unit.getRange() -> "The target is out of range"
        unit.attacksThisTurn > 0 || !unit.hasMovement() -> "The drone has already flown this turn"
        else -> null
    }

    /** Tiles visible to [civ] through its recon spots */
    @Readonly
    fun getTilesVisibleViaRecon(civ: Civilization): Sequence<Tile> {
        if (civ.reconSpots.isEmpty()) return emptySequence()
        val tileMap = civ.gameInfo.tileMap
        return civ.reconSpots.asSequence()
            .filter { tileMap.contains(it.position) }
            .flatMap { tileMap[it.position].getTilesInDistance(it.radius) }
    }

    /**
     * [drone] scouts [target]: reveals the area for this and the next turn, uses up the drone's turn, then may be intercepted.
     * @param random only for tests; by default it depends on the turn, the drone and the target
     * @throws ReconException if the scouting is refused - nothing is changed then
     */
    fun scout(drone: MapUnit, target: Tile, random: Random? = null): ReconResult {
        val civ = drone.civ
        val reason = getCannotScoutReason(drone, target)
        if (reason != null) {
            Log.warn(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s cannot scout %s - %s (distance %d, range %d, attacks %d, movement %.1f)",
                civ.gameInfo.turns, civ.civID, drone.name, drone.id, drone.getTile().position, target.position, reason,
                drone.getTile().aerialDistanceTo(target), drone.getRange(), drone.attacksThisTurn, drone.currentMovement)
            throw ReconException(reason)
        }
        val radius = getRadius(drone)
        val spot = ReconSpot(target.position, radius, civ.gameInfo.turns + 1)
        civ.reconSpots.add(spot)
        drone.attacksThisTurn++
        drone.currentMovement = 0f
        civ.cache.updateViewableTiles()

        val area = target.getTilesInDistance(radius).toList()
        val enemyUnitsSeen = area.mapNotNull { it.militaryUnit }.count { it.civ != civ }
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s scouted %s: %s, %d tiles, %d foreign military units in the area",
            civ.gameInfo.turns, civ.civID, drone.name, drone.id, drone.getTile().position, target.position, spot, area.size, enemyUnitsSeen)

        val interceptor = tryIntercept(drone, target, random ?: Random(hashCode(civ.gameInfo.turns, drone.id, target.position)))
        notifyScoutedPlayers(drone, area, interceptor)
        if (interceptor == null)
            civ.addNotification("Recon by [${drone.name}]: [${area.size}] tiles revealed, [$enemyUnitsSeen] foreign military units seen",
                LocationAction(target.position), NotificationCategory.Units, drone.name)
        return ReconResult(target, area.size, enemyUnitsSeen, interceptor)
    }

    /** Link to a player's own tile or unit, never to the drone's base. Interception already has its own alert. */
    private fun notifyScoutedPlayers(drone: MapUnit, area: List<Tile>, interceptor: MapUnit?) {
        val scout = drone.civ
        val locations = linkedMapOf<Civilization, Tile>()
        fun record(owner: Civilization, tile: Tile) {
            if (owner != scout && owner != interceptor?.civ && owner.isHuman())
                locations.getOrPut(owner) { tile }
        }
        for (tile in area) {
            tile.getOwner()?.let { record(it, tile) }
            for (unit in tile.getUnits())
                if (unit.isVisibleTo(scout)) record(unit.civ, tile)
        }
        for ((owner, tile) in locations) {
            owner.addNotification("A foreign drone scouted our territory or units",
                LocationAction(tile.position), NotificationCategory.Units, drone.name)
            Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) recon alert for %s at %s",
                scout.gameInfo.turns, scout.civID, drone.name, drone.id, owner.civID, tile.position)
        }
    }

    @Readonly
    private fun hashCode(turn: Int, unitId: Int, position: HexCoord): Int = (turn * 31 + unitId) * 31 + position.hashCode()

    /**
     * Every civ at war with the drone's owner, in game order, may intercept it over [target] with its best interceptor in range
     * (the shot counts as that interceptor's interception this turn). The first success destroys the drone.
     * @return the interceptor that shot it down, `null` if it got away
     */
    private fun tryIntercept(drone: MapUnit, target: Tile, random: Random): MapUnit? {
        val civ = drone.civ
        val enemies = civ.gameInfo.civilizations.filter { it != civ && it.isAlive() && it.isAtWarWith(civ) }
        for (enemy in enemies) {
            // Stage 7: missile defense units ("Dome") shoot recon drones down like interceptors, with their own chance
            fun chanceOf(unit: MapUnit) = if (MissileDefense.isAbm(unit)) MissileDefense.chanceOf(unit) else unit.interceptChance()
            val interceptor = enemy.units.getCivUnits()
                .filter { unit -> MissileDefense.canDefend(unit, target) || unit.canIntercept(target)
                    && unit.getMatchingUniques(UniqueType.CannotInterceptUnits).none { drone.matchesFilter(it.params[0]) } }
                .sortedByDescending { chanceOf(it) }
                .firstOrNull() ?: continue
            interceptor.attacksThisTurn++
            val chance = chanceOf(interceptor)
            val roll = random.nextInt(100)
            val success = roll < chance
            Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) of %s at %s tries to intercept %s (id %d) over %s: chance %d%%, roll %d - %s",
                civ.gameInfo.turns, civ.civID, interceptor.name, interceptor.id, enemy.civID, interceptor.getTile().position,
                drone.name, drone.id, target.position, chance, roll, if (success) "shot down" else "missed")
            if (!success) continue

            val droneName = drone.name
            val interceptorSeen = interceptor.getTile() in civ.viewableTiles
            drone.destroy()
            civ.addNotification(
                if (interceptorSeen) "Recon by [$droneName] done, but it was shot down by an intercepting [${interceptor.name}]"
                else "Recon by [$droneName] done, but it was shot down by an unknown interceptor",
                LocationAction(target.position), NotificationCategory.War, droneName, NotificationIcon.Death, interceptor.name)
            enemy.addNotification("Interception by [${interceptor.name}]: an enemy [$droneName] was shot down",
                LocationAction(interceptor.getTile().position, target.position), NotificationCategory.War,
                interceptor.name, NotificationIcon.Death, droneName)
            return interceptor
        }
        return null
    }

    /** At the start of [civ]'s turn: recon spots whose last turn has passed are dropped */
    fun startTurn(civ: Civilization) {
        if (civ.reconSpots.isEmpty()) return
        val turn = civ.gameInfo.turns
        val expired = civ.reconSpots.filter { it.lastTurn < turn }
        if (expired.isEmpty()) return
        civ.reconSpots.removeAll(expired.toSet())
        Log.info(OnlineLogTags.army, "Turn %d, %s: %d recon spots expired %s, %d left",
            turn, civ.civID, expired.size, expired, civ.reconSpots.size)
        civ.cache.updateViewableTiles()
    }

    /** Unused by the AI for now (decision 2026-11-29): it neither builds nor flies drones */
    @Readonly
    fun aiShouldAvoid(baseUnit: BaseUnit): Boolean = isReconDrone(baseUnit)

}
