package com.unciv.logic.civilization

import com.unciv.logic.automation.unit.EspionageAutomation
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.city.City
import com.unciv.logic.city.CityFlags
import com.unciv.logic.city.managers.CityTurnManager
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.DiplomacyFlags
import com.unciv.logic.civilization.diplomacy.DiplomaticModifiers
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.models.Spy
import com.unciv.models.SpyAction
import com.unciv.online.DevPanelActions
import com.unciv.online.SpyOperations
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/** Unciv Online, stage 5: spy operations (sabotage, production line, garrison) - [SpyOperations] */
@RunWith(BaseTestRunner::class)
class SpyOperationsTests {
    private val game = TestGame()
    private lateinit var attacker: Civilization
    private lateinit var victim: Civilization
    private lateinit var victimCity: City

    /** Returns the queued values in order: [nextInt] for rolls and choices, [nextBoolean] as `value != 0` */
    private class FixedRandom(vararg values: Int) : Random() {
        private val queue = ArrayDeque(values.toList())
        override fun nextBits(bitCount: Int): Int = throw IllegalStateException("unexpected nextBits")
        // Random is configured as pure for the purity checker, a scripted test double cannot be
        @Suppress("purity") override fun nextInt(until: Int): Int = queue.removeFirst().also { assertTrue("$it >= $until", it < until) }
        @Suppress("purity") override fun nextBoolean(): Boolean = queue.removeFirst() != 0
    }

    @Before
    fun setUp() {
        game.gameInfo.gameParameters.espionageEnabled = true
        game.makeHexagonalMap(5)
        // Human players: AI civs do not keep notifications
        attacker = game.addCiv(isPlayer = true)
        victim = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings (not set up in tests)
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        attacker.diplomacyFunctions.makeCivilizationsMeet(victim)
        victimCity = game.addCity(victim, game.getTile(2, 0), initialPopulation = 3)
    }

    /** A spy of [civ] with its network set up in [city] (moving 1 turn + network 3 turns) */
    private fun spyInCity(civ: Civilization, city: City): Spy {
        val spy = civ.espionageManager.addSpy()
        spy.moveTo(city)
        repeat(4) { spy.endTurn() }
        assertTrue("spy should be set up, is ${spy.action}", spy.isSetUp())
        return spy
    }

    /** A counter-intelligence spy of the city's owner */
    private fun defenderIn(city: City): Spy {
        val spy = city.civ.espionageManager.addSpy()
        spy.moveTo(city)
        spy.endTurn()
        assertEquals(SpyAction.CounterIntelligence, spy.action)
        return spy
    }

    private fun victimTurnStart(times: Int = 1) = repeat(times) { CityTurnManager(victimCity).startTurn() }

    private fun Civilization.hasNotificationContaining(text: String) = notifications.any { it.text.contains(text) }

    //region Chance and rolls

    @Test
    fun `chance of success is 50, 65 and 80 percent by rank`() {
        val spy = spyInCity(attacker, victimCity)
        assertEquals(50, SpyOperations.getBaseSuccessChance(spy))
        spy.levelUpSpy()
        assertEquals(65, SpyOperations.getBaseSuccessChance(spy))
        spy.levelUpSpy()
        assertEquals(80, SpyOperations.getSuccessChance(spy, victimCity, true))
    }

    @Test
    fun `counter-intelligence takes 25 points, but the window does not reveal it`() {
        val spy = spyInCity(attacker, victimCity)
        defenderIn(victimCity)
        assertEquals(25, SpyOperations.getSuccessChance(spy, victimCity, true))
        assertEquals(50, SpyOperations.getSuccessChance(spy, victimCity, false))
    }

    @Test
    fun `rolls with a fixed seed - chance of success and half of the failures caught`() {
        val random = Random(42)
        val outcomes = (1..10000).map { SpyOperations.rollOutcome(65, random) }
        val successes = outcomes.count { it == SpyOperations.Outcome.Success }
        val caught = outcomes.count { it == SpyOperations.Outcome.Caught }
        assertTrue("successes $successes", abs(successes - 6500) < 200)
        assertTrue("caught $caught of ${10000 - successes}", abs(caught - (10000 - successes) / 2) < 150)
        // The same seed gives the same result - anti save-scum
        assertEquals(SpyOperations.rollOutcome(65, Random(7)), SpyOperations.rollOutcome(65, Random(7)))
    }

    @Test
    fun `rollOutcome branches`() {
        assertEquals(SpyOperations.Outcome.Success, SpyOperations.rollOutcome(50, FixedRandom(49)))
        assertEquals(SpyOperations.Outcome.Caught, SpyOperations.rollOutcome(50, FixedRandom(50, 49)))
        assertEquals(SpyOperations.Outcome.Escaped, SpyOperations.rollOutcome(50, FixedRandom(50, 50)))
    }
    //endregion

    //region Availability, start, cancel

    @Test
    fun `operations only with a network in a city of another major civ`() {
        val spy = attacker.espionageManager.addSpy()
        assertNotNull(SpyOperations.getCannotStartReason(spy, SpyAction.Sabotage)) // hideout
        spy.moveTo(victimCity)
        assertEquals("The spy has not established a network yet", SpyOperations.getCannotStartReason(spy, SpyAction.Sabotage))
        repeat(4) { spy.endTurn() }
        assertNull(SpyOperations.getCannotStartReason(spy, SpyAction.Sabotage))

        val ownCity = game.addCity(attacker, game.getTile(-2, 0))
        val ownSpy = attacker.espionageManager.addSpy()
        ownSpy.moveTo(ownCity)
        ownSpy.endTurn()
        assertEquals("Only in cities of other major civilizations", SpyOperations.getCannotStartReason(ownSpy, SpyAction.Sabotage))

        val cityState = game.addCiv(cityStateType = "Cultured")
        attacker.diplomacyFunctions.makeCivilizationsMeet(cityState)
        val cityStateCity = game.addCity(cityState, game.getTile(0, 3))
        val csSpy = attacker.espionageManager.addSpy()
        csSpy.moveTo(cityStateCity)
        repeat(4) { csSpy.endTurn() }
        assertFalse(SpyOperations.canChooseOperations(csSpy))
    }

    @Test
    fun `start sets the preparation, cancel goes back to stealing tech without cooldown`() {
        val spy = spyInCity(attacker, victimCity)
        assertTrue(SpyOperations.startOperation(spy, SpyAction.Sabotage))
        assertEquals(SpyAction.Sabotage, spy.action)
        assertEquals(6, spy.turnsRemainingForAction)
        assertTrue(spy.isDoingWork())

        assertTrue(SpyOperations.cancelOperation(spy))
        assertFalse(SpyOperations.isOperation(spy.action))
        assertEquals(0, spy.operationCooldown)
        assertTrue(SpyOperations.startOperation(spy, SpyAction.DestroyGarrison))
        assertEquals(8, spy.turnsRemainingForAction)
    }

    @Test
    fun `moving away cancels the preparation`() {
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.DamageProductionLine)
        spy.moveTo(null)
        assertEquals(SpyAction.None, spy.action)
        assertEquals(0, spy.operationCooldown)
    }

    @Test
    fun `preparation takes 4, 6 and 8 turns of the spy's owner, then the operation is done`() {
        val cases = listOf(Triple(SpyAction.DamageProductionLine, 4, -3 to -3), Triple(SpyAction.Sabotage, 6, 0 to -4),
            Triple(SpyAction.DestroyGarrison, 8, 3 to 4))
        for ((action, turns, position) in cases) {
            val city = game.addCity(victim, game.getTile(position.first, position.second))
            val spy = spyInCity(attacker, city)
            SpyOperations.startOperation(spy, action)
            repeat(turns - 1) { spy.endTurn() }
            assertEquals(action, spy.action)
            spy.endTurn()
            assertFalse("$action should be done", SpyOperations.isOperation(spy.action))
            assertTrue(spy.operationCooldown == SpyOperations.OPERATION_COOLDOWN || spy.action == SpyAction.Dead)
        }
    }
    //endregion

    //region Outcomes

    @Test
    fun `success of the production line - progress of the current construction is lost, both sides notified`() {
        victimCity.cityConstructions.setCurrentConstruction("Monument")
        victimCity.cityConstructions.inProgressConstructions["Monument"] = 25
        victimCity.cityConstructions.inProgressConstructions["Shrine"] = 10
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.DamageProductionLine)

        SpyOperations.complete(spy, FixedRandom(0))

        assertEquals(0, victimCity.cityConstructions.getWorkDone("Monument"))
        assertEquals(10, victimCity.cityConstructions.getWorkDone("Shrine")) // only the current construction
        assertTrue(victim.hasNotificationContaining("An unidentified spy destroyed [25] Production of the [Monument]"))
        assertTrue(attacker.hasNotificationContaining("destroyed [25] Production of the [Monument]"))
        assertEquals(2, spy.rank)
        assertEquals(SpyOperations.OPERATION_COOLDOWN, spy.operationCooldown)
        assertEquals(victimCity, spy.getCityOrNull())
    }

    @Test
    fun `production line with nothing in progress succeeds without effect`() {
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.DamageProductionLine)
        SpyOperations.complete(spy, FixedRandom(0))
        assertTrue(victim.hasNotificationContaining("but nothing was being built there"))
        assertTrue(attacker.hasNotificationContaining("but nothing was being built there"))
        assertEquals(SpyOperations.OPERATION_COOLDOWN, spy.operationCooldown)
    }

    @Test
    fun `sabotage never destroys wonders, the palace or free buildings`() {
        val constructions = victimCity.cityConstructions
        constructions.addBuilding("Monument")
        constructions.addBuilding("Stonehenge")
        constructions.addBuilding("National College")
        assertEquals(listOf("Monument"), SpyOperations.getDestroyableBuildings(victimCity).map { it.name })

        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.Sabotage)
        SpyOperations.complete(spy, FixedRandom(0, 1, 0)) // success, building, the first candidate

        assertFalse(constructions.isBuilt("Monument"))
        assertTrue(constructions.isBuilt("Palace"))
        assertTrue(constructions.isBuilt("Stonehenge"))
        assertTrue(constructions.isBuilt("National College"))
        assertFalse(victimCity.hasFlag(CityFlags.SabotagedProduction))
        assertTrue(victim.hasNotificationContaining("An unidentified spy destroyed the [Monument]"))
        assertTrue(attacker.hasNotificationContaining("destroyed the [Monument]"))
    }

    @Test
    fun `sabotage of a repeatable building removes one copy`() {
        val hookahLounge = game.ruleset.buildings["Hookah Lounge"]!!
        victimCity.cityConstructions.completeConstruction(hookahLounge)
        victimCity.cityConstructions.completeConstruction(hookahLounge)
        assertEquals(2, victimCity.cityConstructions.getBuiltCount(hookahLounge))
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.Sabotage)
        val index = SpyOperations.getDestroyableBuildings(victimCity).indexOfFirst { it.name == "Hookah Lounge" }
        SpyOperations.complete(spy, FixedRandom(0, 1, index))
        assertEquals(1, victimCity.cityConstructions.getBuiltCount(hookahLounge))
    }

    @Test
    fun `sabotage of the production - -50 percent for 5 turns of the victim, then a notification`() {
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.Sabotage)
        SpyOperations.complete(spy, FixedRandom(0, 0)) // success, production (coin)

        assertTrue(victimCity.hasFlag(CityFlags.SabotagedProduction))
        val sabotage = victimCity.cityStats.statPercentBonusTree.children[SpyOperations.SABOTAGE_SOURCE]
        assertEquals(-50f, sabotage!!.totalStats.production)
        assertTrue(victim.hasNotificationContaining("sabotaged the production in [${victimCity.name}]"))

        victimTurnStart(5)
        assertEquals(1, victimCity.getFlag(CityFlags.SabotagedProduction)) // the 5th turn of the victim with the effect
        victimTurnStart()
        assertFalse(victimCity.hasFlag(CityFlags.SabotagedProduction))
        assertNull(victimCity.cityStats.statPercentBonusTree.children[SpyOperations.SABOTAGE_SOURCE])
        assertTrue(victim.hasNotificationContaining("has recovered from the sabotage"))
    }

    @Test
    fun `sabotage without destroyable buildings always cuts the production`() {
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.Sabotage)
        SpyOperations.complete(spy, FixedRandom(0, 1)) // success, building - but only the palace
        assertTrue(victimCity.hasFlag(CityFlags.SabotagedProduction))
        assertTrue(victimCity.cityConstructions.isBuilt("Palace"))
    }

    @Test
    fun `garrison - city strength halved for 20 turns, then 10 turns protected`() {
        val strengthBefore = CityCombatant(victimCity).getCityStrength()
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.DestroyGarrison)
        SpyOperations.complete(spy, FixedRandom(0))

        assertEquals((strengthBefore * 0.5f).roundToInt().toFloat(), CityCombatant(victimCity).getCityStrength().toFloat(), 1f)
        assertTrue(victim.hasNotificationContaining("An unidentified spy destroyed the garrison of [${victimCity.name}]"))

        // A spy of a third civ may not target the garrison again
        val third = game.addCiv()
        third.diplomacyFunctions.makeCivilizationsMeet(victim)
        val otherSpy = spyInCity(third, victimCity)
        assertNotNull(SpyOperations.getCannotStartReason(otherSpy, SpyAction.DestroyGarrison))
        assertNull(SpyOperations.getCannotStartReason(otherSpy, SpyAction.Sabotage))

        victimTurnStart(20)
        assertTrue(victimCity.hasFlag(CityFlags.GarrisonDestroyed)) // the 20th turn of the victim with the effect
        victimTurnStart()
        assertFalse(victimCity.hasFlag(CityFlags.GarrisonDestroyed))
        assertEquals(strengthBefore, CityCombatant(victimCity).getCityStrength())
        assertEquals(SpyOperations.GARRISON_RECOVERY_TURNS, victimCity.getFlag(CityFlags.GarrisonRecovering))
        assertTrue(victim.hasNotificationContaining("The garrison of [${victimCity.name}] has been restored"))
        assertNotNull(SpyOperations.getCannotStartReason(otherSpy, SpyAction.DestroyGarrison))

        victimTurnStart(10)
        assertFalse(victimCity.hasFlag(CityFlags.GarrisonRecovering))
        assertNull(SpyOperations.getCannotStartReason(otherSpy, SpyAction.DestroyGarrison))
    }

    @Test
    fun `a garrison operation is cancelled at completion when another spy destroyed it first`() {
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.DestroyGarrison)
        victimCity.setFlag(CityFlags.GarrisonDestroyed, 5)
        SpyOperations.complete(spy, FixedRandom())
        assertEquals(0, spy.operationCooldown)
        assertFalse(SpyOperations.isOperation(spy.action))
        assertEquals(5, victimCity.getFlag(CityFlags.GarrisonDestroyed))
    }

    @Test
    fun `failure, not caught - the victim learns nothing, the spy stays with a cooldown`() {
        victimCity.cityConstructions.addBuilding("Monument")
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.Sabotage)
        val victimNotifications = victim.notifications.size

        SpyOperations.complete(spy, FixedRandom(99, 99))

        assertEquals(victimNotifications, victim.notifications.size)
        assertTrue(victimCity.cityConstructions.isBuilt("Monument"))
        assertTrue(attacker.hasNotificationContaining("failed, but the spy escaped unnoticed"))
        assertTrue(spy.isAlive())
        assertEquals(1, spy.rank)
        assertEquals(victimCity, spy.getCityOrNull())
        assertEquals(SpyOperations.OPERATION_COOLDOWN, spy.operationCooldown)
    }

    @Test
    fun `failure, caught - the spy dies, the victim learns whose it was, the defender levels up`() {
        val defender = defenderIn(victimCity)
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.DestroyGarrison)

        SpyOperations.complete(spy, FixedRandom(99, 0))

        assertEquals(SpyAction.Dead, spy.action)
        assertNull(spy.getCityOrNull())
        assertTrue(victim.hasNotificationContaining("A spy from [${attacker.civName}] was caught and killed by [${defender.name}]"))
        assertTrue(attacker.hasNotificationContaining("was caught and killed during the operation"))
        assertEquals(2, defender.rank)
        val diplomacy = victim.getDiplomacyManager(attacker)!!
        assertTrue(diplomacy.hasModifier(DiplomaticModifiers.SpiedOnUs))
        assertTrue(diplomacy.hasFlag(DiplomacyFlags.DiscoveredSpiesInOurCities))
        assertFalse(victimCity.hasFlag(CityFlags.GarrisonDestroyed))
    }

    @Test
    fun `after an operation the spy steals tech and may start a new one only after 10 turns`() {
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.DamageProductionLine)
        SpyOperations.complete(spy, FixedRandom(99, 99))
        assertEquals("Next operation in [10] turns", SpyOperations.getCannotStartReason(spy, SpyAction.Sabotage))
        repeat(9) { spy.endTurn() }
        assertEquals("Next operation in [1] turns", SpyOperations.getCannotStartReason(spy, SpyAction.Sabotage))
        spy.endTurn()
        assertNull(SpyOperations.getCannotStartReason(spy, SpyAction.Sabotage))
    }
    //endregion

    //region Saving

    @Test
    fun `clones keep the operation, the cooldown and the city effects`() {
        val spy = spyInCity(attacker, victimCity)
        SpyOperations.startOperation(spy, SpyAction.DamageProductionLine)
        SpyOperations.complete(spy, FixedRandom(99, 99))
        SpyOperations.startOperation(spy, SpyAction.Sabotage) // refused: cooldown
        victimCity.setFlag(CityFlags.GarrisonDestroyed, 7)

        val clonedSpy = attacker.espionageManager.clone().spyList.single()
        assertEquals(SpyOperations.OPERATION_COOLDOWN, clonedSpy.operationCooldown)
        assertEquals(spy.action, clonedSpy.action)
        assertEquals(7, victimCity.clone().getFlag(CityFlags.GarrisonDestroyed))

        val preparing = spyInCity(attacker, game.addCity(victim, game.getTile(-2, 2)))
        SpyOperations.startOperation(preparing, SpyAction.Sabotage)
        val clonedPreparing = preparing.clone()
        assertEquals(SpyAction.Sabotage, clonedPreparing.action)
        assertEquals(6, clonedPreparing.turnsRemainingForAction)
    }
    //endregion

    //region AI

    @Test
    fun `AI at war destroys the garrison, sabotages when it is protected, steals tech at peace`() {
        val spy = spyInCity(attacker, victimCity)
        EspionageAutomation(attacker).automateSpies()
        assertFalse("at peace: no operation", SpyOperations.isOperation(spy.action))

        attacker.getDiplomacyManager(victim)!!.declareWar(DeclareWarReason(WarType.DirectWar))
        EspionageAutomation(attacker).automateSpies()
        assertEquals(SpyAction.DestroyGarrison, spy.action)

        SpyOperations.cancelOperation(spy)
        victimCity.setFlag(CityFlags.GarrisonRecovering, 5)
        EspionageAutomation(attacker).automateSpies()
        assertEquals(SpyAction.Sabotage, spy.action)
    }

    @Test
    fun `AI at war sends an idle spy to an enemy city`() {
        attacker.getDiplomacyManager(victim)!!.declareWar(DeclareWarReason(WarType.DirectWar))
        game.addCity(attacker, game.getTile(-3, 0))
        val ownSpy = attacker.espionageManager.addSpy() // the first one guards the capital
        ownSpy.moveTo(attacker.getCapital())
        ownSpy.endTurn()
        val spy = attacker.espionageManager.addSpy()
        victimCity.getCenterTile().setExplored(attacker, true)
        EspionageAutomation(attacker).automateSpies()
        assertEquals(victimCity, spy.getCityOrNull())
    }
    //endregion

    //region Developer panel

    @Test
    fun `developer panel speeds up spies and spy effects`() {
        val panel = DevPanelActions(game.gameInfo, attacker)
        val spy = panel.giveSpy(attacker)
        spy.moveTo(victimCity)
        spy.endTurn() // network: 3 turns
        assertEquals(1, panel.finishSpyCountdowns(attacker))
        assertEquals(1, spy.turnsRemainingForAction)
        spy.endTurn()
        assertTrue(spy.isSetUp())

        SpyOperations.startOperation(spy, SpyAction.DestroyGarrison)
        panel.finishSpyCountdowns(attacker)
        assertEquals(1, spy.turnsRemainingForAction)
        SpyOperations.complete(spy, FixedRandom(0))
        assertEquals(1, panel.resetSpyCooldowns(attacker))
        assertEquals(0, spy.operationCooldown)
        assertEquals(1, panel.levelUpSpies(attacker))
        assertEquals(3, spy.rank)

        assertEquals(1, panel.shortenSpyEffects())
        assertEquals(1, victimCity.getFlag(CityFlags.GarrisonDestroyed))
        victimTurnStart()
        assertEquals(SpyOperations.GARRISON_RECOVERY_TURNS, victimCity.getFlag(CityFlags.GarrisonRecovering))
    }

    @Test(expected = DevPanelActions.DevPanelException::class)
    fun `developer panel refuses spies when espionage is disabled`() {
        game.gameInfo.gameParameters.espionageEnabled = false
        DevPanelActions(game.gameInfo, attacker).giveSpy(attacker)
    }
    //endregion
}
