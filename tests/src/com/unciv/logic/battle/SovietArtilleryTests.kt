package com.unciv.logic.battle

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.AreaStrikes
import com.unciv.online.HealingBlocks
import com.unciv.online.Paradrops
import com.unciv.online.SovietUnits
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online (edits after stage 8, pack 5): the 4-tile zone, the healing blocks (scorched earth, statuses) and the Soviet guns of
 * Kirill - the B-4 howitzer (crew, minimum range, zone strike, scorched earth, ignores half the defense bonuses, fragile), the S-60
 * (far interception of paradrops, escort of tanks, damage vs air) and the ZiS-3 (no support for its targets, position, no attack after
 * moving, damage vs melee when defending). Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class SovietArtilleryTests {
    private val game = TestGame()
    private lateinit var soviets: Civilization
    private lateinit var enemy: Civilization

    @Before
    fun setUp() {
        game.makeHexagonalMap(12)
        soviets = game.addCiv(game.ruleset.nations["Soviet Union"]!!, isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings (not set up in tests)
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        soviets.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)
    private fun unit(name: String, civ: Civilization, at: Tile): MapUnit = game.addUnit(name, civ, at)

    /** A B-4 at the centre with 2 infantry on the first two neighbours (1 own military unit is its crew since pack 6) */
    private fun crewedB4(): MapUnit {
        val b4 = unit("B-4", soviets, tile(0, 0))
        val neighbors = tile(0, 0).neighbors.toList()
        unit("Infantry", soviets, neighbors[0])
        unit("Rifleman", soviets, neighbors[1])
        return b4
    }

    //region Definitions

    @Test
    fun `the three guns replace artillery, anti-aircraft and anti-tank guns`() {
        val b4 = game.ruleset.units["B-4"]!!
        assertEquals("Soviet Union", b4.uniqueTo)
        assertEquals("Artillery", b4.replaces)
        assertEquals(listOf(14, 34, 4, 2, 350), listOf(b4.strength, b4.rangedStrength, b4.range, b4.movement, b4.cost))
        assertEquals("Dynamite", b4.requiredTech)
        assertTrue(b4.promotions.contains("Indirect Fire"))

        val s60 = game.ruleset.units["S-60"]!!
        assertEquals("Anti-Aircraft Gun", s60.replaces)
        assertEquals(listOf(50, 2, 2, 425), listOf(s60.strength, s60.movement, s60.interceptRange, s60.cost))
        assertEquals("Ballistics", s60.requiredTech)

        val zis3 = game.ruleset.units["ZiS-3"]!!
        assertEquals("Anti-Tank Gun", zis3.replaces)
        assertEquals("Ranged Gunpowder", zis3.unitType)
        assertEquals(listOf(45, 55, 2, 1, 320), listOf(zis3.strength, zis3.rangedStrength, zis3.range, zis3.movement, zis3.cost))
        assertEquals("Combined Arms", zis3.requiredTech)
    }

    @Test
    fun `infantry is a tag of foot unit types`() {
        for (name in listOf("Warrior", "Swordsman", "Archer", "Musketman", "Infantry", "Scout", "Gatling Gun", "Red Army Soldier"))
            assertTrue("$name is infantry", game.ruleset.units[name]!!.matchesFilter("Infantry"))
        for (name in listOf("Horseman", "Tank", "Catapult", "Artillery", "Fighter", "Worker", "Great General"))
            assertFalse("$name is not infantry", game.ruleset.units[name]!!.matchesFilter("Infantry"))
    }

    //endregion
    //region The zone

    @Test
    fun `the zone is the target and three tiles behind it`() {
        val from = tile(0, 0)
        for (target in from.getTilesAtDistance(3) + from.getTilesAtDistance(1) + from.getTilesAtDistance(6)) {
            val zone = AreaStrikes.getZone(from, target)
            assertEquals(4, zone.toSet().size)
            assertEquals(target, zone.first())
            val distance = from.aerialDistanceTo(target)
            for (tile in zone) {
                assertTrue("$tile is not in front of the target ${target.position}", from.aerialDistanceTo(tile) >= distance)
                assertTrue("$tile is near the target ${target.position}", tile.aerialDistanceTo(target) <= 2)
                assertTrue("the zone is connected", zone.any { it != tile && it.aerialDistanceTo(tile) == 1 })
            }
            assertEquals("the same zone every time", zone, AreaStrikes.getZone(from, target))
        }
        assertEquals(listOf(from), AreaStrikes.getZone(from, from))
    }

    //endregion
    //region Healing blocks

    @Test
    fun `scorched earth lasts its turns for every civilization`() {
        game.gameInfo.turns = 5
        val target = tile(3, 3)
        // fired by the Soviets (first in the turn order): this round counts for everybody
        HealingBlocks.scorch(target, soviets, 2)
        assertEquals(2, HealingBlocks.getScorchedTurnsLeft(target, soviets))
        assertEquals(2, HealingBlocks.getScorchedTurnsLeft(target, enemy))
        game.gameInfo.turns = 6
        assertEquals(1, HealingBlocks.getScorchedTurnsLeft(target, enemy))
        game.gameInfo.turns = 7
        assertEquals(0, HealingBlocks.getScorchedTurnsLeft(target, enemy))
        assertFalse(HealingBlocks.isScorched(target, soviets))

        // fired by the enemy (second): the Soviets have already ended this round, their 2 turns start next round
        game.gameInfo.turns = 10
        HealingBlocks.scorch(target, enemy, 2)
        assertEquals(2, HealingBlocks.getScorchedTurnsLeft(target, enemy))
        assertEquals(2, HealingBlocks.getScorchedTurnsLeft(target, soviets))
        game.gameInfo.turns = 11
        assertEquals(1, HealingBlocks.getScorchedTurnsLeft(target, enemy))
        assertEquals(2, HealingBlocks.getScorchedTurnsLeft(target, soviets))
        game.gameInfo.turns = 12
        assertEquals(0, HealingBlocks.getScorchedTurnsLeft(target, enemy))
        assertEquals(1, HealingBlocks.getScorchedTurnsLeft(target, soviets))
        game.gameInfo.turns = 13
        assertEquals(0, HealingBlocks.getScorchedTurnsLeft(target, soviets))
    }

    @Test
    fun `no unit heals on scorched earth, own units too`() {
        val resting = unit("Infantry", soviets, tile(2, 0))
        val scorched = unit("Infantry", soviets, tile(-2, 0))
        resting.health = 50
        scorched.health = 50
        HealingBlocks.scorch(scorched.getTile(), soviets, 2)
        UnitTurnManager(resting).endTurn()
        UnitTurnManager(scorched).endTurn()
        assertTrue("normal healing", resting.health > 50)
        assertEquals("scorched earth", 50, scorched.health)
        assertEquals(0f, HealingBlocks.healingFactor(scorched), 0f)
    }

    @Test
    fun `scorched earth blocks the recovery protocol and the repair by swarms`() {
        val mechanites = game.addCiv(game.ruleset.nations["Mechanites"]!!, isPlayer = true)
        val tank = unit("Tank", mechanites, tile(5, 0))
        unit("Large Swarm", mechanites, tile(6, 0))
        tank.health = 50
        tank.currentMovement = 0f // moved: no normal healing
        HealingBlocks.scorch(tank.getTile(), soviets, 2)
        UnitTurnManager(tank).endTurn()
        assertEquals("neither the protocol nor the swarm heals", 50, tank.health)

        val free = unit("Tank", mechanites, tile(-5, 0))
        unit("Large Swarm", mechanites, tile(-6, 0))
        free.health = 50
        free.currentMovement = 0f
        UnitTurnManager(free).endTurn()
        assertEquals("protocol 10 + large swarm 30", 90, free.health)
    }

    @Test
    fun `statuses block or halve healing for their turns`() {
        val blocked = unit("Infantry", soviets, tile(2, 0))
        val halved = unit("Infantry", soviets, tile(-2, 0))
        val normal = unit("Infantry", soviets, tile(0, 3))
        for (unit in listOf(blocked, halved, normal)) unit.health = 50
        HealingBlocks.blockHealing(blocked, 1)
        HealingBlocks.halveHealing(halved, 1)
        // the turn of the hit ends, then the next turn of the hit units starts: the block is still on for its end
        for (unit in listOf(blocked, halved, normal)) UnitTurnManager(unit).startTurn()
        for (unit in listOf(blocked, halved, normal)) UnitTurnManager(unit).endTurn()
        val healed = normal.health - 50
        assertTrue(healed > 0)
        assertEquals(50, blocked.health)
        assertEquals(50 + Math.round(healed * 0.5f), halved.health)
        // one turn later the statuses are gone
        for (unit in listOf(blocked, halved)) UnitTurnManager(unit).startTurn()
        assertFalse(blocked.hasStatus(HealingBlocks.NO_HEALING))
        assertFalse(halved.hasStatus(HealingBlocks.HALF_HEALING))
        assertEquals(1f, HealingBlocks.healingFactor(blocked), 0f)
    }

    //endregion
    //region B-4

    @Test
    fun `one own military unit of any type on an adjacent tile is enough for the B-4`() {
        // Pack 6 of the edits (Kirill, 2026-12-07): it was 2 own infantry
        assertTrue(game.ruleset.units["B-4"]!!.uniques.contains("Can only attack with [1] own [Military] units on adjacent tiles"))
        val b4 = unit("B-4", soviets, tile(0, 0))
        val neighbors = tile(0, 0).neighbors.toList()
        assertFalse(b4.canAttack())
        assertEquals("Needs a crew: [0]/[1] own [Military] units on adjacent tiles", SovietUnits.getCannotAttackReason(b4))
        assertEquals(listOf("Crew: [0]/[1]"), SovietUnits.getStatusLines(b4))
        unit("Infantry", enemy, neighbors[2])
        unit("Worker", soviets, neighbors[1])
        assertFalse("enemy units and civilians are no crew", b4.canAttack())
        unit("Tank", soviets, neighbors[0])
        assertTrue("a tank is enough", b4.canAttack())
        assertNull(SovietUnits.getCannotAttackReason(b4))
        assertEquals(listOf("Crew: [1]/[1]"), SovietUnits.getStatusLines(b4))
    }

    @Test
    fun `the B-4 cannot hit targets closer than 2 tiles`() {
        val b4 = crewedB4()
        val neighbors = tile(0, 0).neighbors.toList()
        val close = unit("Infantry", enemy, neighbors[2])
        val far = unit("Infantry", enemy, tile(0, 0).getTilesAtDistance(2).first { it.aerialDistanceTo(neighbors[0]) == 1 })
        assertTrue(SovietUnits.isTooClose(b4, b4.getTile(), close.getTile()))
        assertFalse(SovietUnits.isTooClose(b4, b4.getTile(), far.getTile()))
        val targets = TargetHelper.getAttackableEnemies(b4, b4.movement.getDistanceToTiles(),
            tilesToCheck = listOf(close.getTile(), far.getTile()), stayOnTile = true).map { it.tileToAttack }
        assertEquals(listOf(far.getTile()), targets.distinct())
    }

    @Test
    fun `B-4 can hit four tiles away but not five`() {
        val b4 = crewedB4()
        val atFour = unit("Infantry", enemy, tile(4, 0))
        val atFive = unit("Infantry", enemy, tile(5, 0))
        // Both enemies are spotted, so sight does not limit the range of indirect fire.
        soviets.viewableTiles += setOf(atFour.getTile(), atFive.getTile())
        assertTrue(atFour.isVisibleTo(soviets) && atFive.isVisibleTo(soviets))
        val targets = TargetHelper.getAttackableEnemies(b4, b4.movement.getDistanceToTiles(),
            tilesToCheck = listOf(atFour.getTile(), atFive.getTile()), stayOnTile = true)
        assertEquals(listOf(atFour.getTile()), targets.map { it.tileToAttack }.distinct())
    }

    @Test
    fun `a B-4 strike hits every enemy in the zone and scorches it`() {
        val b4 = crewedB4()
        val target = tile(0, 0).getTilesAtDistance(3).first()
        val zone = AreaStrikes.getZone(b4.getTile(), target)
        val defender = unit("Infantry", enemy, zone[0])
        val second = unit("Infantry", enemy, zone[1])
        val third = unit("Tank", enemy, zone[2])
        val own = unit("Infantry", soviets, zone[3])
        val outside = unit("Infantry", enemy, tile(0, 0).getTilesAtDistance(6).first())

        Battle.attack(MapUnitCombatant(b4), MapUnitCombatant(defender))

        assertTrue(defender.health < 100)
        assertTrue("the zone strike hits ${second.name}", second.health < 100)
        assertTrue("the zone strike hits ${third.name}", third.health < 100)
        assertEquals("own units are not hit", 100, own.health)
        assertEquals(100, outside.health)
        for (tile in zone) {
            assertTrue(HealingBlocks.isScorched(tile, enemy))
            assertTrue(HealingBlocks.isScorched(tile, soviets))
        }
        assertFalse(HealingBlocks.isScorched(outside.getTile(), enemy))
        assertTrue(soviets.notifications.any { it.text == "[B-4] also hit [2] enemy units in its zone, destroyed: [0]" })
        assertTrue(enemy.notifications.any { it.text == "[B-4] of [${soviets.civName}] left scorched earth: no unit heals there for [2] turns" })
        assertEquals("the attack counts once", 1, b4.attacksThisTurn)
    }

    @Test
    fun `the B-4 ignores half of the terrain and fortification bonuses`() {
        val b4 = crewedB4()
        val artillery = unit("Artillery", soviets, tile(5, 5))
        val position = tile(0, 0).getTilesAtDistance(3).first().position
        game.setTileFeatures(position, "Hill")
        val defender = unit("Infantry", enemy, game.getTile(position))
        defender.fortify()
        defender.turnsFortified = 2
        val normal = BattleDamage.getDefenceModifiers(MapUnitCombatant(artillery), MapUnitCombatant(defender), defender.getTile())
        val byB4 = BattleDamage.getDefenceModifiers(MapUnitCombatant(b4), MapUnitCombatant(defender), b4.getTile())
        assertEquals(25, normal["Tile"])
        assertEquals(12, byB4["Tile"])
        assertEquals(40, normal["Fortification"])
        assertEquals(20, byB4["Fortification"])
    }

    @Test
    fun `the B-4 takes double damage`() {
        val b4 = crewedB4()
        val artillery = unit("Artillery", soviets, tile(5, 5))
        val attacker = MapUnitCombatant(unit("Infantry", enemy, tile(0, 0).getTilesAtDistance(2).first()))
        assertEquals(2f, BattleDamage.getDamageDealtFactor(attacker, MapUnitCombatant(b4), CombatAction.Attack), 0.001f)
        assertEquals(2f, BattleDamage.getDamageDealtFactor(attacker, MapUnitCombatant(b4), CombatAction.Defend), 0.001f)
        assertEquals(1f, BattleDamage.getDamageDealtFactor(attacker, MapUnitCombatant(artillery), CombatAction.Attack), 0.001f)
    }

    //endregion
    //region S-60

    @Test
    fun `the S-60 intercepts paradrops farther with 30 percent`() {
        val s60 = unit("S-60", soviets, tile(0, 0))
        val aaGun = unit("Anti-Aircraft Gun", soviets, tile(-8, 0))
        val near = tile(0, 0).getTilesAtDistance(2).first()
        val far = tile(0, 0).getTilesAtDistance(4).first { it.aerialDistanceTo(aaGun.getTile()) > 4 }
        val tooFar = tile(0, 0).getTilesAtDistance(5).first { it.aerialDistanceTo(aaGun.getTile()) > 4 }
        assertEquals(100, SovietUnits.getParadropInterceptChance(s60, near))
        assertEquals(30, SovietUnits.getParadropInterceptChance(s60, far))
        assertEquals(0, SovietUnits.getParadropInterceptChance(s60, tooFar))
        assertEquals(0, SovietUnits.getParadropInterceptChance(aaGun, tile(-8, 0).getTilesAtDistance(3).first()))

        val paratrooper = unit("Paratrooper", enemy, tile(8, 0))
        assertEquals(s60, Paradrops.findInterceptor(paratrooper, far))
        assertNull(Paradrops.findInterceptor(paratrooper, tooFar))
        s60.attacksThisTurn = 1 // its interception is spent
        assertEquals(0, SovietUnits.getParadropInterceptChance(s60, far))
    }

    @Test
    fun `the S-60 escorts adjacent tanks against air attacks`() {
        unit("S-60", soviets, tile(0, 0))
        val neighbors = tile(0, 0).neighbors.toList()
        val tank = unit("Tank", soviets, neighbors[0])
        val infantry = unit("Infantry", soviets, neighbors[1])
        val farTank = unit("Tank", soviets, tile(0, 0).getTilesAtDistance(2).first())
        game.addCity(enemy, tile(8, 0))
        val bomber = MapUnitCombatant(unit("Bomber", enemy, tile(8, 0)))
        val melee = MapUnitCombatant(unit("Infantry", enemy, tile(6, 0)))

        assertEquals(25, BattleDamage.getDefenceModifiers(bomber, MapUnitCombatant(tank), tank.getTile())["S-60"])
        assertEquals(0, BattleDamage.getDefenceModifiers(melee, MapUnitCombatant(tank), tank.getTile())["S-60"])
        assertEquals(0, BattleDamage.getDefenceModifiers(bomber, MapUnitCombatant(infantry), infantry.getTile())["S-60"])
        assertEquals(0, BattleDamage.getDefenceModifiers(bomber, MapUnitCombatant(farTank), farTank.getTile())["S-60"])
        // the escort is no attack bonus
        assertEquals(0, BattleDamage.getAttackModifiers(MapUnitCombatant(tank), bomber, tank.getTile())["S-60"])
    }

    @Test
    fun `the S-60 deals double damage to aircraft and attacks only helicopters`() {
        val s60 = MapUnitCombatant(unit("S-60", soviets, tile(0, 0)))
        game.addCity(enemy, tile(8, 0))
        val bomber = MapUnitCombatant(unit("Bomber", enemy, tile(8, 0)))
        val infantry = MapUnitCombatant(unit("Infantry", enemy, tile(6, 0)))
        assertEquals(2f, BattleDamage.getDamageDealtFactor(s60, bomber, CombatAction.Attack), 0.001f)
        assertEquals(1f, BattleDamage.getDamageDealtFactor(s60, infantry, CombatAction.Attack), 0.001f)
        assertEquals(listOf("Helicopter"), s60.unit.getMatchingUniques(UniqueType.CanOnlyAttackUnits).map { it.params[0] }.toList())
        assertEquals(100, s60.unit.interceptDamagePercentBonus())
    }

    //endregion
    //region ZiS-3

    @Test
    fun `the targets of the ZiS-3 get no support from generals`() {
        val zis3 = MapUnitCombatant(unit("ZiS-3", soviets, tile(0, 0)))
        val artillery = MapUnitCombatant(unit("Artillery", soviets, tile(0, -2)))
        val defenderTile = tile(0, 0).getTilesAtDistance(2).first()
        val defender = MapUnitCombatant(unit("Infantry", enemy, defenderTile))
        unit("Great General", enemy, defenderTile)
        val withSupport = BattleDamage.getDefenceModifiers(artillery, defender, artillery.getTile())
        val withoutSupport = BattleDamage.getDefenceModifiers(zis3, defender, zis3.getTile())
        assertEquals(15, withSupport.values.sum() - withoutSupport.values.sum())
    }

    @Test
    fun `the ZiS-3 in position deals and resists more`() {
        val zis3 = unit("ZiS-3", soviets, tile(0, 0))
        val tank = MapUnitCombatant(unit("Tank", enemy, tile(0, 0).getTilesAtDistance(2).first()))
        val swordsman = MapUnitCombatant(unit("Swordsman", enemy, tile(0, 0).neighbors.first()))
        val zis3Combatant = MapUnitCombatant(zis3)
        assertFalse(SovietUnits.isInPosition(zis3))
        assertEquals(listOf("Not in position yet"), SovietUnits.getStatusLines(zis3))
        assertEquals(1f, BattleDamage.getDamageDealtFactor(zis3Combatant, tank, CombatAction.Attack), 0.001f)
        assertEquals(0, BattleDamage.getDefenceModifiers(swordsman, zis3Combatant, swordsman.getTile()).values.sum())
        assertEquals("+150% vs armored, in defense too", 150,
            BattleDamage.getDefenceModifiers(tank, zis3Combatant, tank.getTile()).values.sum())

        UnitTurnManager(zis3).endTurn()
        assertTrue(SovietUnits.isInPosition(zis3))
        assertEquals(listOf("In position"), SovietUnits.getStatusLines(zis3))
        assertEquals(1.3f, BattleDamage.getDamageDealtFactor(zis3Combatant, tank, CombatAction.Attack), 0.001f)
        assertEquals(20, BattleDamage.getDefenceModifiers(swordsman, zis3Combatant, swordsman.getTile()).values.sum())
        assertEquals(170, BattleDamage.getDefenceModifiers(tank, zis3Combatant, tank.getTile()).values.sum())
    }

    @Test
    fun `the ZiS-3 cannot attack after moving and only from its tile`() {
        val zis3 = unit("ZiS-3", soviets, tile(0, 0))
        val near = unit("Infantry", enemy, tile(0, 0).getTilesAtDistance(2).first())
        val moveTo = tile(0, 0).neighbors.first { it.aerialDistanceTo(near.getTile()) == 3 }
        val far = unit("Infantry", enemy, tile(0, 0).getTilesAtDistance(3).first { it.aerialDistanceTo(moveTo) == 2 })
        val targets = TargetHelper.getAttackableEnemies(zis3, zis3.movement.getDistanceToTiles(),
            tilesToCheck = listOf(near.getTile(), far.getTile())).map { it.tileToAttack }.distinct()
        assertEquals("no move-then-attack", listOf(near.getTile()), targets)

        zis3.movement.moveToTile(moveTo)
        assertEquals(moveTo, zis3.getTile())
        assertFalse(zis3.canAttack())
        assertEquals("Cannot attack after moving this turn", SovietUnits.getCannotAttackReason(zis3))
        assertEquals(listOf("Moved this turn: cannot attack"), SovietUnits.getStatusLines(zis3))

        UnitTurnManager(zis3).endTurn()
        UnitTurnManager(zis3).startTurn()
        assertTrue(zis3.canAttack())
        assertFalse("a turn after moving it is not in position yet", SovietUnits.isInPosition(zis3))
    }

    @Test
    fun `the ZiS-3 deals more damage to melee attackers`() {
        val zis3 = MapUnitCombatant(unit("ZiS-3", soviets, tile(0, 0)))
        val swordsman = MapUnitCombatant(unit("Swordsman", enemy, tile(0, 0).neighbors.first()))
        val archer = MapUnitCombatant(unit("Archer", enemy, tile(0, 0).getTilesAtDistance(2).first()))
        assertEquals(1.75f, BattleDamage.getDamageDealtFactor(zis3, swordsman, CombatAction.Defend), 0.001f)
        assertEquals(1f, BattleDamage.getDamageDealtFactor(zis3, archer, CombatAction.Defend), 0.001f)
        assertEquals(1f, BattleDamage.getDamageDealtFactor(zis3, swordsman, CombatAction.Attack), 0.001f)
    }

    //endregion
}
