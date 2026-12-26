package com.unciv.online

import com.unciv.Constants
import com.unciv.logic.IsPartOfGameInfoSerialization
import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.MapUnitAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitPromotions
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import com.unciv.utils.hashOf
import yairm210.purity.annotations.Readonly
import kotlin.random.Random

/**
 * Unciv Online, pack 3 (the Mechanites): units that come back after death.
 *
 * - **Reanimation** ([UniqueType.ReanimatesWhenKilled], usually with the squad conditional of [Squads]): the killed unit stands up
 *   again at once on its tile (or the nearest free one) with the given health, at most once per turn per unit.
 * - **Revival** ([UniqueType.RevivesAfterDeath]): otherwise the unit waits in [CivRevivals.pending] (saved with the game) and after
 *   the given number of its owner's turns it appears near the own city nearest to where it died, with the given health,
 *   its experience and promotions, and no movement in that turn. Lost if the civilization has no city left then.
 *
 * Deaths reach [onUnitKilled] from [com.unciv.logic.map.mapunit.MapUnit.takeDamage] (health down to 0: battle, interception, mines,
 * volleys, shells, nukes), from [com.unciv.logic.battle.BattleUnitCapture] (an uncapturable civilian destroyed by an enemy),
 * from the conquest of a city (its garrison) and from [Paradrops] (shot down in the air). Disbanding, upgrading, capture
 * and consumption are no death. The killer is known in battle ([beginCombat] / [endCombat] around the exchange of damage).
 *
 * **Every** reanimation and revival goes through [canBeRevived] - the one place that may forbid it (with the reason in the log).
 * Pack 5 (Soviet guards: "units killed by it cannot be revived") - [SovietUnits.preventsRevival] in [getCannotBeRevivedReason].
 * Pack 4 (tomb) can reuse [placeNearCity] / [Squads.placeSquad] to bring units onto the map.
 *
 * Decisions of the user 2026-12-06. Logged with the tag `UncivMechanites`.
 */
object Revival {

    /** Pending revivals and the reanimation memory of one civilization, saved with the game ([Civilization.revivals]) */
    class CivRevivals : IsPartOfGameInfoSerialization {
        /** Killed units waiting to rise again, in order of death */
        var pending = ArrayList<PendingRevival>()
        /** Unit id (as text, for the save format) to the turn of its last reanimation: one reanimation per unit and turn */
        var reanimatedOnTurn = HashMap<String, Int>()

        fun clone(): CivRevivals {
            val toReturn = CivRevivals()
            toReturn.pending = ArrayList(pending.map { it.clone() })
            toReturn.reanimatedOnTurn = HashMap(reanimatedOnTurn)
            return toReturn
        }
    }

    /** A killed unit waiting to rise again */
    class PendingRevival : IsPartOfGameInfoSerialization {
        var unitName: String = ""
        var equipmentTier: String? = null
        var unitId: Int = Constants.NO_ID
        var instanceName: String? = null
        var promotions = UnitPromotions()
        var abilityToTimesUsed = HashMap<String, Int>()
        var deathPosition: HexCoord = HexCoord.Zero
        /** Owner's turn starts left until it rises again */
        var turnsLeft: Int = 0
        var health: Int = 50
        var diedOnTurn: Int = 0
        /** What killed it, for the log and notifications: "damage", "garrison of a captured city"... */
        var cause: String = ""

        fun clone(): PendingRevival {
            val toReturn = PendingRevival()
            toReturn.unitName = unitName
            toReturn.equipmentTier = equipmentTier
            toReturn.unitId = unitId
            toReturn.instanceName = instanceName
            toReturn.promotions = promotions.clone()
            toReturn.abilityToTimesUsed = HashMap(abilityToTimesUsed)
            toReturn.deathPosition = deathPosition
            toReturn.turnsLeft = turnsLeft
            toReturn.health = health
            toReturn.diedOnTurn = diedOnTurn
            toReturn.cause = cause
            return toReturn
        }

        override fun toString() = "$unitName (id $unitId) died at $deathPosition on turn $diedOnTurn ($cause), $turnsLeft turns left, $health HP"
    }

    /** Chance and health of a reanimation, turns and health of a revival */
    class ReviveRule(val amount: Int, val health: Int)

    // region Combat context

    private class Combat(val attacker: ICombatant, val defender: ICombatant)
    private val currentCombat = ThreadLocal<Combat?>()

    /** Called by [com.unciv.logic.battle.Battle.takeDamage] (and by zone damage outside a battle, [SovietUnits]) before the damage
     *  is dealt, so a death knows its killer */
    fun beginCombat(attacker: ICombatant, defender: ICombatant) = currentCombat.set(Combat(attacker, defender))

    /** Called by [com.unciv.logic.battle.Battle.takeDamage] after the damage is dealt */
    fun endCombat() = currentCombat.set(null)

    /** The other side of the battle being resolved now if [unit] is one of its sides, `null` outside a battle */
    @Readonly @Suppress("purity") // reads the thread-local combat context only
    fun getCombatKiller(unit: MapUnit): ICombatant? {
        val combat = currentCombat.get() ?: return null
        return when (unit) {
            (combat.defender as? MapUnitCombatant)?.unit -> combat.attacker
            (combat.attacker as? MapUnitCombatant)?.unit -> combat.defender
            else -> null
        }
    }

    // endregion
    // region Rules

    /** The reanimation rule of [unit] now (its conditionals, e.g. the squad, checked where it died), `null` if it has none */
    @Readonly
    fun getReanimation(unit: MapUnit): ReviveRule? = unit.getMatchingUniques(UniqueType.ReanimatesWhenKilled)
        .map { ReviveRule(it.params[0].toInt(), it.params[1].toInt()) }
        .maxByOrNull { it.amount }

    /** The revival rule of [unit] (fewest turns), `null` if it has none */
    @Readonly
    fun getRevival(unit: MapUnit): ReviveRule? = unit.getMatchingUniques(UniqueType.RevivesAfterDeath)
        .map { ReviveRule(it.params[0].toInt(), it.params[1].toInt()) }
        .minByOrNull { it.amount }

    @Readonly
    fun hasRevival(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.RevivesAfterDeath)

    /**
     * Why [unit] killed by [killer] may neither be reanimated nor revived, `null` if it may. The one place to forbid it.
     * Pack 5: a unit killed by the Soviet guards ([SovietUnits.preventsRevival]) stays dead.
     */
    @Readonly
    fun getCannotBeRevivedReason(unit: MapUnit, killer: ICombatant?): String? = when {
        unit.civ.isBarbarian -> "barbarians do not rise again"
        unit.civ.isDefeated() -> "its civilization is defeated"
        // Pack 5: units killed by the Soviet guards (KillsCannotBeRevived) stay dead
        SovietUnits.preventsRevival(killer) -> "killed by ${killer!!.getName()}, whose kills cannot be revived"
        else -> null
    }

    /** Checks [getCannotBeRevivedReason] and logs a refusal */
    fun canBeRevived(unit: MapUnit, killer: ICombatant?, cause: String): Boolean {
        val reason = getCannotBeRevivedReason(unit, killer) ?: return true
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) killed at %s by %s (%s) will not rise again - %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, describe(killer), cause, reason)
        return false
    }

    @Readonly
    private fun describe(combatant: ICombatant?): String =
        if (combatant == null) "unknown" else "${combatant.getCivInfo().civID} ${combatant.getName()}"

    // endregion
    // region Death

    /**
     * [unit] has just been destroyed by an enemy (see the class description). Reanimates it, or queues its revival, if it has
     * such a unique and [canBeRevived] allows it.
     * @param killer the enemy combatant, if known; inside a battle it is found by [getCombatKiller] when not given
     * @param cause what killed it, for the log
     */
    fun onUnitKilled(unit: MapUnit, killer: ICombatant? = null, cause: String = "damage") {
        if (!unit.hasTile()) return
        val actualKiller = killer ?: getCombatKiller(unit)
        // Unciv Online, stage 9: a unit that really died (not reanimated) leaves a grave for the necromancers or rises for a Reaper
        unit.reanimated = reanimateOrQueueRevival(unit, actualKiller, cause)
        if (unit.reanimated) return
        if (unit.resolvingCapture) {
            unit.pendingDeath = true
            return
        }
        recordDeath(unit, actualKiller, cause)
    }

    fun finishCapture(unit: MapUnit, attacker: ICombatant, captured: Boolean) {
        unit.resolvingCapture = false
        if (!unit.pendingDeath) return
        unit.pendingDeath = false
        if (!captured) recordDeath(unit, attacker, "combat")
    }

    private fun recordDeath(unit: MapUnit, killer: ICombatant?, cause: String) {
        DeathScience.award(unit, unit.id, cause)
        for (member in unit.packMembers) DeathScience.award(unit, member.id, cause)
        Necromancy.onUnitDied(unit, killer, cause)
    }

    /** @return `true` if [unit] stood up again where it died (reanimated) - then it did not really die */
    private fun reanimateOrQueueRevival(unit: MapUnit, actualKiller: ICombatant?, cause: String): Boolean {
        val reanimation = getReanimation(unit)
        val revival = getRevival(unit)
        if (reanimation == null && revival == null) return false
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) killed at %s by %s (%s), reanimation %s, revival %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, describe(actualKiller), cause,
            reanimation?.let { "${it.amount}% with ${it.health} HP" } ?: "none",
            revival?.let { "in ${it.amount} turns with ${it.health} HP" } ?: "none")
        if (!canBeRevived(unit, actualKiller, cause)) return false
        if (reanimation != null && tryReanimate(unit, reanimation, actualKiller) != null) return true
        if (revival != null) queueRevival(unit, revival, cause)
        return false
    }

    /** Deterministic 0..99 roll of [unit]'s reanimation in this turn */
    @Readonly
    fun reanimationRoll(unit: MapUnit): Int =
        Random(hashOf(unit.civ.gameInfo.gameId.hashCode(), unit.civ.gameInfo.turns, unit.id, "reanimation".hashCode())).nextInt(100)

    /**
     * Rolls [rule]'s chance for the killed [unit]; on success it stands up again where it died (or on the nearest free tile)
     * with the same id, experience and promotions, [ReviveRule.health] HP, and its movement and attacks of this turn spent.
     * @return the new unit, `null` if it stays dead
     */
    fun tryReanimate(unit: MapUnit, rule: ReviveRule, killer: ICombatant?): MapUnit? {
        val civ = unit.civ
        val turn = civ.gameInfo.turns
        val tile = unit.getTile()
        val key = unit.id.toString()
        if (civ.revivals.reanimatedOnTurn[key] == turn) {
            Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) at %s already rose again this turn, no second reanimation",
                turn, civ.civID, unit.name, unit.id, tile.position)
            return null
        }
        val roll = reanimationRoll(unit)
        if (roll >= rule.amount) {
            Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) at %s does not rise again: roll %d, chance %d%%",
                turn, civ.civID, unit.name, unit.id, tile.position, roll, rule.amount)
            return null
        }
        val newUnit = civ.units.placeUnitNearTile(tile.position, unit.baseUnit, unit.id, copiedFrom = unit)
        if (newUnit == null) {
            Log.warn(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) won the reanimation roll at %s (roll %d, chance %d%%) but there is no free tile",
                turn, civ.civID, unit.name, unit.id, tile.position, roll, rule.amount)
            return null
        }
        newUnit.health = rule.health
        newUnit.currentMovement = 0f
        newUnit.action = null
        newUnit.abilityToTimesUsed = HashMap(unit.abilityToTimesUsed)
        newUnit.updateUniques()
        civ.revivals.reanimatedOnTurn.entries.removeAll { it.value != turn }
        civ.revivals.reanimatedOnTurn[key] = turn
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) rose again at %s (died at %s) with %d HP: roll %d, chance %d%%, killer %s",
            turn, civ.civID, newUnit.name, newUnit.id, newUnit.getTile().position, tile.position, newUnit.health, roll, rule.amount, describe(killer))
        civ.addNotification("Our [${newUnit.name}] rose again with [${newUnit.health}] HP",
            MapUnitAction(newUnit), NotificationCategory.War, newUnit.name)
        val killerCiv = killer?.getCivInfo()
        if (killerCiv != null && killerCiv != civ)
            killerCiv.addNotification("The enemy [${newUnit.name}] ([${civ.civName}]) rose again with [${newUnit.health}] HP",
                LocationAction(newUnit.getTile().position), NotificationCategory.War, newUnit.name)
        return newUnit
    }

    /** Puts the killed [unit] into its civilization's [CivRevivals.pending] */
    fun queueRevival(unit: MapUnit, rule: ReviveRule, cause: String): PendingRevival {
        val civ = unit.civ
        val pending = PendingRevival().apply {
            unitName = unit.name
            equipmentTier = unit.equipmentTier
            unitId = unit.id
            instanceName = unit.instanceName
            promotions = unit.promotions.clone()
            abilityToTimesUsed = HashMap(unit.abilityToTimesUsed)
            deathPosition = unit.getTile().position
            turnsLeft = rule.amount
            health = rule.health
            diedOnTurn = civ.gameInfo.turns
            this.cause = cause
        }
        civ.revivals.pending.add(pending)
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: revival queued - %s; %d waiting", civ.gameInfo.turns, civ.civID, pending, civ.revivals.pending.size)
        val nearestCity = getCitiesByDistance(civ, pending.deathPosition).firstOrNull()
        if (nearestCity != null)
            civ.addNotification("Our [${unit.name}] was killed and will rise again near [${nearestCity.name}] in [${rule.amount}] turns",
                LocationAction(pending.deathPosition, nearestCity.location), NotificationCategory.War, unit.name)
        else
            civ.addNotification("Our [${unit.name}] was killed and will rise again in [${rule.amount}] turns if we have a city by then",
                LocationAction(pending.deathPosition), NotificationCategory.War, unit.name)
        return pending
    }

    // endregion
    // region Revival

    /** Start of [civ]'s turn (see [com.unciv.logic.civilization.managers.TurnManager.startTurn], called after the start of turn of its
     *  units, so a unit that rises now keeps no movement): the countdowns go down, units rise */
    fun startTurn(civ: Civilization) {
        val pendingList = civ.revivals.pending
        if (pendingList.isEmpty()) return
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: start of turn, %d revivals waiting", civ.gameInfo.turns, civ.civID, pendingList.size)
        var risen = 0
        var lost = 0
        for (pending in pendingList.toList()) {
            pending.turnsLeft--
            if (pending.turnsLeft > 0) continue
            when (revive(civ, pending)) {
                ReviveResult.Risen -> { pendingList.remove(pending); risen++ }
                ReviveResult.Lost -> { pendingList.remove(pending); lost++ }
                ReviveResult.NoRoom -> pending.turnsLeft = 1
            }
        }
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: revivals done - %d risen, %d lost, %d still waiting",
            civ.gameInfo.turns, civ.civID, risen, lost, pendingList.size)
    }

    enum class ReviveResult { Risen, Lost, NoRoom }

    /** Own cities of [civ] nearest to [position] first (then by name, so the order is the same everywhere) */
    @Readonly
    fun getCitiesByDistance(civ: Civilization, position: HexCoord): List<City> {
        val tileMap = civ.gameInfo.tileMap
        val deathTile = tileMap[position]
        return civ.cities.sortedWith(compareBy<City> { it.getCenterTile().aerialDistanceTo(deathTile) }.thenBy { it.name })
    }

    /**
     * Places a new [baseUnit] near the own city of [civ] nearest to [position] that has room for it (the next nearest otherwise).
     * Reusable for anything that brings units back onto the map (pack 4).
     * @return the unit and its city, `null` if [civ] has no city with room
     */
    fun placeNearCity(civ: Civilization, position: HexCoord, baseUnit: BaseUnit, unitId: Int? = null): Pair<MapUnit, City>? {
        for (city in getCitiesByDistance(civ, position)) {
            val unit = civ.units.placeUnitNearTile(city.location, baseUnit, unitId) ?: continue
            return unit to city
        }
        return null
    }

    /** Brings [pending] back onto the map now */
    fun revive(civ: Civilization, pending: PendingRevival): ReviveResult {
        val turn = civ.gameInfo.turns
        val baseUnit = civ.gameInfo.ruleset.units[pending.unitName]
        if (baseUnit == null) {
            Log.warn(OnlineLogTags.mechanites, "Turn %d, %s: cannot revive %s - no such unit in the ruleset any more", turn, civ.civID, pending)
            return ReviveResult.Lost
        }
        if (civ.cities.isEmpty()) {
            Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s does not rise again - no city left", turn, civ.civID, pending)
            civ.addNotification("Our [${pending.unitName}] could not rise again: we have no cities",
                NotificationCategory.War, pending.unitName)
            return ReviveResult.Lost
        }
        val idFree = pending.unitId != Constants.NO_ID && civ.gameInfo.civilizations.none { other -> other.units.getCivUnits().any { it.id == pending.unitId } }
        val placed = placeNearCity(civ, pending.deathPosition, baseUnit, if (idFree) pending.unitId else null)
        if (placed == null) {
            Log.warn(OnlineLogTags.mechanites, "Turn %d, %s: no room near any of %d cities for %s, it waits another turn",
                turn, civ.civID, civ.cities.size, pending)
            return ReviveResult.NoRoom
        }
        val (unit, city) = placed
        pending.equipmentTier?.let { Modernization.equip(unit, it) }
        val basePromotions = unit.promotions.promotions.toList()
        unit.promotions = pending.promotions.clone(unit)
        for (promotion in basePromotions) unit.promotions.addPromotion(promotion, isFree = true)
        unit.instanceName = pending.instanceName
        unit.abilityToTimesUsed = HashMap(pending.abilityToTimesUsed)
        unit.health = pending.health
        unit.currentMovement = 0f
        unit.updateUniques()
        unit.updateVisibleTiles()
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) rose again at %s near %s with %d HP, XP %d, promotions %s (died at %s on turn %d)",
            turn, civ.civID, unit.name, unit.id, unit.getTile().position, city.name, unit.health, unit.promotions.XP,
            unit.promotions.promotions, pending.deathPosition, pending.diedOnTurn)
        civ.addNotification("Our [${unit.name}] rose again near [${city.name}]", MapUnitAction(unit), NotificationCategory.War, unit.name)
        return ReviveResult.Risen
    }

    /** Developer panel: every pending revival of [civ] happens at the start of its next turn. @return how many are waiting */
    fun shortenAll(civ: Civilization): Int {
        for (pending in civ.revivals.pending) pending.turnsLeft = 1
        return civ.revivals.pending.size
    }

    // endregion
}
