package com.unciv.logic.battle

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.logic.map.mapunit.actions.UnitActions
import com.unciv.logic.map.tile.RoadStatus
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitActionType
import com.unciv.online.MissingUnitIcons
import com.unciv.online.MissileDefense
import com.unciv.online.Paradrops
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
 * Unciv Online (edits after stage 8, pack 2): the Soviet Diversant (paradrop up to 20 tiles, pillage on landing, one free pillage
 * per turn, +200% vs cities, destroyed after attacking a city) and the interception of every paradrop by enemy anti-aircraft
 * (-40 HP and no movement until the end of the turn, shot down with 40 HP or less). Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class ParadropTests {
    private val game = TestGame()
    private lateinit var soviets: Civilization
    private lateinit var enemy: Civilization
    private lateinit var neutral: Civilization
    private lateinit var sovietCity: City
    private lateinit var enemyCity: City
    private lateinit var diversant: MapUnit

    /** A [Random] whose `nextInt` always returns [value] - the roll of the interception */
    private class FixedRoll(private val value: Int) : Random() {
        override fun nextBits(bitCount: Int): Int = throw IllegalStateException("unexpected nextBits")
        @Suppress("purity") override fun nextInt(until: Int): Int = value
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

        sovietCity = game.addCity(soviets, tile(-8, 0))
        enemyCity = game.addCity(enemy, tile(8, 0))
        diversant = game.addUnit("Diversant", soviets, tile(-7, 0))

        soviets.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
        soviets.getDiplomacyManagerOrMeet(neutral)
        soviets.cache.updateViewableTiles()
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)

    /** Gives [target] to the enemy city and puts a Farm on it */
    private fun enemyFarm(target: Tile): Tile {
        enemyCity.expansion.takeOwnership(target)
        target.setImprovement("Farm")
        return target
    }

    /** Paradrops [unit] onto [target] the way the player does: the action, then the move */
    private fun paradrop(unit: MapUnit, target: Tile) {
        assertTrue("the paradrop action is available", UnitActions.invokeUnitAction(unit, UnitActionType.Paradrop))
        assertTrue(unit.isPreparingParadrop())
        unit.movement.moveToTile(target)
    }

    private fun lastNotification(civ: Civilization): String = civ.notifications.last().text

    @Test
    fun diversantIsAnExtraSovietUnitOfFlight() {
        val baseUnit = game.ruleset.units["Diversant"]!!
        assertEquals("Soviet Union", baseUnit.uniqueTo)
        assertNull("the Paratrooper stays", baseUnit.replaces)
        assertEquals("Flight", baseUnit.requiredTech)
        assertEquals(250, baseUnit.cost)
        assertEquals(35, baseUnit.strength)
        assertEquals(2, baseUnit.movement)
        assertNotNull(game.ruleset.units["Paratrooper"])
        assertEquals(1, Paradrops.getFreePillagesPerTurn(diversant))
        assertTrue(Paradrops.aiShouldAvoid(baseUnit))
        assertFalse(Paradrops.aiShouldAvoid(game.ruleset.units["Paratrooper"]!!))
    }

    @Test
    fun diversantParadropsUpTo20Tiles() {
        assertTrue(UnitActions.invokeUnitAction(diversant, UnitActionType.Paradrop))
        assertEquals(20, diversant.cache.paradropDestinationTileFilters["Land"])
    }

    @Test
    fun landingPillagesTheEnemyFarmForFree() {
        val target = enemyFarm(tile(7, 0))
        paradrop(diversant, target)

        assertEquals(target, diversant.getTile())
        assertTrue(target.improvementIsPillaged)
        assertEquals("the paradrop spends 1 movement, the pillage none", 1f, diversant.currentMovement, 0.01f)
        assertEquals("the pillage on landing does not count", 0, diversant.freePillagesUsed)
        assertTrue(enemy.notifications.any { it.text == "An enemy [Diversant] has pillaged our [Farm]" })
    }

    @Test
    fun landingOnARoadOnlyPillagesTheRoad() {
        val target = tile(7, 1)
        enemyCity.expansion.takeOwnership(target)
        target.setRoadStatus(RoadStatus.Road, enemy)
        paradrop(diversant, target)

        assertTrue(target.roadIsPillaged)
        assertEquals(1f, diversant.currentMovement, 0.01f)
    }

    @Test
    fun landingOnAnUnownedFarmDoesNotPillageIt() {
        val target = tile(0, 0)
        target.setImprovement("Farm")
        paradrop(diversant, target)

        assertEquals(target, diversant.getTile())
        assertFalse(target.improvementIsPillaged)
    }

    @Test
    fun theParatrooperDoesNotPillageOnLanding() {
        val paratrooper = game.addUnit("Paratrooper", soviets, tile(-7, 1))
        val target = tile(-4, 1)
        enemyCity.expansion.takeOwnership(target)
        target.setImprovement("Farm")
        paradrop(paratrooper, target)

        assertEquals(target, paratrooper.getTile())
        assertFalse(target.improvementIsPillaged)
        assertEquals(0, Paradrops.getFreePillagesPerTurn(paratrooper))
    }

    @Test
    fun oneFreePillagePerTurnThenPillageSpendsMovement() {
        val first = enemyFarm(tile(7, 1))
        val second = enemyFarm(tile(6, 1))
        diversant.removeFromTile()
        diversant.putInTile(first)
        diversant.currentMovement = 2f

        assertTrue(UnitActions.invokeUnitAction(diversant, UnitActionType.Pillage))
        assertTrue(first.improvementIsPillaged)
        assertEquals("the first pillage is free", 2f, diversant.currentMovement, 0.01f)
        assertEquals(1, diversant.freePillagesUsed)
        assertEquals(0, Paradrops.getFreePillagesLeft(diversant))

        diversant.removeFromTile()
        diversant.putInTile(second)
        assertTrue(UnitActions.invokeUnitAction(diversant, UnitActionType.Pillage))
        assertTrue(second.improvementIsPillaged)
        assertEquals("the second one spends movement", 1f, diversant.currentMovement, 0.01f)

        val clone = diversant.clone()
        assertEquals("the counter is saved with the game", 1, clone.freePillagesUsed)
        UnitTurnManager(diversant).startTurn()
        assertEquals("a new turn gives the free pillage back", 0, diversant.freePillagesUsed)
        assertEquals(1, Paradrops.getFreePillagesLeft(diversant))
    }

    @Test
    fun antiAircraftHitsTheParadrop() {
        val target = enemyFarm(tile(7, 0))
        val antiAircraft = game.addUnit("Anti-Aircraft Gun", enemy, tile(6, 1)) // range 2, 100%
        paradrop(diversant, target)

        assertEquals("it still lands", target, diversant.getTile())
        assertEquals(100 - Paradrops.INTERCEPTION_DAMAGE, diversant.health)
        assertEquals("no movement until the end of the turn", 0f, diversant.currentMovement, 0.01f)
        assertFalse("no pillage after an interception", target.improvementIsPillaged)
        assertEquals("the interception is spent", 1, antiAircraft.attacksThisTurn)
        assertEquals(2, antiAircraft.promotions.XP)
        assertEquals("Our [Diversant] was hit during the paradrop by unknown anti-aircraft: [-40] HP, it cannot move this turn",
            lastNotification(soviets))
        assertFalse("an unseen interceptor's icon would give its type away",
            soviets.notifications.last().icons.contains("Anti-Aircraft Gun"))
        assertTrue(lastNotification(enemy).startsWith("Our [Anti-Aircraft Gun] hit an enemy paradrop: [Diversant]"))
        assertFalse(diversant.isDestroyed)
        // No pillage this turn: no movement left
        assertNull(UnitActions.getUnitActions(diversant, UnitActionType.Pillage).firstOrNull()?.action)
    }

    @Test
    fun aVisibleInterceptorIsNamed() {
        soviets.viewableTiles = game.tileMap.values.toSet()
        game.addUnit("Anti-Aircraft Gun", enemy, tile(6, 1))
        paradrop(diversant, tile(7, 0))
        assertEquals("Our [Diversant] was hit during the paradrop by [Anti-Aircraft Gun] ([${enemy.civName}]): [-40] HP, it cannot move this turn",
            lastNotification(soviets))
        assertTrue(soviets.notifications.last().icons.contains("Anti-Aircraft Gun"))
    }

    @Test
    fun aParadropWith40HpOrLessIsShotDown() {
        val origin = diversant.getTile()
        diversant.health = 40
        game.addUnit("Anti-Aircraft Gun", enemy, tile(6, 1))
        paradrop(diversant, enemyFarm(tile(7, 0)))

        assertTrue(diversant.isDestroyed)
        assertFalse(soviets.units.getCivUnits().contains(diversant))
        assertFalse("did not land", tile(7, 0).getUnits().contains(diversant))
        assertFalse(origin.getUnits().contains(diversant))
        assertFalse(tile(7, 0).improvementIsPillaged)
        assertEquals("Our [Diversant] was shot down during the paradrop by unknown anti-aircraft", lastNotification(soviets))
    }

    @Test
    fun aMissedInterceptionSpendsTheInterceptionOnly() {
        val target = tile(7, 0)
        val gun = game.addUnit("Anti-Aircraft Gun", enemy, tile(6, 1))
        val origin = diversant.getTile()
        val missed = Paradrops.beforeLanding(diversant, origin, target, FixedRoll(100))!!
        assertFalse(missed.hit)
        assertEquals(100, diversant.health)
        assertEquals(1, gun.attacksThisTurn)
        assertEquals(0, gun.promotions.XP)

        // The interception of this turn is spent: nobody else covers the tile
        assertNull(Paradrops.findInterceptor(diversant, target))
    }

    @Test
    fun theRollIsComparedWithTheChance() {
        val halfChance = game.createBaseUnit("Gunpowder", "[50]% chance to intercept air attacks").apply { interceptRange = 2; strength = 10 }
        game.addUnit(halfChance.name, enemy, tile(6, 1))
        val target = tile(7, 0)
        assertFalse(Paradrops.beforeLanding(diversant, diversant.getTile(), target, FixedRoll(50))!!.hit)
        val other = game.addUnit(halfChance.name, enemy, tile(6, 0))
        val hit = Paradrops.beforeLanding(diversant, diversant.getTile(), target, FixedRoll(49))!!
        assertTrue(hit.hit)
        assertEquals(other, hit.interceptor)
        assertEquals(60, diversant.health)
    }

    @Test
    fun theBestInterceptorFiresFirst() {
        val halfChance = game.createBaseUnit("Gunpowder", "[50]% chance to intercept air attacks").apply { interceptRange = 2; strength = 10 }
        game.addUnit(halfChance.name, enemy, tile(6, 0))
        val gun = game.addUnit("Anti-Aircraft Gun", enemy, tile(6, 1))
        assertEquals(gun, Paradrops.findInterceptor(diversant, tile(7, 0)))
    }

    @Test
    fun noInterceptionOutOfRangeOrAtPeace() {
        val target = tile(7, 0)
        game.addUnit("Anti-Aircraft Gun", enemy, tile(4, 0)) // 3 tiles away, range 2
        game.addUnit("Anti-Aircraft Gun", neutral, tile(7, 1)) // in range, but at peace
        assertNull(Paradrops.findInterceptor(diversant, target))
        paradrop(diversant, enemyFarm(target))
        assertEquals(100, diversant.health)
        assertTrue(target.improvementIsPillaged)
    }

    // Pack 6 of the edits (2026-12-07): the ABMs of the "Dome" intercept paradrops with their missile defense chance

    @Test
    fun missileDefenseInterceptsParadropsWithItsChance() {
        val ultima = game.addUnit("ABM Ultima", enemy, tile(7, 1)) // 90%, range 14, 1 + 5 interceptions
        val target = tile(7, 0)
        assertEquals(90, Paradrops.getInterceptChance(ultima, target))
        assertEquals(ultima, Paradrops.findInterceptor(diversant, target))

        val hit = Paradrops.beforeLanding(diversant, diversant.getTile(), target, FixedRoll(89))!!
        assertTrue(hit.hit)
        assertEquals(ultima, hit.interceptor)
        assertEquals(90, hit.chance)
        assertEquals(100 - Paradrops.INTERCEPTION_DAMAGE, diversant.health)
        assertEquals("one interception of the ABM is spent", 1, ultima.attacksThisTurn)
        assertEquals(5, MissileDefense.interceptionsLeft(ultima))
        assertEquals(2, ultima.promotions.XP)
        assertTrue(lastNotification(enemy).startsWith("Our [ABM Ultima] hit an enemy paradrop: [Diversant]"))
        assertEquals("Our [Diversant] was hit during the paradrop by unknown anti-aircraft: [-40] HP, it cannot move this turn",
            lastNotification(soviets))
    }

    @Test
    fun aParadropIntoMissileDefenseLandsWithoutMovementAndPillage() {
        game.addUnit("ABM Edge", enemy, tile(6, 1)) // 60%, range 2
        val target = enemyFarm(tile(7, 0))
        val origin = diversant.getTile()
        val interception = Paradrops.beforeLanding(diversant, origin, target, FixedRoll(59))
        assertTrue(interception!!.hit)
        diversant.removeFromTile()
        diversant.putInTile(target)
        Paradrops.afterLanding(diversant, target, interception)
        assertEquals(0f, diversant.currentMovement, 0.01f)
        assertFalse("no pillage after an interception", target.improvementIsPillaged)
    }

    @Test
    fun aMissedMissileDefenseInterceptionSpendsAnInterception() {
        val center = game.addUnit("ABM Center", enemy, tile(7, 1)) // 75%, 1 + 3 interceptions
        val missed = Paradrops.beforeLanding(diversant, diversant.getTile(), tile(7, 0), FixedRoll(75))!!
        assertFalse(missed.hit)
        assertEquals(100, diversant.health)
        assertEquals(1, center.attacksThisTurn)
        assertEquals(3, MissileDefense.interceptionsLeft(center))
        assertEquals("it may still intercept the next paradrop", center, Paradrops.findInterceptor(diversant, tile(7, 0)))
    }

    @Test
    fun aParadropIntoMissileDefenseWith40HpIsShotDown() {
        diversant.health = 40
        game.addUnit("ABM Ultima", enemy, tile(7, 1))
        val shotDown = Paradrops.beforeLanding(diversant, diversant.getTile(), tile(7, 0), FixedRoll(0))!!
        assertTrue(shotDown.destroyed)
        assertTrue(diversant.isDestroyed)
        assertEquals("Our [Diversant] was shot down during the paradrop by unknown anti-aircraft", lastNotification(soviets))
    }

    @Test
    fun theBestChanceFiresAmongAntiAircraftAndMissileDefense() {
        val target = tile(7, 0)
        val gun = game.addUnit("Anti-Aircraft Gun", enemy, tile(6, 1)) // 100%
        val edge = game.addUnit("ABM Edge", enemy, tile(8, 1)) // 60%
        assertEquals(gun, Paradrops.findInterceptor(diversant, target))
        // Only one interceptor fires per paradrop
        Paradrops.beforeLanding(diversant, diversant.getTile(), target, FixedRoll(0))
        assertEquals(1, gun.attacksThisTurn)
        assertEquals(0, edge.attacksThisTurn)

        gun.destroy()
        val halfChance = game.createBaseUnit("Gunpowder", "[50]% chance to intercept air attacks").apply { interceptRange = 2; strength = 10 }
        game.addUnit(halfChance.name, enemy, tile(6, 0))
        assertEquals("60% of the ABM beats 50% of the anti-aircraft", edge, Paradrops.findInterceptor(diversant, target))
    }

    @Test
    fun missileDefenseOutOfRangeSpentOrAtPeaceDoesNotIntercept() {
        val target = tile(7, 0)
        val edge = game.addUnit("ABM Edge", enemy, tile(4, 0)) // 3 tiles away, range 2
        assertEquals(0, Paradrops.getInterceptChance(edge, target))
        game.addUnit("ABM Ultima", neutral, tile(7, 1)) // in range, but at peace
        assertNull(Paradrops.findInterceptor(diversant, target))

        val spent = game.addUnit("ABM Edge", enemy, tile(6, 1))
        spent.attacksThisTurn = MissileDefense.interceptionsPerTurn(spent) // 1 + 1, all spent on missiles this turn
        assertNull(Paradrops.findInterceptor(diversant, target))
        spent.attacksThisTurn = 1
        assertEquals(spent, Paradrops.findInterceptor(diversant, target))
    }

    @Test
    fun theParatrooperIsInterceptedToo() {
        val paratrooper = game.addUnit("Paratrooper", soviets, tile(-7, 1))
        val target = tile(-4, 1)
        game.addUnit("Anti-Aircraft Gun", enemy, tile(-3, 1))
        paradrop(paratrooper, target)

        assertEquals(target, paratrooper.getTile())
        assertEquals(60, paratrooper.health)
        assertEquals(0f, paratrooper.currentMovement, 0.01f)
    }

    @Test
    fun aMineOnTheLandingTileGoesOff() {
        val target = tile(0, 1)
        target.mineOwner = enemy.civID
        paradrop(diversant, target)

        assertEquals(target, diversant.getTile())
        assertNull("the mine is gone", target.mineOwner)
        assertTrue(diversant.health < 100)
        assertEquals(0f, diversant.currentMovement, 0.01f)
    }

    @Test
    fun diversantGetsPlus200PercentAgainstCities() {
        diversant.removeFromTile()
        diversant.putInTile(tile(7, 0))
        val modifiers = BattleDamage.getAttackModifiers(MapUnitCombatant(diversant), CityCombatant(enemyCity), tile(7, 0))
        assertTrue("modifiers $modifiers", modifiers.values.contains(200))
    }

    @Test
    fun diversantIsDestroyedAfterAttackingACityAndDoesNotCaptureIt() {
        diversant.removeFromTile()
        diversant.putInTile(tile(7, 0))
        diversant.currentMovement = 2f
        val cityHealth = enemyCity.health
        Battle.attack(MapUnitCombatant(diversant), CityCombatant(enemyCity))

        assertTrue(enemyCity.health < cityHealth)
        assertEquals("not captured", enemy, enemyCity.civ)
        assertTrue(diversant.isDestroyed)
        assertFalse(soviets.units.getCivUnits().contains(diversant))
        assertTrue(soviets.notifications.any { it.text == "Our [Diversant] was lost in the attack on [${enemyCity.name}]" })
    }

    @Test
    fun diversantSurvivesAttackingAUnit() {
        diversant.removeFromTile()
        diversant.putInTile(tile(5, 0))
        diversant.currentMovement = 2f
        val warrior = game.addUnit("Warrior", enemy, tile(5, 1))
        Battle.attack(MapUnitCombatant(diversant), MapUnitCombatant(warrior))

        assertFalse(diversant.isDestroyed)
        assertTrue(soviets.units.getCivUnits().contains(diversant))
    }

    @Test
    fun diversantHasItsOwnIconAndBorrowsNone() {
        val baseUnit = game.ruleset.units["Diversant"]!!
        assertNull(MissingUnitIcons.getReplacedUnitIconPath(baseUnit) { true })
    }
}
