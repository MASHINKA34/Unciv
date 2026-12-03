package com.unciv.logic.map.mapunit

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.HexCoord
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.ProductionWorkers
import com.unciv.online.Swarms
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
 * Unciv Online, stage 8: the swarm of the Mechanites - sizes, build speed, production, merge, split, repair, AI.
 * Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class SwarmTests {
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

    private fun swarm(name: String, x: Int, y: Int, civ: Civilization = mechanites) = game.addUnit(name, civ, game.getTile(x, y))

    // region Definitions

    @Test
    fun `three swarm sizes with growing bonuses`() {
        val expected = listOf(
            Triple("Small Swarm", 1, 7f), Triple("Medium Swarm", 2, 14f), Triple("Large Swarm", 3, 21f))
        for ((name, size, production) in expected) {
            val base = game.ruleset.units[name]!!
            assertEquals(name, size, Swarms.getSize(base))
            assertEquals(name, "Mechanites", base.uniqueTo)
            assertTrue(name, base.isCivilian())
            assertTrue(name, base.hasUnique(UniqueType.Uncapturable))
            assertTrue(name, base.hasUnique(UniqueType.BuildImprovements))
            val unit = swarm(name, 0, size)
            assertEquals(name, production, ProductionWorkers.getBonusPercent(unit))
            assertEquals(name, size, Swarms.getWorkerWeight(unit))
        }
        val small = game.ruleset.units["Small Swarm"]!!
        assertEquals(25, small.cost)
        assertEquals("Worker", small.replaces)
        assertEquals("Small Swarm", mechanites.getEquivalentUnit("Worker").name)
        assertEquals("Worker", other.getEquivalentUnit("Worker").name)
        // Medium and Large come only from merges
        assertTrue(game.ruleset.units["Medium Swarm"]!!.hasUnique(UniqueType.Unbuildable))
        assertTrue(game.ruleset.units["Large Swarm"]!!.hasUnique(UniqueType.Unbuildable))
        assertEquals(1, Swarms.getWorkerWeight(game.addUnit("Worker", other, game.getTile(3, 3))))
    }

    @Test
    fun `larger swarms build improvements faster`() {
        val farm = game.ruleset.tileImprovements["Farm"]!!
        val worker = game.addUnit("Worker", other, game.getTile(3, 0))
        assertEquals(7, farm.getTurnsToBuild(other, worker))
        // 7 turns; x1.33 -> 5.3 -> 5; x1.66 -> 4.2 -> 4
        assertEquals(7, farm.getTurnsToBuild(mechanites, swarm("Small Swarm", 0, 0)))
        assertEquals(5, farm.getTurnsToBuild(mechanites, swarm("Medium Swarm", 0, 2)))
        assertEquals(4, farm.getTurnsToBuild(mechanites, swarm("Large Swarm", 0, -2)))
    }

    // endregion
    // region Merge

    @Test
    fun `two small swarms on adjacent tiles merge into a medium one`() {
        val a = swarm("Small Swarm", 0, 0)
        val b = swarm("Small Swarm", 1, 0)
        assertEquals(b, Swarms.getMergePartner(a))
        val action = Swarms.getMergeActions(a, a.getTile()).single()
        assertNotNull(action.action)
        action.action!!.invoke()

        val merged = game.getTile(0, 0).civilianUnit!!
        assertEquals("Medium Swarm", merged.name)
        assertEquals("the merging swarm keeps its id", a.id, merged.id)
        assertTrue(a.isDestroyed)
        assertTrue(b.isDestroyed)
        assertNull(game.getTile(1, 0).civilianUnit)
        assertEquals("no movement after a merge", 0f, merged.currentMovement)
        assertEquals(1, mechanites.units.getCivUnits().count { Swarms.isSwarm(it) })
    }

    @Test
    fun `small and medium make a large swarm, nothing grows beyond large`() {
        val medium = swarm("Medium Swarm", 0, 0)
        swarm("Small Swarm", 0, 1)
        val large = Swarms.merge(medium, Swarms.getMergePartner(medium)!!)!!
        assertEquals("Large Swarm", large.name)

        large.currentMovement = 2f
        swarm("Small Swarm", 1, 0)
        assertNull("3 + 1 has no swarm", Swarms.getMergePartner(large))
        assertTrue(Swarms.getMergeActions(large, large.getTile()).none())
    }

    @Test
    fun `the largest fitting partner is chosen`() {
        val small = swarm("Small Swarm", 0, 0)
        swarm("Small Swarm", 1, 0)
        val medium = swarm("Medium Swarm", -1, 0)
        assertEquals(medium, Swarms.getMergePartner(small))
    }

    @Test
    fun `no merge with swarms further away, of another civ, or without movement`() {
        val a = swarm("Small Swarm", 0, 0)
        swarm("Small Swarm", 2, 0)
        swarm("Small Swarm", 1, 0, civ = other)
        assertNull(Swarms.getMergePartner(a))
        assertTrue(Swarms.getMergeActions(a, a.getTile()).none())

        val b = swarm("Small Swarm", 0, 1)
        a.currentMovement = 0f
        val action = Swarms.getMergeActions(a, a.getTile()).single()
        assertNull("shown, but disabled without movement", action.action)
        assertNull(Swarms.merge(a, b))
        assertFalse(a.isDestroyed)
        assertFalse(b.isDestroyed)
    }

    @Test
    fun `a merge keeps the improvement in progress and speeds it up`() {
        mechanites.tech.addTechnology("Agriculture")
        val farm = game.ruleset.tileImprovements["Farm"]!!
        val tile = game.getTile(0, 0)
        val medium = swarm("Medium Swarm", 0, 0)
        tile.queueImprovement(farm, mechanites, medium)
        assertEquals(5, tile.turnsToImprovement)
        tile.doWorkerTurn(medium)
        assertEquals(4, tile.turnsToImprovement)

        swarm("Small Swarm", 1, 0)
        val large = Swarms.merge(medium, Swarms.getMergePartner(medium)!!)!!
        assertEquals("Farm", tile.improvementInProgress)
        // 4 turns left of 5 for a medium swarm, a large one needs 4 for the whole farm: 4 * 4 / 5 = 3.2 -> 3
        assertEquals(3, tile.turnsToImprovement)
        assertEquals("Large Swarm", large.name)
    }

    // endregion
    // region Split

    @Test
    fun `a large swarm splits into a medium and a small one`() {
        val large = swarm("Large Swarm", 0, 0)
        val action = Swarms.getSplitActions(large, large.getTile()).single()
        assertNotNull(action.action)
        action.action!!.invoke()

        val remainder = game.getTile(0, 0).civilianUnit!!
        assertEquals("Medium Swarm", remainder.name)
        assertEquals(large.id, remainder.id)
        assertEquals(0f, remainder.currentMovement)
        val small = game.getTile(0, 0).neighbors.mapNotNull { it.civilianUnit }.single()
        assertEquals("Small Swarm", small.name)
        assertEquals(0f, small.currentMovement)
    }

    @Test
    fun `a medium swarm splits into two small ones, a small one cannot split`() {
        val medium = swarm("Medium Swarm", 0, 0)
        val (a, b) = Swarms.split(medium)!!
        assertEquals("Small Swarm", a.name)
        assertEquals("Small Swarm", b.name)
        assertEquals(1, a.getTile().aerialDistanceTo(b.getTile()))
        a.currentMovement = 2f
        assertTrue(Swarms.getSplitActions(a, a.getTile()).none())
        assertNull(Swarms.split(a))
    }

    @Test
    fun `no split without a free adjacent tile`() {
        val large = swarm("Large Swarm", 0, 0)
        for (neighbor in large.getTile().neighbors.toList())
            game.addUnit("Worker", mechanites, neighbor)
        assertNull(Swarms.getSplitTile(large))
        val action = Swarms.getSplitActions(large, large.getTile()).single()
        assertNull(action.action)
        assertTrue(action.title, action.title.contains("No free tile nearby"))
        assertNull(Swarms.split(large))
        assertEquals("Large Swarm", game.getTile(0, 0).civilianUnit!!.name)
    }

    @Test
    fun `a split keeps the improvement in progress and slows it down`() {
        mechanites.tech.addTechnology("Agriculture")
        val farm = game.ruleset.tileImprovements["Farm"]!!
        val tile = game.getTile(0, 0)
        val large = swarm("Large Swarm", 0, 0)
        tile.queueImprovement(farm, mechanites, large)
        assertEquals(4, tile.turnsToImprovement)
        Swarms.split(large)!!
        assertEquals("Farm", tile.improvementInProgress)
        // 4 turns left of 4 for a large swarm, a medium one needs 5: 4 * 5 / 4 = 5
        assertEquals(5, tile.turnsToImprovement)
    }

    // endregion
    // region Repair

    private fun damagedMovedUnit(name: String, x: Int, y: Int, civ: Civilization = other): MapUnit {
        val unit = game.addUnit(name, civ, game.getTile(x, y))
        unit.health = 50
        unit.currentMovement = 0f // moved this turn: no normal healing
        return unit
    }

    @Test
    fun `a swarm repairs an adjacent tank even after it moved`() {
        val tank = damagedMovedUnit("Tank", 0, 0)
        swarm("Large Swarm", 1, 0, civ = other)
        UnitTurnManager(tank).endTurn()
        assertEquals(80, tank.health)
    }

    @Test
    fun `swarms do not add up, the best one repairs`() {
        val artillery = damagedMovedUnit("Artillery", 0, 0)
        swarm("Small Swarm", 1, 0, civ = other)
        swarm("Medium Swarm", 0, 1, civ = other)
        swarm("Small Swarm", 0, 0, civ = other) // on the same tile counts too
        UnitTurnManager(artillery).endTurn()
        assertEquals(70, artillery.health)
    }

    @Test
    fun `only vehicles and guardians of the swarm's owner are repaired`() {
        swarm("Small Swarm", 0, 0, civ = other)
        val infantry = damagedMovedUnit("Infantry", 1, 0)
        val guardian = damagedMovedUnit("Guardian", 0, 1)
        val foreignTank = damagedMovedUnit("Tank", -1, 0, civ = mechanites)
        // the Mechanites heal their own units by the recovery protocol, measure only the repair
        assertEquals(0, Swarms.repair(infantry))
        assertEquals(10, Swarms.repair(guardian))
        assertEquals(0, Swarms.repair(foreignTank))
        assertEquals(50, infantry.health)
        assertEquals(60, guardian.health)
        assertEquals(50, foreignTank.health)
    }

    @Test
    fun `the destroyer construct is repaired as siege`() {
        val construct = damagedMovedUnit("Destroyer Construct", 0, 0)
        swarm("Medium Swarm", 1, 0, civ = other)
        assertEquals(20, Swarms.repair(construct))
    }

    // endregion
    // region AI

    @Test
    fun `the AI merges swarms when it has more swarms than cities`() {
        game.addCity(mechanites, game.getTile(0, 0)) // gives a free small swarm in or next to the city
        val free = mechanites.units.getCivUnits().single { Swarms.isSwarm(it) }
        val neighbor = free.getTile().neighbors.first { it.civilianUnit == null && it.isLand }
        val second = game.addUnit("Small Swarm", mechanites, neighbor)
        assertTrue(Swarms.aiTryMerge(second))
        val swarms = mechanites.units.getCivUnits().filter { Swarms.isSwarm(it) }.toList()
        assertEquals(listOf("Medium Swarm"), swarms.map { it.name })
    }

    @Test
    fun `the AI keeps one swarm per city`() {
        game.addCity(mechanites, game.getTile(0, 0))
        game.addCity(mechanites, game.getTile(0, 4))
        val swarms = mechanites.units.getCivUnits().filter { Swarms.isSwarm(it) }.toList()
        assertEquals(2, swarms.size)
        for (s in swarms) assertFalse(Swarms.aiTryMerge(s))
    }

    @Test
    fun `the AI sends a swarm to a partner nearby`() {
        game.addCity(mechanites, game.getTile(0, 0))
        val free = mechanites.units.getCivUnits().single { Swarms.isSwarm(it) }
        free.currentMovement = 0f
        val far = game.addUnit("Small Swarm", mechanites, game.getTile(free.getTile().position.x + 3, free.getTile().position.y))
        // the newer (larger id) of two equal swarms moves
        assertTrue(far.id > free.id)
        val distanceBefore = far.getTile().aerialDistanceTo(free.getTile())
        assertTrue(Swarms.aiTryMerge(far))
        val stillThere = mechanites.units.getCivUnits().filter { Swarms.isSwarm(it) }.toList()
        assertTrue(stillThere.any { it.name == "Medium Swarm" } ||
            far.getTile().aerialDistanceTo(free.getTile()) < distanceBefore)
    }

    @Test
    fun `an idle AI swarm works on the production of its city`() {
        val city = game.addCity(mechanites, game.getTile(0, 0))
        val free = mechanites.units.getCivUnits().single { Swarms.isSwarm(it) }
        if (free.getTile() != city.getCenterTile()) {
            free.removeFromTile()
            free.putInTile(city.getCenterTile())
        }
        Swarms.automateAiSwarm(free) { /* the worker automation found nothing to do */ }
        assertTrue(ProductionWorkers.isWorkingOnProduction(free))
        assertEquals(free, ProductionWorkers.getWorker(city))
    }

    @Test
    fun `an idle AI swarm heads to a city to work there`() {
        val city = game.addCity(mechanites, game.getTile(0, 0))
        mechanites.units.getCivUnits().filter { Swarms.isSwarm(it) }.toList().forEach { it.destroy() }
        val idle = game.addUnit("Small Swarm", mechanites, game.getTile(2, 0))
        Swarms.automateAiSwarm(idle) { }
        assertTrue(idle.getTile().aerialDistanceTo(city.getCenterTile()) < 2)
        if (idle.getTile() == city.getCenterTile()) assertTrue(ProductionWorkers.isWorkingOnProduction(idle))
    }

    // endregion

    @Test
    fun `the free swarm of a new city stands in or next to it`() {
        val city = game.addCity(mechanites, game.getTile(HexCoord.Zero))
        val free = mechanites.units.getCivUnits().single { Swarms.isSwarm(it) }
        assertEquals("Small Swarm", free.name)
        assertTrue(free.getTile().aerialDistanceTo(city.getCenterTile()) <= 1)
        game.addCity(other, game.getTile(0, 5))
        assertTrue("other nations get no swarm", other.units.getCivUnits().none { Swarms.isSwarm(it) })
    }
}
