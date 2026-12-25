package com.unciv.online

import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.ShellCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.Ruleset
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.models.translations.tr
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online: railway guns and shells available to all nations.
 *
 * - [UniqueType.RailroadOnlyMovement] is handled in the movement code.
 * - [UniqueType.FiresShells]: the gun makes no normal attacks, it fires loaded shells at any explored tile in range
 *   (visibility is not needed), see [fire]. A shell is a unit of the named type: it is brought to the gun and loaded
 *   from the same or an adjacent tile ([loadShell], unit action [UnitActionType.LoadShell]), which removes the shell unit.
 * - [UniqueType.ShellCapacity]: how many shells of any types the gun holds ([MapUnit.loadedShells]).
 *
 * Decisions of the user 2026-11-28: loading costs the gun nothing (it may fire in the same turn), no Railroad connection
 * to a city is needed, the AI builds neither the gun nor the shells.
 *
 * Every load, shot and refusal is logged with the tag `UncivRailGun`.
 */
object RailwayGuns {

    /** One kind of shell a gun can fire, from a [UniqueType.FiresShells] unique; [name] is the shell unit's name */
    class Shell(val name: String, val strength: Int, val blastRadius: Int) {
        override fun toString() = "$name(strength=$strength, radius=$blastRadius)"
    }

    /** What one shot did. [hits] counts the targets that took damage, [kills] those destroyed (cities: defence broken) */
    class FireResult(val shell: Shell, val target: Tile, val hits: Int, val kills: Int, val loadedLeft: Int)

    /** Thrown by [fire] and [loadShell] when the action is refused; the message is translatable */
    class RailwayGunException(message: String) : Exception(message)

    //region Guns and shells

    @Readonly
    fun firesShells(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.FiresShells)

    @Readonly
    fun firesShells(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.FiresShells)

    /** The shells [gun] can fire, in the order of its uniques */
    @Readonly
    fun getShells(gun: MapUnit): List<Shell> = gun.getMatchingUniques(UniqueType.FiresShells)
        .map { Shell(it.params[0], it.params[1].toInt(), it.params[2].toInt()) }
        .toList()

    @Readonly
    fun getShell(gun: MapUnit, shellName: String): Shell? = getShells(gun).firstOrNull { it.name == shellName }

    /** How many shells of any types [gun] holds at most */
    @Readonly
    fun getCapacity(gun: MapUnit): Int = gun.getMatchingUniques(UniqueType.ShellCapacity)
        .maxOfOrNull { it.params[0].toInt() } ?: 1

    @Readonly
    fun getLoadedCount(gun: MapUnit): Int = gun.loadedShells.values.sum()

    @Readonly
    fun getLoaded(gun: MapUnit, shellName: String): Int = gun.loadedShells[shellName] ?: 0

    /** Names of all units some unit of [ruleset] fires as shells */
    @Readonly
    fun getShellUnitNames(ruleset: Ruleset): Set<String> = ruleset.units.values.asSequence()
        .flatMap { it.getMatchingUniques(UniqueType.FiresShells) }
        .map { it.params[0] }
        .toSet()

    //endregion
    //region Loading

    /** Own guns on the tile of [shellUnit] or next to it that fire this kind of shell - full ones included */
    @Readonly
    fun getGunsInReach(shellUnit: MapUnit): List<MapUnit> {
        val tile = shellUnit.getTile()
        return (sequenceOf(tile) + tile.neighbors)
            .flatMap { it.getUnits() }
            .filter { it != shellUnit && it.civ == shellUnit.civ && getShell(it, shellUnit.name) != null }
            .toList()
    }

    /** The gun [shellUnit] would be loaded into: one with free space, the one on its own tile first, then the least loaded */
    @Readonly
    fun getGunToLoad(shellUnit: MapUnit): MapUnit? = getGunsInReach(shellUnit)
        .filter { getLoadedCount(it) < getCapacity(it) }
        .sortedWith(compareBy({ it.getTile() != shellUnit.getTile() }, { getLoadedCount(it) }))
        .firstOrNull()

    /** The "Load the shell" action of a shell unit next to a gun; disabled when every gun in reach is full */
    fun getLoadShellAction(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): UnitAction? {
        val guns = getGunsInReach(unit)
        if (guns.isEmpty()) return null
        val gun = getGunToLoad(unit)
        val title = if (gun == null) "{${UnitActionType.LoadShell.value}} ({All railway guns nearby are full})"
            else "{${UnitActionType.LoadShell.value}}: {${gun.name}} (${getLoadedCount(gun)}/${getCapacity(gun)})"
        return UnitAction(UnitActionType.LoadShell, title = title.tr(),
            action = gun?.let { { tryLoadShell(unit, it) } })
    }

    /** [loadShell] for the unit action button: a refusal (already logged by [loadShell]) must not break the UI */
    private fun tryLoadShell(shellUnit: MapUnit, gun: MapUnit) {
        try {
            loadShell(shellUnit, gun)
        } catch (ex: RailwayGunException) {
            Log.debug(OnlineLogTags.railwayGuns, "Load action of %s (id %d) into %s (id %d) refused: %s",
                shellUnit.name, shellUnit.id, gun.name, gun.id, ex.message)
        }
    }

    /**
     * Loads [shellUnit] into [gun]: the gun gets 1 shell of this type, the shell unit is removed.
     * Costs the gun nothing (decision of the user 2026-11-28).
     * @throws RailwayGunException if the gun cannot take it - nothing is changed then
     */
    fun loadShell(shellUnit: MapUnit, gun: MapUnit) {
        val civ = shellUnit.civ
        val reason = when {
            shellUnit.isDestroyed || gun.isDestroyed -> "The unit is gone"
            gun.civ != civ -> "Not your railway gun"
            getShell(gun, shellUnit.name) == null -> "This railway gun does not fire such shells"
            shellUnit.getTile().aerialDistanceTo(gun.getTile()) > 1 -> "The railway gun is too far away"
            getLoadedCount(gun) >= getCapacity(gun) -> "The railway gun is full"
            else -> null
        }
        if (reason != null) {
            Log.warn(OnlineLogTags.railwayGuns, "Turn %d, %s: cannot load %s (id %d) at %s into %s (id %d) at %s - %s (loaded=%s, capacity=%d)",
                civ.gameInfo.turns, civ.civID, shellUnit.name, shellUnit.id, shellUnit.getTile().position,
                gun.name, gun.id, gun.getTile().position, reason, gun.loadedShells, getCapacity(gun))
            throw RailwayGunException(reason)
        }
        gun.loadedShells[shellUnit.name] = getLoaded(gun, shellUnit.name) + 1
        val shellTile = shellUnit.getTile()
        shellUnit.destroy()
        Log.info(OnlineLogTags.railwayGuns, "Turn %d, %s: loaded %s (id %d) from %s into %s (id %d) at %s, now %s (%d/%d), gun movement %.1f",
            civ.gameInfo.turns, civ.civID, shellUnit.name, shellUnit.id, shellTile.position, gun.name, gun.id, gun.getTile().position,
            gun.loadedShells, getLoadedCount(gun), getCapacity(gun), gun.currentMovement)
    }

    //endregion
    //region Firing

    /** Why [unit] cannot fire at [target] at all, whatever the shell; `null` if the target and the gun are fine */
    @Readonly
    fun getCannotFireReason(unit: MapUnit, target: Tile): String? {
        if (!firesShells(unit)) return "This unit cannot fire shells"
        if (target == unit.getTile()) return "Cannot fire at its own tile"
        if (unit.getTile().aerialDistanceTo(target) > unit.getRange()) return "The target is out of range"
        if (!target.isExplored(unit.civ)) return "The target tile is not explored"
        if (!unit.canAttack()) return "This unit cannot fire any more this turn"
        return null
    }

    /** Why [unit] cannot fire [shell] at [target]; `null` if it can */
    @Readonly
    fun getCannotFireReason(unit: MapUnit, shell: Shell, target: Tile): String? {
        val reason = getCannotFireReason(unit, target)
        if (reason != null) return reason
        if (getLoaded(unit, shell.name) < 1) return "No loaded [${shell.name}]"
        return null
    }

    /** `true` if [unit] could fire some shell at some tile now (a shell is loaded and it has attacks left) */
    @Readonly
    fun canFireAnyShell(unit: MapUnit): Boolean =
        firesShells(unit) && unit.canAttack() && getShells(unit).any { getLoaded(unit, it.name) >= 1 }

    /** Explored tiles [unit] may fire at, ignoring the loaded shells */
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
     * Fires [shell] from [unit] at [target]: spends 1 loaded shell, hits every target of [getTargets] as a ranged attack
     * of the shell's Strength, then settles the gun's attack and movement once and gives it experience if anything was hit
     * (+2, or +3 if a city was among the targets).
     * The firing civ is notified with numbers only (the target may be invisible), the hit civs by the normal battle notifications.
     * @throws RailwayGunException if [getCannotFireReason] refuses the shot - nothing is changed then
     */
    fun fire(unit: MapUnit, shell: Shell, target: Tile): FireResult {
        val civ = unit.civ
        val gameInfo = civ.gameInfo
        val from = unit.getTile()
        Log.debug(OnlineLogTags.railwayGuns, "Turn %d, %s: %s (id %d) at %s requests %s at %s, loaded %s",
            gameInfo.turns, civ.civID, unit.name, unit.id, from.position, shell, target.position, unit.loadedShells)

        val reason = getCannotFireReason(unit, shell, target)
        if (reason != null) {
            Log.warn(OnlineLogTags.railwayGuns, "Turn %d, %s: %s (id %d) at %s cannot fire %s at %s - %s " +
                    "(loaded=%s, movement=%.1f, attacksThisTurn=%d)",
                gameInfo.turns, civ.civID, unit.name, unit.id, from.position, shell.name, target.position, reason,
                unit.loadedShells, unit.currentMovement, unit.attacksThisTurn)
            throw RailwayGunException(reason)
        }

        val left = getLoaded(unit, shell.name) - 1
        if (left > 0) unit.loadedShells[shell.name] = left else unit.loadedShells.remove(shell.name)
        val targets = getTargets(civ, target, shell.blastRadius)
        Log.debug(OnlineLogTags.railwayGuns, "Shell %s spent, loaded now %s; %d targets in radius %d of %s: %s",
            shell.name, unit.loadedShells, targets.size, shell.blastRadius, target.position,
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
                "targets=%d hits=%d kills=%d, loaded left %s, xp=%d, movement left=%.1f; %s",
            gameInfo.turns, civ.civID, unit.name, unit.id, from.position, shell.name, target.position,
            from.aerialDistanceTo(target), target.isVisible(civ), targets.size, hits, kills, unit.loadedShells,
            unit.promotions.XP, unit.currentMovement, if (hitDetails.isEmpty()) "nothing hit" else hitDetails.joinToString("; "))
        return FireResult(shell, target, hits, kills, getLoaded(unit, shell.name))
    }

    /** Like [Battle] does after a ranged attack, but once per shot however many targets were hit (also used by [RocketVolleys]) */
    internal fun settleAttack(unit: MapUnit, target: Tile) {
        unit.attacksSinceTurnStart.add(target.position)
        unit.attacksThisTurn += 1
        if (unit.hasUnique(UniqueType.CanMoveAfterAttacking) || unit.maxAttacksPerTurn() > unit.attacksThisTurn)
            unit.useMovementPoints(1f)
        else unit.currentMovement = 0f
        if (unit.isFortified() || unit.isSleeping() || unit.isGuarding() || unit.isMoving())
            unit.action = null
    }

    //endregion
}
