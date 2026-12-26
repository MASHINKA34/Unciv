package com.unciv.logic.map.mapunit

import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.BattleDamage
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.ShellCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.models.Counter
import com.unciv.models.UnitActionType
import com.unciv.online.Packs
import com.unciv.online.ResourceReserve
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.RedirectOutput
import com.unciv.testing.RedirectPolicy
import com.unciv.testing.TestGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unciv Online, stage 9: packs of the Undead - merge, split, battle, area damage, healing, upkeep, supply, resources, upgrade;
 * with pack 7 members hold no strategic resources and a pack upgrade takes the reserve as for one unit.
 * Output is shown to check the log lines.
 */
@RunWith(BaseTestRunner::class)
@RedirectOutput(RedirectPolicy.Show)
class PackTests {
    private val game = TestGame()
    private lateinit var undead: Civilization
    private lateinit var other: Civilization

    @Before
    fun setUp() {
        game.makeHexagonalMap(7)
        game.setSpeed("Standard")
        undead = game.addCiv(game.ruleset.nations["Undead"]!!, isPlayer = true)
        other = game.addCiv(isPlayer = true)
        // A separate current player: meeting civs as the current player touches the game settings
        val currentPlayer = game.addCiv()
        game.gameInfo.currentPlayerCiv = currentPlayer
        game.gameInfo.currentPlayer = currentPlayer.civID
    }

    private fun unit(name: String, x: Int, y: Int, civ: Civilization = undead) = game.addUnit(name, civ, game.getTile(x, y))

    private fun declareWar() = undead.getDiplomacyManagerOrMeet(other).declareWar(DeclareWarReason(WarType.DirectWar))

    /** A pack of [size] units named [name] at ([x], [y]), merged from units placed around it */
    private fun pack(name: String, size: Int, x: Int, y: Int): MapUnit {
        val front = unit(name, x, y)
        val spots = listOf(x + 1 to y, x to y + 1, x - 1 to y)
        for (i in 1 until size) {
            val (px, py) = spots[i - 1]
            assertTrue(Packs.merge(front, unit(name, px, py)))
            unlock(front) // the pack may merge and split again in later checks
        }
        return front
    }

    private fun unlock(unit: MapUnit) {
        unit.packLockTurn = -1
        for (member in unit.packMembers) member.packLockTurn = -1
    }

    // region Merge and split

    @Test
    fun `the Undead merge units of the same kind into a pack on the tile of the selected unit`() {
        val warrior = unit("Warrior", 0, 0)
        val partner = unit("Warrior", 1, 0)
        partner.promotions.XP = 7
        partner.health = 60
        warrior.currentMovement = 2f
        partner.currentMovement = 1f
        partner.setStatus("Exercises", 2)

        val actions = Packs.getMergeActions(warrior, warrior.getTile()).toList()
        assertEquals(1, actions.size)
        assertEquals(UnitActionType.MergePack, actions[0].type)
        assertNotNull(actions[0].action)
        actions[0].action!!.invoke()

        assertTrue(partner.isDestroyed)
        assertEquals(2, Packs.getSize(warrior))
        assertEquals(game.getTile(0, 0), warrior.getTile())
        assertNull(game.getTile(1, 0).militaryUnit)
        assertEquals("the lesser movement left", 1f, warrior.currentMovement)
        assertTrue("statuses of both", warrior.hasStatus("Exercises"))
        val member = warrior.packMembers.single()
        assertEquals(partner.id, member.id)
        assertEquals(60, member.health)
        assertEquals(7, member.promotions.XP)
        assertTrue("both took part in a merge this turn", Packs.isLocked(warrior))
        assertEquals("one unit on the map, two counted", 2, Packs.getSupplyUsed(undead))
    }

    @Test
    fun `a pack holds at most three, and a unit merges or splits once per turn`() {
        val front = pack("Warrior", 3, 0, 0)
        val fourth = unit("Warrior", 0, -1)
        assertEquals("A pack holds at most [3] units", Packs.getCannotMergeReason(front, fourth))
        assertFalse(Packs.merge(front, fourth))
        assertEquals(3, Packs.getSize(front))
        assertFalse(fourth.isDestroyed)

        val a = unit("Warrior", 4, 0)
        val b = unit("Warrior", 4, 1)
        val c = unit("Warrior", 5, 1)
        assertTrue(Packs.merge(a, b))
        assertEquals("Already merged or split this turn", Packs.getCannotMergeReason(a, c))
        assertNull(Packs.getMergeActions(a, a.getTile()).single().action)
    }

    @Test
    fun `no packs of different kinds and no packs for other nations`() {
        val warrior = unit("Warrior", 0, 0)
        unit("Spearman", 1, 0)
        assertTrue(Packs.getMergeActions(warrior, warrior.getTile()).none())

        val foreign = unit("Warrior", 3, 3, other)
        unit("Warrior", 3, 4, other)
        assertFalse(Packs.canFormPacks(foreign))
        assertTrue(Packs.getMergeActions(foreign, foreign.getTile()).none())
        // civilians and units that cannot join packs neither
        assertFalse(Packs.canFormPacks(unit("Worker", -3, 0)))
    }

    @Test
    fun `a unit splits off to a free adjacent tile with its health and experience`() {
        val front = pack("Warrior", 3, 0, 0)
        val member = front.packMembers.first()
        member.health = 45
        member.promotions.XP = 12
        val memberId = member.id
        front.currentMovement = 1.5f

        val actions = Packs.getSplitActions(front, front.getTile()).toList()
        assertEquals("one button for every unit of the pack", 3, actions.size)
        actions.first { it.id == memberId.toString() }.action!!.invoke()

        assertEquals(2, Packs.getSize(front))
        val split = undead.units.getCivUnits().first { it.id == memberId }
        assertEquals(1, split.getTile().aerialDistanceTo(front.getTile()))
        assertEquals(45, split.health)
        assertEquals(12, split.promotions.XP)
        assertEquals(1.5f, split.currentMovement)
        assertTrue(Packs.isLocked(split))
        assertFalse("only the one that left is locked", Packs.isLocked(front))
        assertNull(Packs.getMergeActions(split, split.getTile()).first { it.id == front.id.toString() }.action)

        // the front itself can leave too: the healthiest member takes its place
        val frontId = front.id
        assertNotNull(Packs.split(front, frontId))
        assertEquals(1, Packs.getSize(front))
        assertTrue(undead.units.getCivUnits().any { it.id == frontId && it != front })
        assertTrue(Packs.getSplitActions(front, front.getTile()).none())
    }

    @Test
    fun `a member brought to the front keeps its own data`() {
        val front = pack("Warrior", 2, 0, 0)
        val frontId = front.id
        front.health = 30
        val member = front.packMembers.single()
        member.health = 90
        member.promotions.XP = 15
        val memberId = member.id

        assertTrue(Packs.bringToFront(front, memberId))
        assertEquals(memberId, front.id)
        assertEquals(90, front.health)
        assertEquals(15, front.promotions.XP)
        assertEquals(frontId, front.packMembers.single().id)
        assertEquals(30, front.packMembers.single().health)
        assertFalse(Packs.bringToFront(front, 99999))
    }

    @Test
    fun `a pack is cloned with its members`() {
        val front = pack("Warrior", 3, 0, 0)
        front.packMembers[0].health = 33
        val clone = front.clone()
        assertEquals(2, clone.packMembers.size)
        assertEquals(33, clone.packMembers[0].health)
        assertNotSame(front.packMembers[0], clone.packMembers[0])
        assertEquals(front.packMembers.map { it.id }, clone.packMembers.map { it.id })
    }

    // endregion
    // region Battle

    @Test
    fun `a pack attacks with every member in turn until the target is gone`() {
        declareWar()
        val archers = pack("Archer", 3, 0, 0)
        val target = unit("Spearman", 2, 0, other)
        val oneStrike = BattleDamage.calculateDamageToDefender(MapUnitCombatant(archers), MapUnitCombatant(target))
        assertTrue(archers.canAttack())

        Battle.attack(MapUnitCombatant(archers), MapUnitCombatant(target))

        assertFalse(target.isDestroyed)
        assertTrue("more than one strike landed", target.health < 100 - oneStrike)
        assertEquals(1, archers.attacksThisTurn)
        assertTrue("every member struck", archers.packMembers.all { it.attacksThisTurn == 1 })
        assertFalse(archers.canAttack())
    }

    @Test
    fun `members that did not strike keep their attack when the target dies early`() {
        declareWar()
        val archers = pack("Archer", 3, 0, 0)
        val target = unit("Warrior", 2, 0, other)
        target.health = 5

        Battle.attack(MapUnitCombatant(archers), MapUnitCombatant(target))

        assertTrue(target.isDestroyed)
        assertEquals("one member struck", 1, (listOf(archers.attacksThisTurn) + archers.packMembers.map { it.attacksThisTurn }).sum())
        assertTrue(Packs.anyMemberCanAttack(archers))
        assertTrue("movement is left to attack again", archers.canAttack())
    }

    @Test
    fun `a pack defends with its healthiest member`() {
        declareWar()
        val spearmen = pack("Spearman", 2, 0, 0)
        spearmen.health = 30
        spearmen.packMembers.single().health = 90
        val weakId = spearmen.id
        val attacker = unit("Archer", 2, 0, other)

        Battle.attack(MapUnitCombatant(attacker), MapUnitCombatant(spearmen))

        assertEquals("the weak one stays behind untouched", 30, spearmen.packMembers.single().health)
        assertEquals(weakId, spearmen.packMembers.single().id)
        assertTrue(spearmen.health < 90)
    }

    @Test
    fun `when the front falls the next member steps forward and the pack is not captured`() {
        declareWar()
        val warriors = pack("Warrior", 2, 0, 0)
        warriors.health = 5
        warriors.packMembers.single().health = 5
        val attacker = unit("Swordsman", 1, 0, other)

        Battle.attack(MapUnitCombatant(attacker), MapUnitCombatant(warriors))

        assertFalse(warriors.isDestroyed)
        assertEquals(1, Packs.getSize(warriors))
        assertEquals(undead, warriors.civ)
        assertEquals("the attacker did not move in", game.getTile(1, 0), attacker.getTile())
        assertTrue(undead.notifications.any { it.text == "Our pack of [Warrior] lost a unit, [1] left" })

        // the last one falls - the pack is gone
        Battle.attack(MapUnitCombatant(unit("Swordsman", 0, 1, other)), MapUnitCombatant(warriors))
        assertTrue(warriors.isDestroyed)
    }

    @Test
    fun `a railway gun shell hits every member`() {
        declareWar()
        val warriors = pack("Warrior", 3, 0, 0)
        val gun = unit("Cannon", 3, 0, other)

        Battle.attack(ShellCombatant(gun, 5), MapUnitCombatant(warriors))

        val lost = 100 - warriors.health
        assertTrue(lost in 1..99)
        assertEquals("nobody fell", 3, Packs.getSize(warriors))
        assertTrue(warriors.packMembers.all { it.health == 100 - lost })
    }

    @Test
    fun `area damage hits every member and kills the weak ones`() {
        val warriors = pack("Warrior", 3, 0, 0)
        warriors.health = 10
        warriors.packMembers[0].health = 20
        warriors.packMembers[1].health = 80

        Packs.takeAreaDamage(warriors, 30, "test", other)

        assertFalse(warriors.isDestroyed)
        assertEquals("the healthy one is left in front", 1, Packs.getSize(warriors))
        assertEquals(50, warriors.health)

        val lone = unit("Warrior", 4, 0)
        Packs.takeAreaDamage(lone, 30, "test")
        assertEquals(70, lone.health)
    }

    /** What tells one pack from another for the "nothing changed" checks of the battle preview */
    private fun snapshot(unit: MapUnit): String = "id ${unit.id} ${unit.health}hp xp ${unit.promotions.XP} " +
        "attacks ${unit.attacksThisTurn} movement ${unit.currentMovement}; " + unit.packMembers.joinToString("; ") { it.describe() }

    @Test
    fun `the battle preview of an attacking pack shows every strike and changes nothing`() {
        declareWar()
        val archers = pack("Archer", 3, 0, 0)
        val target = unit("Spearman", 2, 0, other)
        val before = snapshot(archers)
        val promotionsBefore = archers.promotions

        val preview = Packs.getBattlePreview(MapUnitCombatant(archers), MapUnitCombatant(target), archers.getTile())!!

        assertEquals("nothing changed on the map", before, snapshot(archers))
        assertTrue(promotionsBefore === archers.promotions)
        assertEquals(100, target.health)
        assertEquals(3, preview.minStrikes)
        assertEquals(3, preview.maxStrikes)
        assertTrue(preview.attacker.isPack)
        assertEquals(300, preview.attacker.health)
        assertEquals(300, preview.attacker.maxHealth)
        assertEquals("ranged strikes take nothing back", 300, preview.attacker.minRemaining)
        val maxStrike = BattleDamage.calculateDamageToDefender(MapUnitCombatant(archers), MapUnitCombatant(target), archers.getTile(), 1f)
        val minStrike = BattleDamage.calculateDamageToDefender(MapUnitCombatant(archers), MapUnitCombatant(target), archers.getTile(), 0f)
        assertEquals("three strikes of the same unit", 100 - 3 * maxStrike, preview.defender.minRemaining)
        assertEquals(100 - 3 * minStrike, preview.defender.maxRemaining)

        Battle.attack(MapUnitCombatant(archers), MapUnitCombatant(target))
        assertTrue("the real battle (${target.health}) is within the preview ${preview.defender.minRemaining}-${preview.defender.maxRemaining}",
            target.health in preview.defender.minRemaining..preview.defender.maxRemaining)
    }

    @Test
    fun `the battle preview of a defending pack counts all its units and hits the healthiest`() {
        declareWar()
        val spearmen = pack("Spearman", 2, 0, 0)
        spearmen.health = 30
        spearmen.packMembers.single().health = 90
        val before = snapshot(spearmen)
        val attacker = unit("Archer", 2, 0, other)

        val preview = Packs.getBattlePreview(MapUnitCombatant(attacker), MapUnitCombatant(spearmen), attacker.getTile())!!

        assertEquals("nothing changed on the map", before, snapshot(spearmen))
        assertFalse(preview.attacker.isPack)
        assertEquals(1, preview.maxStrikes)
        assertTrue(preview.defender.isPack)
        assertEquals(120, preview.defender.health)
        assertEquals(200, preview.defender.maxHealth)
        assertEquals(2, preview.defender.units)
        assertEquals("nobody falls to one arrow", 2, preview.defender.minUnitsLeft)
        val maxStrike = BattleDamage.calculateDamageToDefender(MapUnitCombatant(attacker), MapUnitCombatant(spearmen), attacker.getTile(), 1f)
        assertEquals(120 - maxStrike, preview.defender.minRemaining)
    }

    @Test
    fun `the battle preview stops when the target falls`() {
        declareWar()
        val swordsmen = pack("Swordsman", 3, 0, 0)
        val target = unit("Warrior", 2, 0, other)
        target.health = 10

        val preview = Packs.getBattlePreview(MapUnitCombatant(swordsmen), MapUnitCombatant(target), game.getTile(1, 0))!!

        assertEquals(1, preview.minStrikes)
        assertEquals(1, preview.maxStrikes)
        assertFalse(preview.defender.isPack)
        assertEquals(0, preview.defender.maxRemaining)
        assertEquals(0, preview.defender.maxUnitsLeft)
        assertEquals(3, preview.attacker.minUnitsLeft)
        assertEquals(10, target.health)
    }

    @Test
    fun `a copy of the front in the battle preview is not its own flanker`() {
        declareWar()
        val swordsmen = pack("Swordsman", 2, 0, 0)
        for (member in swordsmen.packMembers) member.attacksThisTurn = 1 // only the front strikes
        val target = unit("Spearman", 1, 0, other)

        val preview = Packs.getBattlePreview(MapUnitCombatant(swordsmen), MapUnitCombatant(target), swordsmen.getTile())!!

        assertEquals(1, preview.maxStrikes)
        val maxStrike = BattleDamage.calculateDamageToDefender(MapUnitCombatant(swordsmen), MapUnitCombatant(target), swordsmen.getTile(), 1f)
        assertEquals("the same damage as the unit itself, no flanking bonus", 100 - maxStrike, preview.defender.minRemaining)
    }

    @Test
    fun `no battle preview of its own without a pack`() {
        declareWar()
        val archer = unit("Archer", 0, 0)
        val target = unit("Spearman", 2, 0, other)
        assertNull(Packs.getBattlePreview(MapUnitCombatant(archer), MapUnitCombatant(target), archer.getTile()))
    }

    // endregion
    // region Turns, upkeep, supply, resources, upgrade

    @Test
    fun `every member heals on its own`() {
        val warriors = pack("Warrior", 2, 0, 0)
        warriors.currentMovement = warriors.getMaxMovement().toFloat()
        warriors.health = 50
        warriors.packMembers.single().health = 40

        UnitTurnManager(warriors).endTurn()

        assertTrue(warriors.health > 50)
        assertEquals("the same healing for both", warriors.health - 50, warriors.packMembers.single().health - 40)
    }

    @Test
    fun `members are attacking again at the start of a turn`() {
        val warriors = pack("Warrior", 2, 0, 0)
        warriors.packMembers.single().attacksThisTurn = 1
        UnitTurnManager(warriors).startTurn()
        assertEquals(0, warriors.packMembers.single().attacksThisTurn)
    }

    @Test
    fun `upkeep and supply are the same for a pack and for its units apart`() {
        game.addCity(undead, game.getTile(-4, 0))
        // more units than the free ones, so that the upkeep depends on their number
        for (x in -2..2) unit("Warrior", x, -3)
        val units = listOf(unit("Warrior", 0, 2), unit("Warrior", 1, 2), unit("Warrior", 1, 3))
        undead.updateStatsForNextTurn()
        val upkeepApart = undead.stats.getStatMapForNextTurn()["Unit upkeep"]!!.gold
        val supplyApart = Packs.getSupplyUsed(undead)

        assertTrue(Packs.merge(units[0], units[1]))
        unlock(units[0])
        assertTrue(Packs.merge(units[0], units[2]))
        undead.updateStatsForNextTurn()

        assertEquals(6, undead.units.getCivUnits().count { it.name == "Warrior" })
        assertTrue("the upkeep counts units", upkeepApart < 0f)
        assertEquals(upkeepApart,undead.stats.getStatMapForNextTurn()["Unit upkeep"]!!.gold)
        assertEquals(supplyApart, Packs.getSupplyUsed(undead))
    }

    @Test
    fun `members hold no strategic resources and the reserve grows`() {
        // Pack 7: units paid for strategic resources from the reserve when built and hold nothing - pack members too
        undead.developerResourceSupply["Iron"] = 4
        val swordsmen = pack("Swordsman", 3, 0, 0)
        undead.cache.updateCivResources()
        assertEquals(4, undead.getCivResourcesByName()["Iron"])
        assertTrue(undead.detailedCivResources.none { it.origin == "Units" })

        ResourceReserve.startTurn(undead)
        assertEquals(4, undead.resourceReserve["Iron"])
        ResourceReserve.startTurn(undead)
        assertEquals("the whole surplus goes to the reserve", 8, undead.resourceReserve["Iron"])

        Packs.split(swordsmen, swordsmen.packMembers.first().id)
        assertEquals("a split changes nothing", 4, undead.getCivResourcesByName()["Iron"])
    }

    @Test
    fun `every member still holds the resources that do not come from the reserve`() {
        // No unit of our rulesets needs such a resource, so the test makes one: a luxury is never taken from the reserve
        val unitName = game.createBaseUnit("Sword", "Consumes [1] [Hookahs]").apply { strength = 10 }.name
        val pack = pack(unitName, 3, 0, 0)
        undead.cache.updateCivResources()
        assertEquals(-3, undead.getCivResourcesByName()["Hookahs"])
        Packs.split(pack, pack.packMembers.first().id)
        assertEquals("a split keeps the total", -3, undead.getCivResourcesByName()["Hookahs"])
    }

    @Test
    fun `a ruins ghoul pack keeps its equipment on split without lending it to untrained units`() {
        val front = pack("Ghoul", 2, 0, 0)
        val member = front.packMembers.first().id
        front.upgrade.performUpgrade(front.upgrade.getUpgradesOfKind(isSpecial = true).single(), isFree = true)
        assertEquals("Spearman", front.equipmentTier)
        assertEquals("Ghoul", front.name)
        front.currentMovement = 2f
        val split = Packs.split(front, member)!!
        assertEquals(front.equipmentTier, split.equipmentTier)
        assertEquals(front.baseUnit.strength, split.baseUnit.strength)
        val tile = front.getTile().neighbors.first { it.militaryUnit == null }
        val fresh = game.addUnit("Ghoul", undead, tile)
        assertFalse(Packs.merge(front, fresh))
    }

    @Test
    fun `a ghoul pack becomes grave blades and splits into the same upgraded units`() {
        val old = pack("Ghoul", 2, 0, 0)
        val member = old.packMembers.first().id
        old.upgrade.performUpgrade(old.upgrade.getUpgradesOfKind(isSpecial = false).single(), isFree = true)
        val front = undead.units.getUnitById(old.id)!!
        assertNull(front.equipmentTier)
        assertEquals("Grave Blade", front.name)
        front.currentMovement = 2f
        val split = Packs.split(front, member)!!
        assertEquals(front.equipmentTier, split.equipmentTier)
        assertEquals("Grave Blade", split.name)
        assertEquals(front.baseUnit.strength, split.baseUnit.strength)
        val tile = front.getTile().neighbors.first { it.militaryUnit == null }
        val fresh = game.addUnit("Ghoul", undead, tile)
        assertFalse(Packs.merge(front, fresh))
    }

    @Test
    fun `a pack upgrade pays gold for every member but the reserve as for one unit`() {
        // Decision of the user 2026-12-08: the reserve is paid once per upgrade, as for one unit, the gold for every member
        game.addCity(undead, game.getTile(0, 0))
        for (tech in listOf("Bronze Working", "Iron Working")) undead.tech.addTechnology(tech)
        undead.addGold(1000)
        val swordsman = game.ruleset.units["Grave Blade"]!!
        val lone = unit("Warrior", 4, 0)
        val warriors = pack("Warrior", 3, 0, 0)
        undead.resourceReserve["Iron"] = 3 // one Grave Blade costs 3 Iron from the reserve, three would cost 9

        val upgrade = warriors.upgrade.getUpgrades().single { it.upgradedUnit.name == "Grave Blade" }
        assertEquals(UpgradeAvailability.Available, upgrade.availability)
        assertEquals(Counter(mapOf("Iron" to 3)), upgrade.newResourceRequirements)
        assertEquals(lone.upgrade.getCostOfUpgrade(swordsman) * 3, upgrade.goldCostOfUpgrade)

        val goldBefore = undead.gold
        val memberIds = warriors.packMembers.map { it.id }
        warriors.upgrade.performUpgrade(upgrade, isFree = false)

        val upgraded = game.getTile(0, 0).militaryUnit!!
        assertEquals("Grave Blade", upgraded.name)
        assertEquals(memberIds, upgraded.packMembers.map { it.id })
        assertEquals("the reserve as for one unit", 0, undead.resourceReserve["Iron"])
        assertEquals("the gold for every member", goldBefore - upgrade.goldCostOfUpgrade, undead.gold)

        // With less than one unit's cost the pack cannot upgrade, like a lone unit
        val lacking = lone.upgrade.getUpgrades().single { it.upgradedUnit.name == "Grave Blade" }
        assertEquals(UpgradeAvailability.AvailableExceptResources, lacking.availability)
    }

    @Test
    fun `a pack pays the upgrade for every member and keeps them`() {
        val swordsman = game.ruleset.units["Grave Blade"]!!
        val lone = unit("Warrior", 4, 0)
        val warriors = pack("Warrior", 3, 0, 0)
        val single = lone.upgrade.getCostOfUpgrade(swordsman)
        assertEquals(single * 3, warriors.upgrade.getCostOfUpgrade(swordsman))

        val memberIds = warriors.packMembers.map { it.id }
        warriors.upgrade.performUpgrade(warriors.upgrade.getUpgrades().first { it.upgradedUnit.name == "Grave Blade" }, isFree = true)
        val upgraded = game.getTile(0, 0).militaryUnit!!
        assertEquals("Grave Blade", upgraded.name)
        assertEquals(memberIds, upgraded.packMembers.map { it.id })
    }

    @Test
    fun `the AI merges adjacent units of the same kind`() {
        val a = unit("Warrior", 0, 0)
        unit("Warrior", 1, 0)
        assertTrue(Packs.aiTryMerge(a))
        assertEquals(2, Packs.getSize(a))
        assertFalse("nothing more to merge with", Packs.aiTryMerge(a))
    }

    // endregion
}
