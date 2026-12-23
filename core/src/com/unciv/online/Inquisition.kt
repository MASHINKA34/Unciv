package com.unciv.online

import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/** Ordinary AI nations after Theology against a human playing one of the three online nations. */
object Inquisition {
    private val targets = setOf("Soviet Union", "Mechanites", "Undead")

    @Readonly
    private fun applies(bot: Civilization, player: Civilization): Boolean =
        bot.isAI() && bot.isMajorCiv && player.isHuman() && player.nation.name in targets
            && bot.nation.name !in targets && bot.tech.isResearched("Theology")

    @Readonly
    fun damagePercent(dealer: ICombatant, target: ICombatant): Int =
        if (dealer is MapUnitCombatant && target is MapUnitCombatant && dealer.unit.isMilitary()
            && applies(dealer.unit.civ, target.unit.civ)) 20 else 0

    /** Called once for the pair, independent of which side declared the war. */
    fun onWar(first: Civilization, second: Civilization) {
        val bot = when {
            applies(first, second) -> first
            applies(second, first) -> second
            else -> return
        }
        val before = bot.goldenAges.turnsLeftForCurrentGoldenAge
        bot.goldenAges.enterGoldenAge()
        Log.info(OnlineLogTags.army, "Turn %d, war %s -> %s: Inquisition for %s, golden age turns %d -> %d",
            bot.gameInfo.turns, first.civID, second.civID, bot.civID, before, bot.goldenAges.turnsLeftForCurrentGoldenAge)
    }
}
