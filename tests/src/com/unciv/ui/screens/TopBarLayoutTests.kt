package com.unciv.ui.screens

import com.unciv.ui.screens.worldscreen.topbar.TopBarLayout
import org.junit.Assert.*
import org.junit.Test

class TopBarLayoutTests {
    @Test fun asymmetricSides() {
        val bar = TopBarLayout(1373f, 210f, 105f, 780f, 1100f)
        assertFalse(bar.resourcesBelow)
        assertEquals(1058f, bar.centerWidth, 0.01f)
        assertEquals(739f, bar.resourcesCenter, 0.01f)
        assertEquals(1058f, 1100f * bar.resourcesScale, 0.01f)
        assertEquals(1f, bar.statsScale, 0.01f)
    }

    @Test fun narrowAndLargeFonts() {
        for (width in listOf(480f, 800f, 1050f, 1373f, 2000f))
            for (name in listOf(150f, 260f, 450f)) {
                val bar = TopBarLayout(width, name, 180f, 960f, 1600f)
                assertTrue((name + 180f) * bar.sideScale <= width + 0.01f)
                assertTrue(960f * bar.statsScale <= (if (bar.statsBelow) width else bar.centerWidth) + 0.01f)
                assertTrue(1600f * bar.resourcesScale <= (if (bar.resourcesBelow) width else bar.centerWidth) + 0.01f)
            }
    }
}
