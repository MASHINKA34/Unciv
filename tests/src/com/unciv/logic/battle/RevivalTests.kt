package com.unciv.logic.battle

import com.unciv.json.json
import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.civilization.managers.TurnManager
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.online.AreaStrikes
import com.unciv.online.DevPanelActions
import com.unciv.online.Revival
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
 * Unciv Online (edits after stage 8, pack 3): units of the Mechanites rise again - reanimation on the spot in a squad,
 * revival near the nearest own city after 3 turns ([Revival]). Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class RevivalTests {
    private val game = TestGame()
    private lateinit var mechanites: Civilization
    private lateinit var enemy: Civilization
    private lateinit var nearCity: City
    private lateinit var farCity: City

    /** "Always rises on the spot in a squad" - the 25% of the Undying made certain for the tests */
    private val squad = "<when at least [2] other [{Military} {Land}] units of yours are within [1] tiles>"

    @Before
    fun setUp() {
        game.makeHexagonalMap(12)
        mechanites = game.addCiv(game.ruleset.nations["Mechanites"]!!, isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        nearCity = game.addCity(mechanites, tile(6, 0))
        farCity = game.addCity(mechanites, tile(-8, 0))
        game.addCity(enemy, tile(0, 9))
        mechanites.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)

    private fun lastNotification(civ: Civilization): String = civ.notifications.last().text

    /** A land unit of the Mechanites that always rises on the spot in a squad, and also rises again near a city */
    private fun certainReanimator(): String = game.createBaseUnit("Gunpowder",
        "[100]% chance to rise again on the spot with [30] HP when killed $squad",
        "Rises again near the nearest own city [3] turns after being killed, with [50] HP").apply { strength = 30 }.name

    private fun startTurns(count: Int) = repeat(count) { Revival.startTurn(mechanites) }

    // region Revival near a city

    @Test
    fun `a killed mechanite warrior rises again near the nearest city after 3 turns`() {
        val warrior = game.addUnit("Mechanite Warrior", mechanites, tile(3, 0))
        warrior.promotions.XP = 17
        warrior.promotions.addPromotion("Shock I", isFree = true)
        warrior.instanceName = "Seret"
        val id = warrior.id

        warrior.takeDamage(warrior.health)

        assertTrue(warrior.isDestroyed)
        assertEquals(1, mechanites.revivals.pending.size)
        val pending = mechanites.revivals.pending.first()
        assertEquals(3, pending.turnsLeft)
        assertEquals(50, pending.health)
        assertEquals("Our [Mechanite Warrior] was killed and will rise again near [${nearCity.name}] in [3] turns", lastNotification(mechanites))

        startTurns(2)
        assertTrue("not yet", mechanites.units.getCivUnits().none { it.name == "Mechanite Warrior" })
        startTurns(1)

        val risen = mechanites.units.getCivUnits().single { it.name == "Mechanite Warrior" }
        assertEquals(id, risen.id)
        assertEquals(50, risen.health)
        assertEquals(0f, risen.currentMovement)
        assertEquals(17, risen.promotions.XP)
        assertTrue(risen.promotions.promotions.contains("Shock I"))
        assertEquals("Seret", risen.instanceName)
        assertTrue("near the nearest city", risen.getTile().aerialDistanceTo(nearCity.getCenterTile()) <= 1)
        assertTrue(mechanites.revivals.pending.isEmpty())
        assertEquals("Our [Mechanite Warrior] rose again near [${nearCity.name}]", lastNotification(mechanites))
    }

    @Test
    fun `the turn start of the civilization counts down the revivals`() {
        game.addUnit("Mechanite Warrior", mechanites, tile(3, 0)).apply { takeDamage(health) }
        assertEquals(3, mechanites.revivals.pending.single().turnsLeft)
        TurnManager(mechanites).startTurn()
        assertEquals(2, mechanites.revivals.pending.single().turnsLeft)
    }

    @Test
    fun `in a real start of turn the risen unit has no movement and cannot attack`() {
        val warrior = game.addUnit("Mechanite Warrior", mechanites, tile(3, 0))
        val id = warrior.id
        warrior.takeDamage(warrior.health)
        mechanites.revivals.pending.single().turnsLeft = 1

        TurnManager(mechanites).startTurn()

        assertTrue("it rose this turn", mechanites.revivals.pending.isEmpty())
        val risen = mechanites.units.getCivUnits().single { it.id == id }
        assertEquals("no movement in the turn it rises", 0f, risen.currentMovement)
        assertFalse("no attack in the turn it rises", risen.canAttack())
    }

    @Test
    fun `the unit is lost when the civilization has no city left`() {
        game.addUnit("Mechanite Warrior", mechanites, tile(3, 0)).apply { takeDamage(health) }
        nearCity.destroyCity(overrideSafeties = true)
        farCity.destroyCity(overrideSafeties = true)
        startTurns(3)
        assertTrue(mechanites.revivals.pending.isEmpty())
        assertTrue(mechanites.units.getCivUnits().none { it.name == "Mechanite Warrior" })
        assertEquals("Our [Mechanite Warrior] could not rise again: we have no cities", lastNotification(mechanites))
    }

    @Test
    fun `the city nearest to the place of death is chosen`() {
        game.addUnit("Mechanite Warrior", mechanites, tile(-6, 1)).apply { takeDamage(health) }
        startTurns(3)
        val risen = mechanites.units.getCivUnits().single { it.name == "Mechanite Warrior" }
        assertTrue(risen.getTile().aerialDistanceTo(farCity.getCenterTile()) <= 1)
    }

    @Test
    fun `units without the unique stay dead, removed units do not rise`() {
        game.addUnit("Warrior", mechanites, tile(3, 0)).apply { takeDamage(health) }
        assertTrue(mechanites.revivals.pending.isEmpty())
        game.addUnit("Mechanite Warrior", mechanites, tile(3, 1)).destroy() // disbanded, upgraded or removed is no death
        assertTrue(mechanites.revivals.pending.isEmpty())
    }

    @Test
    fun `barbarians never rise again`() {
        val barbarians = game.addBarbarianCiv()
        val unit = game.addUnit("Mechanite Warrior", barbarians, tile(3, 0))
        assertEquals("barbarians do not rise again", Revival.getCannotBeRevivedReason(unit, null))
        unit.takeDamage(unit.health)
        assertTrue(barbarians.revivals.pending.isEmpty())
        assertNull(Revival.getCannotBeRevivedReason(game.addUnit("Mechanite Warrior", mechanites, tile(3, 1)), null))
    }

    @Test
    fun `a unit killed in battle rises again`() {
        val warrior = game.addUnit("Mechanite Warrior", mechanites, tile(3, 0))
        warrior.health = 1
        val attacker = game.addUnit("Rifleman", enemy, tile(4, 0))
        Battle.attack(MapUnitCombatant(attacker), MapUnitCombatant(warrior))
        assertTrue(warrior.isDestroyed)
        assertEquals(1, mechanites.revivals.pending.size)
    }

    @Test
    fun `the eternal commander rises again when an enemy enters its tile`() {
        val commander = game.addUnit("Eternal Commander", mechanites, tile(3, 0))
        val attacker = game.addUnit("Rifleman", enemy, tile(4, 0))
        BattleUnitCapture.captureCivilianUnit(MapUnitCombatant(attacker), MapUnitCombatant(commander))
        assertTrue(commander.isDestroyed)
        val pending = mechanites.revivals.pending.single()
        assertEquals("Eternal Commander", pending.unitName)
        assertEquals(100, pending.health)
        assertEquals("an enemy entered its tile", pending.cause)
    }

    @Test
    fun `pending revivals are saved with the game`() {
        game.addUnit("Mechanite Warrior", mechanites, tile(3, 0)).apply { takeDamage(health) }
        val clone = mechanites.clone()
        assertEquals(1, clone.revivals.pending.size)
        clone.revivals.pending.first().turnsLeft = 1
        assertEquals("the clone is a copy", 3, mechanites.revivals.pending.first().turnsLeft)
        val restored = game.gameInfo.clone().getCivilization(mechanites.civID)
        assertEquals("Mechanite Warrior", restored.revivals.pending.single().unitName)
    }

    @Test
    fun `pending revivals survive the save file format`() {
        val warrior = game.addUnit("Mechanite Warrior", mechanites, tile(3, 0))
        warrior.promotions.XP = 21
        warrior.promotions.addPromotion("Shock I", isFree = true)
        warrior.takeDamage(warrior.health)
        mechanites.revivals.reanimatedOnTurn["7"] = 4

        val text = json().toJson(mechanites.revivals)
        val loaded = json().fromJson(Revival.CivRevivals::class.java, text)
        val pending = loaded.pending.single()
        assertEquals("Mechanite Warrior", pending.unitName)
        assertEquals(tile(3, 0).position, pending.deathPosition)
        assertEquals(3, pending.turnsLeft)
        assertEquals(21, pending.promotions.XP)
        assertTrue(pending.promotions.promotions.contains("Shock I"))
        assertEquals(4, loaded.reanimatedOnTurn["7"])

        mechanites.revivals = loaded
        startTurns(3)
        val risen = mechanites.units.getCivUnits().single { it.name == "Mechanite Warrior" }
        assertEquals(21, risen.promotions.XP)
    }

    @Test
    fun `the developer panel kills a unit and shortens the revivals`() {
        val panel = DevPanelActions(game.gameInfo, mechanites)
        panel.killUnit(game.addUnit("Mechanite Warrior", mechanites, tile(3, 0)))
        assertEquals(1, mechanites.revivals.pending.size)
        assertEquals(1, panel.shortenRevivals(mechanites))
        startTurns(1)
        assertEquals(1, mechanites.units.getCivUnits().count { it.name == "Mechanite Warrior" })
    }

    // endregion
    // region Reanimation on the spot

    /** [unit] with two military land units of its civ next to it */
    private fun inSquad(unit: MapUnit): MapUnit {
        val tile = unit.getTile()
        val free = tile.neighbors.filter { it.isLand && it.militaryUnit == null }.take(2).toList()
        for (neighbor in free) game.addUnit("Warrior", unit.civ, neighbor)
        return unit
    }

    @Test
    fun `in a squad the unit rises again on the spot with 30 HP`() {
        val unit = inSquad(game.addUnit(certainReanimator(), mechanites, tile(0, 0)))
        unit.promotions.XP = 8
        val id = unit.id
        unit.takeDamage(unit.health)

        val risen = tile(0, 0).militaryUnit
        assertNotNull("stands up again on its tile", risen)
        assertEquals(id, risen!!.id)
        assertEquals(30, risen.health)
        assertEquals(8, risen.promotions.XP)
        assertEquals(0f, risen.currentMovement)
        assertTrue("no revival on top of it", mechanites.revivals.pending.isEmpty())
        assertEquals("Our [${risen.name}] rose again with [30] HP", lastNotification(mechanites))
    }

    @Test
    fun `out of a squad there is no reanimation, only the revival`() {
        val unit = game.addUnit(certainReanimator(), mechanites, tile(0, 0))
        game.addUnit("Warrior", mechanites, tile(1, 0)) // one is not enough
        assertNull(Revival.getReanimation(unit))
        unit.takeDamage(unit.health)
        assertNull(tile(0, 0).militaryUnit)
        assertEquals(1, mechanites.revivals.pending.size)
    }

    @Test
    fun `a unit is reanimated at most once per turn`() {
        inSquad(game.addUnit(certainReanimator(), mechanites, tile(0, 0)))
        val first = tile(0, 0).militaryUnit!!
        first.takeDamage(first.health)
        val second = tile(0, 0).militaryUnit!!
        assertEquals(first.id, second.id)

        second.takeDamage(second.health)
        assertNull("the second death in the same turn is final", tile(0, 0).militaryUnit)
        assertEquals("then it waits for the revival", 1, mechanites.revivals.pending.size)
    }

    @Test
    fun `the killer is told that the enemy rose again`() {
        val unit = inSquad(game.addUnit(certainReanimator(), mechanites, tile(0, 0)))
        unit.health = 1
        val attacker = game.addUnit("Rifleman", enemy, tile(0, 0).neighbors.first { it.isLand && it.militaryUnit == null })
        Battle.attack(MapUnitCombatant(attacker), MapUnitCombatant(unit))
        assertEquals(30, tile(0, 0).militaryUnit?.health)
        assertTrue(enemy.notifications.any { it.text == "The enemy [${unit.name}] ([${mechanites.civName}]) rose again with [30] HP" })
        assertFalse("the attacker did not take the tile", tile(0, 0).getUnits().contains(attacker))
    }

    @Test
    fun `the roll decides the reanimation`() {
        val unit = game.addUnit("Undying (Gauss)", mechanites, tile(0, 0))
        val roll = Revival.reanimationRoll(unit)
        assertTrue(roll in 0..99)
        assertEquals("the same in the same turn", roll, Revival.reanimationRoll(unit))
        val result = Revival.tryReanimate(unit.also { it.destroy() }, Revival.ReviveRule(roll, 30), null)
        assertNull("a roll equal to the chance fails", result)
    }

    // endregion
    // region Junction with pack 5: units killed by the Soviet guards stay dead

    @Test
    fun `a unit killed by the soviet guards neither rises on the spot nor revives`() {
        val unit = inSquad(game.addUnit(certainReanimator(), mechanites, tile(0, 0)))
        unit.health = 1
        val guards = game.addUnit("Guards Assault Infantry", enemy, tile(0, 0).neighbors.first { it.isLand && it.militaryUnit == null })
        assertEquals("killed by Guards Assault Infantry, whose kills cannot be revived",
            Revival.getCannotBeRevivedReason(unit, MapUnitCombatant(guards)))

        Battle.attack(MapUnitCombatant(guards), MapUnitCombatant(unit))
        assertTrue(unit.isDestroyed)
        assertTrue("not reanimated", tile(0, 0).militaryUnit == null || tile(0, 0).militaryUnit!!.civ != mechanites)
        assertTrue("no revival", mechanites.revivals.pending.isEmpty())
    }

    @Test
    fun `a unit killed by the grenade of the soviet guards stays dead too`() {
        val guards = game.addUnit("Guards Assault Infantry", enemy, tile(0, 0))
        val target = tile(0, 0).neighbors.first()
        val zone = AreaStrikes.getZone(guards.getTile(), target)
        val defender = game.addUnit("Warrior", mechanites, zone[0])
        val behind = inSquad(game.addUnit(certainReanimator(), mechanites, zone[1]))
        behind.health = 5

        Battle.attack(MapUnitCombatant(guards), MapUnitCombatant(defender))
        assertTrue("the grenade was thrown", guards.grenadeThrown)
        assertTrue(behind.isDestroyed)
        assertNull("not reanimated", zone[1].militaryUnit)
        assertTrue("no revival", mechanites.revivals.pending.isEmpty())
    }

    // endregion
}
