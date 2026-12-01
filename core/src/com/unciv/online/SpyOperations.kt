package com.unciv.online

import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.city.City
import com.unciv.logic.city.CityFlags
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.CityAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.models.Spy
import com.unciv.models.SpyAction
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.PerpetualConstruction
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.stats.Stats
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.random.Random

/**
 * Unciv Online, stage 5: spy operations in a city of another major civ where the spy has set up its network
 * (at peace too; not in city-states, not in own cities). Chosen in the espionage screen instead of stealing tech:
 *
 * | Operation | Preparation | Effect on success |
 * |---|---|---|
 * | [SpyAction.Sabotage] | 6 turns | 50/50: a random building is destroyed (no wonder, palace or free building; one copy of a repeatable one) or [SABOTAGE_PRODUCTION_PERCENT]% Production for 5 turns (always the latter without such buildings) |
 * | [SpyAction.DamageProductionLine] | 4 turns | the progress of the current construction is lost |
 * | [SpyAction.DestroyGarrison] | 8 turns | city strength [GARRISON_STRENGTH_PERCENT]% for 20 turns; no spy may target the garrison again until 10 turns after the effect ends |
 *
 * - Chance of success by rank 50/65/80% ([getBaseSuccessChance]), [COUNTER_INTELLIGENCE_PENALTY] points less with a
 *   counter-intelligence spy of the owner in the city. The window shows the chance without it ([getSuccessChance]).
 * - Failure: caught and killed with [CAUGHT_CHANCE]% - the victim learns whose spy it was, -15 opinion and the demand to stop
 *   spying, the defending spy levels up (as when a tech thief is caught). Not caught: the victim learns nothing.
 * - Success: notification to the victim without the culprit, the spy levels up.
 * - After any attempt the spy cannot start an operation for [OPERATION_COOLDOWN] turns ([Spy.operationCooldown]) and steals tech.
 * - A preparation can be cancelled at any time ([cancelOperation], moving away too) - no cooldown then.
 * - Effects are city flags counted in the victim's turns ([CityFlags.SabotagedProduction], [CityFlags.GarrisonDestroyed],
 *   [CityFlags.GarrisonRecovering]); see [onCityFlagExpired].
 *
 * Rolls are deterministic per spy, city and turn (anti save-scum, like stealing tech). Decisions of the user 2026-12-01.
 * Logged with the tag `UncivSpy`.
 */
object SpyOperations {

    val operations = listOf(SpyAction.Sabotage, SpyAction.DamageProductionLine, SpyAction.DestroyGarrison)

    const val OPERATION_COOLDOWN = 10
    const val CAUGHT_CHANCE = 50
    const val COUNTER_INTELLIGENCE_PENALTY = 25
    const val SABOTAGE_PRODUCTION_PERCENT = -50
    const val SABOTAGE_PRODUCTION_TURNS = 5
    const val GARRISON_STRENGTH_PERCENT = -50
    const val GARRISON_DESTROYED_TURNS = 20
    const val GARRISON_RECOVERY_TURNS = 10

    /** Name of the source in the city's Production breakdown */
    const val SABOTAGE_SOURCE = "Sabotage"

    enum class Outcome { Success, Escaped, Caught }

    @Readonly
    fun isOperation(action: SpyAction) = action in operations

    @Readonly
    fun getPreparationTurns(action: SpyAction): Int = when (action) {
        SpyAction.Sabotage -> 6
        SpyAction.DamageProductionLine -> 4
        SpyAction.DestroyGarrison -> 8
        else -> 0
    }

    //region Chance

    /** 50% for a novice, 65% for an agent, 80% for a special agent (+15 per rank beyond in mods, at most 95) */
    @Readonly
    fun getBaseSuccessChance(spy: Spy): Int = (50 + 15 * (spy.getEffectiveRank() - 1)).coerceIn(5, 95)

    /** The counter-intelligence spy of the city's owner in [city], if there is one at work */
    @Readonly
    fun getDefendingSpy(city: City): Spy? = city.civ.espionageManager.getSpyAssignedToCity(city)
        ?.takeIf { it.isAlive() && it.action == SpyAction.CounterIntelligence }

    /** Chance of success in percent. [includeHiddenFactors] = false for the window: the player must not learn about
     *  a counter-intelligence spy from the number */
    @Readonly
    fun getSuccessChance(spy: Spy, city: City, includeHiddenFactors: Boolean): Int {
        var chance = getBaseSuccessChance(spy)
        if (includeHiddenFactors && getDefendingSpy(city) != null) chance -= COUNTER_INTELLIGENCE_PENALTY
        return chance.coerceIn(0, 100)
    }

    /** Success with [chance] percent, otherwise caught with [CAUGHT_CHANCE] percent */
    fun rollOutcome(chance: Int, random: Random): Outcome {
        if (random.nextInt(100) < chance) return Outcome.Success
        return if (random.nextInt(100) < CAUGHT_CHANCE) Outcome.Caught else Outcome.Escaped
    }
    //endregion

    //region Availability

    /** Whether [spy] may choose operations at all: set up in a city of another living major civ */
    @Readonly
    fun canChooseOperations(spy: Spy): Boolean = getNotAvailableReason(spy) == null

    @Readonly
    private fun getNotAvailableReason(spy: Spy): String? {
        if (!spy.isAlive()) return "The spy is not in a city"
        val city = spy.getCityOrNull() ?: return "The spy is not in a city"
        if (city.civ == spy.civInfo || !city.civ.isMajorCiv) return "Only in cities of other major civilizations"
        if (!spy.isSetUp()) return "The spy has not established a network yet"
        return null
    }

    /** Turns until the garrison of [city] may be targeted again (the effect plus the recovery), 0 when it may */
    @Readonly
    fun getGarrisonBlockedTurns(city: City): Int = when {
        city.hasFlag(CityFlags.GarrisonDestroyed) -> city.getFlag(CityFlags.GarrisonDestroyed) + GARRISON_RECOVERY_TURNS
        city.hasFlag(CityFlags.GarrisonRecovering) -> city.getFlag(CityFlags.GarrisonRecovering)
        else -> 0
    }

    /** Why [spy] cannot start [action] now (a translatable text), `null` if it can. Not for the action in progress. */
    @Readonly
    fun getCannotStartReason(spy: Spy, action: SpyAction): String? {
        getNotAvailableReason(spy)?.let { return it }
        if (!isOperation(action)) return "Unknown operation"
        if (spy.operationCooldown > 0) return "Next operation in [${spy.operationCooldown}] turns"
        if (action == SpyAction.DestroyGarrison) {
            val blocked = getGarrisonBlockedTurns(spy.getCity())
            if (blocked > 0) return "The garrison of this city cannot be targeted for another [$blocked] turns"
        }
        return null
    }
    //endregion

    //region Choice

    /** Starts the preparation of [action]; refused with a log line if [getCannotStartReason] says no */
    fun startOperation(spy: Spy, action: SpyAction, byAi: Boolean = false): Boolean {
        val city = spy.getCityOrNull()
        if (spy.action == action) {
            Log.debug(OnlineLogTags.espionage, "Spy %s (%s): %s is already being prepared in %s", spy.name, spy.civInfo.civID, action, city?.name)
            return false
        }
        val reason = getCannotStartReason(spy, action)
        if (reason != null) {
            Log.warn(OnlineLogTags.espionage, "Spy %s (%s) cannot start %s in %s: %s", spy.name, spy.civInfo.civID, action, city?.name, reason)
            return false
        }
        val previous = spy.action
        val turns = getPreparationTurns(action)
        spy.setAction(action, turns)
        Log.info(OnlineLogTags.espionage, "Turn %d: spy %s (%s, rank %d%s) starts %s in %s of %s: preparation %d turns, chance %d%% (with hidden factors %d%%), previous action %s",
            spy.civInfo.gameInfo.turns, spy.name, spy.civInfo.civID, spy.getEffectiveRank(), if (byAi) ", AI" else "", action,
            city!!.name, city.civ.civID, turns, getSuccessChance(spy, city, false), getSuccessChance(spy, city, true), previous)
        return true
    }

    /** Back to stealing tech: cancels a preparation (without cooldown); does nothing for other actions */
    fun cancelOperation(spy: Spy): Boolean {
        if (!isOperation(spy.action)) return false
        val action = spy.action
        val turnsLeft = spy.turnsRemainingForAction
        spy.resumeStealingTech()
        Log.info(OnlineLogTags.espionage, "Turn %d: spy %s (%s) cancelled %s in %s with %d turns of preparation left, now %s",
            spy.civInfo.gameInfo.turns, spy.name, spy.civInfo.civID, action, spy.getCityOrNull()?.name, turnsLeft, spy.action)
        return true
    }
    //endregion

    //region Completion

    /** Deterministic random of an operation: spy, city and turn (anti save-scum) */
    @Readonly
    private fun operationRandom(spy: Spy): Random = Random(spy.randomSeed() * 31 + spy.action.ordinal)

    /** End of the preparation of the current operation of [spy] (from [Spy.endTurn]) */
    fun complete(spy: Spy, random: Random = operationRandom(spy)) {
        val action = spy.action
        val city = spy.getCityOrNull()
        val turn = spy.civInfo.gameInfo.turns
        if (city == null || getNotAvailableReason(spy) != null) {
            Log.warn(OnlineLogTags.espionage, "Turn %d: spy %s (%s): %s cancelled at completion - %s", turn, spy.name,
                spy.civInfo.civID, action, getNotAvailableReason(spy))
            if (city != null) spy.addNotification("Operation [${action.displayString}] of your spy [${spy.name}] in [${city.name}] was cancelled.")
            if (city != null) spy.resumeStealingTech() else spy.setAction(SpyAction.None)
            return
        }
        if (action == SpyAction.DestroyGarrison && getGarrisonBlockedTurns(city) > 0) {
            Log.info(OnlineLogTags.espionage, "Turn %d: spy %s (%s): %s in %s cancelled at completion - the garrison is already destroyed or recovering (%d turns)",
                turn, spy.name, spy.civInfo.civID, action, city.name, getGarrisonBlockedTurns(city))
            spy.addNotification("Operation [${action.displayString}] of your spy [${spy.name}] in [${city.name}] was cancelled: the garrison there has already been destroyed.")
            spy.resumeStealingTech()
            return
        }

        val victim = city.civ
        val chance = getSuccessChance(spy, city, true)
        val defendingSpy = getDefendingSpy(city)
        val outcome = rollOutcome(chance, random)
        spy.operationCooldown = OPERATION_COOLDOWN
        Log.info(OnlineLogTags.espionage, "Turn %d: spy %s (%s, rank %d) completes %s in %s of %s: chance %d%% (counter-intelligence %s) -> %s",
            turn, spy.name, spy.civInfo.civID, spy.getEffectiveRank(), action, city.name, victim.civID, chance,
            defendingSpy?.name ?: "none", outcome)

        when (outcome) {
            Outcome.Success -> {
                when (action) {
                    SpyAction.Sabotage -> sabotage(spy, city, random)
                    SpyAction.DamageProductionLine -> damageProductionLine(spy, city)
                    SpyAction.DestroyGarrison -> destroyGarrison(spy, city)
                    else -> {}
                }
                city.cityStats.update()
                spy.levelUpSpy()
                spy.resumeStealingTech()
            }
            Outcome.Escaped -> {
                spy.addNotification("Operation [${action.displayString}] of your spy [${spy.name}] in [${city.name}] failed, but the spy escaped unnoticed.")
                spy.resumeStealingTech()
            }
            Outcome.Caught -> {
                val victimText = if (defendingSpy == null)
                    "A spy from [${spy.civInfo.civName}] was caught and killed during the operation [${action.displayString}] in [${city.name}]!"
                else "A spy from [${spy.civInfo.civName}] was caught and killed by [${defendingSpy.name}] during the operation [${action.displayString}] in [${city.name}]!"
                notifyVictim(victim, city, victimText)
                spy.addNotification("Your spy [${spy.name}] was caught and killed during the operation [${action.displayString}] in [${city.name}]!")
                defendingSpy?.levelUpSpy()
                spy.killSpy()
                spy.demandToNotBeSpiedOn(victim)
                Log.info(OnlineLogTags.espionage, "Spy %s of %s killed in %s; defending spy %s levelled up; %s demands to stop spying",
                    spy.name, spy.civInfo.civID, city.name, defendingSpy?.name ?: "none", victim.civID)
            }
        }
    }

    private fun notifyVictim(victim: Civilization, city: City, text: String) {
        victim.addNotification(text, CityAction.withLocation(city), NotificationCategory.Espionage, NotificationIcon.Spy)
    }

    /** Buildings a sabotage may destroy: no wonders (national ones too), no palace or buildings moving with the capital,
     *  no free buildings (they would come back), sorted by name for a deterministic choice */
    @Readonly
    fun getDestroyableBuildings(city: City): List<Building> {
        val freeBuildings = city.civ.civConstructions.getFreeBuildingNames(city)
        return city.cityConstructions.getBuiltBuildings()
            .filter { building ->
                !building.isAnyWonder()
                    && !building.hasUnique(UniqueType.IndicatesCapital, city.state)
                    && !building.hasUnique(UniqueType.MovesToNewCapital, city.state)
                    && building.name !in freeBuildings
            }
            .sortedBy { it.name }
            .toList()
    }

    private fun sabotage(spy: Spy, city: City, random: Random) {
        val destroyBuilding = random.nextBoolean()
        val candidates = getDestroyableBuildings(city)
        if (destroyBuilding && candidates.isNotEmpty()) {
            val building = candidates.random(random)
            val copiesBefore = city.cityConstructions.getBuiltCount(building)
            if (building.isRepeatable()) city.cityConstructions.removeBuildingCopy(building)
            else city.cityConstructions.removeBuilding(building)
            city.population.unassignExtraPopulation() // the building may have had specialist slots
            city.population.autoAssignPopulation()
            city.civ.cache.updateCivResources() // it may have provided or required resources
            Log.info(OnlineLogTags.espionage, "Sabotage in %s of %s: destroyed %s (copies %d -> %d), %d candidates",
                city.name, city.civ.civID, building.name, copiesBefore, city.cityConstructions.getBuiltCount(building), candidates.size)
            spy.addNotification("Your spy [${spy.name}] destroyed the [${building.name}] in [${city.name}]!")
            notifyVictim(city.civ, city, "An unidentified spy destroyed the [${building.name}] in [${city.name}]!")
            return
        }
        // +1: the victim's next turn start counts down before its first turn with the effect
        city.setFlag(CityFlags.SabotagedProduction, SABOTAGE_PRODUCTION_TURNS + 1)
        Log.info(OnlineLogTags.espionage, "Sabotage in %s of %s: %d%% Production for %d turns (coin: building=%s, %d candidates)",
            city.name, city.civ.civID, SABOTAGE_PRODUCTION_PERCENT, SABOTAGE_PRODUCTION_TURNS, destroyBuilding, candidates.size)
        spy.addNotification("Your spy [${spy.name}] sabotaged the production in [${city.name}]: [$SABOTAGE_PRODUCTION_PERCENT]% Production for [$SABOTAGE_PRODUCTION_TURNS] turns!")
        notifyVictim(city.civ, city, "An unidentified spy sabotaged the production in [${city.name}]: [$SABOTAGE_PRODUCTION_PERCENT]% Production for [$SABOTAGE_PRODUCTION_TURNS] turns!")
    }

    private fun damageProductionLine(spy: Spy, city: City) {
        val constructions = city.cityConstructions
        val construction = constructions.getCurrentConstruction()
        val name = construction.name
        val lost = if (construction is PerpetualConstruction) 0 else constructions.getWorkDone(name)
        if (lost <= 0) {
            Log.info(OnlineLogTags.espionage, "Production line in %s of %s: nothing to destroy (current %s, perpetual=%s)",
                city.name, city.civ.civID, name, construction is PerpetualConstruction)
            spy.addNotification("Your spy [${spy.name}] damaged the production line in [${city.name}], but nothing was being built there.")
            notifyVictim(city.civ, city, "An unidentified spy damaged the production line in [${city.name}], but nothing was being built there.")
            return
        }
        constructions.inProgressConstructions.remove(name)
        Log.info(OnlineLogTags.espionage, "Production line in %s of %s: progress of %s %d -> 0", city.name, city.civ.civID, name, lost)
        spy.addNotification("Your spy [${spy.name}] destroyed [$lost] Production of the [$name] in [${city.name}]!")
        notifyVictim(city.civ, city, "An unidentified spy destroyed [$lost] Production of the [$name] in [${city.name}]!")
    }

    private fun destroyGarrison(spy: Spy, city: City) {
        val strengthBefore = CityCombatant(city).getCityStrength()
        // +1: the victim's next turn start counts down before its first turn with the effect
        city.setFlag(CityFlags.GarrisonDestroyed, GARRISON_DESTROYED_TURNS + 1)
        val strengthAfter = CityCombatant(city).getCityStrength()
        Log.info(OnlineLogTags.espionage, "Garrison of %s (%s) destroyed: strength %d -> %d for %d turns, then %d turns protected",
            city.name, city.civ.civID, strengthBefore, strengthAfter, GARRISON_DESTROYED_TURNS, GARRISON_RECOVERY_TURNS)
        spy.addNotification("Your spy [${spy.name}] destroyed the garrison of [${city.name}]: city strength [$GARRISON_STRENGTH_PERCENT]% for [$GARRISON_DESTROYED_TURNS] turns!")
        notifyVictim(city.civ, city, "An unidentified spy destroyed the garrison of [${city.name}]: city strength [$GARRISON_STRENGTH_PERCENT]% for [$GARRISON_DESTROYED_TURNS] turns!")
    }
    //endregion

    //region Effects

    /** The Production malus of a sabotaged city for its stat percent bonus list */
    @Readonly
    fun getStatPercentBonus(city: City): Stats? =
        if (city.hasFlag(CityFlags.SabotagedProduction)) Stats(production = SABOTAGE_PRODUCTION_PERCENT.toFloat()) else null

    /** Multiplier of the whole city strength (defence and the city's own shot) */
    @Readonly
    fun getCityStrengthMultiplier(city: City): Float =
        if (city.hasFlag(CityFlags.GarrisonDestroyed)) 1f + GARRISON_STRENGTH_PERCENT / 100f else 1f

    /** Called by the city's turn start when one of its flags ran out ([com.unciv.logic.city.managers.CityTurnManager]) */
    fun onCityFlagExpired(city: City, flag: String) {
        when (flag) {
            CityFlags.SabotagedProduction.name -> {
                Log.info(OnlineLogTags.espionage, "Turn %d: sabotage of the production in %s (%s) ended", city.civ.gameInfo.turns, city.name, city.civ.civID)
                city.civ.addNotification("Production in [${city.name}] has recovered from the sabotage.",
                    CityAction.withLocation(city), NotificationCategory.Espionage, NotificationIcon.City)
            }
            CityFlags.GarrisonDestroyed.name -> {
                city.setFlag(CityFlags.GarrisonRecovering, GARRISON_RECOVERY_TURNS)
                Log.info(OnlineLogTags.espionage, "Turn %d: garrison of %s (%s) restored, protected from spies for %d turns",
                    city.civ.gameInfo.turns, city.name, city.civ.civID, GARRISON_RECOVERY_TURNS)
                city.civ.addNotification("The garrison of [${city.name}] has been restored.",
                    CityAction.withLocation(city), NotificationCategory.Espionage, NotificationIcon.City)
            }
            CityFlags.GarrisonRecovering.name ->
                Log.info(OnlineLogTags.espionage, "Turn %d: garrison of %s (%s) may be targeted by spies again",
                    city.civ.gameInfo.turns, city.name, city.civ.civID)
        }
    }
    //endregion
}
