package com.unciv.online

import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.battle.CombatAction
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.actions.UnitActionsPillage
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.random.Random

/**
 * Unciv Online (edits after stage 8, pack 2 - Kirill's ideas; decisions of the user 2026-12-06):
 *
 * - **Interception of paradrops.** Any paradrop ([UniqueType.MayParadrop]: the Paratrooper of every nation, the Diversant)
 *   may be intercepted by anti-aircraft. The interceptor is one unit with "[x]% chance to intercept air attacks" of a civilization
 *   at war with the paradropping one, with the landing tile in its interception range and an interception left this turn;
 *   the one with the highest chance (then the nearest). It spends its interception even when it misses. A hit costs the
 *   paradropping unit [INTERCEPTION_DAMAGE] HP: with that much health or less it dies in the air and does not land, otherwise
 *   it lands with no movement left (so no pillage either) until the end of the turn. The interceptor gets 2 XP for a hit.
 * - **Missile defense against paradrops** (pack 6 of the edits, 2026-12-07; in pack 2 they did not take part): the ABMs of the
 *   "Dome" ([MissileDefense]: Edge, Center, Ultima) intercept paradrops too, in their interception range, with their missile
 *   defense chance, spending one of their interceptions of the turn ([MissileDefense.getParadropInterceptChance]). They compete
 *   with the anti-aircraft: still one interceptor per paradrop, the best chance first (see [getInterceptChance]); a hit is the same.
 * - **The Diversant** (Soviet Union): pillages the enemy improvement (or road) it lands on for free
 *   ([UniqueType.PillagesOnParadropLanding]), the first pillages of every turn spend no movement
 *   ([UniqueType.FreePillagesPerTurn]), it is destroyed after attacking a city ([UniqueType.DestroyedAfterAttackingCity]).
 *   The AI does not build it ([aiShouldAvoid]).
 *
 * Every paradrop, interception roll, pillage and the end of a Diversant is logged with the tag `UncivParadrop`.
 */
object Paradrops {
    /** HP an intercepted paradrop loses (decision of the user 2026-12-06) */
    const val INTERCEPTION_DAMAGE = 40
    /** Experience of the interceptor for a hit, as for intercepting an air attack */
    private const val INTERCEPTOR_XP = 2

    private val tag = OnlineLogTags.paradrop

    /**
     * What anti-aircraft did to one paradrop: [interceptor] fired with [chance]% and rolled [roll] (0-99, a hit below [chance]);
     * on a [hit] the unit lost [damage] HP and, if [destroyed], died in the air.
     */
    class Interception(val interceptor: MapUnit, val chance: Int, val roll: Int, val hit: Boolean, val damage: Int, val destroyed: Boolean)

    //region Interception

    /** The anti-aircraft unit that would fire at [unit] paradropping onto [destination], `null` if none can */
    @Readonly
    fun findInterceptor(unit: MapUnit, destination: Tile): MapUnit? {
        if (unit.hasUnique(UniqueType.CannotBeIntercepted)) return null
        val dropper = MapUnitCombatant(unit)
        return unit.civ.gameInfo.civilizations.asSequence()
            .filter { it != unit.civ && it.isAlive() && unit.civ.isAtWarWith(it) }
            .flatMap { it.units.getCivUnits() }
            .filter { getInterceptChance(it, destination) > 0 } // pack 5: the S-60 reaches farther, pack 6: missile defense
            .filter { interceptor ->
                val context = GameContext(interceptor.civ, ourCombatant = MapUnitCombatant(interceptor), theirCombatant = dropper,
                    combatAction = CombatAction.Intercept, attackedTile = destination)
                interceptor.getMatchingUniques(UniqueType.CannotInterceptUnits, context).none { dropper.matchesFilter(it.params[0]) }
            }
            .sortedWith(compareByDescending<MapUnit> { getInterceptChance(it, destination) }
                .thenBy { it.getTile().aerialDistanceTo(destination) }
                .thenBy { it.id })
            .firstOrNull()
    }

    /**
     * The chance in % of [interceptor] to intercept a paradrop onto [destination], 0 if it cannot: anti-aircraft with
     * "[x]% chance to intercept air attacks" in its range (the S-60 farther, see [SovietUnits.getParadropInterceptChance]) or
     * a missile defense unit of the "Dome" with an interception left in its range (pack 6, [MissileDefense.getParadropInterceptChance]).
     */
    @Readonly
    fun getInterceptChance(interceptor: MapUnit, destination: Tile): Int = maxOf(
        SovietUnits.getParadropInterceptChance(interceptor, destination),
        MissileDefense.getParadropInterceptChance(interceptor, destination))

    /** The same roll for the same paradrop (game, turn, unit, landing tile): a unit paradrops at most once per turn */
    private fun createRandom(unit: MapUnit, destination: Tile): Random {
        val gameInfo = unit.civ.gameInfo
        var seed = gameInfo.gameId.hashCode().toLong()
        seed = seed * 31 + gameInfo.turns
        seed = seed * 31 + unit.id
        seed = seed * 31 + destination.position.hashCode()
        return Random(seed)
    }

    /**
     * Called by `UnitMovement.moveToTile` when [unit] paradrops from [origin] onto [destination], before it leaves [origin]:
     * the anti-aircraft of the enemies may fire at it. On a hit the damage is dealt here; a unit killed by it is destroyed
     * where it stood and must not land.
     * @return what the anti-aircraft did, `null` if nobody fired
     */
    fun beforeLanding(unit: MapUnit, origin: Tile, destination: Tile, random: Random = createRandom(unit, destination)): Interception? {
        val turn = unit.civ.gameInfo.turns
        Log.info(tag, "Turn %d: %s (id %d) of %s paradrops from %s to %s (%d tiles, owner %s), hp %d",
            turn, unit.name, unit.id, unit.civ.civID, origin.position, destination.position, origin.aerialDistanceTo(destination),
            destination.getOwner()?.civID ?: "none", unit.health)

        val interceptor = findInterceptor(unit, destination)
        if (interceptor == null) {
            Log.info(tag, "Turn %d: no anti-aircraft of an enemy of %s covers %s - the paradrop of %s (id %d) is not intercepted",
                turn, unit.civ.civID, destination.position, unit.name, unit.id)
            return null
        }

        val chance = getInterceptChance(interceptor, destination)
        val kind = if (MissileDefense.isAbm(interceptor)) "missile defense" else "anti-aircraft"
        val roll = random.nextInt(100)
        interceptor.attacksThisTurn++ // the interception is spent even on a miss, as with air attacks
        if (MissileDefense.isAbm(interceptor))
            Log.info(tag, "Turn %d: %s (id %d) of %s spends a missile defense interception on the paradrop: %d/%d left",
                turn, interceptor.name, interceptor.id, interceptor.civ.civID,
                MissileDefense.interceptionsLeft(interceptor), MissileDefense.interceptionsPerTurn(interceptor))
        if (roll >= chance) {
            Log.info(tag, "Turn %d: %s (id %d, %s) of %s at %s missed the paradrop of %s (id %d) of %s onto %s: roll %d, chance %d%%",
                turn, interceptor.name, interceptor.id, kind, interceptor.civ.civID, interceptor.getTile().position,
                unit.name, unit.id, unit.civ.civID, destination.position, roll, chance)
            return Interception(interceptor, chance, roll, hit = false, damage = 0, destroyed = false)
        }

        val healthBefore = unit.health
        val destroyed = healthBefore <= INTERCEPTION_DAMAGE
        val damage = minOf(INTERCEPTION_DAMAGE, healthBefore)
        Battle.addXp(MapUnitCombatant(interceptor), INTERCEPTOR_XP, MapUnitCombatant(unit))
        Log.info(tag, "Turn %d: %s (id %d, %s) of %s at %s hit the paradrop of %s (id %d) of %s onto %s: roll %d, chance %d%%, hp %d -> %d%s, interceptor xp +%d",
            turn, interceptor.name, interceptor.id, kind, interceptor.civ.civID, interceptor.getTile().position,
            unit.name, unit.id, unit.civ.civID, destination.position, roll, chance, healthBefore, healthBefore - damage,
            if (destroyed) ", destroyed in the air" else ", lands with no movement", INTERCEPTOR_XP)
        notifyInterception(unit, interceptor, origin, destination, damage, destroyed)

        if (destroyed) {
            unit.destroy()
            Revival.onUnitKilled(unit, MapUnitCombatant(interceptor), "shot down during a paradrop") // pack 3: the Prefect rises again
        }
        else unit.takeDamage(damage)
        return Interception(interceptor, chance, roll, hit = true, damage = damage, destroyed = destroyed)
    }

    private fun notifyInterception(unit: MapUnit, interceptor: MapUnit, origin: Tile, destination: Tile, damage: Int, destroyed: Boolean) {
        val unitName = unit.name
        val interceptorName = interceptor.name
        val interceptorCiv = interceptor.civ.civName
        val dropperSeesInterceptor = interceptor.getTile() in unit.civ.viewableTiles
        val dropperText = when {
            destroyed && dropperSeesInterceptor -> "Our [$unitName] was shot down during the paradrop by [$interceptorName] ([$interceptorCiv])"
            destroyed -> "Our [$unitName] was shot down during the paradrop by unknown anti-aircraft"
            dropperSeesInterceptor -> "Our [$unitName] was hit during the paradrop by [$interceptorName] ([$interceptorCiv]): [-$damage] HP, it cannot move this turn"
            else -> "Our [$unitName] was hit during the paradrop by unknown anti-aircraft: [-$damage] HP, it cannot move this turn"
        }
        // An unseen interceptor stays unknown: its icon would give its type away
        val dropperIcons = if (dropperSeesInterceptor) arrayOf(unitName, NotificationIcon.War, interceptorName)
            else arrayOf(unitName, NotificationIcon.War)
        unit.civ.addNotification(dropperText, if (destroyed) origin.position else destination.position,
            NotificationCategory.War, *dropperIcons)

        val interceptorText = if (destroyed) "Our [$interceptorName] shot down an enemy paradrop: [$unitName] ([${unit.civ.civName}])"
            else "Our [$interceptorName] hit an enemy paradrop: [$unitName] ([${unit.civ.civName}]), [-$damage] HP"
        interceptor.civ.addNotification(interceptorText, LocationAction(interceptor.getTile().position, destination.position),
            NotificationCategory.War, interceptorName, NotificationIcon.War, unitName)
    }

    //endregion
    //region Landing and pillage

    /**
     * Called by `UnitMovement.moveToTile` after [unit] landed on [destination] (movement and attack of the paradrop already spent).
     * An intercepted unit loses the rest of its movement; a Diversant that was not intercepted pillages the enemy improvement there.
     */
    fun afterLanding(unit: MapUnit, destination: Tile, interception: Interception?) {
        val turn = unit.civ.gameInfo.turns
        if (unit.isDestroyed) {
            Log.info(tag, "Turn %d: %s (id %d) of %s died on landing at %s (a mine)", turn, unit.name, unit.id, unit.civ.civID, destination.position)
            return
        }
        if (interception?.hit == true) {
            unit.currentMovement = 0f
            Log.info(tag, "Turn %d: %s (id %d) of %s landed at %s after the interception: hp %d, no movement and no pillage this turn",
                turn, unit.name, unit.id, unit.civ.civID, destination.position, unit.health)
            return
        }
        if (!unit.hasUnique(UniqueType.PillagesOnParadropLanding)) {
            Log.info(tag, "Turn %d: %s (id %d) of %s landed at %s, movement left %.1f",
                turn, unit.name, unit.id, unit.civ.civID, destination.position, unit.currentMovement)
            return
        }

        val owner = destination.getOwner()
        val improvement = destination.getImprovementToPillageName()
        val skipReason = when {
            owner == null -> "the tile has no owner"
            !unit.civ.isAtWarWith(owner) -> "not at war with the owner ${owner.civID}"
            improvement == null -> "nothing to pillage"
            !UnitActionsPillage.canPillage(unit, destination) -> "pillage is not allowed here"
            else -> null
        }
        if (skipReason != null) {
            Log.info(tag, "Turn %d: %s (id %d) of %s landed at %s and pillaged nothing: %s, movement left %.1f",
                turn, unit.name, unit.id, unit.civ.civID, destination.position, skipReason, unit.currentMovement)
            return
        }
        val healthBefore = unit.health
        UnitActionsPillage.pillage(unit, destination, spendMovement = false)
        Log.info(tag, "Turn %d: %s (id %d) of %s landed at %s and pillaged %s of %s for free: hp %d -> %d, movement left %.1f, free pillages this turn %d/%d",
            turn, unit.name, unit.id, unit.civ.civID, destination.position, improvement, owner!!.civID, healthBefore, unit.health,
            unit.currentMovement, unit.freePillagesUsed, getFreePillagesPerTurn(unit))
    }

    /** How many pillages per turn [unit] makes without spending movement */
    @Readonly
    fun getFreePillagesPerTurn(unit: MapUnit): Int =
        unit.getMatchingUniques(UniqueType.FreePillagesPerTurn).sumOf { it.params[0].toInt() }

    /** How many free pillages [unit] has left this turn */
    @Readonly
    fun getFreePillagesLeft(unit: MapUnit): Int = (getFreePillagesPerTurn(unit) - unit.freePillagesUsed).coerceAtLeast(0)

    /**
     * Called by the Pillage action of [unit] on [tile]: spends one free pillage of this turn if it has any.
     * @return `true` if this pillage spends no movement
     */
    fun tryUseFreePillage(unit: MapUnit, tile: Tile): Boolean {
        val allowed = getFreePillagesPerTurn(unit)
        if (allowed <= 0) return false
        val turn = unit.civ.gameInfo.turns
        if (unit.freePillagesUsed >= allowed) {
            Log.info(tag, "Turn %d: %s (id %d) of %s pillages %s and spends movement: the free pillages of this turn are used (%d/%d)",
                turn, unit.name, unit.id, unit.civ.civID, tile.position, unit.freePillagesUsed, allowed)
            return false
        }
        unit.freePillagesUsed++
        Log.info(tag, "Turn %d: %s (id %d) of %s pillages %s for free (%d/%d this turn), movement %.1f",
            turn, unit.name, unit.id, unit.civ.civID, tile.position, unit.freePillagesUsed, allowed, unit.currentMovement)
        return true
    }

    //endregion
    //region Attacks on cities and the AI

    /**
     * Called by `Battle.attack` after [attacker] attacked [city]: a unit with [UniqueType.DestroyedAfterAttackingCity] is destroyed.
     * @return `true` if [attacker] has that unique (destroyed now or already killed in the attack)
     */
    fun onAttackedCity(attacker: MapUnitCombatant, city: CityCombatant): Boolean {
        val unit = attacker.unit
        if (!unit.hasUnique(UniqueType.DestroyedAfterAttackingCity)) return false
        val turn = unit.civ.gameInfo.turns
        if (attacker.isDefeated() || unit.isDestroyed) {
            Log.info(tag, "Turn %d: %s (id %d) of %s was killed attacking %s of %s (city hp %d)",
                turn, unit.name, unit.id, unit.civ.civID, city.getName(), city.getCivInfo().civID, city.getHealth())
            return true
        }
        Log.info(tag, "Turn %d: %s (id %d) of %s at %s is destroyed after attacking %s of %s (city hp %d, its hp %d)",
            turn, unit.name, unit.id, unit.civ.civID, unit.getTile().position, city.getName(), city.getCivInfo().civID,
            city.getHealth(), unit.health)
        unit.civ.addNotification("Our [${unit.name}] was lost in the attack on [${city.getName()}]", city.getTile().position,
            NotificationCategory.War, unit.name, NotificationIcon.War)
        DeathScience.destroy(unit, "lost attacking a city")
        return true
    }

    /** `true` for units the AI should not build: the Diversant (the AI of Unciv never paradrops) */
    @Readonly
    fun aiShouldAvoid(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.PillagesOnParadropLanding)

    //endregion
}
