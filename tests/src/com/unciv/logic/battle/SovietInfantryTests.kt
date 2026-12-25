package com.unciv.logic.battle

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitTurnManager
import com.unciv.logic.map.pathingmap.PathingMap
import com.unciv.logic.map.tile.Tile
import com.unciv.online.AreaStrikes
import com.unciv.online.HealingBlocks
import com.unciv.online.MissingUnitIcons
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
 * Unciv Online (edits after stage 8, pack 5): the Soviet infantry units of Kirill - the Guards (limit per cities, finishing, no revival,
 * grenade, tenacity), the KV-2 (damage vs melee, high-explosive splash on infantry with halved healing) and the political officer
 * (auras, no withdrawals, morale against unhappiness, death when its tile is attacked, not for the AI). Output is shown to check the logs.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class SovietInfantryTests {
    private val game = TestGame()
    private lateinit var soviets: Civilization
    private lateinit var enemy: Civilization
    private lateinit var sovietCity: City

    @Before
    fun setUp() {
        game.makeHexagonalMap(12)
        soviets = game.addCiv(game.ruleset.nations["Soviet Union"]!!, isPlayer = true)
        enemy = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings (not set up in tests)
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
        sovietCity = game.addCity(soviets, tile(-8, 0))
        soviets.getDiplomacyManagerOrMeet(enemy).declareWar(DeclareWarReason(WarType.DirectWar))
    }

    private fun tile(x: Int, y: Int): Tile = game.getTile(x, y)
    private fun unit(name: String, civ: Civilization, at: Tile): MapUnit = game.addUnit(name, civ, at)

    //region Definitions

    @Test
    fun `the guards, the KV-2 and the political officer`() {
        val guards = game.ruleset.units["Guards Assault Infantry"]!!
        assertEquals("Soviet Union", guards.uniqueTo)
        assertNull("an extra unit", guards.replaces)
        assertEquals(listOf(80, 2, 750), listOf(guards.strength, guards.movement, guards.cost))
        assertEquals("Plastics", guards.requiredTech)

        val kv2 = game.ruleset.units["KV-2"]!!
        assertEquals("Landship", kv2.replaces)
        assertEquals(listOf(65, 2, 375), listOf(kv2.strength, kv2.movement, kv2.cost))
        assertEquals("Oil", kv2.requiredResource)
        assertEquals("Tank", kv2.upgradesTo)

        val politruk = game.ruleset.units["Politruk"]!!
        assertNull(politruk.replaces)
        assertTrue(politruk.isCivilian())
        assertEquals("Replaceable Parts", politruk.requiredTech)
        assertEquals(150, politruk.cost)
        assertTrue("not for the AI", SovietUnits.aiShouldAvoid(politruk))
        assertFalse(SovietUnits.aiShouldAvoid(guards))
        assertFalse(SovietUnits.aiShouldAvoid(kv2))
    }

    @Test
    fun `the extra units have their own icons and borrow none`() {
        val guards = game.ruleset.units["Guards Assault Infantry"]!!
        val politruk = game.ruleset.units["Politruk"]!!
        assertNull(MissingUnitIcons.getReplacedUnitIconPath(guards) { true })
        assertNull(MissingUnitIcons.getReplacedUnitIconPath(politruk) { true })
    }

    @Test
    fun `one guards unit per city and no limit on political officers`() {
        soviets.tech.addTechnology("Plastics", showNotification = false)
        soviets.tech.addTechnology("Replaceable Parts", showNotification = false)
        val guards = game.ruleset.units["Guards Assault Infantry"]!!
        val politruk = game.ruleset.units["Politruk"]!!
        assertTrue(guards.isBuildable(sovietCity.cityConstructions))
        assertTrue(politruk.isBuildable(sovietCity.cityConstructions))
        unit("Guards Assault Infantry", soviets, tile(-7, 0))
        unit("Politruk", soviets, tile(-7, 0))
        assertFalse("1 city: 1 guards", guards.isBuildable(sovietCity.cityConstructions))
        assertTrue(politruk.isBuildable(sovietCity.cityConstructions))
        game.addCity(soviets, tile(-4, 4))
        assertTrue("2 cities: 2 guards", guards.isBuildable(sovietCity.cityConstructions))
        assertTrue(politruk.isBuildable(sovietCity.cityConstructions))
    }

    //endregion
    //region Guards

    @Test
    fun `the guards finish off wounded units and prevent their revival`() {
        val guards = MapUnitCombatant(unit("Guards Assault Infantry", soviets, tile(0, 0)))
        val wounded = MapUnitCombatant(unit("Infantry", enemy, tile(0, 0).neighbors.first()))
        wounded.unit.health = 40
        assertEquals(1.5f, BattleDamage.getDamageDealtFactor(guards, wounded, CombatAction.Attack), 0.001f)
        wounded.unit.health = 50
        assertEquals(1f, BattleDamage.getDamageDealtFactor(guards, wounded, CombatAction.Attack), 0.001f)

        assertTrue(SovietUnits.preventsRevival(guards))
        assertTrue(SovietUnits.preventsRevival(guards.unit))
        assertFalse(SovietUnits.preventsRevival(wounded))
        assertFalse(SovietUnits.preventsRevival(null as ICombatant?))
        assertFalse(SovietUnits.preventsRevival(CityCombatant(sovietCity)))
    }

    @Test
    fun `the grenade hits every enemy in the zone once, they cannot heal`() {
        val guards = unit("Guards Assault Infantry", soviets, tile(0, 0))
        val target = tile(0, 0).neighbors.first()
        val zone = AreaStrikes.getZone(guards.getTile(), target)
        val defender = unit("Infantry", enemy, zone[0])
        val second = unit("Tank", enemy, zone[1])
        val own = unit("Infantry", soviets, zone[2])
        assertEquals(listOf("Grenade: ready"), SovietUnits.getStatusLines(guards))

        Battle.attack(MapUnitCombatant(guards), MapUnitCombatant(defender))
        assertTrue(guards.grenadeThrown)
        assertEquals("grenade", 80, second.health)
        assertEquals(100, own.health)
        assertTrue(second.hasStatus(HealingBlocks.NO_HEALING))
        assertTrue("the surviving target is hit too", defender.hasStatus(HealingBlocks.NO_HEALING))
        assertTrue(soviets.notifications.any { it.text == "[Guards Assault Infantry] threw a grenade: [2] enemy units hit, destroyed: [0]" })
        assertTrue(enemy.notifications.any { it.text.startsWith("A grenade of [Guards Assault Infantry]") })

        // no second grenade before it is recharged
        guards.health = 100
        guards.attacksThisTurn = 0
        guards.currentMovement = 2f
        Battle.attack(MapUnitCombatant(guards), MapUnitCombatant(defender))
        assertEquals(80, second.health)

        // the hit units do not heal at the end of their next turn
        second.health = 50
        UnitTurnManager(second).startTurn()
        UnitTurnManager(second).endTurn()
        assertEquals(50, second.health)
    }

    @Test
    fun `the grenade recharges in own territory only`() {
        val guards = unit("Guards Assault Infantry", soviets, tile(0, 0))
        guards.grenadeThrown = true
        UnitTurnManager(guards).startTurn()
        assertTrue("no man's land", guards.grenadeThrown)
        assertEquals(listOf("Grenade: recharges in own territory"), SovietUnits.getStatusLines(guards))

        val home = unit("Guards Assault Infantry", soviets, tile(-7, 0))
        home.grenadeThrown = true
        UnitTurnManager(home).startTurn()
        assertFalse(home.grenadeThrown)
    }

    @Test
    fun `fallen infantry nearby make the guards fight harder, up to 30 percent`() {
        val guards = unit("Guards Assault Infantry", soviets, tile(0, 0))
        val target = MapUnitCombatant(unit("Infantry", enemy, tile(0, 0).neighbors.first()))
        val near = tile(0, 0).getTilesAtDistance(2).toList()

        // killed in combat by an enemy attack
        val comrade = unit("Infantry", soviets, near[0])
        comrade.health = 1
        val artillery = unit("Artillery", enemy, tile(0, 0).getTilesAtDistance(4).first { it.aerialDistanceTo(near[0]) >= 2 })
        Battle.attack(MapUnitCombatant(artillery), MapUnitCombatant(comrade))
        assertTrue(comrade.isDestroyed)
        assertEquals(1, guards.fallenComrades)
        assertEquals(1.05f, BattleDamage.getDamageDealtFactor(MapUnitCombatant(guards), target, CombatAction.Attack), 0.001f)
        assertEquals(listOf("Grenade: ready", "Fallen comrades: [+5]% damage"), SovietUnits.getStatusLines(guards))

        // a tank and far infantry do not count
        SovietUnits.onUnitKilled(unit("Tank", soviets, near[1]), MapUnitCombatant(artillery))
        SovietUnits.onUnitKilled(unit("Infantry", soviets, tile(0, 0).getTilesAtDistance(3).first()), null)
        assertEquals(1, guards.fallenComrades)

        repeat(10) { SovietUnits.onUnitKilled(unit("Rifleman", soviets, near[2 + it % 3]).also { it.destroy() }, null) }
        assertEquals(30, SovietUnits.getFallenComradesBonus(guards))
    }

    //endregion
    //region KV-2

    @Test
    fun `the KV-2 deals double damage to melee units`() {
        val kv2 = MapUnitCombatant(unit("KV-2", soviets, tile(0, 0)))
        val infantry = MapUnitCombatant(unit("Infantry", enemy, tile(0, 0).neighbors.first()))
        val archer = MapUnitCombatant(unit("Archer", enemy, tile(0, 0).getTilesAtDistance(2).first()))
        assertEquals(2f, BattleDamage.getDamageDealtFactor(kv2, infantry, CombatAction.Attack), 0.001f)
        assertEquals(1f, BattleDamage.getDamageDealtFactor(kv2, archer, CombatAction.Attack), 0.001f)
    }

    @Test
    fun `the high-explosive shell of the KV-2 hits the infantry in the zone and halves its healing`() {
        val kv2 = unit("KV-2", soviets, tile(0, 0))
        val target = tile(0, 0).neighbors.first()
        val zone = AreaStrikes.getZone(kv2.getTile(), target)
        val defender = unit("Tank", enemy, zone[0])
        val infantry = unit("Infantry", enemy, zone[1])
        val tank = unit("Tank", enemy, zone[2])
        val own = unit("Infantry", soviets, zone[3])

        Battle.attack(MapUnitCombatant(kv2), MapUnitCombatant(defender))
        assertEquals(85, infantry.health)
        assertEquals("not infantry", 100, tank.health)
        assertEquals(100, own.health)
        assertTrue(infantry.hasStatus(HealingBlocks.HALF_HEALING))
        assertTrue("the target heals half too", defender.isDestroyed || defender.hasStatus(HealingBlocks.HALF_HEALING))
        assertFalse(tank.hasStatus(HealingBlocks.HALF_HEALING))
        assertTrue(soviets.notifications.any { it.text == "High-explosive shell of [KV-2]: [1] more enemy units hit, destroyed: [0]" })

        val normal = unit("Infantry", enemy, tile(6, 6))
        for (unit in listOf(infantry, normal)) unit.health = 50
        for (unit in listOf(infantry, normal)) UnitTurnManager(unit).startTurn()
        for (unit in listOf(infantry, normal)) UnitTurnManager(unit).endTurn()
        val healed = normal.health - 50
        assertEquals(50 + Math.round(healed * 0.5f), infantry.health)
    }

    //endregion
    //region Political officer

    @Test
    fun `the political officer raises damage in attack and strength in defense of infantry nearby`() {
        val politruk = unit("Politruk", soviets, tile(0, 0))
        val infantry = MapUnitCombatant(unit("Infantry", soviets, tile(0, 0).getTilesAtDistance(2).first()))
        val far = MapUnitCombatant(unit("Infantry", soviets, tile(0, 0).getTilesAtDistance(3).first()))
        val tank = MapUnitCombatant(unit("Tank", soviets, tile(0, 0).neighbors.first()))
        val enemyUnit = MapUnitCombatant(unit("Infantry", enemy, tile(6, 6)))

        assertEquals(1.15f, BattleDamage.getDamageDealtFactor(infantry, enemyUnit, CombatAction.Attack), 0.001f)
        assertEquals(1f, BattleDamage.getDamageDealtFactor(infantry, enemyUnit, CombatAction.Defend), 0.001f)
        assertEquals(1f, BattleDamage.getDamageDealtFactor(far, enemyUnit, CombatAction.Attack), 0.001f)
        assertEquals(1.15f, BattleDamage.getDamageDealtFactor(tank, enemyUnit, CombatAction.Attack), 0.001f)
        assertEquals(10, BattleDamage.getDefenceModifiers(enemyUnit, infantry, enemyUnit.getTile())["Politruk"])
        assertEquals(0, BattleDamage.getAttackModifiers(infantry, enemyUnit, infantry.getTile())["Politruk"])
        assertEquals(0, BattleDamage.getDefenceModifiers(enemyUnit, far, enemyUnit.getTile())["Politruk"])

        // adds to a great general
        unit("Great General", soviets, infantry.getTile().neighbors.first { it.civilianUnit == null && it.militaryUnit == null })
        val modifiers = BattleDamage.getDefenceModifiers(enemyUnit, infantry, enemyUnit.getTile())
        assertEquals(10, modifiers["Politruk"])
        assertEquals(15, modifiers.filterKeys { it != "Politruk" && it != "Tile" }.values.sum())

        // the targets of a ZiS-3 get none of it
        val zis3 = MapUnitCombatant(unit("ZiS-3", enemy, tile(0, 0).getTilesAtDistance(4).first()))
        assertEquals(0, BattleDamage.getDefenceModifiers(zis3, infantry, zis3.getTile())["Politruk"])
    }

    @Test
    fun `each officer bonus caps separately and movement lasts until the next turn`() {
        val tank = unit("Tank", soviets, tile(0, 0))
        val target = MapUnitCombatant(unit("Warrior", enemy, tile(3, 0)))
        val officers = ArrayList<MapUnit>()
        val base = tank.getMaxMovement()
        val routes = PathingMap.createUnitPathingMap(tank)
        tank.health = 50
        val baseHeal = tank.getHealAmountForCurrentTile()
        for ((i, at) in tank.getTile().neighbors.take(4).withIndex()) {
            officers += unit("Politruk", soviets, at)
            UnitTurnManager(tank).startTurn()
            val support = minOf(30, (i + 1) * 10)
            assertEquals(1f + minOf(30, (i + 1) * 15) / 100f,
                BattleDamage.getDamageDealtFactor(MapUnitCombatant(tank), target, CombatAction.Attack), 0.001f)
            assertEquals(support, BattleDamage.getDefenceModifiers(target, MapUnitCombatant(tank), target.getTile())["Politruk"])
            assertEquals(base * (100 + support) / 100f, tank.currentMovement, 0.001f)
            assertEquals(baseHeal * (100 + support) / 100, tank.getHealAmountForCurrentTile())
        }
        assertTrue(tile(0, 6) in routes.getMovementToTilesAtPosition())
        UnitTurnManager(tank).endTurn()
        assertEquals(50 + baseHeal * 13 / 10, tank.health)
        officers.forEach { it.destroy() }
        assertNull(SovietUnits.officerBonus(tank))
        assertEquals(30, tank.clone().officerMovementPercent)
        tank.useMovementPoints(1f)
        assertTrue(tank.hasUnitMovedThisTurn())
        UnitTurnManager(tank).startTurn()
        assertEquals(base.toFloat(), tank.currentMovement, 0.001f)
    }

    @Test
    fun `officers support workers, city state allies and defensive partners but not neutral or hostile units`() {
        val partner = game.addCiv()
        val minor = game.addCiv(cityStateType = "Cultured")
        val officer = unit("Politruk", soviets, tile(0, 0))
        assertNull(SovietUnits.officerBonus(officer))
        val worker = unit("Worker", partner, tile(1, 0))
        val scout = unit("Scout", minor, tile(0, 1))
        val hostile = unit("Warrior", enemy, tile(-1, 0))
        assertNull(SovietUnits.officerBonus(worker))
        assertNull(SovietUnits.officerBonus(scout))
        assertNull(SovietUnits.officerBonus(hostile))
        minor.allyCiv = soviets
        soviets.getDiplomacyManagerOrMeet(partner).signDefensivePact(20)
        assertEquals(15, SovietUnits.officerBonus(scout)!!.damage)
        UnitTurnManager(worker).startTurn()
        assertEquals(2.2f, worker.currentMovement, 0.001f)
        assertNull(SovietUnits.officerBonus(worker, tile(3, 0)))
        minor.allyCiv = null
        assertNull(SovietUnits.officerBonus(scout))
    }

    @Test
    fun `no unit withdraws from melee near a political officer of either side`() {
        val attacker = MapUnitCombatant(unit("Infantry", soviets, tile(0, 0)))
        val defender = MapUnitCombatant(unit("Infantry", enemy, tile(0, 0).neighbors.first()))
        assertFalse(SovietUnits.preventsWithdrawal(attacker, defender))
        val politruk = unit("Politruk", enemy, defender.getTile().getTilesAtDistance(2).first())
        assertTrue("the defender's own officer", SovietUnits.preventsWithdrawal(attacker, defender))
        politruk.destroy()
        unit("Politruk", soviets, defender.getTile().getTilesAtDistance(2).first())
        assertTrue("the attacker's officer", SovietUnits.preventsWithdrawal(attacker, defender))
    }

    @Test
    fun `infantry near the political officer does not lose strength from unhappiness`() {
        val infantry = MapUnitCombatant(unit("Infantry", soviets, tile(0, 0)))
        val tank = MapUnitCombatant(unit("Tank", soviets, tile(0, 0).neighbors.first()))
        val enemyUnit = MapUnitCombatant(unit("Infantry", enemy, tile(6, 6)))
        soviets.stats.happiness = -20
        val unhappy = BattleDamage.getAttackModifiers(infantry, enemyUnit, infantry.getTile()).values.sum()
        assertEquals(-33, unhappy)

        unit("Politruk", soviets, tile(0, 0).getTilesAtDistance(2).first())
        soviets.stats.happiness = -20 // placing a unit recalculates the happiness
        val attack = BattleDamage.getAttackModifiers(infantry, enemyUnit, infantry.getTile())
        assertEquals(33, attack[SovietUnits.MORALE_MODIFIER])
        assertEquals(0, attack.values.sum())
        assertEquals(0, BattleDamage.getDefenceModifiers(enemyUnit, infantry, enemyUnit.getTile()).filterKeys { it != "Politruk" }.values.sum())
        val tankModifiers = BattleDamage.getAttackModifiers(tank, enemyUnit, tank.getTile())
        assertEquals("tanks are not infantry", 0, tankModifiers[SovietUnits.MORALE_MODIFIER])
        assertTrue(tankModifiers.values.contains(-33))

        soviets.stats.happiness = 5
        assertEquals(0, BattleDamage.getAttackModifiers(infantry, enemyUnit, infantry.getTile())[SovietUnits.MORALE_MODIFIER])
    }

    @Test
    fun `the political officer dies when its tile is attacked`() {
        val guarded = tile(0, 0)
        val infantry = unit("Infantry", soviets, guarded)
        val politruk = unit("Politruk", soviets, guarded)
        val artillery = unit("Artillery", enemy, guarded.getTilesAtDistance(2).first())
        Battle.attack(MapUnitCombatant(artillery), MapUnitCombatant(infantry))
        assertTrue(politruk.isDestroyed)
        assertFalse(infantry.isDestroyed)
        assertTrue(soviets.notifications.any { it.text == "Our [Politruk] was killed in an attack on its tile by [Artillery] ([${enemy.civName}])" })
        assertTrue(enemy.notifications.any { it.text == "Our [Artillery] killed the enemy [Politruk]" })
    }

    //endregion
}
