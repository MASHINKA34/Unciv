package com.unciv.logic.battle

import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class InquisitionTests {
    @Test
    fun `both war directions trigger one golden age and only the ordinary bot deals extra damage`() {
        for (nation in listOf("Soviet Union", "Mechanites", "Undead", "Rome")) {
            for (botDeclares in listOf(true, false)) {
                val game = TestGame()
                game.makeHexagonalMap(7)
                game.setSpeed("Standard")
                val bot = game.addCiv()
                val player = game.addCiv(game.ruleset.nations.getValue(nation), isPlayer = true)
                val observer = game.addCiv()
                game.gameInfo.currentPlayerCiv = observer
                game.gameInfo.currentPlayer = observer.civID
                game.addCity(bot, game.getTile(0, 0))
                game.addCity(player, game.getTile(5, 0))
                val dealer = MapUnitCombatant(game.addUnit("Warrior", bot, game.getTile(2, 0)))
                val target = MapUnitCombatant(game.addUnit("Warrior", player, game.getTile(3, 0)))
                bot.diplomacyFunctions.makeCivilizationsMeet(player)
                assertEquals(1f, BattleDamage.getDamageDealtFactor(dealer, target, CombatAction.Attack))
                bot.tech.addTechnology("Theology", showNotification = false)
                val first = if (botDeclares) bot else player
                val second = if (botDeclares) player else bot
                first.getDiplomacyManager(second)!!.declareWar()
                val affected = nation != "Rome"
                val expected = if (affected) 1.2f else 1f
                for (action in listOf(CombatAction.Attack, CombatAction.Defend)) {
                    assertEquals(expected, BattleDamage.getDamageDealtFactor(dealer, target, action))
                    assertEquals(1f, BattleDamage.getDamageDealtFactor(target, dealer, action))
                }
                assertEquals(if (affected) bot.goldenAges.calculateGoldenAgeLength(10) else 0,
                    bot.goldenAges.turnsLeftForCurrentGoldenAge)
                assertEquals(0, player.goldenAges.turnsLeftForCurrentGoldenAge)
            }
        }
    }
}
