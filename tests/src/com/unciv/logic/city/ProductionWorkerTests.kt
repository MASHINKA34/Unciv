package com.unciv.logic.city

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.models.UnitActionType
import com.unciv.online.ProductionWorkers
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
 * Unciv Online, stage 4: "Work on production" - a Worker in the center of its own city gives it +3 Production (flat, among
 * the base stats, since pack 6 of the edits after stage 8; it was +10%) while it stays there. Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class ProductionWorkerTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var otherCiv: Civilization
    private lateinit var city: City
    private lateinit var foreignCity: City
    private lateinit var worker: MapUnit

    @Before
    fun setUp() {
        game.makeHexagonalMap(8)
        civ = game.addCiv(isPlayer = true)
        otherCiv = game.addCiv()
        city = game.addCity(civ, game.getTile(HexCoord.Zero), initialPopulation = 3)
        foreignCity = game.addCity(otherCiv, game.getTile(6, 0))
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        worker = game.addUnit("Worker", civ, city.getCenterTile())
    }

    private fun workAction(u: MapUnit = worker) = ProductionWorkers.getWorkOnProductionAction(u, u.getTile())

    private fun productionBonus(c: City = city): Float =
        c.cityStats.baseStatTree.children[ProductionWorkers.BONUS_SOURCE]?.totalStats?.production ?: 0f

    @Test
    fun `the worker adds a flat 3 production`() {
        assertEquals(3f, ProductionWorkers.getBonusProduction(worker))
        assertTrue(worker.baseUnit.uniques.contains("Can work on the production of a city for [+3] Production"))
    }

    @Test
    fun `working on production adds 3 production to the base of the city`() {
        city.cityStats.update()
        val productionBefore = city.cityStats.currentCityStats.production
        val percentBefore = city.cityStats.statPercentBonusTree.totalStats.production
        val action = workAction()
        assertNotNull(action!!.action)
        assertEquals("Work on production (+3)", action.title)
        action.action!!.invoke()

        assertTrue(ProductionWorkers.isWorkingOnProduction(worker))
        assertEquals(UnitActionType.WorkOnProduction.value, worker.action)
        assertEquals(3f, productionBonus())
        assertFalse("no longer a percentage bonus",
            city.cityStats.statPercentBonusTree.children.containsKey(ProductionWorkers.BONUS_SOURCE))
        // The base grows by 3 and the city's percentage bonuses apply to it
        assertEquals(productionBefore + 3f * (1f + percentBefore / 100f), city.cityStats.currentCityStats.production, 0.01f)
        assertFalse("a working worker is not idle", worker.isIdle())
        // Shown as the current action while it works
        assertTrue(workAction()!!.isCurrentAction)
    }

    @Test
    fun `moving away ends the bonus at the end of the turn`() {
        ProductionWorkers.startWorking(worker)
        worker.movement.moveToTile(game.getTile(1, 0))
        assertFalse(ProductionWorkers.isWorkingOnProduction(worker))

        ProductionWorkers.refreshCityStatsIfChanged(city)
        assertEquals(0f, productionBonus())
    }

    @Test
    fun `another order ends the bonus`() {
        ProductionWorkers.startWorking(worker)
        worker.action = UnitActionType.Sleep.value
        ProductionWorkers.refreshCityStatsIfChanged(city)
        assertEquals(0f, productionBonus())
    }

    @Test
    fun `only in the center of an own city`() {
        val outside = game.addUnit("Worker", civ, game.getTile(1, 0))
        assertNull(workAction(outside))
        assertFalse(ProductionWorkers.startWorking(outside))

        // A foreign city: a worker of its owner may work there, ours may not even enter without open borders
        val foreignWorker = game.addUnit("Worker", otherCiv, foreignCity.getCenterTile())
        assertTrue(ProductionWorkers.startWorking(foreignWorker))
        assertEquals(3f, productionBonus(foreignCity))
        assertEquals("the bonus goes to the foreign city only", 0f, productionBonus())
    }

    @Test
    fun `units without the unique cannot work on production`() {
        worker.destroy()
        val settler = game.addUnit("Settler", civ, city.getCenterTile())
        assertNull(workAction(settler))
    }

    @Test
    fun `a worker no longer in its city center stops at the next turn start`() {
        ProductionWorkers.startWorking(worker)
        // Teleported away (as when a city is lost) - the action is not reset by a move
        worker.removeFromTile()
        worker.putInTile(game.getTile(1, 0))
        assertTrue(ProductionWorkers.isWorkingOnProduction(worker))
        UnitTurnManager(worker).startTurn()
        assertFalse(ProductionWorkers.isWorkingOnProduction(worker))
    }

    @Test
    fun `the worker still counts for the unit supply`() {
        val unitsBefore = civ.units.getCivUnitsSize()
        ProductionWorkers.startWorking(worker)
        assertEquals(unitsBefore, civ.units.getCivUnitsSize())
    }
}
