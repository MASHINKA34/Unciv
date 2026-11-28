package com.unciv.online

import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.ShellCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.diplomacy.DiplomaticStatus
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.RoadStatus
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.Ruleset
import com.unciv.models.ruleset.tile.TileResource
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.LocalState
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online: railway guns of the Soviet Union (stage 3).
 *
 * - [UniqueType.RailroadOnlyMovement] is handled in the movement code.
 * - [UniqueType.FiresShells]: the unit makes no normal attacks, it fires stockpiled shells at any explored tile in range
 *   (visibility is not needed), see [fire].
 * - [UniqueType.FiringRequiresRailroadConnection]: shells can only be fired while the gun's tile is linked by Railroad
 *   to one of its civ's cities, see [isConnectedToOwnCityByRailroad].
 *
 * Every shot and every refusal is logged with the tag `UncivRailGun`.
 */
object RailwayGuns {

    /** One kind of shell a gun can fire, from a [UniqueType.FiresShells] unique */
    class Shell(val resource: TileResource, val strength: Int, val blastRadius: Int) {
        val name: String get() = resource.name
        override fun toString() = "$name(strength=$strength, radius=$blastRadius)"
    }

    /** What one shot did. [hits] counts the targets that took damage, [kills] those destroyed (cities: defence broken) */
    class FireResult(val shell: Shell, val target: Tile, val hits: Int, val kills: Int, val stockLeft: Int)

    /** Thrown by [fire] when [getCannotFireReason] refuses the shot; the message is translatable */
    class CannotFireException(message: String) : Exception(message)

    @Readonly
    fun firesShells(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.FiresShells)

    @Readonly
    fun firesShells(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.FiresShells)

    /** The shells [unit] can fire, in the order of its uniques. Uniques naming an unknown resource are skipped. */
    @Readonly
    fun getShells(unit: MapUnit): List<Shell> = unit.getMatchingUniques(UniqueType.FiresShells)
        .mapNotNull { unique ->
            val resource = unit.civ.gameInfo.ruleset.tileResources[unique.params[0]] ?: return@mapNotNull null
            Shell(resource, unique.params[1].toInt(), unique.params[2].toInt())
        }.toList()

    @Readonly
    fun getShell(unit: MapUnit, shellName: String): Shell? = getShells(unit).firstOrNull { it.name == shellName }

    /** Names of all resources some unit of [ruleset] fires as shells */
    @Readonly
    fun getShellResourceNames(ruleset: Ruleset): Set<String> = ruleset.units.values.asSequence()
        .flatMap { it.getMatchingUniques(UniqueType.FiresShells) }
        .map { it.params[0] }
        .toSet()

    /** `true` if [building] only makes shells (the shell batches): the AI does not build them, it does not use the guns */
    @Readonly
    fun isShellBatch(building: Building, shellResourceNames: Set<String>): Boolean =
        shellResourceNames.isNotEmpty() && building.getMatchingUniques(UniqueType.OneTimeProvideResources)
            .any { it.params[1] in shellResourceNames }

    /**
     * `true` if the tile of [unit] is linked to a city of its civ by unpillaged Railroad tiles, through territory a city
     * connection could pass: no owner, own, city-states not at war, or civs with open borders.
     */
    @Readonly
    fun isConnectedToOwnCityByRailroad(unit: MapUnit): Boolean {
        val civ = unit.civ
        val start = unit.getTile()
        if (start.isCityCenter() && start.getCity()?.civ == civ) return true
        if (start.getUnpillagedRoad() != RoadStatus.Railroad) return false

        @LocalState val reached = HashSet<Tile>()
        @LocalState val toCheck = ArrayDeque<Tile>()
        reached.add(start)
        toCheck.add(start)
        while (toCheck.isNotEmpty()) {
            val tile = toCheck.removeFirst()
            for (neighbor in tile.neighbors) {
                if (neighbor in reached) continue
                if (neighbor.isCityCenter() && neighbor.getCity()?.civ == civ) return true
                if (neighbor.getUnpillagedRoad() != RoadStatus.Railroad) continue
                val owner = neighbor.getOwner()
                if (owner != null && !canPassBordersOf(civ, owner)) continue
                reached.add(neighbor)
                toCheck.add(neighbor)
            }
        }
        return false
    }

    /** Same rule as the city connections ([com.unciv.logic.civilization.transients.CapitalConnectionsFinder]) */
    @Readonly
    private fun canPassBordersOf(civ: Civilization, owner: Civilization): Boolean {
        if (owner == civ) return true
        if (owner.isBarbarian || civ.isBarbarian) return false
        val diplomacyManager = civ.getDiplomacyManager(owner) ?: return false
        if (owner.isCityState && diplomacyManager.diplomaticStatus != DiplomaticStatus.War) return true
        return diplomacyManager.hasOpenBorders
    }

    /** Why [unit] cannot fire at [target] at all, whatever the shell; `null` if the target and the gun are fine */
    @Readonly
    fun getCannotFireReason(unit: MapUnit, target: Tile): String? {
        if (!firesShells(unit)) return "This unit cannot fire shells"
        if (target == unit.getTile()) return "Cannot fire at its own tile"
        if (unit.getTile().aerialDistanceTo(target) > unit.getRange()) return "The target is out of range"
        if (!target.isExplored(unit.civ)) return "The target tile is not explored"
        if (!unit.canAttack()) return "This unit cannot fire any more this turn"
        if (unit.hasUnique(UniqueType.FiringRequiresRailroadConnection) && !isConnectedToOwnCityByRailroad(unit))
            return "No Railroad connection to one of your cities"
        return null
    }

    /** Why [unit] cannot fire [shell] at [target]; `null` if it can */
    @Readonly
    fun getCannotFireReason(unit: MapUnit, shell: Shell, target: Tile): String? {
        val reason = getCannotFireReason(unit, target)
        if (reason != null) return reason
        if (unit.civ.getResourceAmount(shell.resource) < 1) return "No [${shell.name}] in stock"
        return null
    }

    /** `true` if [unit] could fire some shell at some tile now (it has a shell, attacks left and, if needed, the Railroad connection) */
    @Readonly
    fun canFireAnyShell(unit: MapUnit): Boolean {
        if (!firesShells(unit) || !unit.canAttack()) return false
        if (getShells(unit).none { unit.civ.getResourceAmount(it.resource) >= 1 }) return false
        if (unit.hasUnique(UniqueType.FiringRequiresRailroadConnection) && !isConnectedToOwnCityByRailroad(unit)) return false
        return true
    }

    /** Explored tiles [unit] may fire at, ignoring shells in stock and the Railroad connection */
    @Readonly
    fun getTilesInFireRange(unit: MapUnit): List<Tile> = unit.getTile().getTilesInDistance(unit.getRange())
        .filter { it != unit.getTile() && it.isExplored(unit.civ) }
        .toList()

    /**
     * What a shell bursting on [target] with [blastRadius] hits: on every tile the combatant a normal attack would hit
     * (the city, else the military unit, else the civilian), if its civ is at war with [attackerCiv] (barbarians included).
     */
    @Readonly
    fun getTargets(attackerCiv: Civilization, target: Tile, blastRadius: Int): List<ICombatant> =
        target.getTilesInDistance(blastRadius)
            .mapNotNull { Battle.getMapCombatantOfTile(it) }
            .filter { combatant ->
                val civ = combatant.getCivInfo()
                civ != attackerCiv && attackerCiv.isAtWarWith(civ)
                    && !(combatant is CityCombatant && combatant.city.hasJustBeenConquered)
            }.toList()

    /**
     * Fires [shell] from [unit] at [target]: spends 1 shell, hits every target of [getTargets] as a ranged attack of the
     * shell's Strength, then settles the gun's attack and movement once and gives it experience if anything was hit
     * (+2, or +3 if a city was among the targets).
     * The firing civ is notified with numbers only (the target may be invisible), the hit civs by the normal battle notifications.
     * @throws CannotFireException if [getCannotFireReason] refuses the shot - nothing is changed then
     */
    fun fire(unit: MapUnit, shell: Shell, target: Tile): FireResult {
        val civ = unit.civ
        val gameInfo = civ.gameInfo
        val from = unit.getTile()
        Log.debug(OnlineLogTags.railwayGuns, "Turn %d, %s: %s (id %d) at %s requests %s at %s",
            gameInfo.turns, civ.civID, unit.name, unit.id, from.position, shell, target.position)

        val reason = getCannotFireReason(unit, shell, target)
        if (reason != null) {
            Log.warn(OnlineLogTags.railwayGuns, "Turn %d, %s: %s (id %d) at %s cannot fire %s at %s - %s " +
                    "(stock=%d, movement=%.1f, attacksThisTurn=%d)",
                gameInfo.turns, civ.civID, unit.name, unit.id, from.position, shell.name, target.position, reason,
                civ.getResourceAmount(shell.resource), unit.currentMovement, unit.attacksThisTurn)
            throw CannotFireException(reason)
        }

        civ.gainStockpiledResource(shell.resource, -1)
        val stockLeft = civ.getResourceAmount(shell.resource)
        val targets = getTargets(civ, target, shell.blastRadius)
        Log.debug(OnlineLogTags.railwayGuns, "Shell %s spent, %d left; %d targets in radius %d of %s: %s",
            shell.name, stockLeft, targets.size, shell.blastRadius, target.position,
            targets.joinToString { "${it.getName()}(${it.getCivInfo().civID}) at ${it.getTile().position} hp=${it.getHealth()}" })

        val shellCombatant = ShellCombatant(unit, shell.strength)
        var hits = 0
        var kills = 0
        val hitDetails = ArrayList<String>()
        for (defender in targets) {
            val healthBefore = defender.getHealth()
            val wasDefeated = defender.isDefeated()
            Battle.attack(shellCombatant, defender)
            val damage = healthBefore - defender.getHealth()
            if (damage > 0) hits++
            val destroyed = !wasDefeated && defender.isDefeated()
            if (destroyed) kills++
            hitDetails += "${defender.getName()}(${defender.getCivInfo().civID}) at ${defender.getTile().position}: " +
                "-$damage hp, $healthBefore -> ${defender.getHealth()}" + if (destroyed) ", destroyed" else ""
        }

        settleAttack(unit, target)
        if (hits > 0) {
            val xp = if (targets.any { it is CityCombatant }) 3 else 2
            Battle.addXp(MapUnitCombatant(unit), xp, targets.first())
        }

        val text = if (targets.isEmpty()) "[${unit.name}] fired a [${shell.name}]: no targets were hit"
            else "[${unit.name}] fired a [${shell.name}]: targets hit: [$hits], destroyed: [$kills]"
        civ.addNotification(text, LocationAction(target.position, from.position), NotificationCategory.War, unit.name)

        Log.info(OnlineLogTags.railwayGuns, "Turn %d, %s: %s (id %d) at %s fired %s at %s (distance %d, visible=%b): " +
                "targets=%d hits=%d kills=%d, %s left=%d, xp=%d, movement left=%.1f; %s",
            gameInfo.turns, civ.civID, unit.name, unit.id, from.position, shell.name, target.position,
            from.aerialDistanceTo(target), target.isVisible(civ), targets.size, hits, kills, shell.name, stockLeft,
            unit.promotions.XP, unit.currentMovement, if (hitDetails.isEmpty()) "nothing hit" else hitDetails.joinToString("; "))
        return FireResult(shell, target, hits, kills, stockLeft)
    }

    /** Like [Battle] does after a ranged attack, but once per shot however many targets were hit */
    private fun settleAttack(unit: MapUnit, target: Tile) {
        unit.attacksSinceTurnStart.add(target.position)
        unit.attacksThisTurn += 1
        if (unit.hasUnique(UniqueType.CanMoveAfterAttacking) || unit.maxAttacksPerTurn() > unit.attacksThisTurn)
            unit.useMovementPoints(1f)
        else unit.currentMovement = 0f
        if (unit.isFortified() || unit.isSleeping() || unit.isGuarding() || unit.isMoving())
            unit.action = null
    }
}
