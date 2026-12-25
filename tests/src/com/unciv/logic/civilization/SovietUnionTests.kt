package com.unciv.logic.civilization

import com.unciv.logic.battle.BattleDamage
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.map.HexCoord
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.stats.Stat
import com.unciv.models.translations.tr
import com.unciv.online.RailwayGuns
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import com.unciv.ui.objectdescriptions.BuildingDescriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Unciv Online: the Soviet Union nation (stage 3) - ability "Five-Year Plan", unique units, shells for the AI */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class SovietUnionTests {
    private val game = TestGame()
    private lateinit var soviets: Civilization
    private lateinit var other: Civilization

    @Before
    fun setUp() {
        game.makeHexagonalMap(7)
        game.setSpeed("Standard")
        soviets = game.addCiv(game.ruleset.nations["Soviet Union"]!!, isPlayer = true)
        other = game.addCiv(isPlayer = true)
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
    }

    @Test
    fun `the nation is complete and valid`() {
        val nation = game.ruleset.nations["Soviet Union"]!!
        assertEquals("Stalin", nation.leaderName)
        assertEquals("Five-Year Plan", nation.uniqueName)
        assertEquals(24, nation.cities.size)
        assertEquals(listOf(160, 20, 20), nation.outerColor)
        assertEquals(listOf(240, 200, 60), nation.innerColor)
        assertNotNull(game.ruleset.personalities[nation.personality])
        assertTrue(nation.isMajorCiv)
        for (name in listOf("Red Army Soldier", "Super-Heavy Tank"))
            assertEquals(name, "Soviet Union", game.ruleset.units[name]!!.uniqueTo)
    }

    @Test
    fun `Kolkhoz keeps half food for odd populations and population unhappiness is halved`() {
        val capital = game.addCity(soviets, game.getTile(0, 0), initialPopulation = 3)
        val town = game.addCity(soviets, game.getTile(5, 0), initialPopulation = 4)
        val baseline = game.addCity(other, game.getTile(0, 5), initialPopulation = 4)
        val kolkhoz = soviets.getEquivalentBuilding("Granary")
        assertEquals("Kolkhoz", kolkhoz.name)
        assertEquals("Granary", other.getEquivalentBuilding("Granary").name)
        assertEquals(2.5f, kolkhoz.getStats(capital).food)
        assertEquals(3f, kolkhoz.getStats(town).food)
        assertEquals(2.5f.tr() + Stat.Food.character,
            BuildingDescriptions.formatCityYields(kolkhoz.getStats(capital), iconsOnly = true))
        assertTrue(kolkhoz.getDescription(capital, true).contains("+" + 2.5f.tr()))
        assertEquals(3.tr() + Stat.Food.character,
            BuildingDescriptions.formatCityYields(kolkhoz.getStats(town), iconsOnly = true))
        town.cityStats.update()
        baseline.cityStats.update()
        assertEquals(baseline.cityStats.happinessList.getValue("Population") / 2f,
            town.cityStats.happinessList.getValue("Population"), 0.01f)
    }

    @Test
    fun `the Palace requires every statue and gives each of them happiness`() {
        val capital = game.addCity(soviets, game.getTile(0, 0))
        val town = game.addCity(soviets, game.getTile(5, 0))
        soviets.tech.addTechnology("Philosophy", showNotification = false)
        val palace = game.ruleset.buildings.getValue("Palace of Soviets")
        val statue = game.ruleset.buildings.getValue("Statue of Lenin")
        capital.cityConstructions.addBuilding(statue)
        assertFalse(palace.isBuildable(capital.cityConstructions))
        town.cityConstructions.addBuilding(statue)
        assertTrue(palace.isBuildable(capital.cityConstructions))
        capital.cityConstructions.addBuilding(palace)
        assertFalse(palace.isBuildable(town.cityConstructions))
        assertEquals(4f, palace.getStats(capital).culture)
        assertEquals(5f, palace.getStats(capital).happiness)
        assertEquals(1f, statue.getStats(town).happiness)
        assertEquals(1f, statue.getStats(capital).happiness)
    }

    @Test
    fun `B-4 upgrades into the existing national launcher`() {
        val gun = game.addUnit("B-4", soviets, game.getTile(0, 0))
        assertEquals(4, gun.baseUnit.range)
        val upgrade = gun.upgrade.getUpgrades().single()
        assertEquals("Katyusha", upgrade.upgradedUnit.name)
        gun.upgrade.performUpgrade(upgrade, isFree = true)
        assertEquals("Katyusha", soviets.units.getUnitById(gun.id)!!.name)
    }

    @Test
    fun `workers are a third cheaper`() {
        val worker = game.ruleset.units["Worker"]!!
        assertEquals(70, worker.getProductionCost(other, null))
        // 70 * 0.67 = 46.9, the game drops the fraction
        assertEquals(46, worker.getProductionCost(soviets, null))
        // Other units keep their cost
        val warrior = game.ruleset.units["Warrior"]!!
        assertEquals(warrior.getProductionCost(other, null), warrior.getProductionCost(soviets, null))
    }

    @Test
    fun `cities get 10 percent production`() {
        val city = game.addCity(soviets, game.getTile(HexCoord.Zero))
        val otherCity = game.addCity(other, game.getTile(4, 0))
        city.cityStats.update()
        otherCity.cityStats.update()
        val bonus = city.cityStats.statPercentBonusTree.totalStats.production
        val otherBonus = otherCity.cityStats.statPercentBonusTree.totalStats.production
        assertEquals(10f, bonus - otherBonus, 0.01f)
    }

    @Test
    fun `capital gets 2 culture until the medieval era`() {
        val city = game.addCity(soviets, game.getTile(HexCoord.Zero))
        val otherCity = game.addCity(other, game.getTile(4, 0))
        city.cityStats.update()
        otherCity.cityStats.update()
        assertEquals(2f, city.cityStats.currentCityStats.culture - otherCity.cityStats.currentCityStats.culture, 0.01f)

        val medievalTech = game.ruleset.technologies.values.first { it.era() == "Medieval era" }
        soviets.tech.addTechnology(medievalTech.name)
        assertEquals("Medieval era", soviets.getEra().name)
        city.cityStats.update()
        assertEquals(0f, city.cityStats.currentCityStats.culture - otherCity.cityStats.currentCityStats.culture, 0.01f)
    }

    @Test
    fun `each city raises the policy cost a third less`() {
        for (x in listOf(0, 3, -3)) {
            game.addCity(soviets, game.getTile(x, 3))
            game.addCity(other, game.getTile(x, -3))
        }
        val baseCost = soviets.policies.getPolicyCultureCost(0) // with 3 cities
        val otherCost = other.policies.getPolicyCultureCost(0)
        assertTrue("Soviet cost $baseCost should be below $otherCost", baseCost < otherCost)
    }

    @Test
    fun `unique units replace infantry and tank`() {
        assertEquals("Red Army Soldier", soviets.getEquivalentUnit("Infantry").name)
        assertEquals("Super-Heavy Tank", soviets.getEquivalentUnit("Tank").name)
        assertEquals("Infantry", other.getEquivalentUnit("Infantry").name)
        assertEquals("Tank", other.getEquivalentUnit("Tank").name)

        val soldier = game.ruleset.units["Red Army Soldier"]!!
        assertEquals(60, soldier.strength)
        assertEquals(300, soldier.cost)
        val tank = game.ruleset.units["Super-Heavy Tank"]!!
        assertEquals(90, tank.strength)
        assertEquals(3, tank.movement)
        assertTrue(tank.hasUnique(UniqueType.CannotCaptureCities))
    }

    @Test
    fun `the super-heavy tank is strong against melee units and weak against aircraft`() {
        val tankTile = game.getTile(0, 0)
        val tank = game.addUnit("Super-Heavy Tank", soviets, tankTile)
        val warrior = game.addUnit("Warrior", other, game.getTile(1, 0))
        val vsMelee = BattleDamage.getAttackModifiers(MapUnitCombatant(tank), MapUnitCombatant(warrior), tankTile)
        // +50% vs melee (the missing Oil gives its own -25%)
        assertTrue("Attack modifiers vs melee: $vsMelee", vsMelee.values.contains(50))

        game.addCity(other, game.getTile(-3, 0)) // aircraft need a base
        val bomber = game.addUnit("Bomber", other, game.getTile(-3, 0))
        val vsAir = BattleDamage.getDefenceModifiers(MapUnitCombatant(bomber), MapUnitCombatant(tank), bomber.getTile())
        assertTrue("Defence modifiers vs air: $vsAir", vsAir.values.contains(-50))
    }

    @Test
    fun `all nations can build the railway guns and both civilian shells after their technologies`() {
        val equipment = listOf("Railway Battery", "TM Railway Gun", "High-Explosive Shell", "Cluster Shell")
        for (name in equipment) assertNull(name, game.ruleset.units.getValue(name).uniqueTo)
        for ((index, civ) in listOf(soviets, other).withIndex()) {
            val city = game.addCity(civ, game.getTile(index * 5, 0))
            for (name in equipment)
                assertFalse(name, game.ruleset.units.getValue(name).isBuildable(city.cityConstructions))
            civ.tech.addTechnology("Dynamite", showNotification = false)
            civ.tech.addTechnology("Railroads", showNotification = false)
            for (name in equipment)
                assertTrue(name, game.ruleset.units.getValue(name).isBuildable(city.cityConstructions))
        }
        assertEquals(5, game.ruleset.units.getValue("Railway Battery").range)
        assertEquals(7, game.ruleset.units.getValue("TM Railway Gun").range)
        assertEquals(setOf("High-Explosive Shell", "Cluster Shell"), RailwayGuns.getShellUnitNames(game.ruleset))
        assertTrue(RailwayGuns.firesShells(game.ruleset.units["TM Railway Gun"]!!))
        assertFalse(RailwayGuns.firesShells(game.ruleset.units["Railway Battery"]!!))
        for ((name, cost) in listOf("High-Explosive Shell" to 60, "Cluster Shell" to 75)) {
            val shell = game.ruleset.units[name]!!
            assertTrue(name, shell.isCivilian())
            assertEquals(name, cost, shell.cost)
            assertEquals(name, "Dynamite", shell.requiredTech)
            assertTrue(name, shell.hasUnique(UniqueType.Uncapturable))
        }
        // No shell resources or shell batches any more (changed 2026-11-28)
        assertFalse(game.ruleset.tileResources.containsKey("High-Explosive Shell"))
        assertFalse(game.ruleset.buildings.keys.any { "Shell" in it })
    }

    @Test
    fun `the statue of lenin replaces the monument with one more production`() {
        assertEquals("Statue of Lenin", soviets.getEquivalentBuilding("Monument").name)
        assertEquals("Monument", other.getEquivalentBuilding("Monument").name)
        val statue = game.ruleset.buildings["Statue of Lenin"]!!
        val monument = game.ruleset.buildings["Monument"]!!
        assertEquals(monument.culture, statue.culture, 0.01f)
        assertEquals(monument.production + 1, statue.production, 0.01f)
        assertEquals(monument.cost, statue.cost)
        assertEquals(monument.maintenance, statue.maintenance)

        val city = game.addCity(soviets, game.getTile(HexCoord.Zero))
        city.cityStats.update()
        val productionBefore = city.cityStats.baseStatTree.totalStats.production
        city.cityConstructions.addBuilding(statue)
        city.cityStats.update()
        assertEquals(1f, city.cityStats.baseStatTree.totalStats.production - productionBefore, 0.01f)
    }
}
