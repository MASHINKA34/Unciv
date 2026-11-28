package com.unciv.logic.battle

import com.unciv.logic.map.mapunit.MapUnit
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online: a shell fired by a railway gun ([com.unciv.models.ruleset.unique.UniqueType.FiresShells]),
 * see [com.unciv.online.RailwayGuns.fire].
 *
 * It is the gun itself (its civ, tile, promotions and combat modifiers), but attacks with the Strength of the shell.
 * [Battle.attack] treats it as a normal ranged attack for each hit target, except that the gun's movement,
 * attack count and experience are settled once per shot by [com.unciv.online.RailwayGuns.fire].
 */
class ShellCombatant(unit: MapUnit, val shellStrength: Int) : MapUnitCombatant(unit) {
    @Readonly override fun getAttackingStrength(defender: ICombatant?): Int = shellStrength
    @Readonly override fun isRanged(): Boolean = true
}
