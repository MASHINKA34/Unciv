package com.unciv.logic.map.mapunit

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.tile.Tile
import com.unciv.online.AirBases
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
 * Unciv Online, stage 4: the Fort as an air base for up to 4 own air units (aircraft, missiles, drones) in own territory.
 * Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class AirBaseTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var enemy: Civilization
    private lateinit var city: City
    private lateinit var fortTile: Tile

    @Before
    fun setUp() {
        game.makeHexagonalMap(8)
        civ = game.addCiv(isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        city = game.addCity(civ, game.getTile(HexCoord.Zero))
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        fortTile = game.getTile(1, 0) // in the city's territory
        fortTile.setImprovement("Fort")
        for (tech in listOf("Radar", "Advanced Ballistics")) civ.tech.addTechnology(tech, showNotification = false)
    }

    /** An air unit in the city, sent to [tile] */
    private fun fly(unitName: String, tile: Tile = fortTile): MapUnit {
        val unit = game.addUnit(unitName, civ, city.getCenterTile())
        if (unit.movement.canMoveTo(tile)) unit.movement.moveToTile(tile)
        return unit
    }

    @Test
    fun `the fort bases 4 air units`() {
        assertEquals(4, AirBases.getCapacity(fortTile))
        assertTrue(AirBases.isAirBaseOf(fortTile, civ))
        assertFalse(AirBases.isAirBaseOf(fortTile, enemy))
    }

    @Test
    fun `aircraft, missiles and drones share the 4 places, the fifth cannot land`() {
        val based = listOf(fly("Fighter"), fly("Bomber"), fly("Guided Missile"), fly("Recon Drone"))
        assertTrue(based.all { it.getTile() == fortTile && !it.isTransported })
        assertEquals(4, AirBases.getBasedUnits(fortTile).size)

        val fifth = fly("Fighter")
        assertEquals(city.getCenterTile(), fifth.getTile())
        assertFalse(fifth.movement.canMoveTo(fortTile))
    }

    @Test
    fun `no landing in a pillaged fort or outside own territory, the based units stay`() {
        val fighter = fly("Fighter")
        fortTile.setPillaged()
        val second = fly("Bomber")
        assertEquals(city.getCenterTile(), second.getTile())
        assertEquals(fortTile, fighter.getTile())
        // and it may fly off
        fighter.currentMovement = 1f
        assertTrue(fighter.movement.canMoveTo(city.getCenterTile()))

        val farFort = game.getTile(4, 0)
        farFort.setImprovement("Fort")
        assertEquals(0, if (AirBases.isAirBaseOf(farFort, civ)) 1 else 0)
        assertFalse(game.addUnit("Fighter", civ, city.getCenterTile()).movement.canMoveTo(farFort))
    }

    @Test
    fun `an enemy military unit entering the fort destroys the based aircraft`() {
        val fighter = fly("Fighter")
        val drone = fly("Recon Drone")
        civ.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
        val enemyUnit = game.addUnit("Warrior", enemy, game.getTile(2, 0))
        enemyUnit.movement.moveToTile(fortTile)

        assertEquals(fortTile, enemyUnit.getTile())
        assertTrue(fighter.isDestroyed)
        assertTrue(drone.isDestroyed)
        assertTrue(civ.notifications.any { it.text.contains("was destroyed by an enemy") })
    }

    @Test
    fun `an own unit in the fort leaves the aircraft alone`() {
        val fighter = fly("Fighter")
        val ownUnit = game.addUnit("Warrior", civ, game.getTile(2, 0))
        ownUnit.movement.moveToTile(fortTile)
        assertFalse(fighter.isDestroyed)
    }
}
