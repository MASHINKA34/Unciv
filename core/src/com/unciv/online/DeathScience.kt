package com.unciv.online

import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.utils.Log

/** No tile visibility checks, notifications or killer requirement. Civilian removals never pay. */
object DeathScience {
    fun award(unit: MapUnit, memberId: Int, reason: String) {
        if (!unit.isMilitary()) return
        val game = unit.civ.gameInfo
        val strength = maxOf(unit.baseUnit.strength, unit.baseUnit.rangedStrength)
        for (civ in game.civilizations) {
            if (civ.nation.name != "Undead") continue
            val tech = civ.tech
            val total = tech.deathScienceTenths + strength
            tech.deathScienceTenths = total % 10
            if (total >= 10) tech.addScience(total / 10)
            Log.info(OnlineLogTags.undead, "Turn %d, %s: military loss id=%d (%s) base=%d science=%d remainingTenths=%d",
                game.turns, civ.civID, memberId, reason, strength, total / 10, tech.deathScienceTenths)
        }
    }

    /** For destruction without normal damage, including aircraft overrun at their base. */
    fun destroy(unit: MapUnit, reason: String) {
        if (unit.isDestroyed) return
        unit.destroy()
        award(unit, unit.id, reason)
        for (member in unit.packMembers) award(unit, member.id, reason)
    }
}
