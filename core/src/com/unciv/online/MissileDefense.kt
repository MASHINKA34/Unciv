package com.unciv.online

import com.unciv.logic.battle.CombatAction
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.Ruleset
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import com.unciv.view.MapUnitView
import yairm210.purity.annotations.Readonly
import kotlin.random.Random

/**
 * Unciv Online, stage 7: missile defense of the national project "Dome" - the ABM units Edge, Center and Ultima
 * ([UniqueType.MissileDefense]: chance and damage cut; range = `interceptRange`; interceptions per turn = 1 + extra).
 *
 * Two layers: an air attack on a civ's units or cities - or a nuke hitting the civ - first meets that civ's one best ABM in range
 * with an interception left (the attempt uses one of its interceptions for this turn, hit or miss). On success:
 * - a missile (self-destructing or nuclear: Guided Missile, Shahed, Nuclear and Thermonuclear Missile, Atomic Bomb) is destroyed
 *   without effect - also through "Cannot be intercepted";
 * - any other air attack still happens, with its damage to the target cut by the ABM's percentage.
 * Then the usual interceptors act as before (they cannot touch "Cannot be intercepted"). ABMs take no part in the usual
 * interception (they have no "chance to intercept air attacks"). Recon drones: shot down like by an interceptor (see [ReconDrones]).
 * Paradrops (since pack 6 of the edits after stage 8): an ABM competes with the anti-aircraft with its chance, see
 * [getParadropInterceptChance] and [Paradrops].
 *
 * Hooks: [com.unciv.logic.battle.Battle.attack] (before the usual interception), [com.unciv.logic.battle.Nuke] (for every civ hit),
 * [ReconDrones]. The AI keeps at most [AI_MAX_ABMS] ABMs, standing in its largest cities. Logged with the tag `UncivNuclear`.
 */
object MissileDefense {
    private val tag = OnlineLogTags.nuclear

    const val AI_MAX_ABMS = 2

    enum class Outcome { Missed, ShotDown, DamageCut }

    /** One interception attempt; [damageFactor] is what remains of the attack's damage to its target */
    data class Interception(val abm: MapUnit, val outcome: Outcome, val chance: Int, val roll: Int, val damageCutPercent: Int) {
        val damageFactor: Float get() = if (outcome == Outcome.DamageCut) (1f - damageCutPercent / 100f).coerceAtLeast(0f) else 1f
    }

    @Readonly fun isAbm(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.MissileDefense)
    @Readonly fun isAbm(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.MissileDefense)

    /** Chance of a successful interception, % */
    @Readonly fun chanceOf(unit: MapUnit): Int =
        unit.getMatchingUniques(UniqueType.MissileDefense).maxOfOrNull { it.params[0].toInt() } ?: 0

    /** How much a successful interception cuts the damage of an air attack that is not a missile, % */
    @Readonly fun damageCutOf(unit: MapUnit): Int =
        unit.getMatchingUniques(UniqueType.MissileDefense).maxOfOrNull { it.params[1].toInt() } ?: 0

    @Readonly fun interceptionsPerTurn(unit: MapUnit): Int =
        1 + unit.getMatchingUniques(UniqueType.ExtraInterceptionsPerTurn).sumOf { it.params[0].toInt() }

    @Readonly fun interceptionsLeft(unit: MapUnit): Int = (interceptionsPerTurn(unit) - unit.attacksThisTurn).coerceAtLeast(0)

    /** An ABM that may still intercept this turn and reaches [tile] */
    @Readonly
    fun canDefend(unit: MapUnit, tile: Tile): Boolean =
        isAbm(unit) && unit.hasTile() && interceptionsLeft(unit) > 0 && unit.getTile().aerialDistanceTo(tile) <= unit.getInterceptionRange()

    /** The chance in % of [unit] to intercept a paradrop onto [tile] as missile defense: its chance if it [canDefend] the tile, else 0 */
    @Readonly
    fun getParadropInterceptChance(unit: MapUnit, tile: Tile): Int = if (canDefend(unit, tile)) chanceOf(unit) else 0

    /** A missile: an air unit that destroys itself when attacking, or a nuclear weapon */
    @Readonly
    fun isMissile(unit: MapUnit): Boolean =
        unit.baseUnit.isAirUnit() && (unit.hasUnique(UniqueType.SelfDestructs) || unit.isNuclearWeapon())

    /** The buildings the ABMs require through "<if [building] is constructed>" - the national wonder "Dome" */
    @Readonly
    fun requiredBuildings(ruleset: Ruleset): Set<String> = ruleset.units.values.asSequence()
        .filter { isAbm(it) }
        .flatMap { it.uniqueObjects.asSequence() }
        .flatMap { it.modifiers.asSequence() }
        .filter { it.type == UniqueType.ConditionalBuildingBuilt }
        .map { it.params[0] }
        .filter { ruleset.buildings.containsKey(it) }
        .toSet()

    /** The ABM of [civ] that would meet an air attack on [tile]: the best chance among those that can defend it */
    @Readonly
    fun bestAbm(civ: Civilization, tile: Tile): MapUnit? =
        civ.units.getCivUnits().filter { canDefend(it, tile) }.maxByOrNull { chanceOf(it) }

    /**
     * The missile defense of [defendingCiv] meets the air attack of [attacker] on [attackedTile].
     * A missile shot down is destroyed here. @return null when no ABM could act (no air attack, no ABM in range or none left)
     */
    fun tryDefend(attacker: MapUnitCombatant, attackedTile: Tile, defendingCiv: Civilization, random: Random? = null): Interception? {
        val unit = attacker.unit
        val attackingCiv = attacker.getCivInfo()
        if (!unit.baseUnit.isAirUnit() || defendingCiv == attackingCiv || attacker.isDefeated()) return null
        val abm = bestAbm(defendingCiv, attackedTile) ?: return null
        abm.attacksThisTurn++
        val chance = chanceOf(abm)
        val rng = random ?: GameContext(attacker, null, attackedTile, CombatAction.Intercept).stateBasedRandom("MissileDefense.tryDefend")
        val roll = rng.nextInt(100)
        val missile = isMissile(unit)
        val outcome = when {
            roll >= chance -> Outcome.Missed
            missile -> Outcome.ShotDown
            else -> Outcome.DamageCut
        }
        val result = Interception(abm, outcome, chance, roll, damageCutOf(abm))
        val turn = attackingCiv.gameInfo.turns
        Log.info(tag, "Turn %d: %s (id %d) of %s at %s meets %s (id %d, %s) of %s over %s: chance %d%%, roll %d - %s%s; interceptions left %d/%d",
            turn, abm.name, abm.id, defendingCiv.civID, abm.getTile().position, unit.name, unit.id, if (missile) "missile" else "air attack",
            attackingCiv.civID, attackedTile.position, chance, roll, outcome,
            if (outcome == Outcome.DamageCut) " by ${result.damageCutPercent}%" else "", interceptionsLeft(abm), interceptionsPerTurn(abm))

        val unitName = unit.name
        val abmName = abm.name
        val locations = LocationAction(abm.getTile().position, attackedTile.position)
        when (outcome) {
            Outcome.ShotDown -> {
                unit.takeDamage(unit.health) // destroyed, no explosion
                attackingCiv.addNotification("Our [$unitName] was shot down by missile defense ([$abmName])",
                    LocationAction(attackedTile.position), NotificationCategory.War, unitName, NotificationIcon.Death, abmName)
                defendingCiv.addNotification("Our [$abmName] shot down an enemy [$unitName]",
                    locations, NotificationCategory.War, abmName, NotificationIcon.Death, unitName)
            }
            Outcome.DamageCut -> {
                attackingCiv.addNotification("Missile defense ([$abmName]) cut the damage of our [$unitName] by [${result.damageCutPercent}]%",
                    LocationAction(attackedTile.position), NotificationCategory.War, unitName, NotificationIcon.War, abmName)
                defendingCiv.addNotification("Our [$abmName] cut the damage of an enemy [$unitName] by [${result.damageCutPercent}]%",
                    locations, NotificationCategory.War, abmName, NotificationIcon.War, unitName)
            }
            Outcome.Missed -> defendingCiv.addNotification("Our [$abmName] failed to intercept an enemy [$unitName]",
                locations, NotificationCategory.War, abmName, NotificationIcon.War, unitName)
        }
        return result
    }

    /** The AI's ABM: stays fortified in the largest own city that has no ABM yet */
    fun automateAbm(unitView: MapUnitView) {
        val unit = unitView.getUnit()
        val civ = unit.civ
        val tile = unit.getTile()
        val here = tile.getCity()
        if (here != null && here.civ == civ && tile.isCityCenter()) {
            val otherAbmHere = tile.getUnits().any { it != unit && isAbm(it) }
            if (!otherAbmHere) {
                if (!unit.isFortified() && unit.canFortify()) unit.fortify()
                return
            }
        }
        val target = civ.cities.sortedByDescending { it.population.population }
            .firstOrNull { city -> city.getCenterTile().getUnits().none { isAbm(it) } && unit.movement.canReach(city.getCenterTile()) }
        if (target == null) {
            Log.debug(tag, "Turn %d, %s AI: %s (id %d) at %s has no free city to guard", civ.gameInfo.turns, civ.civID, unit.name, unit.id, tile.position)
            if (!unit.isFortified() && unit.canFortify()) unit.fortify()
            return
        }
        val reached = unit.movement.headTowards(target.getCenterTile())
        Log.debug(tag, "Turn %d, %s AI: %s (id %d) heads to guard %s, now at %s", civ.gameInfo.turns, civ.civID, unit.name, unit.id,
            target.name, reached.position)
        if (reached == target.getCenterTile() && unit.canFortify()) unit.fortify()
    }
}
