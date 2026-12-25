package com.unciv.logic.civilization

import com.unciv.json.json
import com.unciv.logic.battle.BattleDamage
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.city.City
import com.unciv.logic.civilization.managers.TurnManager
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.UpgradeAvailability
import com.unciv.models.Counter
import com.unciv.models.ruleset.PerpetualConstruction
import com.unciv.models.ruleset.RejectionReasonType
import com.unciv.models.stats.Stat
import com.unciv.models.stats.Stats
import com.unciv.online.ResourceReserve
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.view.GameView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online, pack 7: units take their strategic resources from a reserve ([ResourceReserve]) - income every turn up to
 * the limit, one payment of 3x the old need when the construction begins or the unit is bought, the difference on upgrades,
 * nothing held afterwards; buildings and the stockpiled resources of the fusion charge as before.
 */
@RunWith(BaseTestRunner::class)
class ResourceReserveTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var city: City

    @Before
    fun setUp() {
        game.makeHexagonalMap(5)
        civ = game.addCiv(isPlayer = true)
        city = game.addCity(civ, game.getTile(HexCoord.Zero), initialPopulation = 3)
        for (tech in listOf("Bronze Working", "Iron Working", "Animal Husbandry", "Horseback Riding"))
            civ.tech.addTechnology(tech)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
    }

    private fun supply(resource: String, amount: Int) {
        civ.developerResourceSupply[resource] = amount
        civ.cache.updateCivResources()
    }

    private fun perTurn(resource: String) = civ.getCivResourceSupply().firstOrNull { it.resource.name == resource }?.amount ?: 0

    private fun reserveRejections(unitName: String) = game.ruleset.units[unitName]!!
        .getRejectionReasons(city.cityConstructions)
        .filter { it.type == RejectionReasonType.ConsumesResources }.toList()

    //region Rules

    private val projects get() = PerpetualConstruction.perpetualConstructionsMap.values
        .filterIsInstance<PerpetualConstruction.ResourceProject>().associateBy { it.resource }

    @Test
    fun `only revealed strategic resources can be produced starting at five residents`() {
        val orders = city.cityConstructions
        val iron = projects.getValue("Iron")
        val oil = projects.getValue("Oil")
        city.population.setPopulation(4)
        assertFalse(orders.canAddToQueue(iron))
        city.population.setPopulation(5)
        assertTrue(orders.canAddToQueue(iron))
        assertFalse(orders.canAddToQueue(oil))
        civ.tech.techsResearched.add("Biology")
        assertTrue(orders.canAddToQueue(oil))
        orders.addToQueue(iron)
        city.population.setPopulation(4)
        orders.endTurn(Stats(production = 30f))
        assertFalse(iron.name in orders.constructionQueue)
        assertEquals(0, civ.resourceReserve["Iron"])
    }

    @Test
    fun `resource projects have fixed costs and carry over fractional progress per resource`() {
        val costs = mapOf("Horses" to 20, "Iron" to 30, "Coal" to 40, "Oil" to 50, "Aluminum" to 60, "Uranium" to 80)
        assertEquals(costs, projects.mapValues { it.value.cost })
        val orders = city.cityConstructions
        city.population.setPopulation(5)
        for ((resource, cost) in costs) {
            val project = projects.getValue(resource)
            civ.tech.techsResearched.add(game.ruleset.tileResources.getValue(resource).revealedBy!!)
            orders.addToQueue(project)
            orders.endTurn(Stats(production = (cost - 1).toFloat()))
            assertEquals(0, civ.resourceReserve[resource])
            assertEquals(cost - 1, orders.clone().getWorkDone(project.name))
            orders.endTurn(Stats(production = (cost + 4).toFloat()))
            assertEquals(2, civ.resourceReserve[resource])
            assertEquals(3, orders.getWorkDone(project.name))
        }
        orders.addToQueue(projects.getValue("Iron"))
        orders.endTurn(Stats(production = 27f))
        assertEquals(3, civ.resourceReserve["Iron"])
        assertEquals(3, orders.getWorkDone(projects.getValue("Horses").name))
    }

    @Test
    fun `reaching capacity stops each city once including a city waiting on the same stockpile`() {
        val iron = projects.getValue("Iron")
        city.population.setPopulation(5)
        val other = game.addCity(civ, game.getTile(4, 0), initialPopulation = 5)
        civ.resourceReserve["Iron"] = 29
        val orders = listOf(city.cityConstructions, other.cityConstructions)
        for (queue in orders) queue.addToQueue(iron)
        for (queue in orders) {
            queue.endTurn(Stats(production = 95f))
            queue.constructIfEnough()
            assertFalse(iron.name in queue.constructionQueue)
            assertFalse(queue.canAddToQueue(iron))
        }
        assertEquals(30, civ.resourceReserve["Iron"])
        assertEquals(2, civ.notifications.count { "stopped producing [Iron]" in it.text })
        ResourceReserve.add(civ, "Iron", -1)
        assertTrue(city.cityConstructions.canAddToQueue(iron))
    }

    @Test
    fun `strategic resources go to the reserve, others do not`() {
        val resources = game.ruleset.tileResources
        for (name in listOf("Horses", "Iron", "Coal", "Oil", "Aluminum", "Uranium"))
            assertTrue(name, ResourceReserve.isReserveResource(resources[name]!!))
        for (name in listOf("Fusion Charge", "Hookahs", "Wheat", "Silk"))
            assertFalse(name, ResourceReserve.isReserveResource(resources[name]!!))
    }

    @Test
    fun `a unit costs three times its old need`() {
        val units = game.ruleset.units
        assertEquals(Counter(mapOf("Iron" to 3)), ResourceReserve.getUnitCost(units["Swordsman"]!!, civ.state))
        assertEquals(Counter(mapOf("Oil" to 3)), ResourceReserve.getUnitCost(units["Tank"]!!, civ.state))
        // "Consumes [2] [Uranium]"
        assertEquals(Counter(mapOf("Uranium" to 6)), ResourceReserve.getUnitCost(units["Nuclear Missile"]!!, civ.state))
        assertTrue(ResourceReserve.getUnitCost(units["Warrior"]!!, civ.state).isEmpty())
    }

    @Test
    fun `the thermonuclear missile still costs only its fusion charge`() {
        val missile = game.ruleset.units["Thermonuclear Missile"]!!
        assertTrue(ResourceReserve.getUnitCost(missile, civ.state).isEmpty())
        assertEquals(1, missile.getStockpiledResourceRequirements(civ.state)["Fusion Charge"])
    }

    //endregion
    //region Holding and income

    @Test
    fun `units hold no strategic resources`() {
        supply("Iron", 4)
        game.addUnit("Swordsman", civ, game.getTile(HexCoord(1, 0)))
        game.addUnit("Swordsman", civ, game.getTile(HexCoord(2, 0)))
        civ.cache.updateCivResources()

        assertEquals(4, perTurn("Iron"))
        assertTrue(civ.detailedCivResources.none { it.origin == "Units" })
    }

    @Test
    fun `no missing resource malus even with a deficit`() {
        supply("Iron", -2) // e.g. traded away more than there is
        val swordsman = game.addUnit("Swordsman", civ, game.getTile(HexCoord(1, 0)))
        val enemy = game.addCiv()
        val warrior = game.addUnit("Warrior", enemy, game.getTile(HexCoord(2, 0)))

        val modifiers = BattleDamage.getAttackModifiers(MapUnitCombatant(swordsman), MapUnitCombatant(warrior), swordsman.getTile())
        assertFalse(modifiers.containsKey("Missing resource"))
    }

    @Test
    fun `the surplus goes into the reserve every turn`() {
        supply("Iron", 4)
        ResourceReserve.startTurn(civ)
        assertEquals(4, civ.resourceReserve["Iron"])
        ResourceReserve.startTurn(civ)
        assertEquals(8, civ.resourceReserve["Iron"])
    }

    @Test
    fun `the reserve stops at its limit`() {
        supply("Oil", 7)
        repeat(4) { ResourceReserve.startTurn(civ) }
        assertEquals(28, civ.resourceReserve["Oil"])
        ResourceReserve.startTurn(civ) // 2 of 7 fit, 5 are lost
        assertEquals(ResourceReserve.CAP, civ.resourceReserve["Oil"])
        ResourceReserve.startTurn(civ)
        assertEquals(ResourceReserve.CAP, civ.resourceReserve["Oil"])
    }

    @Test
    fun `buildings eat first and a deficit does not touch the reserve`() {
        city.cityConstructions.addBuilding("Factory") // consumes 1 Coal
        supply("Coal", 3)
        assertEquals(2, perTurn("Coal"))
        ResourceReserve.startTurn(civ)
        assertEquals(2, civ.resourceReserve["Coal"])

        supply("Coal", 0) // the factory now lacks coal
        assertEquals(-1, perTurn("Coal"))
        ResourceReserve.startTurn(civ)
        assertEquals(2, civ.resourceReserve["Coal"])
    }

    @Test
    fun `the real start of turn adds the income`() {
        supply("Horses", 2)
        TurnManager(civ).startTurn()
        assertEquals(2, civ.resourceReserve["Horses"])
    }

    @Test
    fun `barbarians neither gain nor need a reserve`() {
        val barbarians = game.addBarbarianCiv()
        assertFalse(ResourceReserve.appliesTo(barbarians))
        assertTrue(ResourceReserve.getShortfall(barbarians, Counter(mapOf("Iron" to 3))).isEmpty())
    }

    //endregion
    //region Construction and purchase

    @Test
    fun `a unit cannot be built without enough in the reserve`() {
        civ.resourceReserve["Iron"] = 2
        val reasons = reserveRejections("Swordsman")
        assertEquals(1, reasons.size)
        assertEquals("Need [1] more [Iron] in the stockpile", reasons.single().errorMessage)

        civ.resourceReserve["Iron"] = 3
        assertTrue(reserveRejections("Swordsman").isEmpty())
    }

    @Test
    fun `a per-turn supply alone does not build a unit`() {
        supply("Iron", 6)
        assertEquals(1, reserveRejections("Swordsman").size)
    }

    @Test
    fun `the construction pays once when it begins`() {
        civ.resourceReserve["Iron"] = 5
        city.cityConstructions.setCurrentConstruction("Swordsman")
        city.cityConstructions.endTurn(Stats(production = 10f))
        assertEquals(2, civ.resourceReserve["Iron"])
        assertTrue(city.cityConstructions.getWorkDone("Swordsman") > 0)

        city.cityConstructions.endTurn(Stats(production = 10f))
        assertEquals(2, civ.resourceReserve["Iron"])
        // a started (paid) unit needs no reserve any more
        assertTrue(reserveRejections("Swordsman").isEmpty())
    }

    @Test
    fun `a queued unit the reserve cannot pay for is removed and reported`() {
        civ.resourceReserve["Iron"] = 3
        city.cityConstructions.setCurrentConstruction("Swordsman")
        city.cityConstructions.addToQueue("Monument")
        civ.resourceReserve["Iron"] = 2 // spent elsewhere before the construction began
        city.cityConstructions.endTurn(Stats(production = 10f))

        assertFalse("Swordsman" in city.cityConstructions.constructionQueue)
        assertEquals(2, civ.resourceReserve["Iron"])
        assertTrue(civ.notifications.any { it.text.startsWith("Not enough [") && "[Swordsman]" in it.text })
    }

    @Test
    fun `a purchase pays the full cost even when the unit is started`() {
        civ.addGold(5000)
        civ.resourceReserve["Iron"] = 6
        city.cityConstructions.setCurrentConstruction("Swordsman")
        city.cityConstructions.endTurn(Stats(production = 10f)) // started, paid 3
        assertEquals(3, civ.resourceReserve["Iron"])

        val swordsman = game.ruleset.units["Swordsman"]!!
        val cost = swordsman.getStatBuyCost(city, Stat.Gold)!!
        assertTrue(city.cityConstructions.isConstructionPurchaseAllowed(swordsman, Stat.Gold, cost))
        assertTrue(city.cityConstructions.purchaseConstruction(swordsman, -1, false, Stat.Gold))
        assertEquals(0, civ.resourceReserve["Iron"])
        assertFalse(city.cityConstructions.isConstructionPurchaseAllowed(swordsman, Stat.Gold, cost))
    }

    @Test
    fun `units appearing without construction cost nothing`() {
        civ.resourceReserve["Iron"] = 3
        civ.units.addUnit("Swordsman", city)
        assertEquals(3, civ.resourceReserve["Iron"])
    }

    //endregion
    //region Upgrades

    @Test
    fun `an upgrade pays the difference`() {
        val warrior = game.addUnit("Warrior", civ, city.getCenterTile())
        val swordsman = game.ruleset.units["Swordsman"]!!
        assertEquals(Counter(mapOf("Iron" to 3)), ResourceReserve.getUpgradeCost(warrior, swordsman))

        val oldSwordsman = game.addUnit("Swordsman", civ, game.getTile(HexCoord(1, 0)))
        assertTrue(ResourceReserve.getUpgradeCost(oldSwordsman, game.ruleset.units["Longswordsman"]!!).isEmpty())

        val tank = game.addUnit("Tank", civ, game.getTile(HexCoord(2, 0)))
        assertEquals(Counter(mapOf("Aluminum" to 3)), ResourceReserve.getUpgradeCost(tank, game.ruleset.units["Modern Armor"]!!))
    }

    @Test
    fun `upgrade all uses stored iron even when the per turn supply differs`() {
        val view = GameView(game.gameInfo, civ).civView
        val cost = Counter(mapOf("Iron" to 6))
        civ.resourceReserve["Iron"] = 6
        assertEquals(0, perTurn("Iron"))
        assertTrue(view.getUpgradeResourceShortfall(cost).isEmpty())

        supply("Iron", 9)
        civ.resourceReserve["Iron"] = 5
        assertEquals(Counter(mapOf("Iron" to 1)), view.getUpgradeResourceShortfall(cost))
        assertEquals(5, civ.resourceReserve["Iron"])
        supply("Hookahs", 1)
        cost.add("Hookahs", 3)
        assertEquals(Counter(mapOf("Iron" to 1, "Hookahs" to 2)), view.getUpgradeResourceShortfall(cost))
    }

    @Test
    fun `an upgrade needs and takes the difference from the reserve`() {
        civ.addGold(1000)
        val warrior = game.addUnit("Warrior", civ, city.getCenterTile())
        civ.resourceReserve["Iron"] = 2
        val lacking = warrior.upgrade.getUpgrades().single { it.upgradedUnit.name == "Swordsman" }
        assertEquals(UpgradeAvailability.AvailableExceptResources, lacking.availability)

        civ.resourceReserve["Iron"] = 4
        val upgrade = warrior.upgrade.getUpgrades().single { it.upgradedUnit.name == "Swordsman" }
        assertEquals(UpgradeAvailability.Available, upgrade.availability)
        warrior.upgrade.performUpgrade(upgrade, isFree = false)

        assertEquals(1, civ.resourceReserve["Iron"])
        assertTrue(civ.units.getCivUnits().any { it.name == "Swordsman" })
    }

    @Test
    fun `a free upgrade takes nothing`() {
        val warrior = game.addUnit("Warrior", civ, city.getCenterTile())
        val upgrade = warrior.upgrade.getUpgrades().single { it.upgradedUnit.name == "Swordsman" }
        warrior.upgrade.performUpgrade(upgrade, isFree = true)
        assertEquals(0, civ.resourceReserve["Iron"])
        assertTrue(civ.units.getCivUnits().any { it.name == "Swordsman" })
    }

    //endregion
    //region AI

    @Test
    fun `the AI builds only what the reserve pays for, counting other cities`() {
        val swordsman = game.ruleset.units["Swordsman"]!!
        civ.resourceReserve["Iron"] = 2
        assertFalse(ResourceReserve.aiCanAfford(civ, swordsman, city))
        civ.resourceReserve["Iron"] = 3
        assertTrue(ResourceReserve.aiCanAfford(civ, swordsman, city))

        // another city begins a swordsman next: not paid yet, so the reserve is spoken for
        val otherCity = game.addCity(civ, game.getTile(HexCoord(4, 0)))
        otherCity.cityConstructions.setCurrentConstruction("Swordsman")
        assertFalse(ResourceReserve.aiCanAfford(civ, swordsman, city))
        civ.resourceReserve["Iron"] = 6
        assertTrue(ResourceReserve.aiCanAfford(civ, swordsman, city))
    }

    //endregion
    //region Saves

    @Test
    fun `the reserve survives the save format and cloning`() {
        civ.resourceReserve["Oil"] = 12
        val loaded = json().fromJson(Counter::class.java, json().toJson(civ.resourceReserve))
        assertEquals(12, loaded["Oil"])
        assertEquals(12, civ.clone().resourceReserve["Oil"])
    }

    @Test
    fun `an old save without a reserve loads with an empty one`() {
        val loaded = json().fromJson(Civilization::class.java, "{\"civName\":\"Old\"}")
        assertTrue(loaded.resourceReserve.isEmpty())
    }

    //endregion
}
