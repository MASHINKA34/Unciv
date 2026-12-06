package com.unciv.logic.battle

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.MissingUnitIcons
import com.unciv.online.Plastuns
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online (edits after stage 8, pack 4): the Plastuns - invisible but to adjacent enemies, revealed after attacking until the end
 * of their next turn, +50% damage from an ambush ([Plastuns]). Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class PlastunsTests {
    private val game = TestGame()
    private lateinit var soviets: Civilization
    private lateinit var enemy: Civilization
    private lateinit var plastuns: MapUnit

    @Before
    fun setUp() {
        game.makeHexagonalMap(10)
        soviets = game.addCiv(game.ruleset.nations["Soviet Union"]!!, isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        game.addCity(soviets, tile(-7, 0))
        game.addCity(enemy, tile(7, 0))
        soviets.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
        plastuns = game.addUnit("Plastuns", soviets, tile(0, 0))
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)

    private fun startTurn(unit: MapUnit) = UnitTurnManager(unit).startTurn()

    @Test
    fun `the plastuns are a weak extra soviet unit that captures no city`() {
        val baseUnit = game.ruleset.units["Plastuns"]!!
        assertEquals("Soviet Union", baseUnit.uniqueTo)
        assertEquals(null, baseUnit.replaces)
        assertEquals(25, baseUnit.strength)
        assertEquals(200, baseUnit.cost)
        assertEquals("Replaceable Parts", baseUnit.requiredTech)
        assertTrue(plastuns.matchesFilter("Infantry"))
        assertTrue(plastuns.hasUnique(UniqueType.CannotCaptureCities))
        assertTrue("the AI does not build them", Plastuns.aiShouldAvoid(baseUnit))
        assertFalse(Plastuns.aiShouldAvoid(game.ruleset.units["Rifleman"]!!))
    }

    @Test
    fun `only an adjacent enemy sees the hidden plastuns`() {
        val far = game.addUnit("Rifleman", enemy, tile(2, 0))
        assertTrue("2 tiles away it is hidden", plastuns.hasActiveInvisibilityUnique(enemy))
        far.removeFromTile()
        far.putInTile(tile(1, 0))
        assertFalse("an adjacent enemy sees it", plastuns.hasActiveInvisibilityUnique(enemy))
    }

    @Test
    fun `an attack reveals the plastuns until the end of their next turn`() {
        val target = game.addUnit("Rifleman", enemy, tile(1, 0))
        Battle.attack(MapUnitCombatant(plastuns), MapUnitCombatant(target))

        assertTrue(Plastuns.isRevealed(plastuns))
        assertEquals(2, plastuns.getStatus(Plastuns.REVEALED)!!.turnsLeft)
        target.removeFromTile()
        assertFalse("revealed: visible to all, not only to adjacent units", plastuns.hasActiveInvisibilityUnique(enemy))
        assertEquals(listOf("Revealed: hidden again in [2] turns"), Plastuns.getStatusLines(plastuns))

        startTurn(plastuns)
        assertTrue("still revealed in its next turn", Plastuns.isRevealed(plastuns))
        assertFalse(plastuns.hasActiveInvisibilityUnique(enemy))

        startTurn(plastuns)
        assertFalse(Plastuns.isRevealed(plastuns))
        assertTrue("hidden again", plastuns.hasActiveInvisibilityUnique(enemy))
        assertEquals(listOf("Hidden: ambush [+50]% damage"), Plastuns.getStatusLines(plastuns))
    }

    @Test
    fun `an ambush deals 50 percent more damage, a revealed attack and the defense do not`() {
        val target = game.addUnit("Rifleman", enemy, tile(1, 0))
        val attacker = MapUnitCombatant(plastuns)
        val defender = MapUnitCombatant(target)
        assertEquals(50, Plastuns.getAmbushBonus(plastuns))
        assertEquals(1.5f, BattleDamage.getDamageDealtFactor(attacker, defender, CombatAction.Attack), 0.001f)
        assertEquals("no ambush when defending", 1f, BattleDamage.getDamageDealtFactor(attacker, defender, CombatAction.Defend), 0.001f)

        plastuns.setStatus(Plastuns.REVEALED, 2)
        assertEquals("no ambush once revealed", 1f, BattleDamage.getDamageDealtFactor(attacker, defender, CombatAction.Attack), 0.001f)
    }

    @Test
    fun `the ambush is the attack that reveals them`() {
        val target = game.addUnit("Rifleman", enemy, tile(1, 0))
        val hidden = BattleDamage.calculateDamageToDefender(MapUnitCombatant(plastuns), MapUnitCombatant(target), randomnessFactor = 0.5f)
        plastuns.setStatus(Plastuns.REVEALED, 2)
        val revealed = BattleDamage.calculateDamageToDefender(MapUnitCombatant(plastuns), MapUnitCombatant(target), randomnessFactor = 0.5f)
        assertTrue("hidden $hidden > revealed $revealed", hidden > revealed)
        assertEquals(revealed * 1.5f, hidden.toFloat(), 1.5f)
    }

    @Test
    fun `other units are not revealed by attacking`() {
        val rifleman = game.addUnit("Rifleman", soviets, tile(0, 1))
        val target = game.addUnit("Rifleman", enemy, tile(1, 1))
        Battle.attack(MapUnitCombatant(rifleman), MapUnitCombatant(target))
        assertFalse(Plastuns.isRevealed(rifleman))
        assertTrue(Plastuns.getStatusLines(rifleman).isEmpty())
    }

    @Test
    fun `without its own icon the plastuns borrow the icon of the scout`() {
        val path = MissingUnitIcons.getReplacedUnitIconPath(game.ruleset.units["Plastuns"]!!) { it == "UnitIcons/Scout" }
        assertEquals("UnitIcons/Scout", path)
    }
}
