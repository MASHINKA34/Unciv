package com.unciv.logic.map.mapunit

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.HexCoord
import com.unciv.online.ArmyAssembly
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online, stage 4: "Assemble an army" - a Great General (or Khan) in own territory is replaced by 3 units of the
 * Warrior line, 1 of the Horseman line and 1 of the Catapult line, the newest researched ones, national units included.
 * Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class ArmyAssemblyTests {
    private val game = TestGame()

    private fun setUpCiv(nation: String? = null): Civilization {
        game.makeHexagonalMap(8)
        val civ = if (nation == null) game.addCiv(isPlayer = true) else game.addCiv(game.ruleset.nations[nation]!!, isPlayer = true)
        game.addCity(civ, game.getTile(HexCoord.Zero), initialPopulation = 3)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        return civ
    }

    private fun research(civ: Civilization, vararg techs: String) {
        for (tech in techs) civ.tech.addTechnology(tech, showNotification = false)
    }

    private fun armyOf(general: MapUnit) = ArmyAssembly.getGroups(general).associate { it.lineStart to it.unit?.name }

    @Test
    fun `the upgrade lines start with the warrior, the horseman and the catapult`() {
        setUpCiv()
        assertEquals(listOf("Warrior", "Swordsman", "Longswordsman", "Musketman", "Rifleman", "Great War Infantry", "Infantry", "Mechanized Infantry"),
            ArmyAssembly.getUpgradeLine(game.ruleset, "Warrior").map { it.name })
        assertEquals(listOf("Horseman", "Knight", "Cavalry", "Landship", "Tank", "Modern Armor", "Giant Death Robot"),
            ArmyAssembly.getUpgradeLine(game.ruleset, "Horseman").map { it.name })
        assertEquals(listOf("Catapult", "Trebuchet", "Cannon", "Artillery", "Rocket Artillery"),
            ArmyAssembly.getUpgradeLine(game.ruleset, "Catapult").map { it.name })
    }

    @Test
    fun `the newest researched unit of each line is taken, resources are not needed`() {
        val civ = setUpCiv()
        research(civ, "Rifling", "Military Science", "Chemistry")
        val general = game.addUnit("Great General", civ, game.getTile(1, 0))

        assertEquals(mapOf("Warrior" to "Rifleman", "Horseman" to "Cavalry", "Catapult" to "Cannon"), armyOf(general))
    }

    @Test
    fun `assembling replaces the general with 5 units that cannot move this turn`() {
        val civ = setUpCiv()
        research(civ, "Rifling", "Military Science", "Chemistry")
        val general = game.addUnit("Great General", civ, game.getTile(1, 0))
        val action = ArmyAssembly.getAssembleArmyActions(general, general.getTile()).single()
        assertNotNull(action.action)
        assertNotNull("the player is asked first", action.confirmation)

        val army = ArmyAssembly.assemble(general)

        assertTrue(general.isDestroyed)
        assertEquals(5, army.size)
        assertEquals(mapOf("Rifleman" to 3, "Cavalry" to 1, "Cannon" to 1), army.groupingBy { it.name }.eachCount())
        assertTrue(army.all { it.currentMovement == 0f })
        assertTrue(army.all { it.getTile().aerialDistanceTo(game.getTile(1, 0)) <= 2 })
        assertTrue(civ.notifications.any { it.text.contains("has assembled an army of [5] units") })
    }

    @Test
    fun `national units replace the line units - Soviet Union`() {
        val soviets = setUpCiv("Soviet Union")
        research(soviets, "Plastics", "Combined Arms", "Rocketry")
        val general = game.addUnit("Great General", soviets, game.getTile(1, 0))

        assertEquals(mapOf("Warrior" to "Red Army Soldier", "Horseman" to "Super-Heavy Tank", "Catapult" to "Rocket Artillery"), armyOf(general))
    }

    @Test
    fun `a line without a researched unit gives nothing`() {
        val civ = setUpCiv() // only the starting techs: Warrior
        val general = game.addUnit("Great General", civ, game.getTile(1, 0))
        assertEquals(mapOf("Warrior" to "Warrior", "Horseman" to null, "Catapult" to null), armyOf(general))

        val army = ArmyAssembly.assemble(general)
        assertEquals(3, army.size)
        assertTrue(army.all { it.name == "Warrior" })
    }

    @Test
    fun `the mongol khan assembles an army too`() {
        val mongols = setUpCiv("Mongolia")
        research(mongols, "Horseback Riding", "Mathematics")
        val khan = game.addUnit("Khan", mongols, game.getTile(1, 0))
        assertEquals(mapOf("Warrior" to "Warrior", "Horseman" to "Horseman", "Catapult" to "Catapult"), armyOf(khan))
    }

    @Test
    fun `not outside own territory, not without movement`() {
        val civ = setUpCiv()
        val outside = game.addUnit("Great General", civ, game.getTile(6, 0))
        assertTrue(ArmyAssembly.getAssembleArmyActions(outside, outside.getTile()).none())
        assertTrue(ArmyAssembly.assemble(outside).isEmpty())
        assertTrue(!outside.isDestroyed)

        val tired = game.addUnit("Great General", civ, game.getTile(1, 0))
        tired.currentMovement = 0f
        assertNull(ArmyAssembly.getAssembleArmyActions(tired, tired.getTile()).single().action)
    }

    @Test
    fun `the great admiral cannot assemble an army`() {
        setUpCiv() // the map has no water for the admiral, its unit type is enough
        assertTrue(!game.ruleset.units["Great Admiral"]!!.hasUnique(com.unciv.models.ruleset.unique.UniqueType.AssemblesArmy))
        assertTrue(game.ruleset.units["Great General"]!!.hasUnique(com.unciv.models.ruleset.unique.UniqueType.AssemblesArmy))
    }
}
