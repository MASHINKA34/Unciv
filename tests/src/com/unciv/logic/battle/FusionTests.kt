package com.unciv.logic.battle

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.DevPanelActions
import com.unciv.online.FusionAi
import com.unciv.online.FusionDetonation
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online, stage 7, part B: the Fusion Reactor, Fusion Charges, the Thermonuclear Missile (strength 3, radius 3:
 * total destruction) and the detonation of captured or destroyed cities. Output is shown to check the logs.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class FusionTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var enemy: Civilization
    private lateinit var city: City
    private lateinit var enemyCapital: City

    private val reactor = "Fusion Reactor"
    private val assembly = "Fusion Charge Assembly"
    private val charge = "Fusion Charge"
    private val missile = "Thermonuclear Missile"

    @Before
    fun setUp() {
        game.makeHexagonalMap(12)
        civ = game.addCiv(isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        city = game.addCity(civ, game.getTile(-9, 0))
        enemyCapital = game.addCity(enemy, game.getTile(9, 0), initialPopulation = 8)
        // A separate current player: meeting civs and puppeting cities as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        civ.getDiplomacyManagerOrMeet(enemy)
    }

    private fun declareWar() = civ.getDiplomacyManager(enemy)!!.declareWar(DeclareWarReason(WarType.DirectWar))

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)

    //region Ruleset

    @Test
    fun `reactor, assembly, charge and missile have the agreed values`() {
        val ruleset = game.ruleset
        val reactorBuilding = ruleset.buildings[reactor]!!
        assertEquals(600, reactorBuilding.cost)
        assertEquals(5, reactorBuilding.maintenance)
        assertEquals("Nuclear Fusion", reactorBuilding.requiredTech)
        assertTrue(FusionAi.isReactor(reactorBuilding))

        val assemblyBuilding = ruleset.buildings[assembly]!!
        assertEquals(300, assemblyBuilding.cost)
        assertEquals(reactor, assemblyBuilding.requiredBuilding)
        assertTrue(assemblyBuilding.isRepeatable())
        assertTrue(FusionAi.isChargeAssembly(assemblyBuilding))

        val resource = ruleset.tileResources[charge]!!
        assertTrue(resource.isStockpiled)
        assertTrue(resource.hasUnique(UniqueType.CannotBeTraded))

        val missileUnit = ruleset.units[missile]!!
        assertEquals(1200, missileUnit.cost)
        assertEquals(12, missileUnit.range)
        assertEquals("Missile", missileUnit.unitType)
        assertEquals("3", missileUnit.getMatchingUniques(UniqueType.NuclearWeapon).first().params[0])
        assertEquals("3", missileUnit.getMatchingUniques(UniqueType.BlastRadius).first().params[0])
        assertEquals(listOf("1", charge), missileUnit.getMatchingUniques(UniqueType.CostsResources).first().params)
        assertTrue("no uranium", missileUnit.getMatchingUniques(UniqueType.ConsumesResources).none())
        assertTrue(FusionAi.isFusionMissile(missileUnit))
    }

    //endregion
    //region Charges

    @Test
    fun `every assembly gives one charge and the city keeps no copy`() {
        city.cityConstructions.addBuilding(reactor)
        assertEquals(0, civ.getResourceAmount(charge))

        city.cityConstructions.addBuilding(assembly)
        assertEquals(1, civ.getResourceAmount(charge))
        assertFalse(city.cityConstructions.isBuilt(assembly))

        city.cityConstructions.addBuilding(assembly)
        city.cityConstructions.addBuilding(assembly)
        assertEquals(3, civ.getResourceAmount(charge))
        assertEquals(0, city.cityConstructions.getBuiltCount(assembly))
    }

    @Test
    fun `charges cannot be traded`() {
        civ.gainStockpiledResource(game.ruleset.tileResources[charge]!!, 2)
        assertTrue(civ.getStockpiledResourcesForTrade().none { it.resource.name == charge })
    }

    @Test
    fun `charges stay when the reactor is lost`() {
        city.cityConstructions.addBuilding(reactor)
        city.cityConstructions.addBuilding(assembly)
        city.cityConstructions.removeBuilding(reactor)
        assertEquals(1, civ.getResourceAmount(charge))
    }

    //endregion
    //region Thermonuclear blast

    @Test
    fun `thermonuclear missile destroys every unit and pillages every improvement within 3 tiles`() {
        declareWar()
        val enemyCity = game.addCity(enemy, tile(4, 0), initialPopulation = 6)
        val launcher = game.addUnit(missile, civ, city.getCenterTile())
        val target = tile(1, 0)
        val near = game.addUnit("Mechanized Infantry", enemy, tile(2, 0))
        val worker = game.addUnit("Worker", enemy, tile(0, 1))
        val edge = game.addUnit("Infantry", enemy, tile(-2, 0)) // 3 tiles away
        val outside = game.addUnit("Infantry", enemy, tile(-3, 0)) // 4 tiles away
        val farm = tile(2, 1)
        farm.setImprovement("Farm")
        val mine = tile(-1, -1)
        mine.setImprovement("Mine")
        val farmInside = target.getTilesInDistance(3).contains(farm)
        assertTrue(farmInside)

        Nuke.NUKE(MapUnitCombatant(launcher), target)

        assertTrue(near.isDestroyed)
        assertTrue(worker.isDestroyed)
        assertTrue(edge.isDestroyed)
        assertFalse(outside.isDestroyed)
        assertTrue(launcher.isDestroyed)
        assertTrue(farm.improvementIsPillaged)
        assertTrue(mine.improvementIsPillaged)
        for (hit in target.getTilesInDistance(3).filter { !it.isCityCenter() && !it.isWater && !it.isImpassible() })
            assertTrue("fallout at ${hit.position}", hit.terrainFeatures.contains("Fallout"))
        // A city that is not an original capital is destroyed
        assertFalse(enemy.cities.contains(enemyCity))
    }

    @Test
    fun `an original capital hit by a thermonuclear missile keeps 1 population and half its health`() {
        declareWar()
        val launcher = game.addUnit(missile, civ, game.addCity(civ, tile(0, 0)).getCenterTile())
        val healthBefore = enemyCapital.health

        Nuke.NUKE(MapUnitCombatant(launcher), tile(8, 0))

        assertTrue(enemy.cities.contains(enemyCapital))
        assertEquals(1, enemyCapital.population.population)
        assertEquals(healthBefore - healthBefore / 2, enemyCapital.health)
    }

    //endregion
    //region Detonation

    @Test
    fun `a captured city with a reactor explodes - 50 damage to every unit within 1 tile, the reactor is gone`() {
        declareWar()
        val target = game.addCity(enemy, tile(3, 0), initialPopulation = 2)
        target.cityConstructions.addBuilding(reactor)
        target.health = 1
        val attacker = game.addUnit("Infantry", civ, tile(2, 0))
        val ownBystander = game.addUnit("Infantry", civ, tile(3, 1))
        val defenderNearby = game.addUnit("Infantry", enemy, tile(4, 0))
        val farAway = game.addUnit("Infantry", enemy, tile(5, 0))
        val farm = tile(3, -1) // a neighbor of the city center
        farm.setImprovement("Farm")

        Battle.attack(MapUnitCombatant(attacker), CityCombatant(target))

        assertFalse(target.cityConstructions.isBuilt(reactor))
        assertEquals(50, ownBystander.health)
        assertEquals(50, defenderNearby.health)
        assertEquals(100, farAway.health)
        assertTrue("the attacker is hit as well", attacker.health <= 50)
        assertTrue(farm.improvementIsPillaged)
        val text = "[${target.name}] was captured and its [$reactor] exploded: [50] damage to every unit within [1] tiles"
        assertTrue(civ.notifications.any { it.text == text })
        assertTrue(enemy.notifications.any { it.text == text })
    }

    @Test
    fun `a city explodes only once - razing it after the capture does not explode again`() {
        declareWar()
        val target = game.addCity(enemy, tile(3, 0), initialPopulation = 2)
        target.cityConstructions.addBuilding(reactor)
        target.health = 1
        val attacker = game.addUnit("Infantry", civ, tile(2, 0))
        val bystander = game.addUnit("Infantry", enemy, tile(4, 0))
        Battle.attack(MapUnitCombatant(attacker), CityCombatant(target))
        assertEquals(50, bystander.health)

        target.destroyCity(overrideSafeties = true)
        assertEquals(50, bystander.health)
    }

    @Test
    fun `a destroyed city with a thermonuclear missile in it explodes and the missile is gone`() {
        declareWar() // our unit may then stand on enemy land
        val target = game.addCity(enemy, tile(3, 0), initialPopulation = 2)
        val stored = game.addUnit(missile, enemy, target.getCenterTile())
        val nearby = game.addUnit("Infantry", civ, tile(2, 0))
        assertEquals(missile, FusionDetonation.chargeOf(target)!!.sourceName)

        target.destroyCity(overrideSafeties = true)

        assertTrue(stored.isDestroyed)
        assertEquals(50, nearby.health)
        val text = "[${target.name}] was destroyed and its [$missile] exploded: [50] damage to every unit within [1] tiles"
        assertTrue(civ.notifications.any { it.text == text })
    }

    @Test
    fun `a city without explosives does not explode`() {
        declareWar()
        val target = game.addCity(enemy, tile(3, 0), initialPopulation = 2)
        val nearby = game.addUnit("Infantry", civ, tile(2, 0))
        assertNull(FusionDetonation.chargeOf(target))
        target.destroyCity(overrideSafeties = true)
        assertEquals(100, nearby.health)
    }

    @Test
    fun `the developer panel blows up a city without explosives with 50 damage within 1 tile, the city stays`() {
        declareWar()
        val target = game.addCity(enemy, tile(3, 0), initialPopulation = 2)
        val nearby = game.addUnit("Infantry", civ, tile(2, 0))
        val result = DevPanelActions(game.gameInfo, civ).detonateCity(target)
        assertEquals(50, result.damage)
        assertEquals(1, result.radius)
        assertEquals(1, result.unitsHit)
        assertEquals(50, nearby.health)
        assertTrue(enemy.cities.contains(target))
    }

    //endregion
    //region AI

    @Test
    fun `the AI follows the fusion chain only at war and with nuclear weapons, at most 2 missiles`() {
        fun step(hasReactor: Boolean = false, stock: Int = 0, reactorAnywhere: Boolean = false, missiles: Int = 0) =
            FusionAi.nextFusionStep(civ, hasReactor, stock, reactorAnywhere, false, missiles)

        assertNull("peace", step())
        declareWar()
        assertNull("no Manhattan Project", step())
        city.cityConstructions.addBuilding("Manhattan Project")
        assertEquals(FusionAi.Step.Reactor, step())
        assertNull("another city has the reactor", step(reactorAnywhere = true))
        assertEquals(FusionAi.Step.ChargeAssembly, step(hasReactor = true, reactorAnywhere = true))
        assertEquals(FusionAi.Step.Missile, step(hasReactor = true, stock = 1, reactorAnywhere = true))
        assertNull("limit reached", step(hasReactor = true, stock = 1, reactorAnywhere = true, missiles = 2))
        game.gameInfo.gameParameters.nuclearWeaponsEnabled = false
        assertNull("nuclear weapons disabled", step(hasReactor = true, stock = 1, reactorAnywhere = true))
    }

    //endregion
}
