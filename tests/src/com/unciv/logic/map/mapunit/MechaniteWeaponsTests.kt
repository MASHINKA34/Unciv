package com.unciv.logic.map.mapunit

import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.BattleDamage
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.actions.UnitActions
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitActionType
import com.unciv.online.MechaniteWeapons
import com.unciv.online.Squads
import com.unciv.online.Swarms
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
 * Unciv Online (edits after stage 8, pack 3): weapons of the Undying and the Prefect ([MechaniteWeapons]), the chain lightning
 * of the Tesla, the squad conditional ([Squads.isInSquad]) and the swarm repair of the new units. Output is shown for the logs.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class MechaniteWeaponsTests {
    private val game = TestGame()
    private lateinit var mechanites: Civilization
    private lateinit var enemy: Civilization
    private lateinit var neutral: Civilization

    @Before
    fun setUp() {
        game.makeHexagonalMap(10)
        mechanites = game.addCiv(game.ruleset.nations["Mechanites"]!!, isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        neutral = game.addCiv()
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        game.addCity(mechanites, tile(-6, 0))
        game.addCity(enemy, tile(6, 0))
        mechanites.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
        mechanites.getDiplomacyManagerOrMeet(neutral)
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)

    @Test
    fun `switching an upgraded weapon preserves the tier and the new weapon abilities`() {
        val gauss = game.addUnit("Undying (Gauss)", mechanites, tile(0, 0))
        gauss.upgrade.performUpgrade(gauss.upgrade.getUpgrades().single(), isFree = true)
        gauss.currentMovement = 2f
        val tesla = MechaniteWeapons.switch(gauss, game.ruleset.units.getValue("Undying (Tesla)"))!!
        assertEquals("Machine Gun", tesla.equipmentTier)
        assertEquals(game.ruleset.units.getValue("Undying (Tesla)").uniques, tesla.baseUnit.uniques)
        assertTrue(tesla.baseUnit.rangedStrength > 28)
    }

    // region Switching weapons

    @Test
    fun `the undying switches between gauss and tesla keeping id, health, experience and promotions`() {
        val gauss = game.addUnit("Undying (Gauss)", mechanites, tile(0, 0))
        gauss.health = 70
        gauss.promotions.XP = 12
        gauss.promotions.addPromotion("Accuracy I", isFree = true)
        val id = gauss.id

        val actions = UnitActions.getUnitActions(gauss, UnitActionType.SwitchWeapon).toList()
        assertEquals(1, actions.size)
        assertEquals("Undying (Tesla)", actions.single().id)
        assertNotNull("available before moving", actions.single().action)
        actions.single().action!!.invoke()

        val tesla = tile(0, 0).militaryUnit!!
        assertEquals("Undying (Tesla)", tesla.name)
        assertEquals(id, tesla.id)
        assertEquals(70, tesla.health)
        assertEquals(12, tesla.promotions.XP)
        assertTrue(tesla.promotions.promotions.contains("Accuracy I"))
        assertEquals("the switch spends the turn", 0f, tesla.currentMovement)
        assertTrue(gauss.isDestroyed)
        assertEquals(28, tesla.baseUnit.rangedStrength)

        val back = UnitActions.getUnitActions(tesla, UnitActionType.SwitchWeapon).single()
        assertEquals("Undying (Gauss)", back.id)
        assertNull("not again in the same turn", back.action)
    }

    @Test
    fun `the prefect has two other weapons`() {
        val prefect = game.addUnit("Prefect (Scepter)", mechanites, tile(0, 0))
        val ids = UnitActions.getUnitActions(prefect, UnitActionType.SwitchWeapon).map { it.id }.toList()
        assertEquals(listOf("Prefect (Decay Blade)", "Prefect (Particle Projector)"), ids)
        val blade = MechaniteWeapons.switch(prefect, game.ruleset.units["Prefect (Decay Blade)"]!!)!!
        assertTrue("the blade is melee", blade.baseUnit.isMelee())
        assertEquals(85, blade.baseUnit.strength)
        val projector = game.ruleset.units["Prefect (Particle Projector)"]!!
        assertEquals(2, projector.range)
        assertEquals(80, projector.rangedStrength)
        assertEquals(55, projector.strength)
    }

    @Test
    fun `no switch after moving or attacking`() {
        val gauss = game.addUnit("Undying (Gauss)", mechanites, tile(0, 0))
        gauss.currentMovement = 1f
        assertEquals("Already moved this turn", MechaniteWeapons.getCannotSwitchReason(gauss))
        assertNull(MechaniteWeapons.switch(gauss, game.ruleset.units["Undying (Tesla)"]!!))
        assertFalse("nothing changed", gauss.isDestroyed)
        gauss.currentMovement = gauss.getMaxMovement().toFloat()
        gauss.attacksThisTurn = 1
        assertEquals("Already attacked this turn", MechaniteWeapons.getCannotSwitchReason(gauss))
        assertNull(MechaniteWeapons.getCannotSwitchReason(game.addUnit("Undying (Gauss)", mechanites, tile(0, 2))))
    }

    @Test
    fun `other units have no switch`() {
        val gatling = game.addUnit("Gatling Gun", enemy, tile(0, 0))
        assertTrue(UnitActions.getUnitActions(gatling, UnitActionType.SwitchWeapon).none())
        assertNull("only the switch is refused", MechaniteWeapons.switch(gatling, game.ruleset.units["Undying (Tesla)"]!!))
    }

    // endregion
    // region Chain lightning

    @Test
    fun `chain lightning hits the two most damaged enemies next to the target and never kills`() {
        val tesla = game.addUnit("Undying (Tesla)", mechanites, tile(0, 0))
        val target = game.addUnit("Rifleman", enemy, tile(1, 0))
        val targetTile = target.getTile()
        val around = targetTile.neighbors.filter { it.isLand && it.militaryUnit == null && it != tesla.getTile() }.toList()
        val hurt = game.addUnit("Rifleman", enemy, around[0]).apply { health = 40 }
        val dying = game.addUnit("Rifleman", enemy, around[1]).apply { health = 5 }
        val healthy = game.addUnit("Rifleman", enemy, around[2])
        val neutralUnit = game.addUnit("Rifleman", neutral, around[3]).apply { health = 20 }
        val own = game.addUnit("Warrior", mechanites, around[4]).apply { health = 30 }

        Battle.attack(MapUnitCombatant(tesla), MapUnitCombatant(target))

        assertEquals("the most damaged first, kept at 1 HP", 1, dying.health)
        assertFalse(dying.isDestroyed)
        assertEquals(30, hurt.health)
        assertEquals("only 2 targets", 100, healthy.health)
        assertEquals("not at war", 20, neutralUnit.health)
        assertEquals("not own units", 30, own.health)
        assertTrue(enemy.notifications.any { it.text == "Chain lightning of [Undying (Tesla)] ([${mechanites.civName}]) hit [2] of our units" })
    }

    @Test
    fun `the gauss has no chain lightning`() {
        val gauss = game.addUnit("Undying (Gauss)", mechanites, tile(0, 0))
        val target = game.addUnit("Rifleman", enemy, tile(1, 0))
        val other = game.addUnit("Rifleman", enemy, target.getTile().neighbors.first { it.isLand && it.militaryUnit == null && it != gauss.getTile() })
        Battle.attack(MapUnitCombatant(gauss), MapUnitCombatant(target))
        assertEquals(100, other.health)
    }

    // endregion
    // region Squad

    @Test
    fun `the squad gives 20 percent in attack and 25 percent in defence`() {
        val undying = game.addUnit("Undying (Gauss)", mechanites, tile(0, 0))
        val enemyUnit = game.addUnit("Rifleman", enemy, tile(2, 0))
        fun attack() = BattleDamage.getAttackModifiers(MapUnitCombatant(undying), MapUnitCombatant(enemyUnit), undying.getTile())
        fun defence() = BattleDamage.getDefenceModifiers(MapUnitCombatant(enemyUnit), MapUnitCombatant(undying), enemyUnit.getTile())
        assertFalse("alone: ${attack()}", attack().values.contains(20))
        assertFalse("alone: ${defence()}", defence().values.contains(25))

        game.addUnit("Warrior", mechanites, tile(-1, 0))
        assertFalse("one is not enough: ${attack()}", attack().values.contains(20))
        game.addUnit("Mechanite Warrior", mechanites, tile(0, -1))
        assertTrue("in a squad: ${attack()}", attack().values.contains(20))
        assertTrue("in a squad: ${defence()}", defence().values.contains(25))
    }

    @Test
    fun `civilians, enemies and far units do not make a squad`() {
        val undying = game.addUnit("Undying (Gauss)", mechanites, tile(0, 0))
        game.addUnit("Small Swarm", mechanites, tile(-1, 0))
        game.addUnit("Rifleman", enemy, tile(1, 0))
        game.addUnit("Warrior", mechanites, tile(0, 2))
        game.addUnit("Warrior", mechanites, tile(0, -1))
        assertEquals(1, Squads.countSquadMates(undying, undying.getTile(), "{Military} {Land}", 1))
    }

    // endregion
    // region Repair by swarms

    @Test
    fun `swarms repair the new units of the mechanites`() {
        val names = listOf("Mechanite Warrior", "Undying (Gauss)", "Undying (Tesla)", "Prefect (Scepter)",
            "Prefect (Decay Blade)", "Prefect (Particle Projector)", "Guardian")
        val swarm = game.addUnit("Medium Swarm", mechanites, tile(0, 0))
        for (name in names) {
            val unit = game.addUnit(name, mechanites, tile(1, 0))
            assertEquals(name, 20, Swarms.getRepairAmount(swarm, unit))
            unit.destroy()
        }
        assertEquals("other infantry is not repaired", 0, Swarms.getRepairAmount(swarm, game.addUnit("Rifleman", mechanites, tile(1, 0))))
    }

    // endregion
}
