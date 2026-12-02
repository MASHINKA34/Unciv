package com.unciv.logic.battle

import com.unciv.Constants
import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.StrikeUnits
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online, stage 6: the unmanned boat (self-destructing naval melee: +100% vs ships, -50% damage vs cities, no capture,
 * only ships, units on water and cities) and the Shahed drone (a missile that interceptors may shoot down, +100% vs cities),
 * and the AI limits on both. Output is shown to check the logs.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class StrikeUnitsTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var enemy: Civilization
    private lateinit var city: City
    private lateinit var enemyCity: City

    /** Land in the west (x < 0) with our city, sea from x = 0 eastwards, the enemy city on an island at x = 5 */
    @Before
    fun setUp() {
        game.makeHexagonalMap(8)
        for (tile in game.tileMap.values)
            if (tile.position.x >= 0) game.setTileTerrain(tile.position, Constants.coast)
        game.setTileTerrain(game.getTile(5, 0).position, Constants.grassland)
        civ = game.addCiv(isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        city = game.addCity(civ, game.getTile(-1, 0))
        enemyCity = game.addCity(enemy, game.getTile(5, 0))
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        civ.getDiplomacyManagerOrMeet(enemy)
    }

    private fun declareWar() = civ.getDiplomacyManager(enemy)!!.declareWar(DeclareWarReason(WarType.DirectWar))

    /** A water tile next to the enemy city */
    private fun seaNextToEnemyCity(): Tile = enemyCity.getCenterTile().neighbors.first { it.isWater }

    //region Unmanned boat

    @Test
    fun `the boat - electronics, 150, movement 6, strength 60, naval melee`() {
        val boat = game.ruleset.units["Unmanned Boat"]!!
        assertEquals("Electronics", boat.requiredTech)
        assertEquals(150, boat.cost)
        assertEquals(6, boat.movement)
        assertEquals(60, boat.strength)
        assertTrue(boat.isMelee())
        assertTrue(boat.isWaterUnit)
        assertTrue(StrikeUnits.isStrikeUnit(boat))
    }

    @Test
    fun `the boat rams a ship and is gone, +100 percent vs ships`() {
        declareWar()
        val shipTile = game.getTile(2, 0)
        val ship = game.addUnit("Ironclad", enemy, shipTile)
        val boat = game.addUnit("Unmanned Boat", civ, shipTile.neighbors.first { it.isWater && it.militaryUnit == null })
        val modifiers = BattleDamage.getAttackModifiers(MapUnitCombatant(boat), MapUnitCombatant(ship), boat.getTile())
        assertEquals(100, modifiers.values.sum())

        Battle.attack(MapUnitCombatant(boat), MapUnitCombatant(ship))
        assertTrue(boat.isDestroyed)
        assertTrue(ship.health < 100)
    }

    @Test
    fun `the boat deals exactly half damage to a city and does not capture it`() {
        declareWar()
        val boat = game.addUnit("Unmanned Boat", civ, seaNextToEnemyCity())
        val attacker = MapUnitCombatant(boat)
        val cityCombatant = CityCombatant(enemyCity)
        assertEquals(0.5f, BattleDamage.getDamageDealtFactor(attacker, cityCombatant, CombatAction.Attack))
        val ship = game.addUnit("Ironclad", enemy, game.getTile(3, 0))
        assertEquals(1f, BattleDamage.getDamageDealtFactor(attacker, MapUnitCombatant(ship), CombatAction.Attack))

        enemyCity.health = 1
        Battle.attack(attacker, cityCombatant)
        assertTrue(boat.isDestroyed)
        assertEquals(enemy, enemyCity.civ)
        assertTrue(enemyCity.health <= 1)
    }

    @Test
    fun `the boat attacks ships, units on water and cities, not land units`() {
        declareWar()
        val boat = game.addUnit("Unmanned Boat", civ, seaNextToEnemyCity())
        val attacker = MapUnitCombatant(boat)
        assertTrue(TargetHelper.containsAttackableEnemy(enemyCity.getCenterTile(), attacker)) // the city
        val shipTile = boat.getTile().neighbors.first { it.isWater && it.getUnits().none() }
        game.addUnit("Ironclad", enemy, shipTile)
        assertTrue(TargetHelper.containsAttackableEnemy(shipTile, attacker))

        val islandTile = game.getTile(-3, 0) // land west of our city
        game.addUnit("Infantry", enemy, islandTile)
        assertFalse(TargetHelper.containsAttackableEnemy(islandTile, attacker))

        val embarkedTile = boat.getTile().neighbors.first { it.isWater && it.getUnits().none() }
        enemy.tech.addTechnology("Optics", showNotification = false)
        val embarked = game.addUnit("Infantry", enemy, embarkedTile)
        assertTrue(embarked.isEmbarked())
        assertTrue(TargetHelper.containsAttackableEnemy(embarkedTile, attacker))
    }

    //endregion
    //region Shahed

    @Test
    fun `the Shahed - a missile of rocketry, 100, strength 45, range 8, +100 percent vs cities`() {
        val shahed = game.ruleset.units["Shahed"]!!
        assertEquals("Missile", shahed.unitType)
        assertEquals("Rocketry", shahed.requiredTech)
        assertEquals(100, shahed.cost)
        assertEquals(45, shahed.rangedStrength)
        assertEquals(8, shahed.range)
        assertTrue(shahed.hasUnique(UniqueType.SelfDestructs))
        assertFalse(shahed.hasUnique(UniqueType.CannotBeIntercepted))
        assertTrue(StrikeUnits.isStrikeUnit(shahed))
        // The other missiles still cannot be intercepted
        assertTrue(game.ruleset.units["Guided Missile"]!!.hasUnique(UniqueType.CannotBeIntercepted))
        assertTrue(game.ruleset.units["Nuclear Missile"]!!.hasUnique(UniqueType.CannotBeIntercepted))
        assertFalse(StrikeUnits.isStrikeUnit(game.ruleset.units["Guided Missile"]!!))

        val unit = game.addUnit("Shahed", civ, city.getCenterTile())
        val modifiers = BattleDamage.getAttackModifiers(MapUnitCombatant(unit), CityCombatant(enemyCity), city.getCenterTile())
        assertEquals(100, modifiers.values.sum())
    }

    @Test
    fun `the Shahed hits a city and is gone`() {
        declareWar()
        val shahed = game.addUnit("Shahed", civ, city.getCenterTile())
        val healthBefore = enemyCity.health
        Battle.attack(MapUnitCombatant(shahed), CityCombatant(enemyCity))
        assertTrue(shahed.isDestroyed)
        assertTrue(enemyCity.health < healthBefore)
    }

    @Test
    fun `an air defence shoots the Shahed down before it hits`() {
        declareWar()
        game.addUnit("Mobile SAM", enemy, enemyCity.getCenterTile()) // 100% interception, range 2
        val shahed = game.addUnit("Shahed", civ, city.getCenterTile())
        val healthBefore = enemyCity.health
        Battle.attack(MapUnitCombatant(shahed), CityCombatant(enemyCity))
        assertTrue(shahed.isDestroyed)
        assertEquals(healthBefore, enemyCity.health)
        assertTrue(civ.notifications.any { "[Shahed]" in it.text && "destroyed" in it.text })
    }

    @Test
    fun `a guided missile is still not intercepted`() {
        declareWar()
        game.addUnit("Mobile SAM", enemy, enemyCity.getCenterTile())
        val missile = game.addUnit("Guided Missile", civ, city.getCenterTile())
        val healthBefore = enemyCity.health
        Battle.attack(MapUnitCombatant(missile), CityCombatant(enemyCity))
        assertTrue(enemyCity.health < healthBefore)
    }

    //endregion
    //region AI

    @Test
    fun `the AI builds boats and drones only at war and only a few`() {
        val boat = game.ruleset.units["Unmanned Boat"]!!
        val shahed = game.ruleset.units["Shahed"]!!
        assertTrue(StrikeUnits.aiShouldAvoid(boat, civ)) // at peace
        declareWar()
        assertFalse(StrikeUnits.aiShouldAvoid(boat, civ))
        game.addUnit("Unmanned Boat", civ, game.getTile(1, 0))
        game.addUnit("Unmanned Boat", civ, game.getTile(1, 1))
        assertTrue(StrikeUnits.aiShouldAvoid(boat, civ)) // 2 of 2
        repeat(2) { game.addUnit("Shahed", civ, city.getCenterTile()) }
        assertFalse(StrikeUnits.aiShouldAvoid(shahed, civ))
        game.addUnit("Shahed", civ, city.getCenterTile())
        assertTrue(StrikeUnits.aiShouldAvoid(shahed, civ)) // 3 of 3
        assertFalse(StrikeUnits.aiShouldAvoid(game.ruleset.units["Guided Missile"]!!, civ))
    }

    //endregion
}
