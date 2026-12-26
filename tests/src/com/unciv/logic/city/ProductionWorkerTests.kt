package com.unciv.logic.city

import com.unciv.logic.battle.BattleUnitCapture
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.models.UnitActionType
import com.unciv.online.Gravediggers
import com.unciv.online.SpiritWorkers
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
 * Unciv Online, stage 4: "Work on production" - a Worker in the center of its own city gives it +10% Production while it stays there. Output is shown to check the log lines.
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

    @Test
    fun `buying a civilian next to the worker charges once and keeps the worker on production`() {
        val settler = game.ruleset.units.getValue("Settler")
        val stat = com.unciv.models.stats.Stat.Gold
        civ.addGold(5000)
        val price = settler.getStatBuyCost(city, stat)!!
        assertFalse(city.canPlaceNewUnit(settler))
        assertTrue(ProductionWorkers.startWorking(worker))
        assertTrue(city.canPlaceNewUnit(settler))
        val before = civ.gold
        assertTrue(city.cityConstructions.purchaseConstruction(settler, -1, false, stat))
        assertEquals(before - price, civ.gold)
        assertEquals(1, city.getCenterTile().neighbors.count { it.civilianUnit?.name == "Settler" })
        assertEquals(worker, ProductionWorkers.getWorker(city))
        for (tile in city.getCenterTile().neighbors)
            if (tile.civilianUnit == null) game.addUnit("Worker", civ, tile)
        assertFalse(city.canPlaceNewUnit(settler))
        assertFalse(city.cityConstructions.purchaseConstruction(settler, -1, false, stat))
        assertEquals(before - price, civ.gold)
    }

    @Test
    fun `each working swarm allows a missionary next door only with sufficient faith`() {
        val faith = com.unciv.models.stats.Stat.Faith
        val religion = game.addReligion(civ)
        religion.addBelief(game.createBelief(com.unciv.models.ruleset.BeliefType.Founder))
        city.religion.addPressure(religion.name, 1000)
        val missionary = game.ruleset.units.getValue("Missionary")
        worker.destroy()
        for (name in listOf("Small Swarm", "Medium Swarm", "Large Swarm")) {
            val swarm = game.addUnit(name, civ, city.getCenterTile())
            assertTrue(ProductionWorkers.startWorking(swarm))
            val cost = missionary.getStatBuyCost(city, faith)!!
            city.addStat(faith, cost - 1 - city.getStatReserve(faith))
            assertFalse(city.cityConstructions.purchaseConstruction(missionary, -1, false, faith))
            assertEquals(cost - 1, city.getStatReserve(faith))
            assertFalse(city.getCenterTile().neighbors.any { it.civilianUnit != null })
            city.addStat(faith, 1)
            assertTrue(city.cityConstructions.purchaseConstruction(missionary, -1, false, faith))
            assertEquals(0, city.getStatReserve(faith))
            assertEquals(swarm, ProductionWorkers.getWorker(city))
            val purchased = city.getCenterTile().neighbors.mapNotNull { it.civilianUnit }.single()
            assertEquals(missionary.name, purchased.name)
            val json = com.unciv.json.json()
            val loaded = json.fromJson(MapUnit::class.java, json.toJson(purchased))
            loaded.civ = civ
            loaded.currentTile = purchased.currentTile
            loaded.setTransients(game.ruleset)
            assertEquals(purchased.id, loaded.id)
            assertEquals(religion.name, loaded.religion)
            purchased.destroy()
            swarm.destroy()
        }
    }

    @Test
    fun `undead capture the same wounded worker and return it without duplicating it`() {
        val undead = game.addCiv(game.ruleset.nations.getValue("Undead"))
        val digger = undead.getEquivalentUnit("Worker")
        assertEquals("Gravedigger", digger.name)
        assertFalse(digger.uniques.contains("Uncapturable"))
        assertTrue(Gravediggers.canConvert("Worker", "Rome", "Undead"))
        assertTrue(Gravediggers.canConvert(digger.name, "Undead", "Rome"))
        assertFalse(Gravediggers.canConvert("Worker", "Rome", "Greece"))
        assertFalse(Gravediggers.canConvert("Small Swarm", "Mechanites", "Undead"))
        assertEquals(worker.baseUnit.cost, digger.cost)
        assertEquals(worker.baseUnit.movement, digger.movement)
        undead.getDiplomacyManagerOrMeet(civ).declareWar(DeclareWarReason(WarType.DirectWar))
        val raider = game.addUnit("Ghoul", undead, game.getTile(1, 0))
        val rescuer = game.addUnit("Warrior", civ, game.getTile(-1, 0))
        val id = worker.id
        worker.health = 43
        assertTrue(ProductionWorkers.startWorking(worker))
        for (attacker in listOf(raider, rescuer)) {
            BattleUnitCapture.captureCivilianUnit(MapUnitCombatant(attacker), MapUnitCombatant(worker), false)
            assertEquals(if (attacker == raider) "Gravedigger" else "Worker", worker.baseUnit.name)
            assertEquals(attacker.civ, worker.civ)
            assertEquals(43, worker.health)
            assertEquals(id, worker.id)
            assertEquals(0f, worker.currentMovement, 0f)
            assertFalse(worker.isDestroyed)
            assertNull(worker.action)
            assertEquals(1, listOf(civ, undead).sumOf { c -> c.units.getCivUnits().count { it === worker } })
        }
    }

    @Test
    fun `three sites follow their builder tick once and pause on loss`() {
        val undead = game.addCiv(game.ruleset.nations.getValue("Undead"))
        val town = game.addCity(undead, game.getTile(-4, 0))
        val ring = town.getCenterTile().neighbors.toList()
        val digger = game.addUnit("Gravedigger", undead, ring[0])
        val second = game.addUnit("Gravedigger", undead, ring[5])
        val farm = game.ruleset.tileImprovements.getValue("Farm")
        for (i in 0..3) {
            if (i != 0) {
                digger.removeFromTile()
                digger.putInTile(ring[i])
            }
            digger.currentMovement = 2f
            ring[i].startWorkingOnImprovement(farm, undead, digger)
            assertEquals(if (i == 3) 2f else 0f, digger.currentMovement, 0f)
        }
        assertFalse(ring[3].hasImprovementInProgress())
        assertEquals(3, Gravediggers.sites(digger).size)
        assertTrue(Gravediggers.sites(second).isEmpty())
        val turns = ring[0].turnsToImprovement
        repeat(2) { Gravediggers.endTurn(digger) }
        for (tile in ring.take(3)) assertEquals(turns - 1, tile.turnsToImprovement)
        ring[1].stopWorkingOnImprovement()
        assertTrue(Gravediggers.canStart(digger, ring[3]))
        ring[2].setOwningCity(foreignCity)
        assertFalse(Gravediggers.active(ring[2]))
        assertEquals(1, Gravediggers.sites(digger).size)
        digger.destroy()
        game.gameInfo.turns++
        Gravediggers.endTurn(digger)
        assertFalse(Gravediggers.active(ring[0]))
        assertEquals(turns - 1, ring[0].turnsToImprovement)
    }

    @Test
    fun `restoring a copied city preserves worker orders and original spirit tiles until an actual transfer`() {
        val undead = game.addCiv(game.ruleset.nations.getValue("Undead"))
        val town = game.addCity(undead, game.getTile(-4, 0))
        val tile = town.getCenterTile().neighbors.first { !town.isWorked(it) }
        val digger = game.addUnit("Gravedigger", undead, tile)
        assertTrue(ProductionWorkers.startWorking(digger, town))
        town.spiritSlots = 1
        town.spiritTiles.add(tile.position)

        val copy = tile.clone()
        val restored = town.clone().also { it.civ = undead.clone() }
        copy.setOwningCity(restored)
        assertEquals(town.id, copy.civilianUnit!!.productionCityId)
        assertTrue(ProductionWorkers.isWorkingOnProduction(copy.civilianUnit!!))
        assertTrue(tile.position in town.spiritTiles)
        assertTrue(tile.position in restored.spiritTiles)

        tile.setOwningCity(foreignCity)
        assertTrue(town.spiritTiles.isEmpty())
        assertNull(digger.action)
        assertNull(digger.productionCityId)
        assertTrue(tile.position in restored.spiritTiles)
        assertEquals(town.id, copy.civilianUnit!!.productionCityId)
    }

    @Test
    fun `seven diggers give seventy points and stop immediately`() {
        val undead = game.addCiv(game.ruleset.nations.getValue("Undead"))
        val town = game.addCity(undead, game.getTile(-4, 0))
        val center = town.getCenterTile()
        town.cityStats.update()
        val before = town.cityStats.currentCityStats.production
        val base = town.cityStats.baseStatTree.totalStats.production
        val workers = (listOf(center) + center.neighbors).mapIndexed { index, tile ->
            game.addUnit("Gravedigger", undead, tile).also {
                assertTrue(ProductionWorkers.startWorking(it, town))
                assertEquals(10f * (index + 1), productionBonus(town), 0.01f)
            }
        }
        assertEquals(before + base * 0.7f, town.cityStats.currentCityStats.production, 0.01f)
        assertFalse(town.canPlaceNewUnit(workers.first().baseUnit))
        assertEquals(town.id, workers.last().clone().productionCityId)
        workers.first().action = null
        assertEquals(60f, productionBonus(town), 0.01f)
        workers.last().destroy()
        assertEquals(50f, productionBonus(town), 0.01f)
        workers[1].action = UnitActionType.Sleep.value
        assertEquals(40f, productionBonus(town), 0.01f)
    }

    @Test
    fun `spirits add yield without population, can move and cannot double work`() {
        val undead = game.addCiv(game.ruleset.nations.getValue("Undead"))
        val town = game.addCity(undead, game.getTile(-4, 0))
        val center = town.getCenterTile()
        val digger = game.addUnit("Gravedigger", undead, center)
        assertNull(SpiritWorkers.cityFor(digger))
        undead.tech.addTechnology("Theology", showNotification = false)
        assertEquals(town, SpiritWorkers.cityFor(digger))
        val tiles = town.getWorkableTiles().filter { SpiritWorkers.available(town, it) }.toList()
        assertTrue(ProductionWorkers.startWorking(digger))
        val free = town.population.getFreePopulation()
        assertFalse(SpiritWorkers.assign(town, center, digger.id))
        assertEquals(digger, center.civilianUnit)
        assertTrue(SpiritWorkers.assign(town, tiles[0], digger.id))
        assertNull(center.civilianUnit)
        assertNull(ProductionWorkers.getStatPercentBonus(town))
        assertEquals(free, town.population.getFreePopulation())
        assertFalse(town.workTile(tiles[0]))
        assertFalse(town.stopWorkingTile(tiles[0]))
        assertTrue(tiles[0].providesYield())
        val copy = town.clone()
        assertEquals(town.spiritTiles, copy.spiritTiles)
        assertTrue(SpiritWorkers.assign(town, tiles[1], from = tiles[0]))
        assertFalse(tiles[0].providesYield())
        assertEquals(setOf(tiles[0].position), copy.spiritTiles)
        town.reassignAllPopulation()
        assertTrue(town.spiritTiles.intersect(town.workedTiles).isEmpty())
        assertEquals(1, town.spiritTiles.size)
        val next = game.addUnit("Gravedigger", undead, center)
        assertFalse(SpiritWorkers.assign(town, tiles[1], next.id))
        assertEquals(next, center.civilianUnit)
        SpiritWorkers.clear(town)
        assertEquals(0, town.spiritSlots)
        assertTrue(town.spiritTiles.isEmpty())
    }

    private fun workAction(u: MapUnit = worker) = ProductionWorkers.getWorkOnProductionAction(u, u.getTile())

    private fun productionBonus(c: City = city): Float =
        c.cityStats.statPercentBonusTree.children[ProductionWorkers.BONUS_SOURCE]?.totalStats?.production ?: 0f

    @Test
    fun `the worker adds ten percent production`() {
        assertEquals(10f, ProductionWorkers.getBonusPercent(worker))
        assertTrue(worker.baseUnit.uniques.contains("Can work on the production of a city for [+10]% Production"))
    }

    @Test
    fun `working on production adds ten percentage points without changing base production`() {
        city.cityStats.update()
        val productionBefore = city.cityStats.currentCityStats.production
        val percentBefore = city.cityStats.statPercentBonusTree.totalStats.production
        val action = workAction()
        assertNotNull(action!!.action)
        assertEquals("Work on production (+10%)", action.title)
        action.action!!.invoke()

        assertTrue(ProductionWorkers.isWorkingOnProduction(worker))
        assertEquals(UnitActionType.WorkOnProduction.value, worker.action)
        assertEquals(10f, productionBonus())
        assertFalse(city.cityStats.baseStatTree.children.containsKey(ProductionWorkers.BONUS_SOURCE))
        assertEquals(percentBefore + 10f, city.cityStats.statPercentBonusTree.totalStats.production, 0.01f)
        assertEquals(productionBefore + city.cityStats.baseStatTree.totalStats.production * 0.1f,
            city.cityStats.currentCityStats.production, 0.01f)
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
        assertEquals(10f, productionBonus(foreignCity))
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
