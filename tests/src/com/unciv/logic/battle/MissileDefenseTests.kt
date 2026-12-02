package com.unciv.logic.battle

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.MissileDefense
import com.unciv.online.ReconDrones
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
import kotlin.random.Random

/**
 * Unciv Online, stage 7, part C: the national project "Dome" and the missile defense units Edge, Center and Ultima -
 * [MissileDefense]. Rolls are scripted ([FixedRoll]) or the unit has a 100% chance. Output is shown to check the logs.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class MissileDefenseTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var enemy: Civilization
    private lateinit var city: City
    private lateinit var enemyCity: City

    /** Every nextInt(until) returns [value] */
    private class FixedRoll(private val value: Int) : Random() {
        override fun nextBits(bitCount: Int): Int = throw IllegalStateException("unexpected nextBits")
        // Random is configured as pure for the purity checker, a scripted test double cannot be
        @Suppress("purity") override fun nextInt(until: Int): Int = value.also { assertTrue("$it >= $until", it < until) }
    }

    private val hit = FixedRoll(0)
    private val miss = FixedRoll(99)

    @Before
    fun setUp() {
        game.makeHexagonalMap(12)
        civ = game.addCiv(isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        city = game.addCity(civ, game.getTile(-8, 0))
        enemyCity = game.addCity(enemy, game.getTile(4, 0), initialPopulation = 5)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        civ.getDiplomacyManagerOrMeet(enemy)
        civ.getDiplomacyManager(enemy)!!.declareWar(DeclareWarReason(WarType.DirectWar))
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)

    /** An ABM that always succeeds, cutting [cut]% of an air attack's damage, range 5, 2 interceptions per turn */
    private fun sureAbm(owner: Civilization, at: Tile, cut: Int = 50): MapUnit {
        val baseUnit = game.createBaseUnit("Gunpowder", "Cannot attack",
            "Missile defense: [100]% chance to shoot down missiles or cut the damage of other air attacks by [$cut]%",
            "[1] extra interceptions may be made per turn")
        baseUnit.strength = 65
        baseUnit.interceptRange = 5
        return game.addUnit(baseUnit.name, owner, at)
    }

    //region Ruleset

    @Test
    fun `the Dome and the three missile defense units have the agreed values`() {
        val dome = game.ruleset.buildings["Dome"]!!
        assertTrue(dome.isNationalWonder)
        assertEquals(1500, dome.cost)
        assertEquals("Lasers", dome.requiredTech)
        assertEquals(setOf("Dome"), MissileDefense.requiredBuildings(game.ruleset))

        fun check(name: String, movement: Int, range: Int, perTurn: Int, chance: Int, cut: Int, cost: Int) {
            val unit = game.addUnit(name, enemy, null)
            assertEquals(name, movement, unit.baseUnit.movement)
            assertEquals(name, range, unit.getInterceptionRange())
            assertEquals(name, perTurn, MissileDefense.interceptionsPerTurn(unit))
            assertEquals(name, chance, MissileDefense.chanceOf(unit))
            assertEquals(name, cut, MissileDefense.damageCutOf(unit))
            assertEquals(name, cost, unit.baseUnit.cost)
            assertEquals("Lasers", unit.baseUnit.requiredTech)
            assertTrue(name, unit.baseUnit.isLandUnit && unit.baseUnit.isMilitary)
            assertTrue(name, unit.hasUnique(UniqueType.CannotAttack))
            assertFalse("$name is no usual interceptor", unit.canIntercept())
        }
        check("ABM Edge", 8, 2, 2, 60, 50, 350)
        check("ABM Center", 5, 7, 4, 75, 75, 700)
        check("ABM Ultima", 2, 14, 6, 90, 90, 1200)
        assertEquals("2", game.ruleset.units["ABM Ultima"]!!.getMatchingUniques(UniqueType.MaxNumberBuildable).first().params[0])
    }

    @Test
    fun `missile defense units need the Dome, the Ultima at most 2 per civ`() {
        civ.tech.addTechnology("Lasers", showNotification = false)
        val edge = game.ruleset.units["ABM Edge"]!!
        val ultima = game.ruleset.units["ABM Ultima"]!!
        assertFalse("no Dome", edge.isBuildable(city.cityConstructions))

        city.cityConstructions.addBuilding("Dome")
        assertTrue(edge.isBuildable(city.cityConstructions))
        assertTrue(ultima.isBuildable(city.cityConstructions))
        game.addUnit("ABM Ultima", civ, tile(-7, 0))
        game.addUnit("ABM Ultima", civ, tile(-7, 1))
        assertFalse("limit 2", ultima.isBuildable(city.cityConstructions))
        assertTrue(edge.isBuildable(city.cityConstructions))
    }

    @Test
    fun `missiles are the self-destructing and the nuclear air units`() {
        for (name in listOf("Guided Missile", "Shahed", "Nuclear Missile", "Thermonuclear Missile", "Atomic Bomb"))
            assertTrue(name, MissileDefense.isMissile(game.addUnit(name, civ, null)))
        for (name in listOf("Bomber", "Jet Fighter", "Recon Drone", "Mobile SAM"))
            assertFalse(name, MissileDefense.isMissile(game.addUnit(name, civ, null)))
    }

    //endregion
    //region Interception rolls

    @Test
    fun `a missile is shot down, even one that cannot be intercepted`() {
        val abm = game.addUnit("ABM Edge", enemy, tile(3, 0))
        val missile = game.addUnit("Guided Missile", civ, city.getCenterTile())
        val result = MissileDefense.tryDefend(MapUnitCombatant(missile), tile(4, 0), enemy, hit)!!

        assertEquals(MissileDefense.Outcome.ShotDown, result.outcome)
        assertEquals(abm, result.abm)
        assertTrue(missile.isDestroyed)
        assertEquals(1, MissileDefense.interceptionsLeft(abm))
        assertTrue(civ.notifications.any { it.text == "Our [Guided Missile] was shot down by missile defense ([ABM Edge])" })
        assertTrue(enemy.notifications.any { it.text == "Our [ABM Edge] shot down an enemy [Guided Missile]" })
    }

    @Test
    fun `a miss uses up an interception and lets the missile through`() {
        val abm = game.addUnit("ABM Ultima", enemy, tile(3, 0))
        val missile = game.addUnit("Shahed", civ, city.getCenterTile())
        val result = MissileDefense.tryDefend(MapUnitCombatant(missile), tile(4, 0), enemy, miss)!!

        assertEquals(MissileDefense.Outcome.Missed, result.outcome)
        assertFalse(missile.isDestroyed)
        assertEquals(5, MissileDefense.interceptionsLeft(abm))
        assertTrue(enemy.notifications.any { it.text == "Our [ABM Ultima] failed to intercept an enemy [Shahed]" })
    }

    @Test
    fun `an aircraft is not destroyed, its damage is cut by the unit's percentage`() {
        game.addUnit("ABM Center", enemy, tile(3, 0))
        val bomber = game.addUnit("Bomber", civ, city.getCenterTile())
        val result = MissileDefense.tryDefend(MapUnitCombatant(bomber), tile(4, 0), enemy, hit)!!
        assertEquals(MissileDefense.Outcome.DamageCut, result.outcome)
        assertEquals(0.25f, result.damageFactor, 0.0001f)
        assertFalse(bomber.isDestroyed)
        assertTrue(civ.notifications.any { it.text == "Missile defense ([ABM Center]) cut the damage of our [Bomber] by [75]%" })
    }

    @Test
    fun `the best chance in range acts, out of range or out of interceptions nobody does`() {
        val edge = game.addUnit("ABM Edge", enemy, tile(2, 0)) // range 2
        val center = game.addUnit("ABM Center", enemy, tile(-2, 0)) // range 7
        assertEquals("both reach it, the Center has the better chance", center, MissileDefense.bestAbm(enemy, tile(4, 0)))
        assertTrue(MissileDefense.canDefend(edge, tile(4, 0)))
        assertNull("6 tiles from the Edge, 10 from the Center", MissileDefense.bestAbm(enemy, tile(8, 0)))

        edge.attacksThisTurn = 2
        assertFalse(MissileDefense.canDefend(edge, tile(3, 0)))
        center.attacksThisTurn = 4
        assertNull(MissileDefense.bestAbm(enemy, tile(3, 0)))
    }

    @Test
    fun `ground attacks and own attacks are not met`() {
        game.addUnit("ABM Edge", enemy, tile(3, 0))
        val tank = game.addUnit("Tank", civ, tile(5, 0))
        assertNull(MissileDefense.tryDefend(MapUnitCombatant(tank), tile(4, 0), enemy, hit))
        val enemyMissile = game.addUnit("Guided Missile", enemy, enemyCity.getCenterTile())
        assertNull(MissileDefense.tryDefend(MapUnitCombatant(enemyMissile), tile(4, 0), enemy, hit))
    }

    //endregion
    //region Battle, nukes, recon drones

    @Test
    fun `in battle a missile shot down deals no damage`() {
        sureAbm(enemy, tile(3, 0))
        val target = game.addUnit("Infantry", enemy, tile(5, 0))
        val missile = game.addUnit("Guided Missile", civ, city.getCenterTile())

        Battle.attack(MapUnitCombatant(missile), MapUnitCombatant(target))

        assertTrue(missile.isDestroyed)
        assertEquals(100, target.health)
    }

    @Test
    fun `in battle a bomber hits with its damage cut`() {
        val target = game.addUnit("Infantry", enemy, tile(5, 0))
        val bomber = game.addUnit("Bomber", civ, city.getCenterTile())
        val fullDamage = BattleDamage.calculateDamageToDefender(MapUnitCombatant(bomber), MapUnitCombatant(target))
        sureAbm(enemy, tile(3, 0), cut = 50)

        Battle.attack(MapUnitCombatant(bomber), MapUnitCombatant(target))

        assertFalse(bomber.isDestroyed)
        assertEquals((fullDamage * 0.5f).toInt(), 100 - target.health)
    }

    @Test
    fun `a nuclear missile shot down does not explode`() {
        val abm = sureAbm(enemy, tile(3, 0))
        val bystander = game.addUnit("Infantry", enemy, tile(5, 0))
        val nuke = game.addUnit("Nuclear Missile", civ, game.addCity(civ, tile(-2, 0)).getCenterTile())
        val populationBefore = enemyCity.population.population

        Nuke.NUKE(MapUnitCombatant(nuke), tile(4, 1))

        assertTrue(nuke.isDestroyed)
        assertFalse(abm.isDestroyed)
        assertEquals(100, bystander.health)
        assertEquals(populationBefore, enemyCity.population.population)
        assertFalse(tile(4, 1).terrainFeatures.contains("Fallout"))
    }

    @Test
    fun `a recon drone is shot down by a missile defense unit, the scouting still happens`() {
        civ.tech.addTechnology("Radar", showNotification = false)
        val drone = game.addUnit("Recon Drone", civ, game.addCity(civ, tile(-2, 0)).getCenterTile())
        val abm = game.addUnit("ABM Center", enemy, tile(4, 0))
        val result = ReconDrones.scout(drone, tile(5, 0), FixedRoll(0))

        assertEquals(abm, result.interceptedBy)
        assertTrue(drone.isDestroyed)
        assertEquals(3, MissileDefense.interceptionsLeft(abm))
    }

    @Test
    fun `losing the Dome city keeps the units but new ones need a new Dome`() {
        enemy.tech.addTechnology("Lasers", showNotification = false)
        val domeCity = game.addCity(enemy, tile(0, 0), initialPopulation = 3)
        domeCity.cityConstructions.addBuilding("Dome")
        val abm = game.addUnit("ABM Edge", enemy, tile(3, 0))
        assertTrue(game.ruleset.units["ABM Edge"]!!.isBuildable(enemyCity.cityConstructions))

        domeCity.health = 1
        val attacker = game.addUnit("Infantry", civ, tile(-1, 0))
        Battle.attack(MapUnitCombatant(attacker), CityCombatant(domeCity))
        domeCity.puppetCity(civ)

        assertFalse(domeCity.cityConstructions.isBuilt("Dome"))
        assertFalse(abm.isDestroyed)
        assertNotNull(MissileDefense.bestAbm(enemy, tile(4, 0)))
        assertFalse(game.ruleset.units["ABM Edge"]!!.isBuildable(enemyCity.cityConstructions))
    }

    //endregion
}
