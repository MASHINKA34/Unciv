package com.unciv.ui

import com.unciv.models.metadata.BaseRuleset
import com.unciv.models.ruleset.RulesetCache
import com.unciv.online.MissingUnitIcons
import com.unciv.testing.BaseTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Unciv Online: every unit of the base rulesets and every unit action we added has its own picture in the packed
 * `ConstructionIcons` atlas (the Android build does not pack atlases, they are committed), so no unit borrows the icon
 * of another unit ([MissingUnitIcons]) and no action button falls back to another icon.
 * A missing region is drawn as a white square or a borrowed icon - the case the artist sessions fix.
 */
@RunWith(BaseTestRunner::class)
class OnlineIconsTests {
    /** Our unit actions, the names of their `UnitActionIcons/<name>` pictures (`UiUnitActionType`) */
    private val ourActions = listOf("LoadShell", "Exercises", "WorkOnProduction", "AssembleArmy", "MergeSwarm", "SplitSwarm",
        "SwitchWeapon", "SummonSquad", "PlantCharge", "MergePack", "SplitPack", "Possess")

    private lateinit var regions: Set<String>

    @Before
    fun loadAtlasAndRulesets() {
        if (RulesetCache.isEmpty())
            RulesetCache.loadRulesets(noMods = true)
        // Tests run in android/assets: an atlas is a list of pages and regions, a region name is a line without
        // indentation and without ':' that is not a page file name
        regions = File("ConstructionIcons.atlas").readLines()
            .filter { it.isNotBlank() && !it[0].isWhitespace() && ':' !in it && !it.endsWith(".png") }
            .toSet()
        assertTrue("regions read from the atlas: ${regions.size}", regions.size > 300)
    }

    @Test
    fun `every unit of the base rulesets has its own icon`() {
        for (base in listOf(BaseRuleset.Civ_V_GnK, BaseRuleset.Civ_V_Vanilla)) {
            val ruleset = RulesetCache[base.fullName]!!
            val missing = ruleset.units.keys.filter { "UnitIcons/$it" !in regions }
            assertEquals("${base.fullName}: units without UnitIcons/<name> in ConstructionIcons.atlas", emptyList<String>(), missing)
        }
    }

    @Test
    fun `our unit actions have their own icons`() {
        val missing = ourActions.filter { "UnitActionIcons/$it" !in regions }
        assertEquals("actions without UnitActionIcons/<name> in ConstructionIcons.atlas", emptyList<String>(), missing)
    }

    @Test
    fun `no unit that replaces nothing borrows an icon`() {
        val ruleset = RulesetCache[BaseRuleset.Civ_V_GnK.fullName]!!
        for (unit in ruleset.units.values.filter { it.replaces == null })
            assertNull(unit.name, MissingUnitIcons.getReplacedUnitIconPath(unit) { true })
    }
}
