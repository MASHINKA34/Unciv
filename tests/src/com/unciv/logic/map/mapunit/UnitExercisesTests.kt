package com.unciv.logic.map.mapunit

import com.unciv.logic.battle.BattleDamage
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.HexCoord
import com.unciv.models.UnitActionType
import com.unciv.online.UnitExercises
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online, stage 4: "Exercises" - in own territory a military land unit loses 5 HP (not below 10) and gains 2 XP
 * (up to 30 in total) per turn, does not heal, and has -10% Strength during the exercises and 2 turns after.
 * Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class UnitExercisesTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var city: City
    private lateinit var unit: MapUnit

    @Before
    fun setUp() {
        game.makeHexagonalMap(6)
        civ = game.addCiv(isPlayer = true)
        city = game.addCity(civ, game.getTile(HexCoord.Zero))
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        unit = game.addUnit("Warrior", civ, game.getTile(1, 0)) // in the city's territory
    }

    private fun exercisesAction(u: MapUnit = unit) = UnitExercises.getExercisesActions(u, u.getTile()).singleOrNull()

    /** The end of the unit's own turn and the start of the next one */
    private fun passTurn(u: MapUnit = unit) {
        UnitTurnManager(u).endTurn()
        UnitTurnManager(u).startTurn()
    }

    @Test
    fun `military land units in own territory can start exercises`() {
        val action = exercisesAction()
        assertNotNull(action)
        assertNotNull(action!!.action)
        action.action!!.invoke()

        assertTrue(unit.isExercising())
        assertEquals(UnitActionType.Exercises.value, unit.action)
        assertTrue(unit.hasStatus(UnitExercises.STATUS))
        assertFalse("an exercising unit is not idle", unit.isIdle())
    }

    @Test
    fun `no exercises outside own territory, for civilians or air units`() {
        val outside = game.addUnit("Warrior", civ, game.getTile(5, 0))
        assertNull(exercisesAction(outside))
        assertFalse(UnitExercises.start(outside))

        val worker = game.addUnit("Worker", civ, game.getTile(0, 1))
        assertNull(exercisesAction(worker))
        civ.tech.addTechnology("Radar", showNotification = false)
        val fighter = game.addUnit("Fighter", civ, game.getTile(HexCoord.Zero))
        assertNull(exercisesAction(fighter))
    }

    @Test
    fun `every turn the unit loses 5 HP and gains 2 XP without healing`() {
        unit.health = 50
        UnitExercises.start(unit)
        passTurn()

        assertEquals(45, unit.health)
        assertEquals(2, unit.promotions.XP)
        assertTrue(unit.isExercising())
    }

    @Test
    fun `health never falls below 10`() {
        unit.health = 13
        UnitExercises.start(unit)
        passTurn()
        assertEquals(10, unit.health)
        passTurn()
        assertEquals(10, unit.health)
        assertEquals(4, unit.promotions.XP)
        assertFalse(unit.isDestroyed)
    }

    @Test
    fun `exercises end by themselves at 30 total XP with a notification`() {
        unit.promotions.XP = 27
        UnitExercises.start(unit)
        passTurn()
        assertEquals(29, unit.promotions.XP)
        assertTrue(unit.isExercising())
        passTurn()

        assertEquals(30, unit.promotions.totalXpProduced())
        assertFalse(unit.isExercising())
        assertTrue(civ.notifications.any { it.text.startsWith("Exercises finished") })
        // The button is now disabled
        assertNull(exercisesAction()!!.action)
    }

    @Test
    fun `XP spent on promotions counts towards the limit`() {
        unit.promotions.XP = 10
        unit.promotions.addPromotion("Shock I") // spends 10 XP, 10 in total
        assertEquals(10, unit.promotions.totalXpProduced())
        unit.promotions.XP = 20 // 30 in total
        assertNull(exercisesAction()!!.action)
    }

    @Test
    fun `the penalty is -10 percent strength during exercises and 2 turns after`() {
        val enemyCiv = game.addCiv()
        val enemy = game.addUnit("Warrior", enemyCiv, game.getTile(2, 0))
        UnitExercises.start(unit)
        val modifiers = BattleDamage.getAttackModifiers(MapUnitCombatant(unit), MapUnitCombatant(enemy), unit.getTile())
        assertEquals(-10, modifiers.filterKeys { it.contains(UnitExercises.STATUS) }.values.sum())

        passTurn()
        unit.action = null // a new order ends the exercises
        assertTrue(unit.hasStatus(UnitExercises.STATUS)) // 1st turn after
        UnitTurnManager(unit).endTurn(); UnitTurnManager(unit).startTurn()
        assertTrue(unit.hasStatus(UnitExercises.STATUS)) // 2nd turn after
        UnitTurnManager(unit).endTurn(); UnitTurnManager(unit).startTurn()
        assertFalse(unit.hasStatus(UnitExercises.STATUS))
    }

    @Test
    fun `moving ends the exercises`() {
        UnitExercises.start(unit)
        unit.movement.moveToTile(game.getTile(1, -1))
        assertFalse(unit.isExercising())
    }

    @Test
    fun `a unit that moved this turn does not train`() {
        UnitExercises.start(unit)
        unit.useMovementPoints(0.5f)
        unit.health = 80
        UnitTurnManager(unit).endTurn()
        assertEquals(80, unit.health)
        assertEquals(0, unit.promotions.XP)
        assertTrue(unit.isExercising())
    }

    @Test
    fun `exercises stop when the tile is no longer own territory`() {
        UnitExercises.start(unit)
        city.expansion.relinquishOwnership(unit.getTile())
        UnitTurnManager(unit).startTurn()
        assertFalse(unit.isExercising())
        assertTrue(civ.notifications.any { it.text.startsWith("Exercises of") })
    }
}
