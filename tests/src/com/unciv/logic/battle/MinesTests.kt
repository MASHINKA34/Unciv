package com.unciv.logic.battle

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.online.DevPanelActions
import com.unciv.online.Mines
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online, stage 6: land mines and sappers - laying and removing, visibility, setting off (damage by class, stop, death),
 * peace, restocking, clean-up, copies, the AI and the developer panel. Output is shown to check the logs.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class MinesTests {
    private val game = TestGame()
    private lateinit var civ: Civilization
    private lateinit var enemy: Civilization
    private lateinit var neutral: Civilization
    private lateinit var city: City
    private lateinit var enemyCity: City
    private lateinit var sapper: MapUnit
    /** A neutral land tile between the two civs */
    private lateinit var field: Tile

    @Before
    fun setUp() {
        game.makeHexagonalMap(10)
        civ = game.addCiv(isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        neutral = game.addCiv(isPlayer = true)
        city = game.addCity(civ, game.getTile(-7, 0))
        enemyCity = game.addCity(enemy, game.getTile(7, 0))
        game.addCity(neutral, game.getTile(0, 7))
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        civ.getDiplomacyManagerOrMeet(enemy)
        civ.getDiplomacyManagerOrMeet(neutral)
        enemy.getDiplomacyManagerOrMeet(neutral)
        field = game.getTile(0, 0)
        sapper = game.addUnit("Sapper", civ, field)
    }

    private fun declareWar() = civ.getDiplomacyManager(enemy)!!.declareWar(DeclareWarReason(WarType.DirectWar))

    private fun mineOf(owner: Civilization, tile: Tile) { tile.mineOwner = owner.civID }

    private fun neighbor(index: Int = 0): Tile = field.neighbors.toList()[index]

    //region Sapper and laying

    @Test
    fun `the sapper is a civilian of the dynamite era holding 3 mines`() {
        val baseUnit = game.ruleset.units["Sapper"]!!
        assertEquals("Dynamite", baseUnit.requiredTech)
        assertEquals(150, baseUnit.cost)
        assertEquals(2, baseUnit.movement)
        assertTrue(sapper.isCivilian())
        assertTrue(Mines.isSapper(sapper))
        assertEquals(3, Mines.getCapacity(sapper))
        assertEquals(3, Mines.getStock(sapper))
        assertTrue(sapper.hasUnique(com.unciv.models.ruleset.unique.UniqueType.Uncapturable))
    }

    @Test
    fun `a sapper lays a mine on an adjacent tile, which uses up its turn`() {
        val target = neighbor()
        Mines.lay(sapper, target)

        assertEquals(civ.civID, target.mineOwner)
        assertEquals(2, Mines.getStock(sapper))
        assertEquals(0f, sapper.currentMovement)
        // No movement left for a second mine this turn
        assertEquals("No movement left", Mines.getCannotLayReason(sapper, field))
        assertThrows(Mines.MineException::class.java) { Mines.lay(sapper, field) }
        assertNull(field.mineOwner)
    }

    @Test
    fun `a sapper lays a mine on its own tile`() {
        Mines.lay(sapper, field)
        assertEquals(civ.civID, field.mineOwner)
    }

    @Test
    fun `laying is refused far away, on water, in cities, on a mine, under a foreign unit and without mines`() {
        assertEquals("Only on its own or an adjacent tile", Mines.getCannotLayReason(sapper, game.getTile(2, 0)))

        val water = game.setTileTerrain(neighbor(0).position, com.unciv.Constants.coast)
        assertEquals("Mines can only be laid on land", Mines.getCannotLayReason(sapper, water))

        val cityTile = game.getTile(-6, 0)
        sapper.removeFromTile()
        sapper.putInTile(cityTile)
        assertEquals("Not in a city", Mines.getCannotLayReason(sapper, city.getCenterTile()))
        sapper.removeFromTile()
        sapper.putInTile(field)

        mineOf(enemy, neighbor(1))
        assertEquals("There is already a mine on this tile", Mines.getCannotLayReason(sapper, neighbor(1)))

        game.addUnit("Warrior", neutral, neighbor(2))
        assertEquals("Not under a foreign unit", Mines.getCannotLayReason(sapper, neighbor(2)))
        // Own units do not stop it
        game.addUnit("Warrior", civ, neighbor(3))
        assertNull(Mines.getCannotLayReason(sapper, neighbor(3)))

        sapper.minesSpent = 3
        assertEquals("No mines left - restock in an own city", Mines.getCannotLayReason(sapper, neighbor(4)))
        assertThrows(Mines.MineException::class.java) { Mines.lay(sapper, neighbor(4)) }
        assertNull(neighbor(4).mineOwner)
    }

    //endregion
    //region Visibility

    @Test
    fun `own mines are always visible, foreign ones only next to an own sapper`() {
        val far = game.getTile(3, 0)
        mineOf(enemy, far)
        mineOf(enemy, neighbor())
        assertTrue(Mines.isMineVisibleTo(far, enemy)) // the owner
        assertFalse(Mines.isMineVisibleTo(far, civ)) // 3 tiles from our sapper
        assertTrue(Mines.isMineVisibleTo(neighbor(), civ)) // next to our sapper
        assertFalse(Mines.isMineVisibleTo(neighbor(), neutral)) // no sapper of its own
        mineOf(enemy, field)
        assertTrue(Mines.isMineVisibleTo(field, civ)) // under our sapper
    }

    @Test
    fun `the developer switch shows all mines`() {
        val far = game.getTile(3, 0)
        mineOf(enemy, far)
        assertFalse(Mines.isMineVisibleTo(far, neutral))
        neutral.developerShowsAllMines = true
        assertTrue(Mines.isMineVisibleTo(far, neutral))
    }

    //endregion
    //region Setting off

    @Test
    fun `mine damage - armored and siege 80, mechanized infantry 40, others 15`() {
        assertEquals(80, Mines.getDamage(game.addUnit("Tank", enemy, null)))
        assertEquals(80, Mines.getDamage(game.addUnit("Artillery", enemy, null)))
        assertEquals(80, Mines.getDamage(game.addUnit("Landship", enemy, null)))
        assertEquals(40, Mines.getDamage(game.addUnit("Mechanized Infantry", enemy, null)))
        assertEquals(15, Mines.getDamage(game.addUnit("Infantry", enemy, null)))
        assertEquals(15, Mines.getDamage(game.addUnit("Mobile SAM", enemy, null)))
        assertEquals(15, Mines.getDamage(game.addUnit("Cavalry", enemy, null)))
        assertEquals(15, Mines.getDamage(game.addUnit("Scout", enemy, null)))
    }

    @Test
    fun `an enemy tank sets off the mine - 80 damage, it stops, the mine is gone, both sides notified`() {
        declareWar()
        val start = game.getTile(3, 0)
        val tank = game.addUnit("Tank", enemy, start)
        // Mines all around the tank: any way west goes through one of them
        for (tile in start.neighbors) mineOf(civ, tile)
        tank.movement.moveToTile(game.getTile(1, 0))

        val stoppedAt = tank.getTile()
        assertEquals(1, start.aerialDistanceTo(stoppedAt))
        assertNull(stoppedAt.mineOwner)
        assertEquals(5, start.neighbors.count { it.mineOwner == civ.civID })
        assertEquals(20, tank.health)
        assertEquals(0f, tank.currentMovement)
        assertTrue(enemy.notifications.any { it.text.startsWith("Our [Tank] hit a mine of") && "[-80] HP" in it.text })
        assertTrue(civ.notifications.any { it.text.startsWith("Our mine damaged an enemy [Tank]") })
    }

    @Test
    fun `infantry takes 15, mechanized infantry 40`() {
        declareWar()
        mineOf(civ, neighbor(0))
        mineOf(civ, neighbor(1))
        val infantry = game.addUnit("Infantry", enemy, neighbor(0))
        val mechanized = game.addUnit("Mechanized Infantry", enemy, neighbor(1))
        assertEquals(85, infantry.health)
        assertEquals(60, mechanized.health)
        assertNull(neighbor(0).mineOwner)
        assertNull(neighbor(1).mineOwner)
    }

    @Test
    fun `a mine can kill`() {
        declareWar()
        val start = game.getTile(3, 0)
        val tank = game.addUnit("Tank", enemy, start)
        tank.health = 50
        val target = start.neighbors.first()
        mineOf(civ, target)
        tank.movement.moveToTile(target)

        assertTrue(tank.isDestroyed)
        assertFalse(tank in enemy.units.getCivUnits())
        assertNull(target.mineOwner)
        assertTrue(enemy.notifications.any { it.text.startsWith("Our [Tank] was destroyed by a mine of") })
        assertTrue(civ.notifications.any { it.text.startsWith("Our mine destroyed an enemy [Tank]") })
    }

    @Test
    fun `own units, units at peace, civilians and helicopters do not set mines off`() {
        mineOf(civ, neighbor(0))
        val own = game.addUnit("Tank", civ, neighbor(0))
        assertEquals(100, own.health)
        assertEquals(civ.civID, neighbor(0).mineOwner)

        mineOf(civ, neighbor(1))
        val atPeace = game.addUnit("Tank", neutral, neighbor(1))
        assertEquals(100, atPeace.health)
        assertEquals(civ.civID, neighbor(1).mineOwner)

        declareWar()
        mineOf(civ, neighbor(2))
        val worker = game.addUnit("Worker", enemy, neighbor(2))
        assertEquals(100, worker.health)
        assertEquals(civ.civID, neighbor(2).mineOwner)

        mineOf(civ, neighbor(3))
        val helicopter = game.addUnit("Helicopter Gunship", enemy, neighbor(3))
        assertEquals(100, helicopter.health)
        assertEquals(civ.civID, neighbor(3).mineOwner)
    }

    @Test
    fun `at peace the mines lie inert and go off again in a new war`() {
        declareWar()
        civ.getDiplomacyManager(enemy)!!.makePeace()
        val target = neighbor()
        mineOf(civ, target)
        val tank = game.addUnit("Tank", enemy, target)
        assertEquals(100, tank.health)
        assertEquals(civ.civID, target.mineOwner)

        tank.removeFromTile()
        tank.putInTile(game.getTile(3, 0))
        declareWar()
        tank.removeFromTile()
        tank.putInTile(target)
        assertEquals(20, tank.health)
        assertNull(target.mineOwner)
    }

    //endregion
    //region Removing and restocking

    @Test
    fun `a sapper destroys a foreign mine, both sides are notified`() {
        val target = neighbor()
        mineOf(enemy, target)
        val ownMine = Mines.remove(sapper, target)

        assertFalse(ownMine)
        assertNull(target.mineOwner)
        assertEquals(3, Mines.getStock(sapper)) // a foreign mine does not go to the stock
        assertEquals(0f, sapper.currentMovement)
        assertTrue(civ.notifications.any { it.text.startsWith("Our [Sapper] removed a mine of") })
        assertTrue(enemy.notifications.any { it.text.startsWith("Our mine was removed by a [Sapper]") })
    }

    @Test
    fun `an own mine goes back to the stock, not over the capacity`() {
        val target = neighbor()
        mineOf(civ, target)
        assertEquals("The stock of mines is full", Mines.getCannotRemoveReason(sapper, target))

        sapper.minesSpent = 1
        assertTrue(Mines.remove(sapper, target))
        assertNull(target.mineOwner)
        assertEquals(3, Mines.getStock(sapper))
    }

    @Test
    fun `nothing to remove on a tile without a mine or out of reach`() {
        assertEquals("There is no mine on this tile", Mines.getCannotRemoveReason(sapper, neighbor()))
        mineOf(enemy, game.getTile(2, 0))
        assertEquals("Only on its own or an adjacent tile", Mines.getCannotRemoveReason(sapper, game.getTile(2, 0)))
    }

    @Test
    fun `a sapper restocks 1 mine per turn in an own city center only`() {
        sapper.minesSpent = 2
        Mines.startTurn(sapper) // in the field
        assertEquals(1, Mines.getStock(sapper))

        sapper.removeFromTile()
        sapper.putInTile(city.getCenterTile())
        Mines.startTurn(sapper)
        assertEquals(2, Mines.getStock(sapper))
        Mines.startTurn(sapper)
        Mines.startTurn(sapper)
        assertEquals(3, Mines.getStock(sapper))
        assertEquals(0, sapper.minesSpent)
    }

    //endregion
    //region Clean-up and copies

    @Test
    fun `the mines of a destroyed civ disappear`() {
        val loser = game.addCiv(isPlayer = true)
        mineOf(loser, neighbor(0))
        mineOf(loser, neighbor(1))
        mineOf(civ, neighbor(2))
        loser.destroy()
        assertNull(neighbor(0).mineOwner)
        assertNull(neighbor(1).mineOwner)
        assertEquals(civ.civID, neighbor(2).mineOwner)
    }

    @Test
    fun `a city founded on a mined tile clears it`() {
        val tile = game.getTile(-3, 3)
        mineOf(enemy, tile)
        game.addCity(civ, tile)
        assertNull(tile.mineOwner)
    }

    @Test
    fun `copies keep the mine, the sapper stock and the developer switch`() {
        mineOf(enemy, field)
        sapper.minesSpent = 2
        civ.developerShowsAllMines = true
        assertEquals(enemy.civID, field.clone().mineOwner)
        assertEquals(2, sapper.clone().minesSpent)
        assertTrue(civ.clone().developerShowsAllMines)
    }

    //endregion
    //region AI

    @Test
    fun `the AI wants up to 2 sappers, only at war`() {
        assertFalse(Mines.aiWantsSapper(civ)) // at peace, though it has 1
        declareWar()
        assertTrue(Mines.aiWantsSapper(civ)) // 1 of 2
        game.addUnit("Sapper", civ, city.getCenterTile())
        assertFalse(Mines.aiWantsSapper(civ))
    }

    @Test
    fun `an AI sapper at war mines the land around its city`() {
        declareWar()
        sapper.removeFromTile()
        sapper.putInTile(city.getCenterTile())
        sapper.currentMovement = 2f
        Mines.automateSapper(sapper)

        val mined = game.tileMap.values.filter { it.mineOwner == civ.civID }
        assertEquals(1, mined.size)
        assertTrue(mined.first().aerialDistanceTo(city.getCenterTile()) in 1..2)
        assertEquals(2, Mines.getStock(sapper))
    }

    @Test
    fun `an AI sapper removes a visible enemy mine in its territory`() {
        declareWar()
        sapper.removeFromTile()
        sapper.putInTile(city.getCenterTile())
        val target = city.getCenterTile().neighbors.first { it.getOwner() == civ }
        mineOf(enemy, target)
        Mines.automateSapper(sapper)
        assertNull(target.mineOwner)
    }

    //endregion
    //region Developer panel

    @Test
    fun `the developer panel lays, removes, shows mines and refills a sapper`() {
        val actions = DevPanelActions(game.gameInfo, civ)
        val tile = game.getTile(3, 3)
        actions.layMine(enemy, tile)
        assertEquals(enemy.civID, tile.mineOwner)
        assertThrows(DevPanelActions.DevPanelException::class.java) { actions.layMine(civ, tile) }
        assertThrows(DevPanelActions.DevPanelException::class.java) { actions.layMine(civ, city.getCenterTile()) }

        assertTrue(actions.toggleShowAllMines())
        assertTrue(Mines.isMineVisibleTo(tile, civ))
        assertFalse(actions.toggleShowAllMines())

        actions.removeMine(tile)
        assertNull(tile.mineOwner)
        assertThrows(DevPanelActions.DevPanelException::class.java) { actions.removeMine(tile) }

        sapper.minesSpent = 3
        actions.refillMines(sapper)
        assertEquals(3, Mines.getStock(sapper))
        assertTrue(enemy.notifications.any { it.text.contains("(developer panel)") && "laid a mine of" in it.text })
        assertNotNull(civ.notifications.firstOrNull { "refilled the mines of" in it.text })
    }

    //endregion
}
