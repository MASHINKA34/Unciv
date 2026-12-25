package com.unciv.logic.battle

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.online.ReconDrones
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/**
 * Unciv Online, stage 4: the recon drone - once per turn it reveals a radius of 3 around a tile in range 8 for this and
 * the next turn; any interception by a civ at war destroys it (the scouting still happens). Output is shown to check the logs.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class ReconDroneTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var enemy: Civilization
    private lateinit var city: City
    private lateinit var drone: MapUnit
    private lateinit var target: Tile
    private val alert = "A foreign drone scouted our territory or units"

    @Before
    fun setUp() {
        game.makeHexagonalMap(12)
        civ = game.addCiv(isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        city = game.addCity(civ, game.getTile(-6, 0))
        game.addCity(enemy, game.getTile(6, 0))
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        civ.tech.addTechnology("Radar", showNotification = false)
        enemy.tech.addTechnology("Radar", showNotification = false)
        drone = game.addUnit("Recon Drone", civ, city.getCenterTile())
        target = game.getTile(2, 0) // 8 tiles from the drone
        civ.getDiplomacyManagerOrMeet(enemy)
        civ.cache.updateViewableTiles()
    }

    @Test
    fun `the drone is a civilian air unit of the radar era with range 8`() {
        val baseUnit = game.ruleset.units["Recon Drone"]!!
        assertEquals("Radar", baseUnit.requiredTech)
        assertEquals(120, baseUnit.cost)
        assertEquals(8, baseUnit.range)
        assertTrue(drone.baseUnit.isAirUnit())
        assertTrue(drone.isCivilian())
        assertEquals(3, ReconDrones.getRadius(drone))
    }

    @Test
    fun `scouting reveals radius 3 around the target`() {
        assertFalse(target in civ.viewableTiles)
        val result = ReconDrones.scout(drone, target, Random(1))

        assertEquals(37, result.revealedTiles) // 1 + 6 + 12 + 18
        assertTrue(target.getTilesInDistance(3).all { it in civ.viewableTiles })
        assertFalse(result.droneDestroyed)
        assertEquals(city.getCenterTile(), drone.getTile()) // still at its base
        assertTrue(civ.notifications.any { it.text.startsWith("Recon by") })
    }

    @Test
    fun `one alert per scouted player covers territory and visible units even in peace`() {
        val third = game.addCiv(isPlayer = true)
        game.addUnit("Warrior", enemy, target)
        game.addUnit("Worker", enemy, game.getTile(3, 0))
        game.addUnit("Worker", third, game.getTile(1, 0))
        ReconDrones.scout(drone, target, Random(1))
        for (owner in listOf(enemy, third))
            assertEquals(1, owner.notifications.count { it.text == alert })
        assertFalse(civ.notifications.any { it.text == alert })
    }

    @Test
    fun `unoccupied land in the radius alerts its owner but distant players get no alert`() {
        val distant = game.addCiv(isPlayer = true)
        game.addCity(distant, game.getTile(-6, -6))
        ReconDrones.scout(drone, target, Random(1))
        assertEquals(1, enemy.notifications.count { it.text == alert })
        assertFalse(distant.notifications.any { it.text == alert })
    }

    @Test
    fun `once per turn and only within range`() {
        assertThrows(ReconDrones.ReconException::class.java) { ReconDrones.scout(drone, game.getTile(3, 0), Random(1)) }
        ReconDrones.scout(drone, target, Random(1))
        assertThrows(ReconDrones.ReconException::class.java) { ReconDrones.scout(drone, target, Random(1)) }
    }

    @Test
    fun `the area stays visible this and the next turn`() {
        val turn = game.gameInfo.turns
        ReconDrones.scout(drone, target, Random(1))

        game.gameInfo.turns = turn + 1
        ReconDrones.startTurn(civ)
        civ.cache.updateViewableTiles()
        assertTrue(target in civ.viewableTiles)

        game.gameInfo.turns = turn + 2
        ReconDrones.startTurn(civ)
        assertFalse(target in civ.viewableTiles)
        assertTrue(civ.reconSpots.isEmpty())
    }

    @Test
    fun `an interceptor of a civ at war shoots it down, but the scouting happened`() {
        civ.getDiplomacyManager(enemy)!!.declareWar(DeclareWarReason(WarType.DirectWar))
        val fighter = game.addUnit("Fighter", enemy, game.getTile(6, 0)) // 100% interception, range 8
        val result = ReconDrones.scout(drone, target, Random(1))

        assertTrue(result.droneDestroyed)
        assertEquals(fighter, result.interceptedBy)
        assertTrue(drone.isDestroyed)
        assertTrue(target in civ.viewableTiles)
        assertTrue(enemy.notifications.any { it.text.startsWith("Interception by") })
        assertFalse(enemy.notifications.any { it.text == alert })
    }

    @Test
    fun `without a war nobody intercepts`() {
        game.addUnit("Fighter", enemy, game.getTile(6, 0))
        val result = ReconDrones.scout(drone, target, Random(1))
        assertNull(result.interceptedBy)
        assertFalse(drone.isDestroyed)
    }

    @Test
    fun `an interceptor out of its range does not shoot`() {
        civ.getDiplomacyManager(enemy)!!.declareWar(DeclareWarReason(WarType.DirectWar))
        game.addUnit("Anti-Aircraft Gun", enemy, game.getTile(6, 0)) // interception range 2, target 4 tiles away
        val result = ReconDrones.scout(drone, target, Random(1))
        assertFalse(result.droneDestroyed)
    }

    @Test
    fun `the recon spots survive cloning the game`() {
        ReconDrones.scout(drone, target, Random(1))
        val clone = civ.clone()
        assertEquals(1, clone.reconSpots.size)
        assertEquals(target.position, clone.reconSpots.first().position)
    }
}
