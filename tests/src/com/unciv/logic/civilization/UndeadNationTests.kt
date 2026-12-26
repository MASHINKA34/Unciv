package com.unciv.logic.civilization

import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.city.CityStats
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.models.stats.Stat
import com.unciv.online.Blight
import com.unciv.online.HealingBlocks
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

/** Unciv Online, stage 9: the Undead nation - Blight, science from kills, hidden wonder bonuses, the Ziggurat */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class UndeadNationTests {
    private val game = TestGame()
    private lateinit var undead: Civilization
    private lateinit var other: Civilization

    @Before
    fun setUp() {
        game.makeHexagonalMap(8)
        game.setSpeed("Standard")
        undead = game.addCiv(game.ruleset.nations["Undead"]!!, isPlayer = true)
        other = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
    }

    private fun declareWar() = undead.getDiplomacyManagerOrMeet(other).declareWar(DeclareWarReason(WarType.DirectWar))

    @Test
    fun `the nation is complete and valid`() {
        val nation = game.ruleset.nations["Undead"]!!
        assertEquals("Morven", nation.leaderName)
        assertEquals("Blight", nation.uniqueName)
        assertTrue(nation.uniqueText.isNotEmpty())
        assertEquals(12, nation.cities.size)
        assertEquals(listOf(20, 24, 38), nation.outerColor)
        assertEquals(listOf(140, 205, 255), nation.innerColor)
        assertNotNull(game.ruleset.personalities[nation.personality])
        assertTrue(nation.isMajorCiv)
        assertEquals("Undead", game.ruleset.buildings["Ziggurat"]!!.uniqueTo)
    }

    // region Ziggurat

    @Test
    fun `the ziggurat replaces the walls and adds stats and unit supply`() {
        assertEquals("Ziggurat", undead.getEquivalentBuilding("Walls").name)
        assertEquals("Walls", other.getEquivalentBuilding("Walls").name)
        val ziggurat = game.ruleset.buildings["Ziggurat"]!!
        assertEquals(110, ziggurat.cost)
        assertEquals(1, ziggurat.maintenance)
        assertEquals(5f, ziggurat.cityStrength.toFloat(), 0f)
        assertEquals(50, ziggurat.cityHealth)
        assertEquals("Masonry", ziggurat.requiredTech)
        assertEquals(1f, ziggurat.food, 0f)
        assertEquals(1f, ziggurat.culture, 0f)
        assertEquals(1f, ziggurat.happiness, 0f)

        val city = game.addCity(undead, game.getTile(HexCoord.Zero))
        val supplyBefore = undead.stats.getUnitSupply()
        val healthBefore = city.cityConstructions.getBuiltBuildings().sumOf { it.cityHealth }
        city.cityConstructions.addBuilding("Ziggurat")
        assertEquals(supplyBefore + 1, undead.stats.getUnitSupply())
        assertEquals(healthBefore + 50, city.cityConstructions.getBuiltBuildings().sumOf { it.cityHealth })
        // The castle needs walls - the ziggurat counts
        assertTrue(city.cityConstructions.containsBuildingOrEquivalent("Walls"))
    }

    // endregion
    // region Blight

    @Test
    fun `own units heal 10 more in own land within 2 tiles of own cities`() {
        val city = game.addCity(undead, game.getTile(HexCoord.Zero))
        val far = game.getTile(3, 0)
        city.expansion.takeOwnership(game.getTile(2, 0))
        city.expansion.takeOwnership(far)
        val near = game.addUnit("Warrior", undead, game.getTile(2, 0))
        val away = game.addUnit("Warrior", undead, far)
        assertEquals(10, Blight.getOwnHealBonus(near, near.getTile()))
        assertEquals(0, Blight.getOwnHealBonus(away, far))
        near.health = 50
        away.health = 50
        UnitTurnManager(near).endTurn()
        UnitTurnManager(away).endTurn()
        assertEquals("own land 20 + Blight 10", 80, near.health)
        assertEquals("own land beyond the Blight", 70, away.health)
    }

    @Test
    fun `enemy units at war heal half as much in the blight`() {
        game.addCity(undead, game.getTile(HexCoord.Zero))
        declareWar()
        val enemy = game.addUnit("Warrior", other, game.getTile(1, 0))
        enemy.health = 50
        assertEquals(undead, Blight.getHostileBlight(enemy))
        assertEquals(0.5f, HealingBlocks.healingFactor(enemy), 0f)
        UnitTurnManager(enemy).endTurn()
        assertEquals("foreign land 10, halved by the Blight", 55, enemy.health)
        // Outside the Blight (no undead land) the same unit heals normally
        val outside = game.addUnit("Warrior", other, game.getTile(-5, 0))
        outside.health = 50
        assertNull(Blight.getHostileBlight(outside))
        UnitTurnManager(outside).endTurn()
        assertEquals("neutral land 10", 60, outside.health)
    }

    @Test
    fun `the blight is only on tiles owned by the undead`() {
        game.addCity(undead, game.getTile(HexCoord.Zero))
        game.addCity(other, game.getTile(0, 5))
        declareWar()
        val ownUnit = game.addUnit("Warrior", undead, game.getTile(0, 4)) // the other civ's land, 1 tile from its city
        assertEquals(0, Blight.getOwnHealBonus(ownUnit, ownUnit.getTile()))
        assertNull(Blight.getBlight(game.getTile(0, 4)))
        assertNotNull(Blight.getBlight(game.getTile(0, 1)))
    }

    // endregion
    // region Science from kills

    @Test
    fun `military loss grants ten percent with no old kill reward`() {
        declareWar()
        val attacker = game.addUnit("Swordsman", undead, game.getTile(1, 0))
        val victim = game.addUnit("Musketman", other, game.getTile(2, 0)) // strength 24
        victim.health = 1
        undead.tech.techsToResearch.add("Pottery")
        val before = undead.tech.researchOfTech("Pottery")
        Battle.attack(MapUnitCombatant(attacker), MapUnitCombatant(victim))
        assertTrue(victim.isDestroyed)
        assertEquals(before + 2, undead.tech.researchOfTech("Pottery"))
        assertEquals(4, undead.tech.deathScienceTenths)
    }

    @Test
    fun `two skeleton losses bank tenths and a foreign ranged loss uses the stronger base`() {
        game.addCity(undead, game.getTile(HexCoord.Zero))
        assertTrue(undead.tech.costOfTech("Pottery") > 3)
        undead.tech.techsToResearch.add("Pottery")
        val before = undead.tech.researchOfTech("Pottery")
        game.addUnit("Skeleton", undead, game.getTile(1, 0)).takeDamage(100)
        assertEquals(6, undead.tech.clone().deathScienceTenths)
        game.addUnit("Skeleton", undead, game.getTile(2, 0)).takeDamage(100)
        assertEquals(before + 1, undead.tech.researchOfTech("Pottery"))
        assertEquals(2, undead.tech.deathScienceTenths)
        game.addUnit("Crossbowman", other, game.getTile(3, 0)).takeDamage(100)
        assertEquals(before + 3, undead.tech.researchOfTech("Pottery"))
        assertEquals(0, undead.tech.deathScienceTenths)
        game.addUnit("Worker", other, game.getTile(3, 0)).takeDamage(100)
        game.addUnit("Infantry", other, game.getTile(2, 0)).disband()
        assertEquals(before + 3, undead.tech.researchOfTech("Pottery"))
    }

    // endregion
    // region Hidden wonder bonuses

    @Test
    fun `wonders get 20 percent more production, hidden from the breakdown`() {
        val city = game.addCity(undead, game.getTile(HexCoord.Zero))
        city.cityStats.update(currentConstruction = game.ruleset.buildings["The Pyramids"]!!)
        val tree = city.cityStats.statPercentBonusTree
        assertEquals(20f, tree.children[CityStats.HIDDEN_BONUS_SOURCE]!!.totalStats[Stat.Production], 0f)
        assertEquals("the visible nation bonus stays +10%", 10f, tree.children["Nation"]!!.totalStats[Stat.Production], 0f)

        city.cityStats.update(currentConstruction = game.ruleset.units["Warrior"]!!)
        assertFalse(city.cityStats.statPercentBonusTree.children.containsKey(CityStats.HIDDEN_BONUS_SOURCE))
    }

    @Test
    fun `wonders yield 25 percent more for the undead only`() {
        val undeadCity = game.addCity(undead, game.getTile(HexCoord.Zero))
        val otherCity = game.addCity(other, game.getTile(0, 5))
        val pyramids = game.ruleset.buildings["The Pyramids"]!!
        assertEquals(1f, pyramids.getStats(otherCity).culture, 0.001f)
        assertEquals(1.25f, pyramids.getStats(undeadCity).culture, 0.001f)
    }

    // endregion
}
