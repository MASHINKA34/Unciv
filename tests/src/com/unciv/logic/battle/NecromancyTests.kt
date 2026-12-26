package com.unciv.logic.battle

import com.unciv.json.json
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.civilization.managers.TurnManager
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.Necromancy
import com.unciv.online.Packs
import com.unciv.online.Possession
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
 * Unciv Online, stage 9: the dead of the Undead - graves, the Necromancer, the Reaper, the Skeleton - and the possession of the Banshee.
 * Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class NecromancyTests {
    private val game = TestGame()
    private lateinit var undead: Civilization
    private lateinit var enemy: Civilization

    @Before
    fun setUp() {
        game.makeHexagonalMap(10)
        game.setSpeed("Standard")
        undead = game.addCiv(game.ruleset.nations["Undead"]!!, isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings (not set up in tests)
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        undead.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)
    private fun unit(name: String, civ: Civilization, x: Int, y: Int): MapUnit = game.addUnit(name, civ, tile(x, y))
    private fun kill(unit: MapUnit) = unit.takeDamage(unit.health)
    private fun skeletons(): List<MapUnit> = undead.units.getCivUnits().filter { it.name == "Skeleton" || it.name == Necromancy.ARCHER }.toList()

    // region The Necromancer

    @Test
    fun `a necromancer raises a skeleton at the start of the turn for an enemy that died within 2 tiles`() {
        val necromancer = unit("Necromancer", undead, 0, 0)
        val victim = unit("Swordsman", enemy, 2, 0)
        kill(victim)
        assertEquals(1, undead.graves.size)
        assertEquals("Swordsman", undead.graves.single().unitName)
        assertTrue("other civilizations without necromancers keep no graves", enemy.graves.isEmpty())
        assertEquals(listOf("Graves nearby: [1], [1] rise at the start of our next turn"), Necromancy.getStatusLines(necromancer))

        TurnManager(undead).startTurn()

        val skeleton = skeletons().single()
        assertEquals(tile(2, 0), skeleton.getTile())
        assertEquals("risen without movement", 0f, skeleton.currentMovement)
        assertTrue(undead.graves.isEmpty())
        assertTrue(undead.notifications.any { it.text == "Our [Necromancer] raised [1] [${skeleton.name}] from the dead" })
    }

    @Test
    fun `graves survive the save file format and the copy of the game`() {
        unit("Necromancer", undead, 0, 0)
        kill(unit("Swordsman", enemy, 2, 0))
        val text = json().toJson(undead)
        val loaded = json().fromJson(Civilization::class.java, text)
        val grave = loaded.graves.single()
        assertEquals("Swordsman", grave.unitName)
        assertEquals(enemy.civID, grave.ownerCivID)
        assertEquals(tile(2, 0).position, grave.position)
        assertEquals(game.gameInfo.turns, grave.turn)

        val copy = undead.clone().graves.single()
        assertEquals("Swordsman", copy.unitName)
        assertEquals(tile(2, 0).position, copy.position)
        assertTrue("the copy is a separate object", copy !== undead.graves.single())
    }

    @Test
    fun `own units count too, at most 2 rise per turn and far graves are gone`() {
        unit("Necromancer", undead, 0, 0)
        kill(unit("Ghoul", undead, 1, 0))
        kill(unit("Ghoul", undead, 0, 1))
        kill(unit("Ghoul", undead, -1, 0))
        kill(unit("Swordsman", enemy, 5, 0))
        assertEquals(4, undead.graves.size)
        Necromancy.startTurn(undead)
        assertEquals(2, skeletons().size)
        assertTrue("left-over graves are gone", undead.graves.isEmpty())
        Necromancy.startTurn(undead)
        assertEquals("only deaths since the last turn count", 2, skeletons().size)
    }

    @Test
    fun `no grave without a necromancer, for a skeleton, for a civilian or for a unit that rose again`() {
        kill(unit("Swordsman", enemy, 2, 0))
        assertTrue("no necromancer - no grave", undead.graves.isEmpty())

        unit("Necromancer", undead, 0, 0)
        unit("Swordsman", enemy, 8, 0) // the enemy must not be defeated, or its units do not rise again
        kill(unit("Skeleton", undead, 1, 0))
        kill(unit("Worker", enemy, 0, 1))
        val reanimator = game.createBaseUnit("Gunpowder", "[100]% chance to rise again on the spot with [30] HP when killed")
            .apply { strength = 30 }.name
        kill(unit(reanimator, enemy, -1, 0))
        assertEquals("the reanimated unit stands", 30, tile(-1, 0).militaryUnit?.health)
        assertTrue(undead.graves.isEmpty())
    }

    @Test
    fun `every fallen member of a pack leaves a grave`() {
        unit("Necromancer", undead, 0, 0)
        val front = unit("Warrior", undead, 2, 0)
        assertTrue(Packs.merge(front, unit("Warrior", undead, 3, 0)))
        front.packLockTurn = -1; front.packMembers.forEach { it.packLockTurn = -1 }
        assertTrue(Packs.merge(front, unit("Warrior", undead, 2, 1)))
        Packs.takeAreaDamage(front, 10, "test blast", enemy, memberAmount = 100)
        assertEquals(1, Packs.getSize(front))
        assertEquals(2, undead.graves.size)
    }

    // endregion
    // region The Reaper and the Skeleton

    @Test
    fun `units killed by the Reaper rise as skeletons right after the battle and leave no grave`() {
        unit("Necromancer", undead, -3, 0)
        val reaper = unit("Reaper", undead, 0, 0)
        val victim = unit("Swordsman", enemy, 1, 0)
        victim.health = 1
        Battle.attack(MapUnitCombatant(reaper), MapUnitCombatant(victim))
        assertTrue(victim.isDestroyed)
        val skeleton = skeletons().single()
        assertEquals("risen without movement", 0f, skeleton.currentMovement)
        assertTrue("on or next to the tile of the kill", skeleton.getTile().aerialDistanceTo(tile(1, 0)) <= 1)
        assertTrue("no grave as well", undead.graves.isEmpty())
        assertTrue(undead.notifications.any { it.text == "An enemy killed by our [Reaper] rose as our [${skeleton.name}]" })
    }

    @Test
    fun `skeletons cost no upkeep and no supply, join no packs and grow with the era`() {
        val skeleton = unit("Skeleton", undead, 0, 0)
        assertEquals(0, Packs.getSupplyUsed(undead))
        assertFalse(Packs.canFormPacks(skeleton))
        assertTrue(game.ruleset.units["Skeleton"]!!.hasUnique(UniqueType.Unbuildable))
        val upkeep = undead.stats.getStatMapForNextTurn()["Unit upkeep"]?.gold ?: 0f
        repeat(10) { unit("Skeleton", undead, 1 + it % 3, it / 3) }
        assertEquals("ten more skeletons cost nothing", upkeep, undead.stats.getStatMapForNextTurn()["Unit upkeep"]?.gold ?: 0f)

        fun eraBonus() = skeleton.getMatchingUniques(UniqueType.Strength).sumOf { it.params[0].toInt() }
        assertEquals("Ancient era: 6", 0, eraBonus())
        for (tech in listOf("Bronze Working", "Pottery", "Animal Husbandry", "Archery", "Mining", "Writing", "Calendar",
                "The Wheel", "Masonry", "Sailing", "Trapping", "Optics", "Horseback Riding", "Mathematics", "Iron Working",
                "Philosophy", "Construction", "Currency", "Drama and Poetry", "Civil Service"))
            undead.tech.addTechnology(tech)
        skeleton.updateUniques()
        assertEquals("Medieval era: 13", 117, eraBonus())
    }

    // endregion
    // region The Banshee

    @Test
    fun `a banshee possesses an adjacent weak enemy, which joins the undead, and is gone`() {
        val banshee = unit("Banshee", undead, 0, 0)
        val target = unit("Swordsman", enemy, 1, 0)
        target.health = 50
        target.promotions.XP = 7
        val action = Possession.getPossessActions(banshee, banshee.getTile()).single()
        assertEquals(UnitActionType.Possess, action.type)
        assertNotNull(action.action)

        action.action!!.invoke()

        assertTrue(banshee.isDestroyed)
        assertEquals(undead, target.civ)
        assertEquals(50, target.health)
        assertEquals(7, target.promotions.XP)
        assertEquals("cannot move this turn", 0f, target.currentMovement)
        assertEquals(target, tile(1, 0).militaryUnit)
        assertTrue(undead.notifications.any { it.text == "Our [Banshee] possessed an enemy [Swordsman]: it joins us" })
        assertTrue(enemy.notifications.any { it.text == "An enemy [Banshee] possessed our [Swordsman]: it joined [${undead.civName}]" })
    }

    @Test
    fun `no possession of a healthy unit, a unit in a city, a pack or at peace`() {
        val banshee = unit("Banshee", undead, 0, 0)
        val healthy = unit("Swordsman", enemy, 1, 0)
        healthy.health = 51
        assertEquals("Too healthy: at most [50] HP", Possession.getCannotPossessReason(banshee, healthy))
        assertNull(Possession.getPossessActions(banshee, banshee.getTile()).single().action)
        assertFalse(Possession.possess(banshee, healthy))
        assertEquals(enemy, healthy.civ)

        game.addCity(enemy, tile(0, 1))
        val garrison = tile(0, 1).militaryUnit ?: unit("Swordsman", enemy, 0, 1)
        garrison.health = 10
        assertEquals("The unit is in a city", Possession.getCannotPossessReason(banshee, garrison))

        val packFront = unit("Warrior", enemy, -1, 0)
        packFront.health = 10
        packFront.packMembers.add(com.unciv.online.PackMember().apply { id = 9001 })
        assertEquals("A pack cannot be possessed", Possession.getCannotPossessReason(banshee, packFront))

        val third = game.addCiv(isPlayer = true)
        undead.getDiplomacyManagerOrMeet(third)
        val neutral = unit("Swordsman", third, 1, -1)
        neutral.health = 10
        assertEquals("Not at war with its owner", Possession.getCannotPossessReason(banshee, neutral))
        assertFalse(banshee.isDestroyed)
    }

    @Test
    fun `the AI banshee possesses the weakest enemy next to it`() {
        val banshee = unit("Banshee", undead, 0, 0)
        val weak = unit("Swordsman", enemy, 1, 0).apply { health = 20 }
        val weaker = unit("Spearman", enemy, -1, 0).apply { health = 10 }
        assertTrue(Possession.automateAi(banshee))
        assertEquals(undead, weaker.civ)
        assertEquals(enemy, weak.civ)
        assertTrue(banshee.isDestroyed)
    }

    // endregion
    // region AI

    @Test
    fun `the AI wants one necromancer per 3 cities at war and follows the army with it`() {
        unit("Swordsman", enemy, 2, 0) // a civilization without units and cities is defeated - no war with it
        assertEquals(1, Necromancy.aiWantedNecromancers(undead))
        for (x in listOf(-6, -3, 3, 6)) game.addCity(undead, tile(x, 4))
        assertEquals(2, Necromancy.aiWantedNecromancers(undead))

        val necromancer = unit("Necromancer", undead, 0, -3)
        val atFront = unit("Ghoul", undead, 0, 0)
        unit("Ghoul", undead, 0, -5)
        undead.cache.updateViewableTiles()
        assertTrue(Necromancy.automateAi(necromancer))
        assertTrue("moved towards the unit at the front",
            necromancer.getTile().aerialDistanceTo(atFront.getTile()) < 3)
    }

    // endregion
}
