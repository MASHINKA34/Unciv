package com.unciv.logic.battle

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.RoadStatus
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitActionType
import com.unciv.online.RailwayGuns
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
 * Unciv Online: Soviet railway guns (stage 3) - movement only along Railroads, shells as units loaded into the TM gun
 * (up to 3), blind fire with the loaded shells. Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class RailwayGunTests {
    private val game = TestGame()
    private lateinit var soviets: Civilization
    private lateinit var enemy: Civilization
    private lateinit var neutral: Civilization
    private lateinit var city: City
    private lateinit var gun: MapUnit

    private val heShell = "High-Explosive Shell"
    private val clusterShell = "Cluster Shell"

    @Before
    fun setUp() {
        game.makeHexagonalMap(8)
        soviets = game.addCiv(game.ruleset.nations["Soviet Union"]!!, isPlayer = true)
        enemy = game.addCiv(isPlayer = true) // humans get the battle notifications
        neutral = game.addCiv()
        // A separate current player: meeting civs as the current player touches the game settings (not set up in tests)
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID

        city = game.addCity(soviets, game.getTile(-6, 0))
        // Railroad from the city eastwards: (-5,0) .. (0,0)
        for (x in -5..0) layRailroad(game.getTile(x, 0))
        gun = game.addUnit("TM Railway Gun", soviets, game.getTile(0, 0))

        soviets.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
        soviets.getDiplomacyManagerOrMeet(neutral)
        for (tile in game.tileMap.values) tile.setExplored(soviets, true)
        soviets.cache.updateViewableTiles()
    }

    private fun layRailroad(tile: Tile) = tile.setRoadStatus(RoadStatus.Railroad, soviets)

    /** A shell unit next to the gun, loaded right away */
    private fun load(shellName: String, times: Int = 1) = repeat(times) {
        val shellUnit = game.addUnit(shellName, soviets, game.getTile(0, -1))
        RailwayGuns.loadShell(shellUnit, gun)
    }

    private fun shell(name: String) = RailwayGuns.getShell(gun, name)!!

    private fun loaded(name: String) = RailwayGuns.getLoaded(gun, name)

    private fun loadAction(shellUnit: MapUnit) = RailwayGuns.getLoadShellAction(shellUnit, shellUnit.getTile())

    //region Movement

    @Test
    fun `railway guns can only enter tiles with an unpillaged railroad`() {
        assertTrue(gun.movement.canMoveTo(game.getTile(-1, 0)))
        assertFalse(gun.movement.canMoveTo(game.getTile(1, 0)))
        assertFalse(gun.movement.canMoveTo(game.getTile(0, 1)))

        game.getTile(-1, 0).roadIsPillaged = true
        assertFalse(gun.movement.canMoveTo(game.getTile(-1, 0)))

        val battery = game.addUnit("Railway Battery", soviets, game.getTile(-3, 0))
        assertTrue(battery.movement.canMoveTo(game.getTile(-4, 0)))
        assertFalse(battery.movement.canMoveTo(game.getTile(-3, 1)))
        // Normal units are not limited
        val warrior = game.addUnit("Warrior", soviets, game.getTile(-2, 2))
        assertTrue(warrior.movement.canMoveTo(game.getTile(-2, 3)))
    }

    @Test
    fun `a path of a railway gun stays on the rails`() {
        gun.currentMovement = gun.getMaxMovement().toFloat()
        val path = gun.movement.getShortestPath(game.getTile(-5, 0))
        assertTrue(path.isNotEmpty())
        assertTrue(path.all { it.getUnpillagedRoad() == RoadStatus.Railroad })
        assertTrue(gun.movement.getShortestPath(game.getTile(2, 2)).isEmpty())
    }

    //endregion
    //region Loading

    @Test
    fun `a shell next to the gun is loaded by its action, costing the gun nothing`() {
        val movementBefore = gun.currentMovement
        val shellUnit = game.addUnit(heShell, soviets, game.getTile(1, 1))
        val action = loadAction(shellUnit)
        assertNotNull(action)
        assertEquals(UnitActionType.LoadShell, action!!.type)
        assertNotNull("enabled while the gun has room", action.action)

        action.action!!.invoke()

        assertEquals(1, loaded(heShell))
        assertTrue(shellUnit.isDestroyed)
        assertFalse(soviets.units.getCivUnits().contains(shellUnit))
        assertEquals(movementBefore, gun.currentMovement, 0.01f)
        assertTrue(gun.canAttack())
    }

    @Test
    fun `a shell on the gun's own tile can be loaded too`() {
        val shellUnit = game.addUnit(clusterShell, soviets, gun.getTile())
        assertEquals(gun, RailwayGuns.getGunToLoad(shellUnit))
        RailwayGuns.loadShell(shellUnit, gun)
        assertEquals(1, loaded(clusterShell))
    }

    @Test
    fun `a shell two tiles away has no load action`() {
        val shellUnit = game.addUnit(heShell, soviets, game.getTile(2, 0))
        assertNull(loadAction(shellUnit))
        assertThrows(RailwayGuns.RailwayGunException::class.java) { RailwayGuns.loadShell(shellUnit, gun) }
        assertEquals(0, loaded(heShell))
        assertFalse(shellUnit.isDestroyed)
    }

    @Test
    fun `the gun holds 3 shells of any types`() {
        load(heShell, 2)
        load(clusterShell)
        assertEquals(3, RailwayGuns.getLoadedCount(gun))
        assertEquals(3, RailwayGuns.getCapacity(gun))

        val fourth = game.addUnit(heShell, soviets, game.getTile(0, -1))
        val action = loadAction(fourth)
        assertNotNull("the action is shown", action)
        assertNull("but disabled while the gun is full", action!!.action)
        assertThrows(RailwayGuns.RailwayGunException::class.java) { RailwayGuns.loadShell(fourth, gun) }
        assertFalse(fourth.isDestroyed)
        assertEquals(2, loaded(heShell))
    }

    @Test
    fun `loaded shells are kept when the unit is copied`() {
        load(heShell, 2)
        assertEquals(2, gun.clone().loadedShells[heShell])
    }

    @Test
    fun `an enemy destroys a shell instead of capturing it`() {
        val shellUnit = game.addUnit(heShell, soviets, game.getTile(3, 3))
        val enemyWarrior = game.addUnit("Warrior", enemy, game.getTile(3, 4))
        Battle.attack(MapUnitCombatant(enemyWarrior), MapUnitCombatant(shellUnit))
        assertTrue(shellUnit.isDestroyed)
        assertTrue(enemy.units.getCivUnits().none { it.name == heShell })
    }

    //endregion
    //region Firing

    @Test
    fun `the TM gun makes no normal attacks`() {
        game.addUnit("Warrior", enemy, game.getTile(1, 0))
        soviets.cache.updateViewableTiles()
        assertTrue(TargetHelper.getAttackableEnemies(gun, gun.movement.getDistanceToTiles()).isEmpty())
        // The battery attacks normally
        val battery = game.addUnit("Railway Battery", soviets, game.getTile(-1, 0))
        soviets.cache.updateViewableTiles()
        assertTrue(TargetHelper.getAttackableEnemies(battery, battery.movement.getDistanceToTiles()).isNotEmpty())
    }

    @Test
    fun `a high-explosive shell hits an invisible enemy and is spent`() {
        val target = game.getTile(4, 0)
        // Infantry survives a Strength 60 shell
        val enemyUnit = game.addUnit("Infantry", enemy, target)
        assertFalse("the target should be out of sight", target.isVisible(soviets))
        load(heShell, 2)

        val result = RailwayGuns.fire(gun, shell(heShell), target)

        assertEquals(1, loaded(heShell))
        assertEquals(1, result.hits)
        assertTrue(enemyUnit.health < 100)
        assertEquals(1, gun.attacksThisTurn)
        assertEquals(0f, gun.currentMovement, 0.01f)
        assertEquals(2, gun.promotions.XP)
        val notification = soviets.notifications.last().text
        assertEquals("[TM Railway Gun] fired a [High-Explosive Shell]: targets hit: [1], destroyed: [0]", notification)
        assertTrue(enemy.notifications.any { "[TM Railway Gun]" in it.text })
    }

    @Test
    fun `a cluster shell hits every enemy within 1 tile, but not own or neutral units`() {
        val target = game.getTile(4, 0)
        val enemyCenter = game.addUnit("Warrior", enemy, target)
        val enemyNear = game.addUnit("Warrior", enemy, game.getTile(5, 0))
        val enemyFar = game.addUnit("Warrior", enemy, game.getTile(6, 0))
        val own = game.addUnit("Warrior", soviets, game.getTile(4, 1))
        val neutralUnit = game.addUnit("Warrior", neutral, game.getTile(3, 0))
        load(clusterShell)

        val result = RailwayGuns.fire(gun, shell(clusterShell), target)

        assertEquals(2, result.hits)
        assertTrue(enemyCenter.health < 100)
        assertTrue(enemyNear.health < 100)
        assertEquals(100, enemyFar.health)
        assertEquals(100, own.health)
        assertEquals(100, neutralUnit.health)
        assertEquals(0, loaded(clusterShell))
        assertFalse(gun.loadedShells.containsKey(clusterShell))
        // Experience once per shot, not per target
        assertEquals(2, gun.promotions.XP)
        assertEquals(1, gun.attacksThisTurn)
    }

    @Test
    fun `the cluster shell is weaker per target than the high-explosive shell`() {
        val heTarget = game.addUnit("Infantry", enemy, game.getTile(4, 0))
        load(heShell)
        load(clusterShell)
        RailwayGuns.fire(gun, shell(heShell), heTarget.getTile())
        gun.attacksThisTurn = 0
        gun.currentMovement = gun.getMaxMovement().toFloat()
        val clusterTarget = game.addUnit("Infantry", enemy, game.getTile(0, 4))
        RailwayGuns.fire(gun, shell(clusterShell), clusterTarget.getTile())
        assertTrue("HE ${100 - heTarget.health} vs cluster ${100 - clusterTarget.health}", heTarget.health < clusterTarget.health)
    }

    @Test
    fun `a shell fired at an empty tile is spent too`() {
        load(heShell)
        val result = RailwayGuns.fire(gun, shell(heShell), game.getTile(3, 1))
        assertEquals(0, result.hits)
        assertEquals(0, loaded(heShell))
        assertEquals(0, gun.promotions.XP)
        assertEquals(0f, gun.currentMovement, 0.01f)
        assertEquals("[TM Railway Gun] fired a [High-Explosive Shell]: no targets were hit", soviets.notifications.last().text)
    }

    @Test
    fun `a city is hit and the gun gets 3 experience`() {
        val enemyCity = game.addCity(enemy, game.getTile(4, 0))
        val healthBefore = enemyCity.health
        load(heShell)
        RailwayGuns.fire(gun, shell(heShell), enemyCity.getCenterTile())
        assertTrue(enemyCity.health < healthBefore)
        assertEquals(enemy, enemyCity.civ)
        assertEquals(3, gun.promotions.XP)
    }

    @Test
    fun `without a loaded shell there is no shot and nothing changes`() {
        val target = game.getTile(4, 0)
        val enemyUnit = game.addUnit("Infantry", enemy, target)
        load(clusterShell)
        assertEquals("No loaded [High-Explosive Shell]", RailwayGuns.getCannotFireReason(gun, shell(heShell), target))
        assertThrows(RailwayGuns.RailwayGunException::class.java) { RailwayGuns.fire(gun, shell(heShell), target) }
        assertEquals(100, enemyUnit.health)
        assertEquals(0, gun.attacksThisTurn)
        assertEquals(1, loaded(clusterShell))
        assertTrue(RailwayGuns.canFireAnyShell(gun))

        gun.loadedShells.clear()
        assertFalse(RailwayGuns.canFireAnyShell(gun))
    }

    @Test
    fun `no railroad connection to a city is needed`() {
        // Cut the line between the gun and the city
        game.getTile(-3, 0).roadIsPillaged = true
        load(heShell)
        assertNull(RailwayGuns.getCannotFireReason(gun, shell(heShell), game.getTile(4, 0)))
    }

    @Test
    fun `range, exploration, own tile and one shot per turn are checked`() {
        load(heShell, 3)
        assertNull(RailwayGuns.getCannotFireReason(gun, shell(heShell), game.getTile(7, 0)))
        assertEquals("The target is out of range", RailwayGuns.getCannotFireReason(gun, shell(heShell), game.getTile(8, 0)))
        assertEquals("Cannot fire at its own tile", RailwayGuns.getCannotFireReason(gun, shell(heShell), gun.getTile()))
        game.getTile(5, 0).setExplored(soviets, false)
        assertEquals("The target tile is not explored", RailwayGuns.getCannotFireReason(gun, shell(heShell), game.getTile(5, 0)))

        RailwayGuns.fire(gun, shell(heShell), game.getTile(4, 0))
        assertEquals("This unit cannot fire any more this turn", RailwayGuns.getCannotFireReason(gun, shell(heShell), game.getTile(4, 0)))
        assertEquals(2, loaded(heShell))
    }

    @Test
    fun `fire range lists explored tiles within 7 tiles`() {
        val tiles = RailwayGuns.getTilesInFireRange(gun)
        assertTrue(tiles.all { it.aerialDistanceTo(gun.getTile()) in 1..7 })
        assertEquals(168, tiles.size) // a full hexagon of radius 7 without its center
    }

    //endregion
}
