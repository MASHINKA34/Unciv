package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, stage 6: land mines ([com.unciv.logic.map.tile.Tile.mineOwner]) and sappers ([UniqueType.LaysMines]).
 *
 * - A mine belongs to a civ and lies on a land tile that is not a city center, one per tile, whatever the improvement or the territory.
 * - The owner always sees its mines; other civs see them only within [SAPPER_SIGHT] tile of an own sapper (allies too), the developer
 *   panel switch [Civilization.developerShowsAllMines] shows all of them.
 * - A military non-air unit of a civ at war with the owner that enters the tile ([onUnitEnteredTile] from `MapUnit.moveThroughTile`,
 *   so also on the way of a longer move, after a won melee attack, a withdrawal or when placed there) sets it off: it takes
 *   [getDamage] (it may die), loses the rest of its turn and its move order, the mine is gone, both sides are notified.
 *   Civilians, air units and units with [UniqueType.IgnoresMines] (helicopters) never set mines off. At peace the mines lie inert.
 * - A sapper lays a mine on its own or an adjacent tile ([lay]) and removes a visible one there ([remove]): a foreign mine is destroyed,
 *   an own one returns to its stock. Both use up the rest of its turn. In an own city center the stock grows by 1 at the start of the
 *   owner's turn ([startTurn]).
 * - Mines of a destroyed civ disappear ([removeAllOf]), a city founded on a mined tile clears it ([onCityFounded]).
 * - The AI: up to [AI_MAX_SAPPERS] sappers while at war ([aiWantsSapper]), they mine the tiles around its cities nearest to the enemy and
 *   remove visible foreign mines in its territory ([automateSapper]).
 *
 * Decisions of the user 2026-12-01. Logged with the tag `UncivMines`.
 */
object Mines {
    /** Damage of a mine to a unit without [UniqueType.MineDamage] */
    const val DEFAULT_DAMAGE = 15
    /** Foreign mines are visible within this distance of an own sapper */
    const val SAPPER_SIGHT = 1
    /** How many sappers the AI keeps while at war */
    const val AI_MAX_SAPPERS = 2

    /** Thrown by [lay] and [remove] when they are refused; the message is translatable */
    class MineException(message: String) : Exception(message)

    //region Queries

    @Readonly fun isSapper(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.LaysMines)

    @Readonly fun isSapper(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.LaysMines)

    /** How many mines [unit] holds at most, 0 if it is no sapper */
    @Readonly
    fun getCapacity(unit: MapUnit): Int = unit.getMatchingUniques(UniqueType.LaysMines)
        .maxOfOrNull { it.params[0].toInt() } ?: 0

    /** How many mines [unit] holds now */
    @Readonly
    fun getStock(unit: MapUnit): Int = (getCapacity(unit) - unit.minesSpent).coerceIn(0, getCapacity(unit))

    /** The living owner of the mine on [tile], `null` if there is no mine (or its owner is gone) */
    @Readonly
    fun getOwner(tile: Tile): Civilization? {
        val ownerId = tile.mineOwner ?: return null
        return tile.tileMap.gameInfo.getCivilizationOrNull(ownerId)?.takeIf { !it.isDefeated() }
    }

    /** `true` if a mine may lie on [tile] at all: land, passable, not a city center */
    @Readonly
    fun canHoldMine(tile: Tile): Boolean = tile.isLand && !tile.isImpassible() && !tile.isCityCenter()

    /** `true` if [civ] has a sapper within [SAPPER_SIGHT] tiles of [tile] */
    @Readonly
    fun hasSapperNear(civ: Civilization, tile: Tile): Boolean =
        tile.getTilesInDistance(SAPPER_SIGHT).any { nearTile -> nearTile.getUnits().any { it.civ == civ && isSapper(it) } }

    /** `true` if [civ] sees the mine on [tile]: its own, near its sapper, or all of them by the developer panel switch */
    @Readonly
    fun isMineVisibleTo(tile: Tile, civ: Civilization): Boolean {
        val ownerId = tile.mineOwner ?: return false
        if (ownerId == civ.civID) return true
        if (civ.developerShowsAllMines) return true
        return hasSapperNear(civ, tile)
    }

    /** `true` if [unit] sets off the mines of civs at war with its owner: military, not an air unit, without [UniqueType.IgnoresMines] */
    @Readonly
    fun setsOffMines(unit: MapUnit): Boolean =
        unit.isMilitary() && !unit.baseUnit.isAirUnit() && !unit.hasUnique(UniqueType.IgnoresMines)

    /**
     * Damage a mine deals to [unit]: [UniqueType.MineDamage] of the unit itself, else of its unit type, else [DEFAULT_DAMAGE]
     * (several uniques at the same level - the highest one)
     */
    @Readonly
    fun getDamage(unit: MapUnit): Int {
        val ownDamage = unit.baseUnit.uniqueObjects.filter { it.type == UniqueType.MineDamage }
            .maxOfOrNull { it.params[0].toInt() }
        if (ownDamage != null) return ownDamage
        val typeDamage = unit.baseUnit.type.uniqueObjects.filter { it.type == UniqueType.MineDamage }
            .maxOfOrNull { it.params[0].toInt() }
        return typeDamage ?: DEFAULT_DAMAGE
    }

    /** Why [unit] cannot lay a mine on [tile] now, `null` if it can */
    @Readonly
    fun getCannotLayReason(unit: MapUnit, tile: Tile): String? = when {
        !isSapper(unit) -> "This unit cannot lay mines"
        unit.getTile().aerialDistanceTo(tile) > 1 -> "Only on its own or an adjacent tile"
        !tile.isLand -> "Mines can only be laid on land"
        tile.isCityCenter() -> "Not in a city"
        tile.isImpassible() -> "Not on impassable terrain"
        tile.mineOwner != null -> "There is already a mine on this tile"
        tile.getUnits().any { it.civ != unit.civ } -> "Not under a foreign unit"
        getStock(unit) <= 0 -> "No mines left - restock in an own city"
        !unit.hasMovement() -> "No movement left"
        else -> null
    }

    /** Why [unit] cannot remove a mine from [tile] now, `null` if it can */
    @Readonly
    fun getCannotRemoveReason(unit: MapUnit, tile: Tile): String? = when {
        !isSapper(unit) -> "This unit cannot lay mines"
        unit.getTile().aerialDistanceTo(tile) > 1 -> "Only on its own or an adjacent tile"
        !isMineVisibleTo(tile, unit.civ) -> "There is no mine on this tile"
        tile.mineOwner == unit.civ.civID && getStock(unit) >= getCapacity(unit) -> "The stock of mines is full"
        !unit.hasMovement() -> "No movement left"
        else -> null
    }

    //endregion
    //region Sapper actions

    /**
     * [unit] lays a mine of its owner on [tile]: the stock -1, the rest of its turn is used up
     * @throws MineException if it is refused - nothing is changed then
     */
    fun lay(unit: MapUnit, tile: Tile) {
        val civ = unit.civ
        val reason = getCannotLayReason(unit, tile)
        if (reason != null) {
            Log.warn(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) at %s cannot lay a mine at %s - %s (stock %d/%d, movement %.1f, mine there: %s)",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, tile.position, reason,
                getStock(unit), getCapacity(unit), unit.currentMovement, tile.mineOwner)
            throw MineException(reason)
        }
        tile.mineOwner = civ.civID
        unit.minesSpent++
        unit.currentMovement = 0f
        Log.info(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) at %s laid a mine at %s (territory of %s), stock left %d/%d",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, tile.position,
            tile.getOwner()?.civID ?: "nobody", getStock(unit), getCapacity(unit))
    }

    /**
     * [unit] removes the visible mine on [tile]: a foreign one is destroyed (both sides are notified), an own one returns to the stock.
     * The rest of its turn is used up.
     * @return `true` if it was an own mine (returned to the stock)
     * @throws MineException if it is refused - nothing is changed then
     */
    fun remove(unit: MapUnit, tile: Tile): Boolean {
        val civ = unit.civ
        val reason = getCannotRemoveReason(unit, tile)
        if (reason != null) {
            Log.warn(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) at %s cannot remove a mine at %s - %s (stock %d/%d, movement %.1f, mine there: %s)",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, tile.position, reason,
                getStock(unit), getCapacity(unit), unit.currentMovement, tile.mineOwner)
            throw MineException(reason)
        }
        val ownerId = tile.mineOwner!!
        tile.mineOwner = null
        unit.currentMovement = 0f
        val ownMine = ownerId == civ.civID
        if (ownMine) unit.minesSpent--
        Log.info(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) at %s removed a mine of %s at %s - %s, stock %d/%d",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, ownerId, tile.position,
            if (ownMine) "back to the stock" else "destroyed", getStock(unit), getCapacity(unit))
        if (!ownMine) {
            val owner = civ.gameInfo.getCivilizationOrNull(ownerId)
            civ.addNotification("Our [${unit.name}] removed a mine of [${owner?.civName ?: ownerId}]",
                LocationAction(tile.position), NotificationCategory.War, unit.name)
            owner?.addNotification("Our mine was removed by a [${unit.name}] of [${civ.civName}]",
                LocationAction(tile.position), NotificationCategory.War, unit.name, NotificationIcon.War)
        }
        return ownMine
    }

    /** At the start of [unit]'s owner's turn: a sapper in an own city center gets 1 mine back */
    fun startTurn(unit: MapUnit) {
        if (unit.minesSpent <= 0) return
        val capacity = getCapacity(unit)
        if (capacity <= 0) return
        if (unit.minesSpent > capacity) unit.minesSpent = capacity
        val tile = unit.getTile()
        if (!tile.isCityCenter() || tile.getOwner() != unit.civ) {
            Log.debug(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) at %s not in an own city - no restock (stock %d/%d)",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, tile.position, getStock(unit), capacity)
            return
        }
        unit.minesSpent--
        Log.info(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) restocked in %s: stock %d/%d",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, tile.getCity()?.name, getStock(unit), capacity)
    }

    //endregion
    //region Setting off

    /** Called from `MapUnit.moveThroughTile` when [unit] has entered [tile]: sets off an enemy mine there, see [Mines] */
    fun onUnitEnteredTile(unit: MapUnit, tile: Tile) {
        val ownerId = tile.mineOwner ?: return
        if (ownerId == unit.civ.civID || unit.isDestroyed) return
        if (!setsOffMines(unit)) {
            Log.debug(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) entered the mine of %s at %s - does not set off mines",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, ownerId, tile.position)
            return
        }
        val owner = getOwner(tile)
        if (owner == null) {
            Log.warn(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) entered the mine at %s of %s that is gone or defeated - inert",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, tile.position, ownerId)
            return
        }
        if (!owner.isAtWarWith(unit.civ)) {
            Log.debug(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) entered the mine of %s at %s - no war, inert",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, ownerId, tile.position)
            return
        }
        explode(unit, tile, owner)
    }

    private fun explode(unit: MapUnit, tile: Tile, owner: Civilization) {
        val victim = unit.civ
        val unitName = unit.name
        val damage = getDamage(unit)
        val healthBefore = unit.health
        tile.mineOwner = null
        unit.currentMovement = 0f
        if (unit.isMoving()) unit.action = null
        Packs.takeAreaDamage(unit, damage, "mine of ${owner.civID}", owner) // stage 9: every member of a pack
        val destroyed = unit.isDestroyed || unit.health <= 0
        Log.info(OnlineLogTags.mines, "Turn %d, %s: %s (id %d) set off the mine of %s at %s: damage %d, health %d -> %d%s",
            victim.gameInfo.turns, victim.civID, unitName, unit.id, owner.civID, tile.position, damage, healthBefore,
            unit.health, if (destroyed) ", destroyed" else ", stopped")
        val location = LocationAction(tile.position)
        if (destroyed) {
            victim.addNotification("Our [$unitName] was destroyed by a mine of [${owner.civName}]",
                location, NotificationCategory.War, unitName, NotificationIcon.Death)
            owner.addNotification("Our mine destroyed an enemy [$unitName] of [${victim.civName}]",
                location, NotificationCategory.War, NotificationIcon.War, unitName)
        } else {
            victim.addNotification("Our [$unitName] hit a mine of [${owner.civName}] ([-$damage] HP)",
                location, NotificationCategory.War, unitName, NotificationIcon.War)
            owner.addNotification("Our mine damaged an enemy [$unitName] of [${victim.civName}] ([-$damage] HP)",
                location, NotificationCategory.War, NotificationIcon.War, unitName)
        }
    }

    //endregion
    //region Clean-up

    /** [civ] is destroyed: its mines disappear */
    fun removeAllOf(civ: Civilization) {
        val tiles = civ.gameInfo.tileMap.values.filter { it.mineOwner == civ.civID }
        if (tiles.isEmpty()) return
        for (tile in tiles) tile.mineOwner = null
        Log.info(OnlineLogTags.mines, "Turn %d: %s is destroyed - its %d mines are gone %s",
            civ.gameInfo.turns, civ.civID, tiles.size, tiles.map { it.position })
    }

    /** A city was founded on [tile]: a mine there is gone (no mines in city centers) */
    fun onCityFounded(tile: Tile) {
        val ownerId = tile.mineOwner ?: return
        tile.mineOwner = null
        Log.info(OnlineLogTags.mines, "Turn %d: a city was founded at %s - the mine of %s there is gone",
            tile.tileMap.gameInfo.turns, tile.position, ownerId)
    }

    //endregion
    //region AI

    /** `true` if the AI [civ] wants one more sapper: at war and fewer than [AI_MAX_SAPPERS] sappers, counting those being built */
    @Readonly
    fun aiWantsSapper(civ: Civilization): Boolean {
        if (!civ.isAtWar()) return false
        val sappers = civ.units.getCivUnits().count { isSapper(it) }
        val inProduction = civ.cities.count { city ->
            val current = city.cityConstructions.getCurrentConstruction()
            current is BaseUnit && isSapper(current)
        }
        return sappers + inProduction < AI_MAX_SAPPERS
    }

    /**
     * Moves an AI (or automated) sapper: removes a visible foreign mine in own territory next to it; in a war - flees from nearby enemies,
     * mines the free tiles within 2 of the own city nearest to an enemy city, goes home to restock when empty; at peace - goes home.
     */
    fun automateSapper(unit: MapUnit) {
        val civ = unit.civ
        val tile = unit.getTile()
        if (!unit.hasMovement()) return

        val foreignMine = tile.getTilesInDistance(1).firstOrNull {
            it.mineOwner != null && it.mineOwner != civ.civID && it.getOwner() == civ && getCannotRemoveReason(unit, it) == null
        }
        if (foreignMine != null) {
            Log.info(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) removes the mine of %s at %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, foreignMine.mineOwner, foreignMine.position)
            remove(unit, foreignMine)
            return
        }

        if (!civ.isAtWar()) {
            goHome(unit, "at peace")
            return
        }

        val enemyNear = tile.getTilesInDistance(2).any { nearTile ->
            nearTile in civ.viewableTiles && nearTile.militaryUnit?.let { it.civ.isAtWarWith(civ) } == true
        }
        if (enemyNear && tile.militaryUnit?.civ != civ) {
            goHome(unit, "an enemy is near")
            return
        }

        if (getStock(unit) <= 0) {
            goHome(unit, "no mines left")
            return
        }

        val target = chooseTileToMine(unit)
        if (target == null) {
            goHome(unit, "nothing to mine")
            return
        }
        if (target.aerialDistanceTo(tile) <= 1) {
            Log.info(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) lays a mine at %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, target.position)
            lay(unit, target)
            return
        }
        val reached = unit.movement.headTowards(target)
        Log.debug(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) heads to mine %s, now at %s",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, target.position, reached.position)
        if (unit.hasMovement() && target.aerialDistanceTo(unit.getTile()) <= 1 && getCannotLayReason(unit, target) == null) {
            Log.info(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) lays a mine at %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, target.position)
            lay(unit, target)
        }
    }

    /** A free tile in own territory within 2 of the own city nearest to a known enemy city, nearest to that enemy first */
    @Readonly
    private fun chooseTileToMine(unit: MapUnit): Tile? {
        val civ = unit.civ
        val enemyCityTiles = civ.gameInfo.civilizations
            .filter { it != civ && it.isAtWarWith(civ) && !it.isDefeated() }
            .flatMap { enemy -> enemy.cities.map { it.getCenterTile() } }
            .filter { it.isExplored(civ) }
        @Readonly fun distanceToEnemy(tile: Tile): Int = enemyCityTiles.minOfOrNull { it.aerialDistanceTo(tile) } ?: 0

        val cities = civ.cities.sortedBy { distanceToEnemy(it.getCenterTile()) }
        for (city in cities) {
            val candidates = city.getCenterTile().getTilesInDistance(2)
                .filter { canHoldMine(it) && it.mineOwner == null && it.getOwner() == civ && it.getUnits().none { u -> u.civ != civ } }
                .filter { it == unit.getTile() || unit.movement.canReach(it) || unit.getTile().aerialDistanceTo(it) <= 1 }
                .toList()
            if (candidates.isEmpty()) continue
            return candidates.minWith(compareBy<Tile>({ distanceToEnemy(it) }, { it.aerialDistanceTo(unit.getTile()) }))
        }
        return null
    }

    private fun goHome(unit: MapUnit, why: String) {
        val tile = unit.getTile()
        if (tile.isCityCenter() && tile.getOwner() == unit.civ) return
        val city = unit.civ.cities
            .filter { unit.movement.canReach(it.getCenterTile()) && unit.movement.canMoveTo(it.getCenterTile()) }
            .minByOrNull { it.getCenterTile().aerialDistanceTo(tile) }
        if (city == null) {
            Log.debug(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) at %s cannot go home (%s) - no reachable city",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, tile.position, why)
            return
        }
        val reached = unit.movement.headTowards(city.getCenterTile())
        Log.debug(OnlineLogTags.mines, "Turn %d, %s AI: %s (id %d) goes home to %s (%s), now at %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, city.name, why, reached.position)
    }

    //endregion
}
