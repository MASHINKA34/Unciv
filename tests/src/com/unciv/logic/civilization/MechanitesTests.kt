package com.unciv.logic.civilization

import com.unciv.logic.battle.BattleDamage
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.online.RecoveryProtocol
import com.unciv.online.Swarms
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Unciv Online: the Mechanites nation (stage 8) - "Recovery Protocol", the free swarm of new cities, the Guardian and the Destroyer Construct */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class MechanitesTests {
    private val game = TestGame()
    private lateinit var mechanites: Civilization
    private lateinit var other: Civilization

    @Before
    fun setUp() {
        game.makeHexagonalMap(7)
        game.setSpeed("Standard")
        mechanites = game.addCiv(game.ruleset.nations["Mechanites"]!!, isPlayer = true)
        other = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
    }

    @Test
    fun `the nation is complete and valid`() {
        val nation = game.ruleset.nations["Mechanites"]!!
        assertEquals("Var-Ammon", nation.leaderName)
        assertEquals("Recovery Protocol", nation.uniqueName)
        assertTrue(nation.uniqueText.isNotEmpty())
        assertEquals(10, nation.cities.size)
        assertEquals(listOf(25, 25, 30), nation.outerColor)
        assertEquals(listOf(60, 230, 140), nation.innerColor)
        assertNotNull(game.ruleset.personalities[nation.personality])
        assertTrue(nation.isMajorCiv)
        for (name in listOf("Small Swarm", "Medium Swarm", "Large Swarm", "Guardian", "Destroyer Construct"))
            assertEquals(name, "Mechanites", game.ruleset.units[name]!!.uniqueTo)
    }

    @Test
    fun `unique units replace the worker, the musketman and the artillery`() {
        assertEquals("Small Swarm", mechanites.getEquivalentUnit("Worker").name)
        assertEquals("Guardian", mechanites.getEquivalentUnit("Musketman").name)
        assertEquals("Destroyer Construct", mechanites.getEquivalentUnit("Artillery").name)
        assertEquals("Musketman", other.getEquivalentUnit("Musketman").name)

        val guardian = game.ruleset.units["Guardian"]!!
        assertEquals(26, guardian.strength)
        assertEquals(160, guardian.cost)
        assertEquals("Rifleman", guardian.upgradesTo)
        val construct = game.ruleset.units["Destroyer Construct"]!!
        assertEquals(24, construct.strength)
        assertEquals(30, construct.rangedStrength)
        assertEquals(3, construct.range)
        assertEquals(330, construct.cost)
        assertEquals("Siege", construct.unitType)
    }

    @Test
    fun `the guardian defends 25 percent better on own land only`() {
        game.addCity(mechanites, game.getTile(HexCoord.Zero))
        val guardian = game.addUnit("Guardian", mechanites, game.getTile(1, 0))
        val attacker = game.addUnit("Warrior", other, game.getTile(2, 0))
        val home = BattleDamage.getDefenceModifiers(MapUnitCombatant(attacker), MapUnitCombatant(guardian), guardian.getTile())
        assertTrue("Defence modifiers at home: $home", home.values.contains(25))

        val away = game.addUnit("Guardian", mechanites, game.getTile(5, 0))
        val attacker2 = game.addUnit("Warrior", other, game.getTile(6, 0))
        val abroad = BattleDamage.getDefenceModifiers(MapUnitCombatant(attacker2), MapUnitCombatant(away), away.getTile())
        assertFalse("Defence modifiers abroad: $abroad", abroad.values.contains(25))
    }

    @Test
    fun `every new city gets a free small swarm`() {
        game.addCity(mechanites, game.getTile(HexCoord.Zero))
        game.addCity(mechanites, game.getTile(0, 5))
        assertEquals(2, mechanites.units.getCivUnits().count { it.name == "Small Swarm" })
        game.addCity(other, game.getTile(5, 0))
        assertTrue(other.units.getCivUnits().none { Swarms.isSwarm(it) })
    }

    // region Recovery Protocol

    @Test
    fun `military units heal 10 even after moving or attacking`() {
        val warrior = game.addUnit("Warrior", mechanites, game.getTile(3, 3))
        warrior.health = 50
        warrior.currentMovement = 0f
        assertEquals(10, RecoveryProtocol.getAmount(warrior))
        UnitTurnManager(warrior).endTurn()
        assertEquals(60, warrior.health)

        val otherWarrior = game.addUnit("Warrior", other, game.getTile(-3, -3))
        otherWarrior.health = 50
        otherWarrior.currentMovement = 0f
        UnitTurnManager(otherWarrior).endTurn()
        assertEquals("other nations do not heal after moving", 50, otherWarrior.health)

        val attacked = game.addUnit("Warrior", mechanites, game.getTile(3, -3))
        attacked.health = 50
        attacked.attacksThisTurn = 1
        UnitTurnManager(attacked).endTurn()
        assertEquals(60, attacked.health)
    }

    @Test
    fun `resting units heal 10 more than usual`() {
        game.addCity(mechanites, game.getTile(HexCoord.Zero))
        game.addCity(other, game.getTile(0, 5))
        val warrior = game.addUnit("Warrior", mechanites, game.getTile(1, 0)) // own land: 20
        val otherWarrior = game.addUnit("Warrior", other, game.getTile(0, 4)) // own land: 20
        warrior.health = 50
        otherWarrior.health = 50
        UnitTurnManager(warrior).endTurn()
        UnitTurnManager(otherWarrior).endTurn()
        assertEquals(70, otherWarrior.health)
        assertEquals(80, warrior.health)
    }

    @Test
    fun `civilians and full health units are not healed by the protocol`() {
        val swarm = game.addUnit("Small Swarm", mechanites, game.getTile(3, 3))
        swarm.health = 50
        swarm.currentMovement = 0f
        assertEquals(0, RecoveryProtocol.getAmount(swarm))
        assertEquals(0, RecoveryProtocol.healWithoutRest(swarm))
        val warrior = game.addUnit("Warrior", mechanites, game.getTile(3, -3))
        warrior.currentMovement = 0f
        assertEquals(0, RecoveryProtocol.healWithoutRest(warrior))
        assertEquals(100, warrior.health)
    }

    @Test
    fun `the protocol and the swarm repair add up for a tank`() {
        val tank = game.addUnit("Tank", mechanites, game.getTile(3, 3))
        game.addUnit("Large Swarm", mechanites, game.getTile(3, 2))
        tank.health = 40
        tank.currentMovement = 0f
        UnitTurnManager(tank).endTurn()
        // 10 by the protocol + 30 by the large swarm
        assertEquals(80, tank.health)
    }

    // endregion
}
