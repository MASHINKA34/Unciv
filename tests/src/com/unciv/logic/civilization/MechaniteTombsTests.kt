package com.unciv.logic.civilization

import com.unciv.logic.city.City
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.civilization.managers.TurnManager
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.logic.map.tile.Tile
import com.unciv.online.DevPanelActions
import com.unciv.online.HealingBlocks
import com.unciv.online.MechaniteTombs
import com.unciv.online.Plastuns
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

/**
 * Unciv Online (edits after stage 8, pack 4): the tomb that stays under a captured city of the Mechanites, the squad rising from it,
 * the charge and the detection of the Plastuns ([MechaniteTombs], [Plastuns]). Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class MechaniteTombsTests {
    private val game = TestGame()
    private lateinit var mechanites: Civilization
    private lateinit var soviets: Civilization
    private lateinit var third: Civilization
    /** A city of the Mechanites, captured by the Soviet Union in most tests */
    private lateinit var city: City

    @Before
    fun setUp() {
        game.makeHexagonalMap(12)
        mechanites = game.addCiv(game.ruleset.nations["Mechanites"]!!, isPlayer = true)
        soviets = game.addCiv(game.ruleset.nations["Soviet Union"]!!, isPlayer = true)
        third = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        game.addCity(mechanites, tile(-8, 0)) // the capital stays, so the Mechanites are not defeated
        city = game.addCity(mechanites, tile(0, 0), initialPopulation = 4)
        game.addCity(soviets, tile(8, 0))
        game.addCity(third, tile(0, 9))
        // Each new city of the Mechanites gets a free Small Swarm: remove them, so only the squad stands around the city
        for (unit in mechanites.units.getCivUnits().toList()) unit.destroy()
        mechanites.getDiplomacyManagerOrMeet(soviets).declareWar(DeclareWarReason(WarType.DirectWar))
        mechanites.getDiplomacyManagerOrMeet(third)
        soviets.getDiplomacyManagerOrMeet(third)
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)

    private fun research(civ: Civilization, vararg techs: String) {
        for (tech in techs) civ.tech.addTechnology(tech, showNotification = false)
    }

    private fun captureBySoviets() = city.puppetCity(soviets)

    private fun moveTo(unit: MapUnit, target: Tile) {
        unit.removeFromTile()
        unit.putInTile(target)
    }

    private fun squadUnits(): List<MapUnit> = mechanites.units.getCivUnits().filter { it.getTile().aerialDistanceTo(city.getCenterTile()) <= 3 }.toList()

    /** Changes the game id until the tomb's roll of this turn satisfies [predicate] (the roll is deterministic) */
    private fun makeRoll(predicate: (Int) -> Boolean): Int {
        for (i in 0 until 1000) {
            game.gameInfo.gameId = "tomb-test-$i"
            val roll = MechaniteTombs.roll(city)
            if (predicate(roll)) return roll
        }
        throw AssertionError("no game id gives such a roll")
    }

    // region Capture

    @Test
    fun `a captured city of the mechanites keeps their tomb, both sides are told`() {
        captureBySoviets()

        val tomb = city.mechaniteTomb
        assertNotNull(tomb)
        assertEquals(mechanites.civID, tomb!!.ownerCivId)
        assertEquals(0, tomb.chance)
        assertEquals(mechanites, MechaniteTombs.getTombOwner(city))
        assertTrue(mechanites.notifications.any { it.text == "Our tomb stays under [${city.name}]: while we are at war with [${soviets.civName}], a squad of ours may rise from it" })
        assertTrue(soviets.notifications.any { it.text == "A tomb of the [${mechanites.civName}] lies under [${city.name}]: while we are at war with them, a squad of theirs may rise from it" })
    }

    @Test
    fun `a captured city of another nation keeps no tomb`() {
        val sovietCity = soviets.cities.first()
        mechanites.getDiplomacyManagerOrMeet(soviets) // already at war
        sovietCity.puppetCity(mechanites)
        assertNull(sovietCity.mechaniteTomb)
    }

    @Test
    fun `the tomb is gone when the mechanites take the city back`() {
        captureBySoviets()
        city.puppetCity(mechanites)
        assertNull(city.mechaniteTomb)
        assertNull(MechaniteTombs.getActiveTomb(city))
    }

    @Test
    fun `the tomb is gone when the city is liberated to the mechanites`() {
        captureBySoviets()
        third.getDiplomacyManagerOrMeet(soviets).declareWar(DeclareWarReason(WarType.DirectWar))
        city.liberateCity(third)
        assertEquals(mechanites, city.civ)
        assertNull(city.mechaniteTomb)
    }

    @Test
    fun `the tomb stays when a third nation captures the city, it is told`() {
        captureBySoviets()
        third.getDiplomacyManagerOrMeet(soviets).declareWar(DeclareWarReason(WarType.DirectWar))
        city.puppetCity(third)

        assertEquals(third, city.civ)
        assertEquals(mechanites.civID, city.mechaniteTomb!!.ownerCivId)
        assertTrue(third.notifications.any { it.text == "A tomb of the [${mechanites.civName}] lies under [${city.name}]: while we are at war with them, a squad of theirs may rise from it" })
    }

    @Test
    fun `a tomb of a defeated nation does nothing`() {
        captureBySoviets()
        for (other in mechanites.cities.toList()) other.destroyCity(overrideSafeties = true)
        for (unit in mechanites.units.getCivUnits().toList()) unit.destroy()
        assertTrue(mechanites.isDefeated())
        assertNull(MechaniteTombs.getActiveTomb(city))
        assertNull(MechaniteTombs.getVisibleChance(city, mechanites))
    }

    @Test
    fun `the tomb is kept in a copy of the game`() {
        captureBySoviets()
        city.mechaniteTomb!!.chance = 15
        val copy = game.gameInfo.clone()
        val copiedTomb = copy.getCities().first { it.id == city.id }.mechaniteTomb
        assertNotNull(copiedTomb)
        assertEquals(15, copiedTomb!!.chance)
        assertEquals(mechanites.civID, copiedTomb.ownerCivId)
    }

    // endregion
    // region Chance

    @Test
    fun `the chance grows by 5 every turn at war up to 50`() {
        captureBySoviets()
        val tomb = city.mechaniteTomb!!
        assertEquals(5, MechaniteTombs.getNextChance(city))
        tomb.chance = 45
        assertEquals(50, MechaniteTombs.getNextChance(city))
        tomb.chance = 50
        assertEquals(50, MechaniteTombs.getNextChance(city))
    }

    @Test
    fun `a roll above the chance raises nothing, the chance grows`() {
        captureBySoviets()
        makeRoll { it >= 50 }
        repeat(3) { MechaniteTombs.startTurn(mechanites) }
        assertEquals(15, city.mechaniteTomb!!.chance)
        assertTrue(squadUnits().isEmpty())
        city.mechaniteTomb!!.chance = 50
        MechaniteTombs.startTurn(mechanites)
        assertEquals("not above the maximum", 50, city.mechaniteTomb!!.chance)
    }

    @Test
    fun `at peace the tomb sleeps`() {
        captureBySoviets()
        mechanites.getDiplomacyManager(soviets)!!.makePeace()
        assertFalse(mechanites.isAtWarWith(soviets))
        city.mechaniteTomb!!.chance = 30
        makeRoll { it < 10 }
        MechaniteTombs.startTurn(mechanites)
        assertEquals(30, city.mechaniteTomb!!.chance)
        assertTrue(squadUnits().isEmpty())
        assertEquals("nothing shown at peace", 0, MechaniteTombs.getNextChance(city))
    }

    // endregion
    // region Squad

    @Test
    fun `a roll below the chance raises the squad around the city and empties the tomb`() {
        research(mechanites, "Steel", "Industrialization")
        captureBySoviets()
        city.mechaniteTomb!!.chance = 20
        makeRoll { it < 25 }

        MechaniteTombs.startTurn(mechanites)

        assertNull(city.mechaniteTomb)
        val squad = squadUnits()
        assertEquals(listOf("Mechanite Warrior", "Mechanite Warrior", "Undying (Gauss)"), squad.map { it.name }.sorted())
        for (unit in squad) {
            assertFalse("not in the city center", unit.getTile().isCityCenter())
            assertTrue("no movement in that turn", unit.currentMovement == 0f)
            assertEquals(100, unit.health)
        }
        assertTrue(mechanites.notifications.any { it.text == "A squad of [3] units rose from our tomb under [${city.name}]" })
        assertTrue(soviets.notifications.any { it.text == "A squad of the [${mechanites.civName}] ([3] units) rose from the tomb under [${city.name}]!" })
    }

    @Test
    fun `the squad takes the newest units of its lines`() {
        assertEquals(listOf("Warrior" to 2), MechaniteTombs.getSquadGroups(mechanites).map { it.first.name to it.second })
        research(mechanites, "Archery")
        assertEquals(listOf("Warrior" to 2, "Archer" to 1), MechaniteTombs.getSquadGroups(mechanites).map { it.first.name to it.second })
        research(mechanites, "Gunpowder", "Industrialization")
        assertEquals("the guardian and the undying replace the musketman and the gatling gun",
            listOf("Guardian" to 2, "Undying (Gauss)" to 1), MechaniteTombs.getSquadGroups(mechanites).map { it.first.name to it.second })
        research(mechanites, *game.ruleset.technologies.keys.toTypedArray())
        assertEquals("both lines end in the same unit - one group of 3", 1, MechaniteTombs.getSquadGroups(mechanites).size)
        assertEquals(3, MechaniteTombs.getSquadGroups(mechanites).single().second)
    }

    @Test
    fun `the squad does not stand on tiles with foreign units`() {
        captureBySoviets()
        val neighbors = city.getCenterTile().neighbors.toList()
        // A worker of the Soviet Union on every neighbor but one
        for (neighbor in neighbors.drop(1)) game.addUnit("Worker", soviets, neighbor)
        MechaniteTombs.makeCertainForDeveloperPanel(city)

        val squad = MechaniteTombs.rise(city, mechanites)

        assertEquals(2, squad.size)
        for (unit in squad) {
            val tile = unit.getTile()
            assertTrue(tile.civilianUnit == null || tile.civilianUnit!!.civ == mechanites)
            assertFalse(tile.isCityCenter())
        }
        assertTrue("one of them on the free neighbor", squad.any { it.getTile() == neighbors.first() })
    }

    @Test
    fun `a certain roll from the developer panel raises the squad next turn`() {
        captureBySoviets()
        DevPanelActions(game.gameInfo, soviets).makeTombCertain(city)
        assertEquals(100, city.mechaniteTomb!!.chance)
        MechaniteTombs.startTurn(mechanites)
        assertNull(city.mechaniteTomb)
        assertEquals(2, squadUnits().size)
    }

    // endregion
    // region Charge and detection of the Plastuns

    @Test
    fun `the plastuns plant a charge in an own city with a tomb, once`() {
        captureBySoviets()
        val plastuns = game.addUnit("Plastuns", soviets, city.getCenterTile())

        assertNull(Plastuns.getCannotPlantChargeReason(plastuns))
        assertTrue(Plastuns.plantCharge(plastuns))

        val tomb = city.mechaniteTomb!!
        assertEquals(soviets.civID, tomb.chargedBy)
        assertEquals(30, tomb.chargeDamage)
        assertEquals(1, tomb.chargeNoHealingTurns)
        assertTrue(plastuns.currentMovement == 0f)

        plastuns.currentMovement = 2f
        assertEquals("A charge is already planted in this tomb", Plastuns.getCannotPlantChargeReason(plastuns))
        assertFalse(Plastuns.plantCharge(plastuns))
    }

    @Test
    fun `no charge outside an own city with a tomb`() {
        val plastuns = game.addUnit("Plastuns", soviets, soviets.cities.first().getCenterTile())
        assertEquals("Only in the center of an own city with a tomb", Plastuns.getCannotPlantChargeReason(plastuns))
        assertNull("no action in a city without a tomb", Plastuns.getPlantChargeAction(plastuns, plastuns.getTile()))

        captureBySoviets()
        moveTo(plastuns, city.getCenterTile().neighbors.first { it.militaryUnit == null && it.isLand })
        assertEquals("next to the city is not in it", "Only in the center of an own city with a tomb", Plastuns.getCannotPlantChargeReason(plastuns))

        val rifleman = game.addUnit("Rifleman", soviets, city.getCenterTile())
        assertEquals("This unit cannot plant charges", Plastuns.getCannotPlantChargeReason(rifleman))
    }

    @Test
    fun `the charge hits every unit of the rising squad`() {
        captureBySoviets()
        val plastuns = game.addUnit("Plastuns", soviets, city.getCenterTile())
        Plastuns.plantCharge(plastuns)
        MechaniteTombs.makeCertainForDeveloperPanel(city)

        val squad = MechaniteTombs.rise(city, mechanites)

        assertEquals(2, squad.size)
        for (unit in squad) {
            assertEquals(70, unit.health)
            assertTrue(unit.hasStatus(HealingBlocks.NO_HEALING))
            assertEquals(0f, HealingBlocks.healingFactor(unit))
        }
        assertTrue(mechanites.notifications.any { it.text == "A charge in the tomb hit the squad: [30] damage to each unit, no healing for [1] turns" })
        assertTrue(soviets.notifications.any { it.text == "Our charge under [${city.name}] hit the squad of the [${mechanites.civName}]: [2] units, [30] damage to each" })
    }

    @Test
    fun `in a real start of turn the squad has no movement and the charge blocks one healing`() {
        captureBySoviets()
        val plastuns = game.addUnit("Plastuns", soviets, city.getCenterTile())
        Plastuns.plantCharge(plastuns)
        MechaniteTombs.makeCertainForDeveloperPanel(city)

        TurnManager(mechanites).startTurn()

        assertNull(city.mechaniteTomb)
        val squad = squadUnits()
        assertEquals(2, squad.size)
        for (unit in squad) {
            assertTrue("no movement in the turn it rises", unit.currentMovement == 0f)
            assertEquals(70, unit.health)
            assertEquals(1, unit.getStatus(HealingBlocks.NO_HEALING)!!.turnsLeft)
        }
        val unit = squad.first()
        UnitTurnManager(unit).endTurn()
        assertEquals("no healing at the end of the turn it rises", 70, unit.health)
        UnitTurnManager(unit).startTurn()
        assertFalse(unit.hasStatus(HealingBlocks.NO_HEALING))
        UnitTurnManager(unit).endTurn()
        assertTrue("heals again a turn later, health ${unit.health}", unit.health > 70)
    }

    @Test
    fun `the plastuns see the chance within 3 tiles, the mechanites always`() {
        captureBySoviets()
        city.mechaniteTomb!!.chance = 20
        assertNull("no plastuns - no chance", MechaniteTombs.getVisibleChance(city, soviets))
        assertEquals("the owner of the tomb sees it", 25, MechaniteTombs.getVisibleChance(city, mechanites))
        assertNull(MechaniteTombs.getVisibleChance(city, third))

        val rifleman = game.addUnit("Rifleman", soviets, tile(1, 0))
        assertNull("other units detect nothing", MechaniteTombs.getVisibleChance(city, soviets))
        assertNotNull(rifleman)

        val plastuns = game.addUnit("Plastuns", soviets, tile(4, 0))
        assertNull("4 tiles away", MechaniteTombs.getVisibleChance(city, soviets))
        moveTo(plastuns, tile(3, 0))
        assertEquals("3 tiles away", 25, MechaniteTombs.getVisibleChance(city, soviets))
        assertNull("only for the nation of the plastuns", MechaniteTombs.getVisibleChance(city, third))
    }

    // endregion
}
