package com.unciv.ui

import com.unciv.models.metadata.BaseRuleset
import com.unciv.models.ruleset.RulesetCache
import com.unciv.testing.BaseTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Unciv Online: every land and sea unit of the base rulesets has a map sprite in the packed `AbsoluteUnits` atlas
 * (the Android build does not pack atlases, they are committed) - its own or, for a unit that replaces another one,
 * the sprite of the replaced unit (`TileSetStrings.tryGetUnitImageLocation`). Without one the map shows only the flag.
 * Air units are never drawn on the map (they live in `Tile.airUnits`), so they need no sprite.
 */
@RunWith(BaseTestRunner::class)
class OnlineSpritesTests {
    private val units = "TileSets/AbsoluteUnits/Units/"
    private lateinit var regions: Set<String>

    @Before
    fun loadAtlasAndRulesets() {
        if (RulesetCache.isEmpty())
            RulesetCache.loadRulesets(noMods = true)
        // Tests run in android/assets: a region name is a line without indentation and without ':' that is not a page
        regions = File("AbsoluteUnits.atlas").readLines()
            .filter { it.isNotBlank() && !it[0].isWhitespace() && ':' !in it && !it.endsWith(".png") }
            .toSet()
        assertTrue("regions read from the atlas: ${regions.size}", regions.size > 400)
    }

    @Test
    fun `every land and sea unit of the base rulesets has a map sprite`() {
        for (base in listOf(BaseRuleset.Civ_V_GnK, BaseRuleset.Civ_V_Vanilla)) {
            val ruleset = RulesetCache[base.fullName]!!
            val missing = ruleset.units.values
                .filter { !ruleset.unitTypes[it.unitType]!!.isAirUnit() }
                .filter { "$units${it.name}" !in regions && (it.replaces == null || "$units${it.replaces}" !in regions) }
                .map { it.name }
            assertEquals("${base.fullName}: land and sea units without a sprite in AbsoluteUnits.atlas", emptyList<String>(), missing)
        }
    }

    @Test
    fun `every mechanite unit has its own map sprite`() {
        val ruleset = RulesetCache[BaseRuleset.Civ_V_GnK.fullName]!!
        val mechanite = ruleset.units.values.filter { it.uniqueTo == "Mechanites" }
        assertTrue("Mechanite units in the ruleset: ${mechanite.size}", mechanite.size >= 12)
        val missing = mechanite.map { it.name }.filter { "$units$it" !in regions }
        assertEquals("Mechanite units drawn with the sprite of the unit they replace", emptyList<String>(), missing)
    }

    @Test
    fun `every nation color layer has its base picture`() {
        val layer = Regex("^(.*)-[12]$")
        val orphans = regions.filter { it.startsWith(units) }
            .mapNotNull { layer.find(it)?.groupValues?.get(1) }
            .filter { it !in regions }
            .distinct()
        assertEquals("-1 / -2 layers without the picture they color", emptyList<String>(), orphans)
    }
}
