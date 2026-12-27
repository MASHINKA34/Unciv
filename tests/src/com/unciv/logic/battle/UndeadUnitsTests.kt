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
import com.unciv.online.Necromancy
import com.unciv.online.Packs
import com.unciv.online.Plastuns
import com.unciv.online.UndeadUnits
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import com.unciv.ui.components.fonts.Fonts
import com.unciv.ui.objectdescriptions.BaseUnitDescriptions.addUnitDifferences
import com.unciv.ui.objectdescriptions.FormattedLineListBuilder.Companion.buildCivilopediaText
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
 * Unciv Online, stage 9: the units of the Undead - their numbers, the plague of the Plague Cart and the Plague Mortar, the poison,
 * the frost of the Ice Serpent, the stench of the Abomination, the aura of the Death Knight, the web of the Crypt Spider and
 * the Ghost Ship. Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class UndeadUnitsTests {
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
    private fun unit(name: String, civ: Civilization, at: Tile): MapUnit = game.addUnit(name, civ, at)
    private fun startTurn(unit: MapUnit) = UnitTurnManager(unit).startTurn()
    private fun endTurn(unit: MapUnit) = UnitTurnManager(unit).endTurn()

    /** A random source whose every roll of 0 until 100 is [roll] */
    private fun fixedRoll(roll: Int) = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextInt(until: Int): Int = roll
    }

    // region The units

    private class Expected(val name: String, val replaces: String?, val strength: Int, val ranged: Int, val range: Int, val cost: Int,
                           val resource: String?)

    @Test
    fun `the units of the Undead have the numbers of the TZ and replace the stock units`() {
        val expected = listOf(
            Expected("Ghoul", "Warrior", 8, 0, 2, 40, null),
            Expected("Crypt Spider", "Archer", 5, 7, 2, 40, null),
            Expected("Plague Cart", "Catapult", 7, 8, 2, 75, null),
            Expected("Abomination", "Longswordsman", 22, 0, 2, 120, "Iron"),
            Expected("Gargoyle", "Knight", 35, 0, 2, 120, "Horses"),
            Expected("Bone Golem", "Rifleman", 45, 0, 2, 225, null),
            Expected("Plague Mortar", "Artillery", 21, 31, 4, 320, null),
            Expected("Ghost Ship", "Destroyer", 55, 0, 2, 375, null),
            Expected("Ice Serpent", "Bomber", 65, 65, 10, 375, "Oil"),
            Expected("Bone Colossus", "Modern Armor", 110, 0, 2, 425, "Aluminum"),
            Expected("Reaper", "Giant Death Robot", 210, 0, 2, 425, "Uranium"),
            Expected("Death Knight", "Great General", 0, 0, 2, -1, null),
        )
        for (e in expected) {
            val baseUnit = game.ruleset.units[e.name]!!
            assertEquals(e.name, "Undead", baseUnit.uniqueTo)
            assertEquals(e.name, e.replaces, baseUnit.replaces)
            assertEquals(e.name, e.strength, baseUnit.strength)
            assertEquals(e.name, e.ranged, baseUnit.rangedStrength)
            assertEquals(e.name, e.range, baseUnit.range)
            if (e.cost > 0) assertEquals(e.name, e.cost, baseUnit.cost)
            assertEquals(e.name, e.resource, baseUnit.requiredResource)
            if (e.replaces != null) {
                val replaced = game.ruleset.units[e.replaces]!!
                assertEquals("${e.name} upgrades like ${e.replaces}", replaced.upgradesTo, baseUnit.upgradesTo)
                assertEquals("${e.name} needs the technology of ${e.replaces}", replaced.requiredTech, baseUnit.requiredTech)
                assertEquals("${e.name} is a unit of the type of ${e.replaces}", replaced.unitType, baseUnit.unitType)
                assertEquals("the Undead build ${e.name} instead of ${e.replaces}", e.name, undead.getEquivalentUnit(e.replaces).name)
                assertEquals("other civilizations keep ${e.replaces}", e.replaces, enemy.getEquivalentUnit(e.replaces).name)
            }
        }
        assertTrue(game.ruleset.units["Gargoyle"]!!.hasUnique(UniqueType.IgnoresTerrainCost))
        assertTrue(game.ruleset.units["Ghoul"]!!.hasUnique(UniqueType.HealsAfterKilling))
        assertNotNull("the Death Knight has its own names", game.ruleset.unitNameGroups["Death Knight"])
    }

    // endregion
    // region Plague and poison

    @Test
    fun `a unit hit by the Plague Cart does not heal at the end of its next turn`() {
        val cart = unit("Plague Cart", undead, 0, 0)
        val victim = unit("Warrior", enemy, 2, 0)
        Battle.attack(MapUnitCombatant(cart), MapUnitCombatant(victim))
        val hurt = victim.health
        assertTrue(hurt in 1..99)
        assertEquals(0f, HealingBlocks.healingFactor(victim))

        startTurn(victim)
        endTurn(victim)
        assertEquals("no healing on its next turn", hurt, victim.health)

        startTurn(victim)
        assertFalse(victim.hasStatus(HealingBlocks.NO_HEALING))
        endTurn(victim)
        assertTrue("it heals again on the turn after", victim.health > hurt)
    }

    @Test
    fun `the Plague Mortar damages and poisons only its target for 2 turns`() {
        val mortar = unit("Plague Mortar", undead, 0, 0)
        val target = tile(4, 0)
        val zone = AreaStrikes.getZone(mortar.getTile(), target)
        val defender = unit("Rifleman", enemy, zone[0])
        val neighbors = zone.drop(1).map { unit("Rifleman", enemy, it) } + unit("Ghoul", undead, 4, 2)

        Battle.attack(MapUnitCombatant(mortar), MapUnitCombatant(defender))

        assertTrue(defender.health < 100)
        assertTrue(defender.hasStatus(UndeadUnits.POISONED))
        assertEquals(10, defender.poisonPerTurn)
        assertEquals(0f, HealingBlocks.healingFactor(defender))
        for (neighbor in neighbors) {
            assertEquals(100, neighbor.health)
            assertFalse(neighbor.hasStatus(UndeadUnits.POISONED))
            assertFalse(neighbor.hasStatus(HealingBlocks.NO_HEALING))
            assertEquals(0, neighbor.poisonPerTurn)
        }

        val before = defender.health
        startTurn(defender)
        assertEquals("poison on the first turn", before - 10, defender.health)
        endTurn(defender)
        assertEquals("no healing on the first turn", before - 10, defender.health)

        startTurn(defender)
        assertEquals("poison on the second turn", before - 20, defender.health)
        assertFalse(defender.hasStatus(UndeadUnits.POISONED))
        endTurn(defender)
        assertEquals("no healing on the second turn", before - 20, defender.health)

        startTurn(defender)
        assertEquals("the poison is over", before - 20, defender.health)
        assertEquals(0, defender.poisonPerTurn)
    }

    @Test
    fun `mortar poison cannot kill a weakened target`() {
        val mortar = unit("Plague Mortar", undead, 0, 0)
        val victim = unit("Rifleman", enemy, 3, 0)
        Battle.attack(MapUnitCombatant(mortar), MapUnitCombatant(victim))
        victim.health = 15
        startTurn(victim)
        assertEquals(5, victim.health)
        endTurn(victim)
        startTurn(victim)
        assertEquals("not below 1 HP", 1, victim.health)
    }

    @Test
    fun `poison hits every member of a pack`() {
        val front = unit("Warrior", enemy, 3, 0)
        // A pack of the enemy is not possible without the unique - build it directly
        front.packMembers.add(com.unciv.online.PackMember().apply { id = 9001; health = 80 })
        front.packMembers.add(com.unciv.online.PackMember().apply { id = 9002; health = 5 })
        UndeadUnits.afterStrike(MapUnitCombatant(unit("Plague Mortar", undead, 0, 0)), MapUnitCombatant(front))
        startTurn(front)
        assertEquals(90, front.health)
        assertEquals(listOf(70, 1), front.packMembers.map { it.health })
        assertEquals(3, Packs.getSize(front))
    }

    // endregion
    // region Frost

    @Test
    fun `a unit frozen by the Ice Serpent cannot move or attack on its next turn only`() {
        game.addCity(undead, tile(0, 0)) // an air unit needs a base
        val serpent = unit("Ice Serpent", undead, 0, 0)
        val victim = unit("Swordsman", enemy, 3, 0)
        UndeadUnits.afterStrike(MapUnitCombatant(serpent), MapUnitCombatant(victim), fixedRoll(19))
        assertTrue(victim.hasStatus(UndeadUnits.FROZEN))
        assertTrue(UndeadUnits.getStatusLines(victim).contains("Frozen: cannot move or attack on its next turn"))
        assertTrue(enemy.notifications.any { it.text == "An enemy [Ice Serpent] froze our [Swordsman]: it cannot move or attack on its next turn" })
        assertTrue(undead.notifications.any { it.text == "Our [Ice Serpent] froze an enemy [Swordsman]: it cannot move or attack on its next turn" })

        startTurn(victim)
        assertEquals(0f, victim.currentMovement)
        assertTrue(victim.cache.cannotMove)
        assertFalse(victim.canAttack())
        assertTrue(UndeadUnits.getStatusLines(victim).contains("Frozen: cannot move or attack this turn"))
        endTurn(victim)

        startTurn(victim)
        assertFalse(victim.hasStatus(UndeadUnits.FROZEN))
        assertEquals(victim.getMaxMovement().toFloat(), victim.currentMovement)
        assertFalse(victim.cache.cannotMove)
        assertTrue(victim.canAttack())
    }

    @Test
    fun `the frost has a 20 percent chance and does not touch cities`() {
        game.addCity(undead, tile(0, 0)) // an air unit needs a base
        val serpent = unit("Ice Serpent", undead, 0, 0)
        val victim = unit("Swordsman", enemy, 3, 0)
        UndeadUnits.afterStrike(MapUnitCombatant(serpent), MapUnitCombatant(victim), fixedRoll(20))
        assertFalse(victim.hasStatus(UndeadUnits.FROZEN))
        val city = game.addCity(enemy, tile(5, 0))
        UndeadUnits.afterStrike(MapUnitCombatant(serpent), CityCombatant(city), fixedRoll(0))
        assertTrue(undead.notifications.none { it.text.contains("froze") })
    }

    // endregion
    // region Stench

    @Test
    fun `enemy units ending their turn next to an Abomination lose 5 HP, not below 1, without stacking`() {
        unit("Abomination", undead, 0, 0)
        unit("Abomination", undead, 2, 0)
        val between = unit("Swordsman", enemy, 1, 0)
        val far = unit("Swordsman", enemy, 5, 0)
        val own = unit("Ghoul", undead, 0, 1)
        endTurn(between); endTurn(far); endTurn(own)
        assertEquals("two Abominations around count once", 95, between.health)
        assertEquals(100, far.health)
        assertEquals("own units do not suffer", 100, own.health)
        assertTrue(enemy.notifications.any { it.text == "Our [Swordsman] lost [5] HP to the stench of an enemy [Abomination]" })

        between.health = 3
        UndeadUnits.stench(between)
        assertEquals(1, between.health)
        UndeadUnits.stench(between)
        assertEquals(1, between.health)
    }

    @Test
    fun `there is no stench in peace`() {
        val third = game.addCiv(isPlayer = true)
        undead.getDiplomacyManagerOrMeet(third)
        unit("Abomination", undead, 0, 0)
        val neighbor = unit("Swordsman", third, 1, 0)
        UndeadUnits.stench(neighbor)
        assertEquals(100, neighbor.health)
    }

    // endregion
    // region The Death Knight

    @Test
    fun `own military units starting their turn next to a Death Knight get 1 more movement`() {
        unit("Death Knight", undead, 0, 0)
        val near = unit("Ghoul", undead, 1, 0)
        val onTile = unit("Ghoul", undead, 0, 0)
        val far = unit("Ghoul", undead, 4, 0)
        val enemyNear = unit("Swordsman", enemy, 0, 1)
        for (u in listOf(near, onTile, far, enemyNear)) startTurn(u)
        assertEquals(3f, near.currentMovement)
        assertEquals("the unit on its tile too", 3f, onTile.currentMovement)
        assertEquals(2f, far.currentMovement)
        assertEquals("enemies get nothing", 2f, enemyNear.currentMovement)
        assertEquals("the Death Knight is the Great General of the Undead", "Death Knight", undead.getEquivalentUnit("Great General").name)
        assertEquals(10, game.ruleset.units["Death Knight"]!!.getMatchingUniques(UniqueType.HealAdjacentUnits).single().params[0].toInt())
    }

    // endregion
    // region Stealth

    @Test
    fun `the Crypt Spider is visible and web rolls once at the fifty percent boundary`() {
        val spider = unit("Crypt Spider", undead, 0, 0)
        val victim = unit("Swordsman", enemy, 2, 0)
        endTurn(spider)
        startTurn(spider)
        assertFalse(spider.hasActiveInvisibilityUnique(enemy))
        assertTrue(Plastuns.getStatusLines(spider).isEmpty())
        fun hit(roll: Int) = UndeadUnits.afterStrike(MapUnitCombatant(spider), MapUnitCombatant(victim), fixedRoll(roll))
        hit(50)
        assertFalse(victim.hasStatus(UndeadUnits.WEBBED))
        hit(49)
        assertEquals(2, victim.getStatus(UndeadUnits.WEBBED)?.turnsLeft)
        startTurn(victim)
        assertFalse(victim.canAttack())
        assertFalse(victim.hasMovement())
        endTurn(victim)
        startTurn(victim)
        assertFalse(victim.hasStatus(UndeadUnits.WEBBED))
        assertTrue(victim.canAttack())
    }

    @Test
    fun `undead shooters can hit the last tile of their range but not the next one without moving`() {
        val ranges = listOf("Skeleton Archer" to 2, "Undead Crossbowman" to 2, "Bone Thrower" to 1,
            "Grave Machine Gun" to 1, "Bone Battery" to 2, "Plague Mortar" to 4)
        for ((row, entry) in ranges.withIndex()) {
            val (name, range) = entry
            val shooter = unit(name, undead, 0, row)
            val last = unit("Infantry", enemy, range, row).getTile()
            val outside = unit("Infantry", enemy, range + 1, row).getTile()
            undead.viewableTiles += setOf(last, outside)
            assertEquals(name, range, shooter.getRange())
            val targets = TargetHelper.getAttackableEnemies(shooter, shooter.movement.getDistanceToTiles(),
                tilesToCheck = listOf(last, outside), stayOnTile = true)
            assertEquals(name, listOf(last), targets.map { it.tileToAttack }.distinct())
        }
    }

    @Test
    fun `only the plague mortar omits its range from unit descriptions and upgrade comparisons`() {
        val units = game.ruleset.units
        val mortar = units.getValue("Plague Mortar")
        val artillery = units.getValue("Artillery")
        val city = game.addCity(undead, tile(0, 0))
        for (base in listOf(mortar, artillery)) {
            val pedia = base.getCivilopediaTextLines(game.ruleset).joinToString { it.text }
            for (text in listOf(pedia, base.getDescription(city))) {
                assertTrue(text, "${base.rangedStrength}${Fonts.rangedStrength}" in text)
                assertEquals(text, base == artillery, Fonts.range in text)
            }
        }
        fun comparison(from: String, to: String) = buildCivilopediaText {
            addUnitDifferences(game.ruleset, units.getValue(from), units.getValue(to))
        }.joinToString { it.text }
        val replacement = comparison("Artillery", "Plague Mortar")
        assertTrue(replacement, Fonts.rangedStrength in replacement)
        assertFalse(replacement, Fonts.range in replacement)
        assertFalse(Fonts.range in comparison("Plague Cannon", "Plague Mortar"))
        assertFalse(Fonts.range in comparison("Plague Mortar", "Plague Rocket Artillery"))
        assertTrue(Fonts.range in comparison("Cannon", "Artillery"))
        for (name in listOf("Undead Crossbowman", "Bone Thrower", "Grave Machine Gun")) {
            val original = units.getValue(name).replaces!!
            assertEquals(name, units.getValue(original).range, units.getValue(name).range)
            assertFalse(name, Fonts.range in comparison(original, name))
        }
    }

    @Test
    fun `only the two early archers roll once at 20 percent, no automatic damage or third shot`() {
        val victim = unit("Infantry", enemy, 2, 1)
        val line = listOf("Skeleton Archer", "Undead Crossbowman", "Bone Thrower", "Grave Machine Gun", "Bone Battery")
        for ((i, name) in line.withIndex()) {
            val archer = unit(name, undead, i, 0)
            assertFalse(archer.hasActiveInvisibilityUnique(enemy))
            val hint = archer.baseUnit.uniques.singleOrNull { it.contains("After the first shot") }
            if (i >= 2) {
                assertNull(name, hint)
                UndeadUnits.rollSecondShot(archer, fixedRoll(0))
                assertEquals(name, 0, archer.secondShot)
                assertEquals(name, 1, archer.maxAttacksPerTurn())
                continue
            }
            assertTrue(name, hint?.contains("20%") == true)
            UndeadUnits.rollSecondShot(archer, fixedRoll(19))
            UndeadUnits.rollSecondShot(archer, fixedRoll(20))
            assertEquals(2, archer.maxAttacksPerTurn())
            assertEquals(100, victim.health)
            archer.attacksThisTurn = 1
            assertTrue(archer.canAttack())
            assertEquals(name, 2, archer.getRange())
            archer.attacksThisTurn = 2
            assertFalse(archer.canAttack())
            startTurn(archer)
            UndeadUnits.rollSecondShot(archer, fixedRoll(20))
            UndeadUnits.rollSecondShot(archer, fixedRoll(0))
            assertEquals(1, archer.maxAttacksPerTurn())
        }
        assertNull(game.ruleset.units.getValue("Bone Battery").upgradesTo)
        assertEquals("Bone Battery", game.ruleset.units.getValue("Grave Machine Gun").upgradesTo)
        assertEquals("Skeleton Archer", undead.getEquivalentUnit("Composite Bowman").name)
    }

    @Test
    fun `the gunner neither poisons a target nor cancels existing siege poison`() {
        val gunner = MapUnitCombatant(unit("Plague Gunner", undead, 0, 0))
        val victim = unit("Infantry", enemy, 1, 0)
        UndeadUnits.afterStrike(gunner, MapUnitCombatant(victim))
        assertFalse(victim.hasStatus(UndeadUnits.POISONED))
        assertEquals(0, victim.poisonPerTurn)
        startTurn(victim)
        assertEquals(100, victim.health)
        val cannon = MapUnitCombatant(unit("Plague Cannon", undead, 2, 0))
        UndeadUnits.afterStrike(cannon, MapUnitCombatant(victim))
        UndeadUnits.afterStrike(gunner, MapUnitCombatant(victim))
        assertEquals(1, victim.getStatus(UndeadUnits.POISONED)?.turnsLeft)
        startTurn(victim)
        assertEquals(90, victim.health)
        assertFalse(victim.hasStatus(UndeadUnits.POISONED))
    }

    @Test
    fun `plague engines prolong neither the single poison tick nor the healing ban`() {
        for ((i, name) in listOf("Plague Trebuchet", "Plague Cannon").withIndex()) {
            val siege = unit(name, undead, i, 0)
            val victim = unit("Infantry", enemy, i, 2)
            UndeadUnits.afterStrike(MapUnitCombatant(siege), MapUnitCombatant(victim))
            assertEquals(1, victim.getStatus(UndeadUnits.POISONED)?.turnsLeft)
            startTurn(victim)
            assertEquals(90, victim.health)
            assertTrue(victim.hasStatus(HealingBlocks.NO_HEALING))
            endTurn(victim)
            startTurn(victim)
            assertFalse(victim.hasStatus(HealingBlocks.NO_HEALING))
            assertEquals(90, victim.health)
        }
    }

    @Test
    fun `the Ghost Ship is invisible to units that are not adjacent`() {
        val ocean = tile(0, 0)
        for (t in ocean.getTilesInDistance(4)) { t.baseTerrain = "Ocean"; t.setTransients() }
        val ship = unit("Ghost Ship", undead, ocean)
        unit("Destroyer", enemy, tile(3, 0))
        assertTrue(ship.hasActiveInvisibilityUnique(enemy))
        unit("Destroyer", enemy, tile(1, 0))
        assertFalse("an adjacent enemy sees it", ship.hasActiveInvisibilityUnique(enemy))
        assertNull(game.ruleset.units["Ghost Ship"]!!.upgradesTo)
    }

    // endregion

    @Test
    fun `all eight undead infantry heal ten on a kill without going over full health`() {
        val line = listOf("Ghoul", "Grave Blade", "Abomination", "Plague Gunner", "Bone Golem",
            "Crypt Assault Infantry", "Grave Guard", "Armored Legionary")
        for ((i, name) in line.withIndex()) {
            val attacker = unit(name, undead, i, 0)
            val target = unit("Warrior", enemy, i, 1)
            target.health = 1
            val before = if (i == line.lastIndex) 98 else 50
            attacker.health = before
            val damage = Battle.attack(MapUnitCombatant(attacker), MapUnitCombatant(target))
            assertTrue(name, target.isDestroyed)
            assertEquals(name, minOf(100, before - damage.defenderDealt + 10), attacker.health)
        }
    }

    @Test
    fun `a golem gets neither healing nor movement from a nonlethal attack`() {
        game.gameInfo.currentPlayerCiv = undead
        game.gameInfo.currentPlayer = undead.civID
        val golem = unit("Bone Golem", undead, 0, 0)
        val victim = unit("Rifleman", enemy, 1, 0)
        golem.health = 80
        val damage = Battle.attack(MapUnitCombatant(golem), MapUnitCombatant(victim))
        assertFalse(victim.isDestroyed)
        assertEquals(80 - damage.defenderDealt, golem.health)
        assertFalse(golem.hasMovement())
        assertFalse(golem.canAttack())
    }

    @Test
    fun `a golem regains movement but spends its attack even when healing is blocked`() {
        game.gameInfo.currentPlayerCiv = undead
        game.gameInfo.currentPlayer = undead.civID
        val golem = unit("Bone Golem", undead, 0, 0)
        golem.health = 42
        for (i in 1..3) {
            if (i > 1) startTurn(golem)
            assertTrue(golem.canAttack())
            val victim = unit("Warrior", enemy, i, 0)
            victim.health = 1
            val before = golem.health
            val damage = Battle.attack(MapUnitCombatant(golem), MapUnitCombatant(victim))
            assertTrue(victim.isDestroyed)
            assertEquals(minOf(100, before - damage.defenderDealt + 10), golem.health)
            assertEquals(golem.getTurnMovement(), golem.currentMovement)
            assertEquals(1, golem.attacksThisTurn)
            assertFalse(golem.canAttack())
        }
        startTurn(golem)
        HealingBlocks.blockHealing(golem, 1)
        golem.health = 50
        val victim = unit("Warrior", enemy, 4, 0)
        victim.health = 1
        Battle.attack(MapUnitCombatant(golem), MapUnitCombatant(victim))
        assertTrue(golem.health <= 50)
        assertFalse(golem.canAttack())
        assertEquals(golem.getTurnMovement(), golem.currentMovement)
    }

    @Test
    fun `a golem pack spends only the attacks used and cannot chain another kill with the same fighter`() {
        game.gameInfo.currentPlayerCiv = undead
        game.gameInfo.currentPlayer = undead.civID
        val golems = unit("Bone Golem", undead, 0, 0)
        assertTrue(Packs.merge(golems, unit("Bone Golem", undead, 0, 1)))
        for (i in 1..2) {
            val victim = unit("Warrior", enemy, i, 0)
            victim.health = 1
            assertTrue(golems.canAttack())
            Battle.attack(MapUnitCombatant(golems), MapUnitCombatant(victim))
            assertTrue(victim.isDestroyed)
            assertEquals(golems.getTurnMovement(), golems.currentMovement)
            assertEquals(1, golems.attacksThisTurn)
            assertEquals(i - 1, golems.packMembers.single().attacksThisTurn)
        }
        assertFalse(golems.canAttack())
    }

    @Test
    fun `a golem gets movement during automation but never outside its turn`() {
        val golem = unit("Bone Golem", undead, 0, 0)
        val victim = unit("Warrior", enemy, 1, 0)
        victim.health = 1
        Battle.attack(MapUnitCombatant(golem), MapUnitCombatant(victim))
        assertTrue(victim.isDestroyed)
        assertFalse(golem.canAttack())
        assertFalse(golem.hasMovement())
        undead.withAutomatedTurn {
            startTurn(golem)
            val next = unit("Warrior", enemy, 2, 0)
            next.health = 1
            Battle.attack(MapUnitCombatant(golem), MapUnitCombatant(next))
            assertTrue(next.isDestroyed)
            assertFalse(golem.canAttack())
            assertEquals(golem.getTurnMovement(), golem.currentMovement)
        }
        assertFalse(undead.takingAutomatedTurn)
    }

    @Test
    fun `infantry and heavy lines have independent personal abilities`() {
        val expected = listOf("Ghoul", "Grave Blade", "Abomination", "Plague Gunner", "Bone Golem",
            "Crypt Assault Infantry", "Grave Guard", "Armored Legionary")
        for ((i, name) in expected.withIndex()) {
            val base = game.ruleset.units.getValue(name)
            assertEquals(expected.getOrNull(i+1), base.upgradesTo?.let { undead.getEquivalentUnit(it).name })
            assertEquals(name, listOf("10"), base.getMatchingUniques(UniqueType.HealsAfterKilling).map { it.params[0] }.toList())
            assertEquals(name == "Abomination", base.hasUnique(UniqueType.Stench))
            assertFalse(name, base.hasUnique(UniqueType.PoisonsOnHit))
            assertFalse(base.hasUnique(UniqueType.BlocksHealingOnHit))
        }
        val line = listOf("Gargoyle", "Wasteland Rider", "Bone Tankette", "Crypt Tank", "Bone Colossus", "Reaper")
        for ((i, name) in line.withIndex()) {
            val base = game.ruleset.units.getValue(name)
            assertEquals(line.getOrNull(i+1), base.upgradesTo?.let { undead.getEquivalentUnit(it).name })
            assertEquals(listOf(35,36,60,70,110,210)[i], base.strength)
            assertEquals(i == 0, base.hasUnique(UniqueType.IgnoresTerrainCost))
        }
    }

    @Test
    fun `great serpent freezes and never kills the last citizen`() {
        val base = game.addCity(undead, tile(0,0))
        val serpent = MapUnitCombatant(unit("Great Ice Serpent", undead, base.getCenterTile()))
        val victim = unit("Warrior", enemy, 3, 0)
        UndeadUnits.afterStrike(serpent, MapUnitCombatant(victim), fixedRoll(40))
        assertFalse(victim.hasStatus(UndeadUnits.FROZEN))
        UndeadUnits.afterStrike(serpent, MapUnitCombatant(victim), fixedRoll(39))
        startTurn(victim)
        assertFalse(victim.canAttack())
        startTurn(victim)
        assertTrue(victim.canAttack())
        val city = game.addCity(enemy, tile(6,0), initialPopulation = 2)
        for ((roll, population) in listOf(5 to 2, 4 to 1, 0 to 1)) {
            UndeadUnits.afterStrike(serpent, CityCombatant(city), fixedRoll(roll))
            assertEquals(population, city.population.population)
        }
    }

    @Test
    fun `only the defending colossus summons melee and the reaper never executes a city`() {
        val colossus = MapUnitCombatant(unit("Bone Colossus", undead, 0, 0))
        val attacker = MapUnitCombatant(unit("Reaper", enemy, 1, 0))
        UndeadUnits.onDefense(attacker, colossus, fixedRoll(30))
        UndeadUnits.onDefense(colossus, attacker, fixedRoll(0))
        assertEquals(1, undead.units.getCivUnits().count())
        UndeadUnits.onDefense(attacker, colossus, fixedRoll(29))
        assertEquals(1, undead.units.getCivUnits().count { it.name == "Skeleton" && !it.hasMovement() })
        assertTrue(UndeadUnits.execute(attacker, colossus, fixedRoll(19)))
        assertFalse(UndeadUnits.execute(attacker, colossus, fixedRoll(20)))
        val city = game.addCity(undead, tile(-5,0))
        assertFalse(UndeadUnits.execute(attacker, CityCombatant(city), fixedRoll(0)))
    }

    @Test
    fun `lich aura includes the reaper, respects blocks, radius and does not stack`() {
        val reaper = unit("Reaper", undead, 0, 0)
        unit("Reaper", undead, 0, 1)
        val near = unit("Infantry", undead, 3, 0)
        val far = unit("Warrior", undead, 4, 0)
        val blocked = unit("Warrior", undead, -1, 0)
        HealingBlocks.blockHealing(blocked, 1)
        val foe = unit("Warrior", enemy, 1, 0)
        for (u in listOf(reaper, near, far, blocked, foe)) {
            u.health = 60
            UndeadUnits.startTurn(u)
        }
        assertEquals(listOf(70, 70, 60, 60, 60), listOf(reaper, near, far, blocked, foe).map { it.health })
    }

    @Test
    fun `both summoned types are temporary troops and the archer only shoots once`() {
        unit("Necromancer", undead, 2, 0)
        val melee = game.ruleset.units.getValue("Skeleton")
        for ((roll, name) in listOf(49 to "Skeleton", 50 to "Summoned Archer")) {
            val risen = Necromancy.raise(undead, tile(0,0).position, melee, fixedRoll(roll))!!
            assertEquals(name, risen.name)
            assertFalse(Packs.canFormPacks(risen))
            assertTrue(risen.baseUnit.hasUnique(UniqueType.Unbuildable))
            assertTrue(risen.hasUnique(UniqueType.NoUnitSupply))
            assertNull(risen.baseUnit.upgradesTo)
            assertEquals(if (roll == 49) 1 else 2, risen.getRange())
            UndeadUnits.rollSecondShot(risen, fixedRoll(0))
            assertEquals(1, risen.maxAttacksPerTurn())
            risen.takeDamage(100)
            assertTrue(undead.graves.isEmpty())
        }
    }
}
