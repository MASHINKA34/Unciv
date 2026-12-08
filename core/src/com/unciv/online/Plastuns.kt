package com.unciv.online

import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.city.City
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.models.translations.tr
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online (edits after stage 8, pack 4 - the idea of Kirill): the Plastuns, a Soviet recon group.
 *
 * - **Stealth** - in the JSON: "Invisible to non-adjacent units <for units without [Revealed]>" (only an enemy on an adjacent tile sees
 *   them) and [UniqueType.RevealedAfterAttacking]: after each attack [afterAttack] gives the status [REVEALED] (hidden promotion)
 *   for the turn of the attack and the given number of the owner's next turns - everybody who sees the tile sees them then.
 * - **Ambush** - in the JSON: "[+50]% damage dealt <when attacking> <for units without [Revealed]>": an attack while not revealed.
 *   The status is given after the damage is dealt, so the attack that reveals them is the ambush.
 * - **The charge** ([UniqueType.PlantsTombCharge], action "Plant a charge", [plantCharge]): in the center of an own city with a tomb
 *   of the Mechanites ([MechaniteTombs]), one charge per tomb, the rest of the turn is used up; it hits the squad rising from the tomb.
 * - **Detection** ([UniqueType.DetectsTombs]): [MechaniteTombs.getVisibleChance].
 * - The AI does not build them ([aiShouldAvoid]).
 *
 * Decisions of the user 2026-12-06. Logged with the tag `UncivTomb`.
 */
object Plastuns {
    /** Status (hidden promotion in UnitPromotions.json) of a unit that has given itself away by attacking */
    const val REVEALED = "Revealed"

    private val tag = OnlineLogTags.tomb

    // region Stealth

    @Readonly fun isRevealed(unit: MapUnit): Boolean = unit.hasStatus(REVEALED)

    /** The number of the owner's next turns [unit] stays revealed after an attack, `null` if attacks do not reveal it */
    @Readonly
    fun getRevealTurns(unit: MapUnit): Int? = unit.getMatchingUniques(UniqueType.RevealedAfterAttacking, GameContext.IgnoreConditionals)
        .maxOfOrNull { it.params[0].toInt() }

    /** The ambush bonus (% damage dealt) of [unit]: its "% damage dealt" uniques that need it not to be [REVEALED] */
    @Readonly
    fun getAmbushBonus(unit: MapUnit): Int = unit.getMatchingUniques(UniqueType.DamageDealtPercent, GameContext.IgnoreConditionals)
        .filter { unique -> unique.modifiers.any { it.type == UniqueType.ConditionalUnitWithoutPromotion && it.params[0] == REVEALED } }
        .sumOf { it.params[0].toInt() }

    /**
     * After [attacker] attacked [defender] ([com.unciv.logic.battle.Battle.attack], after the damage): an attacker with
     * [UniqueType.RevealedAfterAttacking] gets the status [REVEALED]. Logs whether the attack was an ambush.
     */
    fun afterAttack(attacker: ICombatant, defender: ICombatant) {
        if (attacker !is MapUnitCombatant) return
        val unit = attacker.unit
        val turns = getRevealTurns(unit) ?: return
        val civ = unit.civ
        val wasHidden = !isRevealed(unit)
        val ambush = getAmbushBonus(unit)
        if (unit.isDestroyed || !unit.hasTile()) {
            Log.info(tag, "Turn %d, %s: %s (id %d) attacked %s %s (%s, ambush bonus %d%%) and did not survive",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, defender.getCivInfo().civID, defender.getName(),
                if (wasHidden) "from hiding" else "already revealed", if (wasHidden) ambush else 0)
            return
        }
        unit.setStatus(REVEALED, turns + 1)
        Log.info(tag, "Turn %d, %s: %s (id %d) at %s attacked %s %s at %s %s, now revealed for this and %d more own turns",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, defender.getCivInfo().civID, defender.getName(),
            defender.getTile().position, if (wasHidden) "from hiding - ambush, +$ambush% damage" else "while revealed - no ambush", turns)
    }

    /** Lines for the unit panel: hidden with the ambush bonus, or revealed for how long */
    @Readonly
    fun getStatusLines(unit: MapUnit): List<String> {
        if (getRevealTurns(unit) == null) return emptyList()
        val revealed = unit.getStatus(REVEALED)
        if (revealed != null) return listOf("Revealed: hidden again in [${revealed.turnsLeft}] turns")
        // Unciv Online, stage 9: the Crypt Spider hides only after holding its position, the Ghost Ship has no ambush bonus
        if (!unit.hasUnique(UniqueType.InvisibleToNonAdjacent)) return listOf("Not hidden: hides after holding its position for a whole turn")
        val ambush = getAmbushBonus(unit)
        return listOf(if (ambush > 0) "Hidden: ambush [+$ambush]% damage" else "Hidden from enemies that are not adjacent")
    }

    // endregion
    // region The charge

    /** The tomb of the own city whose center [unit] stands on, `null` if there is none */
    @Readonly
    private fun getOwnTombCity(unit: MapUnit): City? {
        if (!unit.hasTile()) return null
        val city = unit.getTile().getCity() ?: return null
        if (city.civ != unit.civ || !unit.getTile().isCityCenter()) return null
        return city.takeIf { MechaniteTombs.getActiveTomb(it) != null }
    }

    /** Why [unit] cannot plant a charge now, `null` if it can */
    @Readonly
    fun getCannotPlantChargeReason(unit: MapUnit): String? {
        if (!unit.hasUnique(UniqueType.PlantsTombCharge)) return "This unit cannot plant charges"
        val city = getOwnTombCity(unit) ?: return "Only in the center of an own city with a tomb"
        return when {
            city.mechaniteTomb!!.hasCharge() -> "A charge is already planted in this tomb"
            !unit.hasMovement() -> "No movement left"
            else -> null
        }
    }

    /** "Plant a charge" in the center of an own city with a tomb; disabled with the reason; hidden elsewhere */
    fun getPlantChargeAction(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): UnitAction? {
        if (!unit.hasUnique(UniqueType.PlantsTombCharge)) return null
        if (getOwnTombCity(unit) == null) return null
        val reason = getCannotPlantChargeReason(unit)
        val title = if (reason != null) "{${UnitActionType.PlantCharge.value}} ({$reason})" else UnitActionType.PlantCharge.value
        return UnitAction(UnitActionType.PlantCharge, title = title.tr(), action = { plantCharge(unit); Unit }.takeIf { reason == null })
    }

    /**
     * [unit] plants a charge in the tomb under its city: the rest of its turn is used up.
     * @return false if refused (nothing changed then)
     */
    fun plantCharge(unit: MapUnit): Boolean {
        val civ = unit.civ
        val reason = getCannotPlantChargeReason(unit)
        if (reason != null) {
            Log.warn(tag, "Turn %d, %s: %s (id %d) at %s cannot plant a charge - %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, if (unit.hasTile()) unit.getTile().position.toString() else "nowhere", reason)
            return false
        }
        val city = getOwnTombCity(unit)!!
        val tomb = city.mechaniteTomb!!
        val unique = unit.getMatchingUniques(UniqueType.PlantsTombCharge).first()
        tomb.chargedBy = civ.civID
        tomb.chargeDamage = unique.params[0].toInt()
        tomb.chargeNoHealingTurns = unique.params[1].toInt()
        unit.currentMovement = 0f
        Log.info(tag, "Turn %d, %s: %s (id %d) planted a charge in the tomb under %s - %s",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, city.name, tomb)
        civ.addNotification("[${unit.name}] planted a charge in the tomb under [${city.name}]: the squad rising from it takes [${tomb.chargeDamage}] damage",
            LocationAction(city.location), NotificationCategory.Units, unit.name)
        return true
    }

    // endregion

    /** `true` for units the AI should not build: the Plastuns (stealth, charges and detection are not for the AI) */
    @Readonly
    fun aiShouldAvoid(baseUnit: BaseUnit): Boolean =
        baseUnit.hasUnique(UniqueType.PlantsTombCharge) || baseUnit.hasUnique(UniqueType.DetectsTombs)
}
