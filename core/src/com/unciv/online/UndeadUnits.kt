package com.unciv.online

import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.battle.ICombatant
import com.unciv.logic.civilization.diplomacy.DiplomacyFlags
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.MapUnitAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.random.Random

/**
 * Unciv Online (stage 9 - the Undead): the abilities of the units of the Undead that the stock uniques do not have.
 *
 * - **Plague** ([UniqueType.BlocksHealingOnHit], the Plague Cart and the Plague Mortar): a unit hit cannot heal for N turns
 *   (status [HealingBlocks.NO_HEALING], the one check of [HealingBlocks]).
 * - **Poison** ([UniqueType.PoisonsOnHit], the Plague Mortar): status [POISONED] for N turns, the unit loses [MapUnit.poisonPerTurn]
 *   HP at the start of each of them, not below 1 ([startTurn]); a pack - every member.
 * - **Frost** ([UniqueType.FreezesOnHit], the Ice Serpent): a roll per unit hit, on success status [FROZEN] ("Cannot move",
 *   "Cannot attack") for its next turn; [startTurn] also takes its movement away, so it is not an idle unit.
 * - **Stench** ([UniqueType.Stench], the Abomination): enemy units ending their turn next to it lose HP, not below 1 ([stench]).
 * - **Aura of the Death Knight** ([UniqueType.MovementForAdjacentUnits]): own units starting their turn next to it get extra movement.
 *
 * The Plague Mortar makes one direct attack. [afterStrike] applies both effects only to the surviving defender.
 * Statuses count down at the end of `UnitTurnManager.startTurn`, after [startTurn]: a status for the next N turns is set to N
 * (poison - applied at each of N starts) or N + 1 (frost and plague - must last through the N-th turn).
 *
 * Everything is logged with the tag `UncivUndead`.
 */
object UndeadUnits {
    /** Status (hidden promotion in UnitPromotions.json) of a unit losing HP at the start of its turns */
    const val POISONED = "Poisoned"
    /** Status (hidden promotion in UnitPromotions.json, "Cannot move" + "Cannot attack") of a unit frozen by the Ice Serpent */
    const val FROZEN = "Frozen"
    const val WEBBED = "Webbed"
    const val SECOND_SHOT_CHANCE = 20
    const val EXECUTION_CHANCE = 20
    const val CITIZEN_KILL_CHANCE = 5
    val secondShotArchers = setOf("Skeleton Archer", "Undead Crossbowman")
    // Migration needs the entire ranged line, even after the second shot is lost.
    val archers = secondShotArchers + listOf("Bone Thrower", "Grave Machine Gun", "Bone Battery")

    /** A pre-balance save or a mid-turn upgrade may carry the old roll for any member. */
    fun clearIneligibleShots(unit: MapUnit) {
        if (unit.secondShot == 0 && unit.packMembers.none { it.secondShot != 0 }) return
        if (unit.name in secondShotArchers) return
        Log.debug(tag, "%s: clearing obsolete second shot for %s id=%d, roll=%d, pack members=%d",
            unit.owner, unit.name, unit.id, unit.secondShot, unit.packMembers.size)
        unit.secondShot = 0
        for (member in unit.packMembers) member.secondShot = 0
    }

    /** The result is per fighter. Only a committed first attack can request a roll. */
    fun rollSecondShot(unit: MapUnit, random: Random? = null) {
        if (unit.name !in secondShotArchers || unit.isDestroyed || unit.attacksThisTurn != 0 || unit.secondShot != 0) return
        val roll = (random ?: createRandom(unit, unit, "second shot")).nextInt(100)
        unit.secondShot = if (roll < SECOND_SHOT_CHANCE) 1 else -1
        Log.info(tag, "Turn %d, %s: %s id=%d second shot roll %d/%d, result %d",
            unit.civ.gameInfo.turns, unit.owner, unit.name, unit.id, roll, SECOND_SHOT_CHANCE, unit.secondShot)
        if (unit.secondShot == 1) unit.civ.addNotification("Second shot available", MapUnitAction(unit),
            NotificationCategory.Units, unit.name)
    }

    private val tag = OnlineLogTags.undead

    val infantry = setOf("Ghoul", "Grave Blade", "Abomination", "Plague Gunner", "Bone Golem",
        "Crypt Assault Infantry", "Grave Guard", "Armored Legionary")

    fun execute(attacker: ICombatant, defender: ICombatant, random: Random? = null): Boolean {
        if (attacker !is MapUnitCombatant || attacker.unit.name != "Reaper" ||
            defender !is MapUnitCombatant || !defender.unit.isMilitary() || defender.isDefeated() ||
            attacker.getCivInfo() == defender.getCivInfo()) return false
        val unit = attacker.unit
        val roll = (random ?: createRandom(unit, defender.unit, "execution")).nextInt(100)
        val lethal = roll < EXECUTION_CHANCE
        Log.info(tag, "Turn %d, %s: Reaper id=%d -> id=%d execution roll %d/%d, lethal=%s",
            unit.civ.gameInfo.turns, unit.owner, unit.id, defender.unit.id, roll, EXECUTION_CHANCE, lethal)
        return lethal
    }

    fun golemKill(attacker: ICombatant, defender: ICombatant) {
        if (attacker !is MapUnitCombatant || defender !is MapUnitCombatant ||
            !defender.isDefeated() || !defender.unit.isMilitary() || defender.unit.reanimated) return
        val unit = attacker.unit
        if (unit.name != "Bone Golem" || unit.isDestroyed || unit.health <= 0) return
        if (!unit.civ.takingAutomatedTurn && !unit.civ.isCurrentPlayer()) {
            Log.debug(tag, "Turn %d, %s: Golem id=%d defeated id=%d outside its turn, movement unchanged",
                unit.civ.gameInfo.turns, unit.owner, unit.id, defender.unit.id)
            return
        }
        unit.currentMovement = unit.getTurnMovement()
        unit.due = true
        Log.info(tag, "Turn %d, %s: Golem id=%d defeated id=%d, restored movement %.1f, attacks spent=%d",
            unit.civ.gameInfo.turns, unit.owner, unit.id, defender.unit.id, unit.currentMovement, unit.attacksThisTurn)
    }

    fun onDefense(attacker: ICombatant, defender: ICombatant, random: Random? = null) {
        if (defender !is MapUnitCombatant || defender.unit.name != "Bone Colossus" ||
            attacker.getCivInfo() == defender.getCivInfo()) return
        val unit = defender.unit
        val civ = unit.civ
        val source = (attacker as? MapUnitCombatant)?.unit
        val roll = (random ?: createRandom(source ?: unit, unit, "colossus" + attacker.getTile().position)).nextInt(100)
        val skeleton = if (roll < 30) civ.units.placeUnitNearTile(unit.getTile().position, "Skeleton") else null
        skeleton?.currentMovement = 0f
        Log.info(tag, "Turn %d, %s: Colossus id=%d attacked by %s roll %d/30, result %s",
            civ.gameInfo.turns, unit.owner, unit.id, source?.id, roll,
            skeleton?.let { "Skeleton id=${it.id} at ${it.getTile().position}" } ?: if (roll < 30) "no tile" else "miss")
    }

    private fun strikeCity(unit: MapUnit, defender: CityCombatant, random: Random?) {
        val city = defender.city
        val roll = (random ?: createRandom(unit, unit, "ice" + city.id)).nextInt(100)
        val before = city.population.population
        if (roll < CITIZEN_KILL_CHANCE && before > 1) {
            city.population.addPopulation(-1)
            val action = LocationAction(city.getCenterTile().position)
            for (civ in listOf(city.civ, unit.civ))
                civ.addNotification("One citizen died in the attack on [${city.name}]", action, NotificationCategory.War, unit.name)
        }
        Log.info(tag, "Turn %d, %s: Great Ice Serpent id=%d city=%s roll %d/%d population %d -> %d",
            unit.civ.gameInfo.turns, unit.owner, unit.id, city.id, roll, CITIZEN_KILL_CHANCE, before, city.population.population)
    }

    private fun lichAura(unit: MapUnit) {
        if (unit.health >= 100 && unit.packMembers.none { it.health < 100 }) return
        val recipient = unit.civ
        val reaper = unit.getTile().getTilesInDistance(3).mapNotNull { it.militaryUnit }.firstOrNull {
            if (it.name != "Reaper") return@firstOrNull false
            val owner = it.civ
            owner == recipient || recipient.isCityState && recipient.allyCiv == owner ||
                owner.isCityState && owner.allyCiv == recipient ||
                owner.getDiplomacyManager(recipient)?.hasFlag(DiplomacyFlags.DefensivePact) == true
        } ?: return
        fun heal() {
            if (unit.health >= 100) return
            val before = unit.health
            val amount = HealingBlocks.adjust(unit, 10, "lich aura")
            if (amount > 0) unit.healBy(amount)
            Log.info(tag, "Turn %d, %s: lich aura id=%d -> id=%d HP %d -> %d",
                recipient.gameInfo.turns, unit.owner, reaper.id, unit.id, before, unit.health)
        }
        heal()
        Packs.forEachMemberInFront(unit) { heal() }
    }

    // region Hits

    /**
     * After [attacker] struck [defender] (`Battle.attack`, after the damage and the zone strikes): the plague, the poison and the frost
     * of an attacker with such uniques hit a [defender] unit that is still alive (a pack lives while it has members).
     */
    fun afterStrike(attacker: ICombatant, defender: ICombatant, random: Random? = null) {
        if (attacker !is MapUnitCombatant) return
        val unit = attacker.unit
        if (defender is CityCombatant && unit.name == "Great Ice Serpent") strikeCity(unit, defender, random)
        if (defender !is MapUnitCombatant) return
        val blockTurns = unit.getMatchingUniques(UniqueType.BlocksHealingOnHit).maxOfOrNull { it.params[0].toInt() }
        val poison = unit.getMatchingUniques(UniqueType.PoisonsOnHit).maxByOrNull { it.params[0].toInt() }
        val freezeChance = unit.getMatchingUniques(UniqueType.FreezesOnHit).maxOfOrNull { it.params[0].toInt() }
        if (blockTurns == null && poison == null && freezeChance == null && unit.name != "Crypt Spider") return

        val victim = defender.unit
        val civ = unit.civ
        val turn = civ.gameInfo.turns
        val alive = !victim.isDestroyed && victim.hasTile() && (victim.health > 0 || Packs.isPack(victim))
        if (!alive || victim.civ == civ) {
            Log.info(tag, "Turn %d, %s: %s (id %d) hit %s %s (id %d) - %s, no plague, poison or frost",
                turn, civ.civID, unit.name, unit.id, victim.civ.civID, victim.name, victim.id,
                if (!alive) "the unit did not survive" else "own unit")
            return
        }
        val where = victim.getTile().position.toPrettyString()

        if (unit.name == "Crypt Spider") {
            val roll = (random ?: createRandom(unit, victim, "web")).nextInt(100)
            Log.info(tag, "Turn %d, %s: web id=%d -> %s id=%d roll %d/50 applied=%s",
                turn, unit.owner, unit.id, victim.owner, victim.id, roll, roll < 50)
            if (roll < 50) {
                victim.setStatus(WEBBED, 2)
                victim.civ.addNotification("A web has trapped our [${victim.name}] for its next turn",
                    MapUnitAction(victim), NotificationCategory.War, victim.name)
            }
        }

        if (blockTurns != null) {
            HealingBlocks.blockHealing(victim, blockTurns)
            Log.info(tag, "Turn %d, %s: plague of %s (id %d) hit %s %s (id %d) at %s: no healing for its next %d turns",
                turn, civ.civID, unit.name, unit.id, victim.civ.civID, victim.name, victim.id, where, blockTurns)
        }

        if (poison != null) {
            val amount = poison.params[0].toInt()
            val turns = poison.params[1].toInt()
            val stillPoisoned = victim.hasStatus(POISONED)
            victim.poisonPerTurn = if (stillPoisoned) maxOf(victim.poisonPerTurn, amount) else amount
            victim.setStatus(POISONED, turns)
            Log.info(tag, "Turn %d, %s: poison of %s (id %d) hit %s %s (id %d) at %s: %d HP at the start of each of its next %d turns%s",
                turn, civ.civID, unit.name, unit.id, victim.civ.civID, victim.name, victim.id, where, victim.poisonPerTurn,
                victim.getStatus(POISONED)!!.turnsLeft, if (stillPoisoned) " (was already poisoned)" else "")
        }

        if (freezeChance != null) {
            val roll = (random ?: createRandom(unit, victim)).nextInt(100)
            val frozen = roll < freezeChance
            Log.info(tag, "Turn %d, %s: frost of %s (id %d) on %s %s (id %d) at %s: roll %d, chance %d%% - %s",
                turn, civ.civID, unit.name, unit.id, victim.civ.civID, victim.name, victim.id, where, roll, freezeChance,
                if (frozen) "frozen for its next turn" else "not frozen")
            if (frozen) {
                victim.setStatus(FROZEN, 2)
                val locations = LocationAction(victim.getTile().position, unit.getTile().position)
                civ.addNotification("Our [${unit.name}] froze an enemy [${victim.name}]: it cannot move or attack on its next turn",
                    locations, NotificationCategory.War, unit.name, NotificationIcon.War, victim.name)
                victim.civ.addNotification("An enemy [${unit.name}] froze our [${victim.name}]: it cannot move or attack on its next turn",
                    locations, NotificationCategory.War, unit.name, NotificationIcon.War, victim.name)
            }
        }
    }

    /** The same roll for the same hit: game, turn, attacker, victim and the number of attacks of the attacker this turn */
    private fun createRandom(unit: MapUnit, victim: MapUnit, effect: String = "frost"): Random {
        val gameInfo = unit.civ.gameInfo
        var seed = gameInfo.gameId.hashCode().toLong()
        seed = seed * 31 + gameInfo.turns
        seed = seed * 31 + unit.id
        seed = seed * 31 + victim.id
        seed = seed * 31 + unit.attacksSinceTurnStart.size
        seed = seed * 31 + effect.hashCode()
        return Random(seed)
    }

    // endregion
    // region Turns

    /** Is [unit] frozen for the turn it is starting now? (the status is set to 2 and counts down at the end of the start of the turn) */
    @Readonly
    private fun isFrozenForStartingTurn(unit: MapUnit): Boolean = (unit.getStatus(FROZEN)?.turnsLeft ?: 0) >= 2

    /**
     * At the start of [unit]'s turn (`UnitTurnManager.startTurn`, after its movement is restored, before statuses count down):
     * poison, frost, and the extra movement from a Death Knight next to it.
     */
    fun startTurn(unit: MapUnit) {
        if (unit.isDestroyed || !unit.hasTile()) return
        val turn = unit.civ.gameInfo.turns
        if (unit.hasStatus(POISONED)) applyPoison(unit)
        if (unit.isDestroyed) return

        lichAura(unit)
        if (isFrozenForStartingTurn(unit) || (unit.getStatus(WEBBED)?.turnsLeft ?: 0) >= 2) {
            unit.currentMovement = 0f
            Log.info(tag, "Turn %d, %s: %s (id %d) at %s is immobilized - no movement and no attacks this turn",
                turn, unit.civ.civID, unit.name, unit.id, unit.getTile().position.toPrettyString())
            return
        }

        val (bonus, source) = getMovementBonus(unit) ?: return
        unit.currentMovement += bonus
        Log.info(tag, "Turn %d, %s: %s (id %d) at %s starts next to %s (id %d): +%d movement, now %s",
            turn, unit.civ.civID, unit.name, unit.id, unit.getTile().position.toPrettyString(), source.name, source.id, bonus, unit.currentMovement)
    }

    private fun applyPoison(unit: MapUnit) {
        val amount = unit.poisonPerTurn.takeIf { it > 0 } ?: return
        val frontDamage = minOf(amount, unit.health - 1).coerceAtLeast(0)
        val turnsLeft = unit.getStatus(POISONED)!!.turnsLeft - 1
        val before = unit.health
        if (frontDamage > 0 || Packs.isPack(unit))
            Packs.takeAreaDamage(unit, frontDamage, "poison", null, memberAmount = amount, memberMinHealth = 1)
        Log.info(tag, "Turn %d, %s: poison: %s (id %d) at %s lost %d HP (%d -> %d, not below 1), poisoned for %d more turns",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position.toPrettyString(), frontDamage, before, unit.health, turnsLeft)
        if (frontDamage > 0)
            unit.civ.addNotification("Our [${unit.name}] lost [$frontDamage] HP to poison", MapUnitAction(unit),
                NotificationCategory.Units, unit.name)
        if (turnsLeft <= 0) unit.poisonPerTurn = 0
    }

    /** The extra movement [unit] gets at the start of its turn from an own unit next to it, and that unit; `null` if none */
    @Readonly
    fun getMovementBonus(unit: MapUnit): Pair<Int, MapUnit>? {
        var best: Pair<Int, MapUnit>? = null
        for (tile in unit.getTile().getTilesInDistance(1)) {
            for (other in tile.getUnits()) {
                if (other == unit || other.civ != unit.civ) continue
                for (unique in other.getMatchingUniques(UniqueType.MovementForAdjacentUnits)) {
                    if (!unit.matchesFilter(unique.params[0])) continue
                    val bonus = unique.params[1].toInt()
                    if (best == null || bonus > best.first) best = bonus to other
                }
            }
        }
        return best
    }

    /**
     * At the end of [unit]'s turn (`UnitTurnManager.endTurn`, next to the citadel damage): the stench of the strongest enemy unit
     * with [UniqueType.Stench] next to it - no stacking, not below 1 HP; a pack - every member.
     */
    fun stench(unit: MapUnit) {
        if (unit.isDestroyed || !unit.hasTile() || unit.baseUnit.isAirUnit()) return
        var source: MapUnit? = null
        var amount = 0
        for (tile in unit.getTile().neighbors) {
            for (other in tile.getUnits()) {
                if (!other.civ.isAtWarWith(unit.civ)) continue
                val stench = other.getMatchingUniques(UniqueType.Stench).maxOfOrNull { it.params[0].toInt() } ?: continue
                if (stench > amount) { amount = stench; source = other }
            }
        }
        if (source == null) return
        val frontDamage = minOf(amount, unit.health - 1).coerceAtLeast(0)
        val before = unit.health
        if (frontDamage > 0 || Packs.isPack(unit))
            Packs.takeAreaDamage(unit, frontDamage, "stench of ${source.name}", source.civ, memberAmount = amount, memberMinHealth = 1)
        Log.info(tag, "Turn %d, %s: stench of %s %s (id %d) at %s: %s (id %d) at %s lost %d HP (%d -> %d, not below 1)",
            unit.civ.gameInfo.turns, unit.civ.civID, source.civ.civID, source.name, source.id, source.getTile().position.toPrettyString(),
            unit.name, unit.id, unit.getTile().position.toPrettyString(), frontDamage, before, unit.health)
        if (frontDamage > 0)
            unit.civ.addNotification("Our [${unit.name}] lost [$frontDamage] HP to the stench of an enemy [${source.name}]",
                LocationAction(unit.getTile().position, source.getTile().position), NotificationCategory.War, unit.name, source.name)
    }

    // endregion
    // region UI

    /** Lines about poison and frost of [unit] (and the graves near a necromancer) for the unit panel (translatable);
     *  "No healing" is shown by [SovietUnits.getStatusLines] */
    @Readonly
    fun getStatusLines(unit: MapUnit): List<String> {
        val lines = ArrayList<String>(Necromancy.getStatusLines(unit))
        val poisoned = unit.getStatus(POISONED)
        if (poisoned != null && unit.poisonPerTurn > 0)
            lines += "Poisoned: [${unit.poisonPerTurn}] HP at the start of the next [${poisoned.turnsLeft}] turns"
        if (unit.secondShot == 1 && unit.attacksThisTurn == 1) lines += "Second shot available"
        unit.getStatus(WEBBED)?.let {
            lines += if (it.turnsLeft >= 2) "Webbed: cannot move or attack on its next turn" else "Webbed: cannot move or attack this turn"
        }
        val frozen = unit.getStatus(FROZEN)
        if (frozen != null)
            lines += if (frozen.turnsLeft >= 2) "Frozen: cannot move or attack on its next turn" else "Frozen: cannot move or attack this turn"
        return lines
    }

    // endregion
}
