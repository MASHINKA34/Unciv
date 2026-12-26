package com.unciv.online

import com.unciv.logic.GameInfo
import com.unciv.utils.Log

/** Before unit transients and queue validation. No unit creation, combat or resource payments. */
object UndeadMigration {
    fun apply(game: GameInfo) {
        if (game.ruleset.units[Gravediggers.NAME]?.uniqueTo != "Undead") return
        val owners = game.civilizations.filter { it.nation.name == "Undead" }
        if (owners.isEmpty()) return
        val replacements = mapOf("Worker" to Gravediggers.NAME)
        val ownerIds = owners.mapTo(hashSetOf()) { it.civID }
        var changed = 0
        for (tile in game.tileMap.tileList) for (unit in tile.getUnits()) {
            if (unit.owner !in ownerIds) continue
            val target = replacements[unit.name] ?: continue
            Log.debug(OnlineLogTags.undead, "Turn %d, %s: restoring %s id=%d as %s",
                game.turns, unit.owner, unit.name, unit.id, target)
            unit.name = target
            changed++
        }
        for (owner in owners) for (city in owner.cities) {
            city.cityConstructions.restoreUnitNames(replacements)
            val center = game.tileMap.tileList.firstOrNull { it.position == city.location.toHexCoord() }
            val worker = center?.civilianUnit ?: continue
            if (worker.owner == owner.civID && worker.name == Gravediggers.NAME &&
                worker.productionCityId == null && ProductionWorkers.isWorkingOnProduction(worker))
                worker.productionCityId = city.id
        }
        if (changed > 0) Log.info(OnlineLogTags.undead, "Turn %d: restored %d national units", game.turns, changed)
    }
}
