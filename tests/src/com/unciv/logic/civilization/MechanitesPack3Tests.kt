package com.unciv.logic.civilization

import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.actions.UnitActions
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.validation.RulesetErrorSeverity
import com.unciv.online.MissingUnitIcons
import com.unciv.online.Squads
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
 * Unciv Online (edits after stage 8, pack 3): the Mechanites get +10% Science and Production and half the unhappiness from
 * population, the Mechanite Warrior, the Undying, the Prefect and the Eternal Commander with its squad ([Squads.summon]).
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class MechanitesPack3Tests {
    private val game = TestGame()
    private lateinit var mechanites: Civilization
    private lateinit var other: Civilization

    private val newUnits = listOf("Mechanite Warrior", "Undying (Gauss)", "Undying (Tesla)", "Prefect (Scepter)",
        "Prefect (Decay Blade)", "Prefect (Particle Projector)", "Eternal Commander")

    @Before
    fun setUp() {
        game.makeHexagonalMap(8)
        game.setSpeed("Standard")
        mechanites = game.addCiv(game.ruleset.nations["Mechanites"]!!, isPlayer = true)
        other = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
    }

    private fun research(civ: Civilization, vararg techs: String) {
        for (tech in techs) civ.tech.addTechnology(tech, showNotification = false)
    }

    // region Nation

    @Test
    fun `the mechanites get 10 percent science and production and half the unhappiness from population`() {
        val city = game.addCity(mechanites, game.getTile(HexCoord.Zero), initialPopulation = 6)
        val otherCity = game.addCity(other, game.getTile(0, 5), initialPopulation = 6)
        city.cityStats.update()
        otherCity.cityStats.update()
        val bonus = city.cityStats.statPercentBonusTree.totalStats
        val otherBonus = otherCity.cityStats.statPercentBonusTree.totalStats
        assertEquals(otherBonus.science + 10f, bonus.science)
        assertEquals(otherBonus.production + 10f, bonus.production)
        val ours = city.cityStats.happinessList["Population"]!!
        val theirs = otherCity.cityStats.happinessList["Population"]!!
        assertEquals(theirs / 2, ours, 0.01f)
        assertTrue(game.ruleset.nations["Mechanites"]!!.uniqueText.contains("+10% Science and Production"))
    }

    @Test
    fun `the new units belong to the mechanites and are valid`() {
        for (name in newUnits) assertEquals(name, "Mechanites", game.ruleset.units[name]!!.uniqueTo)
        assertEquals("Mechanite Warrior", mechanites.getEquivalentUnit("Longswordsman").name)
        assertEquals("Undying (Gauss)", mechanites.getEquivalentUnit("Gatling Gun").name)
        assertEquals("Prefect (Scepter)", mechanites.getEquivalentUnit("Paratrooper").name)
        assertEquals("Eternal Commander", mechanites.getEquivalentUnit("Great General").name)
        assertEquals("Longswordsman", other.getEquivalentUnit("Longswordsman").name)
        for (variant in listOf("Undying (Tesla)", "Prefect (Decay Blade)", "Prefect (Particle Projector)"))
            assertTrue("$variant cannot be built", game.ruleset.units[variant]!!.hasUnique(UniqueType.Unbuildable))

        val warrior = game.ruleset.units["Mechanite Warrior"]!!
        assertEquals(23, warrior.strength)
        assertEquals(130, warrior.cost)
        assertEquals("the guardian follows", "Guardian", mechanites.getEquivalentUnit(warrior.upgradesTo!!).name)
        assertEquals(32, game.ruleset.units["Undying (Gauss)"]!!.rangedStrength)
        assertEquals(250, game.ruleset.units["Undying (Gauss)"]!!.cost)
        assertEquals(70, game.ruleset.units["Prefect (Scepter)"]!!.rangedStrength)
        assertEquals(425, game.ruleset.units["Prefect (Scepter)"]!!.cost)

        val errors = game.ruleset.getErrorList().filter { error ->
            error.errorSeverityToReport > RulesetErrorSeverity.WarningOptionsOnly && newUnits.any { error.text.contains(it) }
        }
        assertTrue("ruleset errors: $errors", errors.isEmpty())
    }

    @Test
    fun `the weapon variants have their own icons and borrow none, the others replace a unit that has one`() {
        val icons = setOf("UnitIcons/Gatling Gun", "UnitIcons/Paratrooper", "UnitIcons/Longswordsman", "UnitIcons/Great General")
        for (name in newUnits) {
            val unit = game.ruleset.units[name]!!
            if (unit.replaces == null) assertNull(name, MissingUnitIcons.getReplacedUnitIconPath(unit) { true })
            else assertNotNull(name, MissingUnitIcons.getReplacedUnitIconPath(unit) { it in icons })
        }
    }

    @Test
    fun `the prefect paradrops up to 15 tiles`() {
        game.addCity(mechanites, game.getTile(HexCoord.Zero))
        val prefect = game.addUnit("Prefect (Scepter)", mechanites, game.getTile(1, 0))
        assertTrue(UnitActions.invokeUnitAction(prefect, UnitActionType.Paradrop))
        assertEquals(15, prefect.cache.paradropDestinationTileFilters["Land"])
    }

    // endregion
    // region Eternal Commander

    private fun commander(): MapUnit {
        game.addCity(mechanites, game.getTile(HexCoord.Zero))
        return game.addUnit("Eternal Commander", mechanites, game.getTile(2, 0))
    }

    @Test
    fun `the commander summons 2 warriors, an undying and a prefect once and stays`() {
        val commander = commander()
        research(mechanites, "Steel", "Industrialization", "Radar")
        val before = mechanites.units.getCivUnits().toList()

        val action = UnitActions.getUnitActions(commander, UnitActionType.SummonSquad).single()
        assertNotNull(action.action)
        action.action!!.invoke()

        val summonedUnits = mechanites.units.getCivUnits().filter { it !in before }.toList()
        val summoned = summonedUnits.map { it.name }.groupingBy { it }.eachCount()
        assertEquals(4, summonedUnits.size)
        assertEquals(2, summoned["Mechanite Warrior"])
        assertEquals(1, summoned["Undying (Gauss)"])
        assertEquals(1, summoned["Prefect (Scepter)"])
        assertTrue("the new units cannot move this turn", summonedUnits.all { it.currentMovement == 0f })
        assertFalse("the commander stays", commander.isDestroyed)
        assertEquals(0f, commander.currentMovement)
        assertTrue(Squads.hasSummoned(commander))
        assertTrue("the action is gone", UnitActions.getUnitActions(commander, UnitActionType.SummonSquad).none())
        commander.currentMovement = 2f
        assertEquals("The squad has already been summoned", Squads.getCannotSummonReason(commander))
        assertTrue(Squads.summon(commander).isEmpty())
    }

    @Test
    fun `only researched units come`() {
        val commander = commander()
        val action = UnitActions.getUnitActions(commander, UnitActionType.SummonSquad).single()
        assertNull("nothing researched yet", action.action)
        assertEquals("No units of the squad are available yet", Squads.getCannotSummonReason(commander))

        research(mechanites, "Steel")
        val placed = Squads.summon(commander)
        assertEquals(listOf("Mechanite Warrior", "Mechanite Warrior"), placed.map { it.name })
    }

    @Test
    fun `the commander has no army assembly but the bonuses of a great general`() {
        val commander = commander()
        assertFalse(commander.hasUnique(UniqueType.AssemblesArmy))
        assertTrue(UnitActions.getUnitActions(commander, UnitActionType.AssembleArmy).none())
        assertTrue(commander.baseUnit.hasUnique(UniqueType.GreatPersonFromCombat, GameContext.IgnoreConditionals))
        assertTrue("earned in battle by the mechanites instead of the great general",
            game.ruleset.greatGeneralUnits.any { it.name == "Eternal Commander" })
        assertTrue(game.ruleset.unitNameGroups.containsKey("Eternal Commander"))
    }

    @Test
    fun `the ai summons only at war`() {
        val commander = commander()
        research(mechanites, "Steel")
        game.addCity(other, game.getTile(0, 6)) // a civilization with nothing left is not at war any more
        assertFalse(Squads.aiTrySummon(commander))
        mechanites.getDiplomacyManagerOrMeet(other).declareWar(DeclareWarReason(WarType.DirectWar))
        assertTrue(Squads.aiTrySummon(commander))
        assertTrue(Squads.hasSummoned(commander))
    }

    // endregion
}
