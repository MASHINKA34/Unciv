package com.unciv.logic.civilization

import com.unciv.logic.city.City
import com.unciv.logic.map.HexCoord
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online, stage 4: Supply Depot - "[+1] Unit Supply per [2] population [in this city]".
 * Before stage 4 such a local unique gave nothing at all (it is not a civ-wide unique);
 * now [com.unciv.logic.civilization.transients.CivInfoStatsForNextTurn.getUnitSupplyFromBuildings] counts the
 * population of the city with the building only.
 */
@RunWith(BaseTestRunner::class)
class SupplyDepotTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var cityWithDepot: City
    private lateinit var cityWithoutDepot: City

    @Before
    fun setUp() {
        game.makeHexagonalMap(6)
        civ = game.addCiv(isPlayer = true)
        cityWithDepot = game.addCity(civ, game.getTile(HexCoord.Zero), initialPopulation = 7)
        cityWithoutDepot = game.addCity(civ, game.getTile(HexCoord(4, 0)), initialPopulation = 10)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
    }

    @Test
    fun `the supply depot is a medieval building costing 100 with upkeep 1`() {
        val depot = game.ruleset.buildings["Supply Depot"]!!
        assertEquals("Civil Service", depot.requiredTech)
        assertEquals(100, depot.cost)
        assertEquals(1, depot.maintenance)
    }

    @Test
    fun `without a depot buildings give no supply`() {
        assertEquals(0, civ.stats.getUnitSupplyFromBuildings())
    }

    @Test
    fun `a depot counts whole pairs of citizens of its own city only`() {
        val supplyBefore = civ.stats.getUnitSupply()
        cityWithDepot.cityConstructions.addBuilding("Supply Depot")

        // 7 citizens = 3 pairs; the 10 citizens of the other city do not count
        assertEquals(3, civ.stats.getUnitSupplyFromBuildings())
        assertEquals(supplyBefore + 3, civ.stats.getUnitSupply())
    }

    @Test
    fun `every city with a depot adds its own population`() {
        cityWithDepot.cityConstructions.addBuilding("Supply Depot")
        cityWithoutDepot.cityConstructions.addBuilding("Supply Depot")

        assertEquals(3 + 5, civ.stats.getUnitSupplyFromBuildings())
    }

    @Test
    fun `the supply follows the population of the city`() {
        cityWithDepot.cityConstructions.addBuilding("Supply Depot")
        cityWithDepot.population.addPopulation(1) // 8 citizens

        assertEquals(4, civ.stats.getUnitSupplyFromBuildings())
    }

    @Test
    fun `the global population supply is not changed by the depot`() {
        val fromPopulation = civ.stats.getUnitSupplyFromPop()
        cityWithDepot.cityConstructions.addBuilding("Supply Depot")

        assertEquals(fromPopulation, civ.stats.getUnitSupplyFromPop())
    }
}
