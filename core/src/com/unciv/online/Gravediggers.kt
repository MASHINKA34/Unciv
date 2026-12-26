package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.utils.Log

object Gravediggers {
    const val NAME = "Gravedigger"

    /** Only this pair of workers can change hands, including recapture. Swarms are never converted. */
    fun capture(worker: MapUnit, captor: Civilization): Boolean {
        if (worker.name != "Worker" && worker.name != NAME) return false
        if (worker.civ.nation.name != "Undead" && captor.nation.name != "Undead") return false
        val rules = captor.gameInfo.ruleset
        if (rules.units[NAME]?.uniqueTo != "Undead") return false
        val previous = worker.owner
        val oldName = worker.name
        worker.name = if (captor.nation.name == "Undead") NAME else "Worker"
        worker.setTransients(rules)
        worker.capturedBy(captor)
        Log.info(OnlineLogTags.undead, "Turn %d, %s captured %s of %s id=%d as %s at %s, hp=%d movement=%.1f",
            captor.gameInfo.turns, captor.civID, oldName, previous, worker.id, worker.name,
            worker.getTile().position, worker.health, worker.currentMovement)
        return true
    }
}
