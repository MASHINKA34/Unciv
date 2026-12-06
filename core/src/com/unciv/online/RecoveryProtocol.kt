package com.unciv.online

import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, stage 8: "Recovery Protocol" of the Mechanites ([UniqueType.HealsEvenAfterActionAmount]).
 *
 * The nation has "[+10] HP when healing <for [Military] units>" (normal healing of resting units is 10 more) and
 * "Heals [10] HP every turn, even after moving or attacking <for [Military] units>": a unit that got no normal healing
 * at the end of its turn (it moved or attacked, or rested where it cannot heal, such as foreign water) heals that much anyway.
 * Not embarked units, not units on exercises (stage 4), not units that heal only by pillaging.
 *
 * Decisions of the user 2026-12-03. Logged with the tag `UncivSwarm`.
 */
object RecoveryProtocol {

    /** HP [unit] heals in a turn without normal healing, 0 if it has no such unique */
    @Readonly
    fun getAmount(unit: MapUnit): Int = unit.getMatchingUniques(UniqueType.HealsEvenAfterActionAmount, checkCivInfoUniques = true)
        .sumOf { it.params[0].toInt() }

    /**
     * End of [unit]'s turn, called when it got no normal healing (see [com.unciv.logic.map.mapunit.UnitTurnManager.endTurn]).
     * @return the HP actually healed
     */
    fun healWithoutRest(unit: MapUnit): Int {
        if (unit.health >= 100 || unit.isEmbarked()) return 0
        if (getAmount(unit) <= 0) return 0
        if (unit.hasUnique(UniqueType.HealOnlyByPillaging, checkCivInfoUniques = true)) return 0
        val amount = HealingBlocks.adjust(unit, getAmount(unit), "recovery protocol") // pack 5: healing blocks
        if (amount <= 0) return 0
        val healthBefore = unit.health
        unit.healBy(amount)
        Log.info(OnlineLogTags.swarm, "Turn %d, %s: recovery protocol healed %s (id %d) at %s by %d (moved %s, attacks %d): health %d -> %d",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, amount,
            unit.hasUnitMovedThisTurn(), unit.attacksThisTurn, healthBefore, unit.health)
        return unit.health - healthBefore
    }
}
