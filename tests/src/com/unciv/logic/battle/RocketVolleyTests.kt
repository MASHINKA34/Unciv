package com.unciv.logic.battle

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.actions.UnitActions
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.MissingUnitIcons
import com.unciv.online.RocketVolleys
import com.unciv.online.RocketVolleys.ZoneShape
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import com.unciv.view.GameView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.random.Random

/**
 * Unciv Online (after stage 8): the Soviet Katyusha - volleys of 12 rockets of exactly 30 damage on random tiles of a scatter
 * zone whose shape depends on the distance (along the line of fire, a circle of radius 3, across the line of fire).
 * Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class RocketVolleyTests {
    private val game = TestGame()
    private lateinit var soviets: Civilization
    private lateinit var enemy: Civilization
    private lateinit var neutral: Civilization
    private lateinit var city: City
    private lateinit var katyusha: MapUnit

    /** Every rocket lands on the zone tile with the next of these indexes (the last one repeats) */
    private class ScriptedRockets(private vararg val indexes: Int) : Random() {
        private var next = 0
        override fun nextBits(bitCount: Int): Int = throw IllegalStateException("unexpected nextBits")
        @Suppress("purity") override fun nextInt(until: Int): Int {
            val index = indexes[minOf(next, indexes.size - 1)]
            next++
            assertTrue("$index >= $until", index < until)
            return index
        }
    }

    @Before
    fun setUp() {
        game.makeHexagonalMap(20)
        soviets = game.addCiv(game.ruleset.nations["Soviet Union"]!!, isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        neutral = game.addCiv()
        // A separate current player: meeting civs as the current player touches the game settings (not set up in tests)
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID

        city = game.addCity(soviets, game.getTile(-3, 0))
        katyusha = game.addUnit("Katyusha", soviets, game.getTile(0, 0))

        soviets.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
        soviets.getDiplomacyManagerOrMeet(neutral)
        for (tile in game.tileMap.values) tile.setExplored(soviets, true)
        soviets.cache.updateViewableTiles()
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)

    private fun zone(target: Tile) = RocketVolleys.getZone(katyusha.getTile(), target)

    /** Index in the zone of [target] of the tile [tile] - for [ScriptedRockets] */
    private fun indexIn(target: Tile, tile: Tile): Int = zone(target).indexOf(tile).also { assertTrue("$tile not in the zone", it >= 0) }

    /** How far the zone of [target] reaches along and across the line of fire from the Katyusha, in tiles */
    private fun extents(target: Tile): Pair<Float, Float> {
        val line = RocketVolleys.getOffset(katyusha.getTile(), target)
        val length = kotlin.math.sqrt(line.x * line.x + line.y * line.y)
        val dirX = line.x / length
        val dirY = line.y / length
        var along = 0f
        var across = 0f
        for (tile in zone(target)) {
            val offset = RocketVolleys.getOffset(target, tile)
            along = maxOf(along, abs(offset.x * dirX + offset.y * dirY))
            across = maxOf(across, abs(offset.y * dirX - offset.x * dirY))
        }
        return along to across
    }

    @Test
    fun `a saved Katyusha with no equipment field still fires twelve rockets`() {
        val json = com.unciv.json.json()
        val data = json.toJson(katyusha)
        assertFalse(data.contains("equipmentTier"))
        val loaded = json.fromJson(MapUnit::class.java, data)
        loaded.civ = soviets
        loaded.currentTile = katyusha.currentTile
        loaded.setTransients(game.ruleset)
        assertEquals("Katyusha", loaded.name)
        assertEquals(12, RocketVolleys.getVolley(loaded)!!.rockets)
        assertFalse(loaded.precisionVolley)
        assertEquals(15, RocketVolleys.getVolley(loaded)!!.maxDistance)
    }

    @Test
    fun `precision is per launcher, free to toggle and saved across turns`() {
        val other = game.addUnit("Katyusha", soviets, tile(-2, 0))
        val movement = katyusha.currentMovement
        assertTrue(UnitActions.invokeUnitAction(katyusha, UnitActionType.SwitchVolley))
        assertEquals(8, katyusha.getRange())
        assertEquals(15, other.getRange())
        assertTrue(katyusha.clone().precisionVolley)
        val json = com.unciv.json.json()
        assertTrue(json.fromJson(MapUnit::class.java, json.toJson(katyusha)).precisionVolley)
        assertTrue(UnitActions.invokeUnitAction(katyusha, UnitActionType.SwitchVolley))
        assertEquals(15, katyusha.getRange())
        assertNull(RocketVolleys.getCannotFireReason(katyusha, tile(15, 0)))
        assertEquals(movement, katyusha.currentMovement)
        assertEquals(0, katyusha.attacksThisTurn)
        val artillery = game.addUnit("Artillery", soviets, tile(1, 0))
        assertFalse(UnitActions.invokeUnitAction(artillery, UnitActionType.SwitchVolley))
    }

    @Test
    fun `precision preview, legal range and rocket scatter agree for 2 through 8 tiles`() {
        val view = GameView(game.gameInfo, soviets)
        val launcher = view.getMapUnitView(katyusha)
        assertTrue(UnitActions.invokeUnitAction(katyusha, UnitActionType.SwitchVolley))
        assertEquals(210, launcher.getTilesInVolleyRange().size)
        for (distance in 1..9) {
            val target = tile(distance, 0)
            val preview = launcher.getVolleyPreview(view.getTile(target))!!
            assertEquals(8, preview.maxDistance)
            if (distance in 2..8) {
                assertNull(preview.cannotFireReason)
                assertEquals(ZoneShape.Precision.description, preview.shapeDescription)
                assertEquals(target.getTilesInDistance(1).map { it.position }.toSet(), preview.zone.map { it.position() }.toSet())
            } else {
                assertNotNull(preview.cannotFireReason)
                assertTrue(preview.zone.isEmpty())
                assertThrows(RocketVolleys.RocketVolleyException::class.java) { RocketVolleys.fire(katyusha, target) }
            }
        }
        val result = RocketVolleys.fire(katyusha, tile(8, 0))
        assertEquals(ZoneShape.Precision, result.shape)
        assertEquals(12, result.rocketTiles.size)
        assertTrue(result.rocketTiles.all { it.aerialDistanceTo(result.target) <= 1 })
        assertTrue(result.rocketTiles.distinct().size < result.rocketTiles.size)
        assertTrue(UnitActions.invokeUnitAction(katyusha, UnitActionType.SwitchVolley))
        assertFalse(RocketVolleys.canFire(katyusha))
        assertEquals(1, katyusha.attacksThisTurn)
    }

    @Test
    fun `precision fire on regular rocket artillery can hit the same unit twice`() {
        val launcher = game.addUnit("Rocket Artillery", soviets, tile(0, 3))
        val victim = game.addUnit("Warrior", enemy, tile(2, 3))
        assertTrue(UnitActions.invokeUnitAction(launcher, UnitActionType.SwitchVolley))
        val target = victim.getTile()
        val zone = target.getTilesInDistance(1).toList()
        val result = RocketVolleys.fire(launcher, target, ScriptedRockets(zone.indexOf(target), zone.indexOf(target), zone.indexOfFirst { it != target }))
        assertEquals(7, result.zone.size)
        assertEquals(8, result.rocketTiles.size)
        assertEquals(2, result.hits)
        assertEquals(40, victim.health)
    }

    @Test
    fun `two plague hits deal sixty six damage but do not stack poison`() {
        val launcher = game.addUnit("Plague Rocket Artillery", soviets, tile(0, 3))
        val victim = game.addUnit("Warrior", enemy, tile(2, 3))
        assertTrue(UnitActions.invokeUnitAction(launcher, UnitActionType.SwitchVolley))
        val target = victim.getTile()
        val zone = target.getTilesInDistance(1).toList()
        val result = RocketVolleys.fire(launcher, target, ScriptedRockets(zone.indexOf(target), zone.indexOf(target), zone.indexOfFirst { it != target }))
        assertEquals(8, result.rocketTiles.size)
        assertEquals(2, result.hits)
        assertEquals(34, victim.health)
        assertEquals(2, victim.getStatus("Poisoned")?.turnsLeft)
        assertEquals(10, victim.poisonPerTurn)
        assertFalse(launcher.canAttack())
        com.unciv.logic.map.mapunit.UnitTurnManager(victim).startTurn()
        assertEquals(24, victim.health)
    }

    //region Unit and zones

    @Test
    fun `the Katyusha replaces Rocket Artillery for the Soviet Union with the agreed volley`() {
        val baseUnit = game.ruleset.units["Katyusha"]!!
        assertEquals("Soviet Union", baseUnit.uniqueTo)
        assertEquals("Rocket Artillery", baseUnit.replaces)
        assertEquals(425, baseUnit.cost)
        assertEquals("Rocketry", baseUnit.requiredTech)
        assertTrue(RocketVolleys.firesVolley(baseUnit))
        val volley = RocketVolleys.getVolley(katyusha)!!
        assertEquals(12, volley.rockets)
        assertEquals(2, volley.minDistance)
        assertEquals(15, volley.maxDistance)
        assertEquals(30, volley.damage)
        assertTrue(baseUnit.getMatchingUniques(UniqueType.FiresRocketVolley).any())
    }

    @Test
    fun `the zone shape follows the distance bands 2-7, 8-11 and 12-15`() {
        for (distance in 2..7) assertEquals("$distance", ZoneShape.AlongFireLine, RocketVolleys.getShape(distance))
        for (distance in 8..11) assertEquals("$distance", ZoneShape.Circle, RocketVolleys.getShape(distance))
        for (distance in 12..15) assertEquals("$distance", ZoneShape.AcrossFireLine, RocketVolleys.getShape(distance))
    }

    @Test
    fun `a near zone is stretched along the line of fire in every direction`() {
        // Targets 5 tiles away in six directions and one between them
        for (target in listOf(tile(5, 5), tile(0, 5), tile(-5, 0), tile(-5, -5), tile(0, -5), tile(5, 0), tile(3, -2))) {
            assertEquals(5, katyusha.getTile().aerialDistanceTo(target))
            val size = zone(target).size
            val (along, across) = extents(target)
            assertTrue("$target: $size tiles", size in 35..45)
            assertTrue("$target: along $along", along >= 3.4f && along <= 4.5f)
            assertTrue("$target: across $across", across <= 2.5f)
            assertTrue("$target: along $along > across $across", along > across + 1f)
            assertTrue(target in zone(target))
        }
    }

    @Test
    fun `a far zone is stretched across the line of fire in every direction`() {
        for (target in listOf(tile(13, 13), tile(0, 13), tile(-13, 0), tile(0, -13), tile(13, 0), tile(8, -5))) {
            assertEquals(13, katyusha.getTile().aerialDistanceTo(target))
            val size = zone(target).size
            val (along, across) = extents(target)
            assertTrue("$target: $size tiles", size in 35..45)
            assertTrue("$target: across $across", across >= 3.4f && across <= 4.5f)
            assertTrue("$target: along $along", along <= 2.5f)
        }
    }

    @Test
    fun `a middle zone is the circle of radius 3`() {
        val target = tile(10, 0)
        assertEquals(10, katyusha.getTile().aerialDistanceTo(target))
        assertEquals(target.getTilesInDistance(3).toSet(), zone(target).toSet())
        assertEquals(37, zone(target).size)
    }

    //endregion
    //region Refusals

    @Test
    fun `the volley needs a target 2 to 15 tiles away, explored, and the attack of the turn`() {
        assertEquals("Too close: the target must be at least [2] tiles away", RocketVolleys.getCannotFireReason(katyusha, tile(1, 0)))
        assertEquals("The target is out of range", RocketVolleys.getCannotFireReason(katyusha, tile(16, 0)))
        assertNull(RocketVolleys.getCannotFireReason(katyusha, tile(15, 0)))
        assertNull(RocketVolleys.getCannotFireReason(katyusha, tile(2, 0)))
        tile(9, 0).setExplored(soviets, false)
        assertEquals("The target tile is not explored", RocketVolleys.getCannotFireReason(katyusha, tile(9, 0)))
        // A refused volley changes nothing
        assertThrows(RocketVolleys.RocketVolleyException::class.java) { RocketVolleys.fire(katyusha, tile(1, 0)) }
        assertEquals(0, katyusha.attacksThisTurn)

        RocketVolleys.fire(katyusha, tile(6, 0), ScriptedRockets(0))
        assertFalse(RocketVolleys.canFire(katyusha))
        assertEquals("This unit cannot fire any more this turn", RocketVolleys.getCannotFireReason(katyusha, tile(6, 0)))
        assertThrows(RocketVolleys.RocketVolleyException::class.java) { RocketVolleys.fire(katyusha, tile(6, 0)) }

        val artillery = game.addUnit("Artillery", soviets, tile(0, 1))
        assertEquals("This unit cannot fire volleys", RocketVolleys.getCannotFireReason(artillery, tile(6, 0)))
    }

    @Test
    fun `the Katyusha makes no normal attacks`() {
        game.addUnit("Warrior", enemy, tile(1, 0))
        soviets.cache.updateViewableTiles()
        assertTrue(TargetHelper.getAttackableEnemies(katyusha, katyusha.movement.getDistanceToTiles()).isEmpty())
    }

    @Test
    fun `the explored tiles in range form a ring 2 to 15 tiles away`() {
        val tiles = RocketVolleys.getTilesInFireRange(katyusha)
        assertTrue(tiles.all { katyusha.getTile().aerialDistanceTo(it) in 2..15 })
        assertFalse(tile(1, 0) in tiles)
        assertTrue(tile(15, 0) in tiles)
    }

    //endregion
    //region Hits

    @Test
    fun `every rocket deals exactly 30 to every enemy unit on its tile, whatever its strength`() {
        val target = tile(6, 0)
        val hitTile = tile(6, 1)
        val emptyTile = tile(6, -1)
        val infantry = game.addUnit("Infantry", enemy, hitTile)
        val worker = game.addUnit("Worker", enemy, hitTile)
        val warrior = game.addUnit("Warrior", enemy, tile(7, 0))
        // The first rocket on the infantry and the worker, all others on an empty tile
        val result = RocketVolleys.fire(katyusha, target,
            ScriptedRockets(indexIn(target, hitTile), *IntArray(11) { indexIn(target, emptyTile) }))
        assertEquals(12, result.rocketTiles.size)
        assertEquals(70, infantry.health)
        assertEquals(70, worker.health)
        assertEquals("missed", 100, warrior.health)
        assertEquals(2, result.hits)
        assertEquals(0, result.kills)
    }

    @Test
    fun `rockets on the same tile add up and kill`() {
        val target = tile(6, 0)
        val enemyUnit = game.addUnit("Infantry", enemy, target)
        enemyUnit.health = 50
        val result = RocketVolleys.fire(katyusha, target, ScriptedRockets(indexIn(target, target)))
        assertTrue(enemyUnit.isDestroyed)
        assertEquals(2, result.hits) // the other 10 rockets landed on the tile after the unit was gone
        assertEquals(1, result.kills)
        assertTrue(enemy.notifications.any { it.text == "A volley of [Katyusha] of [${soviets.civName}] hit us [2] times, units lost: [1]" })
        assertTrue(soviets.notifications.any { it.text == "[Katyusha] fired a volley of [12] rockets: hits: [2], destroyed: [1]" })
    }

    @Test
    fun `a city takes 30 per rocket but never drops below 1, its garrison is not hit`() {
        val enemyCity = game.addCity(enemy, tile(9, 0))
        val garrison = game.addUnit("Infantry", enemy, enemyCity.getCenterTile())
        enemyCity.health = 70
        val target = tile(9, 0)
        val result = RocketVolleys.fire(katyusha, target, ScriptedRockets(indexIn(target, target)))
        assertEquals(1, enemyCity.health)
        assertEquals(100, garrison.health)
        assertEquals(12, result.cityHits)
        assertEquals(0, result.kills)
        // A city among the hits gives 3 experience
        assertEquals(3, katyusha.promotions.XP)
    }

    @Test
    fun `own and neutral units are not hit, barbarians are`() {
        val target = tile(6, 0)
        val own = game.addUnit("Infantry", soviets, target)
        val neutralTile = tile(7, 0)
        val neutralUnit = game.addUnit("Worker", neutral, neutralTile)
        val barbarians = game.addBarbarianCiv()
        val barbarianTile = tile(6, 1)
        val barbarian = game.addUnit("Warrior", barbarians, barbarianTile)
        // (Air units cannot stand outside cities and carriers in a test map; on a city center only the city is hit anyway)

        // One rocket each on the own and the neutral unit, the other 10 on the barbarian
        val result = RocketVolleys.fire(katyusha, target,
            ScriptedRockets(indexIn(target, target), indexIn(target, neutralTile), indexIn(target, barbarianTile)))
        assertEquals(100, own.health)
        assertEquals(100, neutralUnit.health)
        assertTrue("barbarian destroyed by the 4th rocket", barbarian.isDestroyed)
        assertEquals(4, result.hits)
        assertEquals(1, result.kills)
    }

    @Test
    fun `the attack and the experience are settled once per volley`() {
        val target = tile(6, 0)
        game.addUnit("Infantry", enemy, target)
        katyusha.currentMovement = 2f
        RocketVolleys.fire(katyusha, target, ScriptedRockets(indexIn(target, target), indexIn(target, tile(6, 2))))
        assertEquals(1, katyusha.attacksThisTurn)
        assertEquals(0f, katyusha.currentMovement)
        assertEquals("+2 for a volley without a city", 2, katyusha.promotions.XP)
    }

    @Test
    fun `nothing hit - no experience, but the volley is spent`() {
        val result = RocketVolleys.fire(katyusha, tile(6, 0))
        assertEquals(0, result.hits)
        assertEquals(0, katyusha.promotions.XP)
        assertEquals(1, katyusha.attacksThisTurn)
        assertTrue(soviets.notifications.any { it.text == "[Katyusha] fired a volley of [12] rockets: no targets were hit" })
    }

    @Test
    fun `rockets of the default random land inside the zone`() {
        val target = tile(12, 0)
        val result = RocketVolleys.fire(katyusha, target)
        val zone = zone(target).toSet()
        assertEquals(12, result.rocketTiles.size)
        assertTrue(result.rocketTiles.all { it in zone })
        assertEquals(ZoneShape.AcrossFireLine, result.shape)
    }

    //endregion
    //region AI

    @Test
    fun `the AI fires at the largest visible group of enemies`() {
        soviets.viewableTiles = game.tileMap.values.toSet()
        game.addUnit("Infantry", enemy, tile(-9, 0)) // alone
        val group = listOf(tile(9, 0), tile(9, 1), tile(10, 1), tile(10, 0))
        for (groupTile in group) game.addUnit("Infantry", enemy, groupTile)

        assertTrue(RocketVolleys.aiTryVolley(katyusha))
        val target = game.tileMap[katyusha.attacksSinceTurnStart.last().x, katyusha.attacksSinceTurnStart.last().y]
        val zone = RocketVolleys.getZone(katyusha.getTile(), target).toSet()
        assertTrue("the group should be in the zone of $target", group.all { it in zone })
        assertFalse("fired once", RocketVolleys.aiTryVolley(katyusha))
    }

    @Test
    fun `the AI does not fire at what it does not see or at peace`() {
        val hidden = game.addUnit("Infantry", enemy, tile(9, 0))
        soviets.viewableTiles = setOf(katyusha.getTile())
        assertFalse("not visible", RocketVolleys.aiTryVolley(katyusha))
        soviets.viewableTiles = game.tileMap.values.toSet()
        game.addUnit("Infantry", neutral, tile(-9, 0))
        hidden.destroy()
        assertFalse("only a neutral unit is left", RocketVolleys.aiTryVolley(katyusha))
        assertEquals(0, katyusha.attacksThisTurn)
        assertNotNull(tile(-9, 0).militaryUnit)
    }

    //endregion
    //region The Rocket Artillery of every nation (edits after stage 8, pack 6)

    @Test
    fun `the Rocket Artillery of every nation fires the volley of the Katyusha with 8 rockets`() {
        val baseUnit = game.ruleset.units["Rocket Artillery"]!!
        assertNull("every nation", baseUnit.uniqueTo)
        assertTrue(RocketVolleys.firesVolley(baseUnit))
        assertTrue("no Indirect Fire: there is no normal attack", baseUnit.promotions.isEmpty())
        assertFalse("no bonus vs cities: there is no normal attack", baseUnit.uniques.any { it.contains("vs cities") })
        val launcher = game.addUnit("Rocket Artillery", enemy, tile(0, 5))
        val volley = RocketVolleys.getVolley(launcher)!!
        assertEquals(8, volley.rockets)
        assertEquals(2, volley.minDistance)
        assertEquals(15, volley.maxDistance)
        assertEquals(30, volley.damage)
        assertEquals("the Katyusha keeps its 12 rockets", 12, RocketVolleys.getVolley(katyusha)!!.rockets)
    }

    @Test
    fun `the Rocket Artillery of another nation fires 8 rockets at its enemies and makes no normal attacks`() {
        val launcher = game.addUnit("Rocket Artillery", enemy, tile(0, 5))
        val warrior = game.addUnit("Warrior", soviets, tile(0, 3))
        enemy.viewableTiles = game.tileMap.values.toSet()
        for (tile in game.tileMap.values) tile.setExplored(enemy, true)
        assertTrue(TargetHelper.getAttackableEnemies(launcher, launcher.movement.getDistanceToTiles()).isEmpty())

        val target = warrior.getTile()
        val zone = RocketVolleys.getZone(launcher.getTile(), target)
        val onWarrior = zone.indexOf(target)
        val empty = zone.indexOfFirst { it.getUnits().none() && !it.isCityCenter() }
        val result = RocketVolleys.fire(launcher, target, ScriptedRockets(onWarrior, onWarrior, empty))

        assertEquals(8, result.rocketTiles.size)
        assertEquals(2, result.hits)
        assertEquals(40, warrior.health)
        assertEquals(2, launcher.promotions.XP)
        assertFalse(RocketVolleys.canFire(launcher))
        assertTrue(enemy.notifications.any { it.text == "[Rocket Artillery] fired a volley of [8] rockets: hits: [2], destroyed: [0]" })
        assertTrue(soviets.notifications.any { it.text == "A volley of [Rocket Artillery] of [${enemy.civName}] hit us [2] times, units lost: [0]" })
    }

    @Test
    fun `the AI fires the volley of its Rocket Artillery too`() {
        val launcher = game.addUnit("Rocket Artillery", enemy, tile(0, 5))
        game.addUnit("Infantry", soviets, tile(0, 12))
        enemy.viewableTiles = game.tileMap.values.toSet()
        for (tile in game.tileMap.values) tile.setExplored(enemy, true)
        assertTrue(RocketVolleys.aiTryVolley(launcher))
        assertEquals(1, launcher.attacksThisTurn)
    }

    //endregion

    @Test
    fun `until its own icon is drawn the katyusha borrows the icon of the rocket artillery`() {
        val katyushaUnit = game.ruleset.units["Katyusha"]!!
        assertEquals("UnitIcons/Rocket Artillery",
            MissingUnitIcons.getReplacedUnitIconPath(katyushaUnit) { it == "UnitIcons/Rocket Artillery" })
        assertNull("the replaced unit has no icon either", MissingUnitIcons.getReplacedUnitIconPath(katyushaUnit) { false })
        assertNull("a unit that replaces nothing", MissingUnitIcons.getReplacedUnitIconPath(game.ruleset.units["Rocket Artillery"]!!) { true })
    }
}
