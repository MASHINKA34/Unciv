package com.unciv.online

import com.unciv.logic.city.City
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.unique.UniqueType
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online (stage 9 - the Undead): small hooks of the nation that have no mechanic of their own.
 *
 * - [getWonderYieldFactor]: the hidden "[+25]% yields of its wonders" ([UniqueType.WonderYieldPercent]) - the stats of every wonder
 *   of the civilization are multiplied in `Building.getStats`, so they show up in the "Buildings" line of the city like any building
 *   stats and nowhere as a separate bonus.
 *
 * Nothing here changes the game state, so there is nothing to log; the stats of a city are logged nowhere either.
 */
object UndeadNation {
    /** Factor for the stats of [building] in [city]: 1 for non-wonders and civilizations without [UniqueType.WonderYieldPercent] */
    @Readonly
    fun getWonderYieldFactor(building: Building, city: City): Float {
        if (!building.isAnyWonder()) return 1f
        var percent = 0f
        city.civ.forEachMatchingUnique(UniqueType.WonderYieldPercent, city.state) { percent += it.params[0].toFloat() }
        return 1f + percent / 100f
    }
}
