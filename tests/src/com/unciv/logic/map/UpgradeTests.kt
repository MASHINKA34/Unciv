@file:Suppress("UNUSED_VARIABLE")  // These are tests and the names serve readability

package com.unciv.logic.map

import com.unciv.models.ruleset.unique.Unique
import com.unciv.models.ruleset.unique.UniqueTriggerActivation
import com.unciv.models.translations.tr
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(BaseTestRunner::class)
class UpgradeTests {

    val testGame = TestGame()

    @Before
    fun initTest() {
        testGame.makeHexagonalMap(5)
    }

    @Test
    fun `national upgrades retain abilities and equipment through serialization`() {
        var checked = 0
        for (nation in listOf("Soviet Union", "Mechanites", "Undead")) {
            val civ = testGame.addCiv(testGame.ruleset.nations.getValue(nation), isPlayer = true)
            for (base in testGame.ruleset.units.values.filter { it.uniqueTo == nation && it.upgradesTo != null }) {
                val target = civ.getEquivalentUnit(base.upgradesTo!!)
                val spawn = if (base.isAirUnit()) testGame.addCity(civ, testGame.getTile(4, 0)).getCenterTile()
                    else testGame.getTile(0, 0)
                val unit = testGame.addUnit(base.name, civ, spawn)
                val upgrade = unit.upgrade.getUpgrades().single { it.upgradedUnit == target }
                unit.health = 71
                unit.promotions.XP = 8
                unit.upgrade.performUpgrade(upgrade, isFree = true)
                val result = civ.units.getUnitById(unit.id)!!
                if (target.uniqueTo == null) {
                    Assert.assertEquals(base.name, result.name)
                    Assert.assertEquals(target.name, result.equipmentTier)
                    Assert.assertEquals("${base.name} - Equipment: ${target.name}",
                        result.displayName().tr("English", hideIcons = true))
                    Assert.assertEquals(base.uniques, result.baseUnit.uniques)
                    Assert.assertEquals(base.unitType, result.baseUnit.unitType)
                    Assert.assertTrue(result.baseUnit.strength > base.strength)
                    if (base.isRanged()) Assert.assertTrue(result.baseUnit.rangedStrength > base.rangedStrength)
                    Assert.assertEquals(target.upgradesTo, result.baseUnit.upgradesTo)
                    Assert.assertEquals(upgrade.previewUnit().strength, result.baseUnit.strength)
                    Assert.assertEquals(result.equipmentTier, result.clone().equipmentTier)
                    val json = com.unciv.json.json()
                    val loaded = json.fromJson(com.unciv.logic.map.mapunit.MapUnit::class.java, json.toJson(result))
                    loaded.civ = civ
                    loaded.currentTile = result.currentTile
                    loaded.setTransients(testGame.ruleset)
                    Assert.assertEquals(result.baseUnit.strength, loaded.baseUnit.strength)
                    Assert.assertEquals(result.baseUnit.rangedStrength, loaded.baseUnit.rangedStrength)
                    Assert.assertEquals(result.baseUnit.upgradesTo, loaded.baseUnit.upgradesTo)
                    Assert.assertFalse(result.upgrade.canPerformUpgrade(upgrade, isFree = true))
                } else {
                    Assert.assertEquals(target.name, result.name)
                    Assert.assertEquals(target.uniques, result.baseUnit.uniques)
                    Assert.assertEquals(target.range, result.baseUnit.range)
                    Assert.assertEquals(target.rangedStrength, result.baseUnit.rangedStrength)
                    Assert.assertNull(result.equipmentTier)
                }
                Assert.assertEquals(71, result.health)
                Assert.assertEquals(8, result.promotions.XP)
                Assert.assertEquals(0f, result.currentMovement, 0f)
                result.destroy()
                checked++
            }
        }
        Assert.assertEquals(26, checked)
    }

    @Test
    fun `ruins equip a ghoul once and follow the spearman branch`() {
        val civ = testGame.addCiv(testGame.ruleset.nations.getValue("Undead"))
        val ghoul = testGame.addUnit("Ghoul", civ, testGame.getTile(0, 0))
        val special = ghoul.upgrade.getUpgradesOfKind(isSpecial = true).single()
        ghoul.upgrade.performUpgrade(special, isFree = true)
        Assert.assertEquals("Spearman", ghoul.equipmentTier)
        Assert.assertEquals("Ghoul", ghoul.name)
        Assert.assertFalse(ghoul.upgrade.getUpgrades().any { it.isSpecial })
        val next = ghoul.upgrade.getUpgrades().single()
        Assert.assertEquals("Pikeman", next.upgradedUnit.name)
        ghoul.upgrade.performUpgrade(next, isFree = true)
        Assert.assertEquals("Pikeman", ghoul.equipmentTier)
        Assert.assertEquals("Ghoul", ghoul.name)
    }

    @Test
    fun ruinsUpgradeToSpecialUnit() {
        val unitToUpgradeTo = testGame.createBaseUnit()
        val testUnit = testGame.createBaseUnit(uniques = arrayOf("May upgrade to [${unitToUpgradeTo.name}] through ruins-like effects"))
        testUnit.upgradesTo = "Warrior"

        val civ = testGame.addCiv()
        var unit1 = testGame.addUnit(testUnit.name, civ, testGame.getTile(HexCoord.Zero))
        val triggerUnique = Unique("[This Unit] upgrades for free including special upgrades")
        UniqueTriggerActivation.triggerUnique(triggerUnique, unit1)
        unit1 = testGame.getTile(HexCoord.Zero).getFirstUnit()!!

        Assert.assertTrue("Unit should upgrade to special unit, not warrior", unit1.baseUnit == unitToUpgradeTo)
    }

    @Test
    fun ruinsUpgradeToNormalUnitWithoutUnique() {
        val unitToUpgradeTo = testGame.createBaseUnit()
        val testUnit = testGame.createBaseUnit()
        testUnit.upgradesTo = "Warrior"

        val civ = testGame.addCiv()
        var unit1 = testGame.addUnit(testUnit.name, civ, testGame.getTile(HexCoord.Zero))
        val triggerUnique = Unique("[This Unit] upgrades for free including special upgrades")
        UniqueTriggerActivation.triggerUnique(triggerUnique, unit1)
        unit1 = testGame.getTile(HexCoord.Zero).getFirstUnit()!!

        Assert.assertEquals("Unit should upgrade to Warrior without unique", "Warrior", unit1.baseUnit.name)
    }

    @Test
    fun regularUpgradeCannotUpgradeToSpecialUnit() {
        val unitToUpgradeTo = testGame.createBaseUnit()
        val testUnit = testGame.createBaseUnit(uniques = arrayOf("May upgrade to [${unitToUpgradeTo.name}] through ruins-like effects"))
        testUnit.upgradesTo = "Warrior"

        val civ = testGame.addCiv()
        var unit1 = testGame.addUnit(testUnit.name, civ, testGame.getTile(HexCoord.Zero))
        val upgrades = unit1.upgrade.getUpgradesOfKind(isSpecial = false)
            .filter { unit1.upgrade.canPerformUpgrade(it, isFree = true) }

        Assert.assertEquals(1, upgrades.size)
        Assert.assertFalse("Unit should not be able to upgrade to special unit",
            upgrades.any { it.upgradedUnit == unitToUpgradeTo })

        val triggerUnique = Unique("[This Unit] upgrades for free")
        UniqueTriggerActivation.triggerUnique(triggerUnique, unit1)
        unit1 = testGame.getTile(HexCoord.Zero).getFirstUnit()!!

        Assert.assertTrue(unit1.baseUnit.name == "Warrior")
    }

    @Test
    fun canUpgradeToMultipleWithUnique() {
        val unitToUpgradeTo = testGame.createBaseUnit()
        val testUnit = testGame.createBaseUnit(uniques = arrayOf(
            "Can upgrade to [${unitToUpgradeTo.name}]",
            "Can upgrade to [Warrior]",
        ))

        val civ = testGame.addCiv()
        var unit1 = testGame.addUnit(testUnit.name, civ, testGame.getTile(HexCoord.Zero))
        val upgrades = unit1.upgrade.getUpgradesOfKind(isSpecial = false)
            .filter { unit1.upgrade.canPerformUpgrade(it, isFree = true) }

        Assert.assertEquals(2, upgrades.size)

        val triggerUnique = Unique("[This Unit] upgrades for free")
        UniqueTriggerActivation.triggerUnique(triggerUnique, unit1)
        unit1 = testGame.getTile(HexCoord.Zero).getFirstUnit()!!

        Assert.assertFalse(unit1.baseUnit == testUnit)
    }

    @Test
    fun cannotUpgradeWithoutGold() {
        val unitToUpgradeTo = testGame.createBaseUnit()
        val testUnit = testGame.createBaseUnit()
        testUnit.upgradesTo = unitToUpgradeTo.name

        val civ = testGame.addCiv()
        testGame.addCity(civ, testGame.getTile(HexCoord.Zero)) // We need to own the tile to be able to upgrade here

        val unit1 = testGame.addUnit(testUnit.name, civ, testGame.getTile(HexCoord.Zero))
        var upgrades = unit1.upgrade.getUpgradesOfKind(isSpecial = false)

        Assert.assertTrue("We should need gold to upgrade here", upgrades.none { unit1.upgrade.canPerformUpgrade(it, isFree = false) })

        civ.addGold(unit1.upgrade.getCostOfUpgrade(unitToUpgradeTo))

        upgrades = unit1.upgrade.getUpgradesOfKind(isSpecial = false)

        Assert.assertEquals(1, upgrades.size)
        Assert.assertTrue(upgrades.all { unit1.upgrade.canPerformUpgrade(it, isFree = false) })
    }
}
