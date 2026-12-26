package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

object Gravediggers {
    const val NAME = "Gravedigger"

    const val LIMIT = 3

    @Readonly
    fun active(tile: Tile) = tile.improvementQueue.firstOrNull()?.builderOwner != null

    @Readonly
    fun sites(unit: MapUnit): List<Tile> {
        if (unit.name != NAME) return emptyList()
        return unit.civ.cities.asSequence().flatMap { it.getTiles() }.filter { tile ->
            val job = tile.improvementQueue.firstOrNull()
            job?.builderOwner == unit.owner && job.builderId == unit.id && tile.getOwner() == unit.civ
        }.toList()
    }

    @Readonly
    fun canStart(unit: MapUnit, tile: Tile): Boolean {
        if (active(tile)) return false
        if (unit.name != NAME) return true
        return unit.hasMovement() && !unit.isDestroyed && unit.getTile() == tile &&
            tile.getOwner() == unit.civ && sites(unit).size < LIMIT
    }

    fun assign(unit: MapUnit, tile: Tile) {
        if (unit.name != NAME) return
        for (step in tile.improvementQueue) {
            step.builderOwner = unit.owner
            step.builderId = unit.id
        }
        unit.useMovementPoints(unit.currentMovement)
        Log.info(OnlineLogTags.undead, "Turn %d, %s id=%d started %s at %s, %d turns, sites=%d/%d",
            unit.civ.gameInfo.turns, unit.owner, unit.id, tile.improvementInProgress,
            tile.position, tile.turnsToImprovement, sites(unit).size, LIMIT)
    }

    fun pause(tile: Tile, reason: String) {
        val job = tile.improvementQueue.firstOrNull() ?: return
        Log.info(OnlineLogTags.undead, "%s id=%d paused %s at %s, %d turns left: %s",
            job.builderOwner, job.builderId, job.improvement, tile.position, tile.turnsToImprovement, reason)
        for (step in tile.improvementQueue) {
            step.builderOwner = null
            step.builderId = -1
        }
    }

    fun release(unit: MapUnit) {
        if (unit.name == NAME) for (tile in sites(unit)) pause(tile, "builder lost")
    }

    fun endTurn(unit: MapUnit) {
        if (unit.name != NAME || unit.isDestroyed) return
        for (tile in sites(unit)) {
            val name = tile.improvementInProgress
            if (tile.doWorkerTurn(unit)) tile.getCity()?.shouldReassignPopulation = true
            Log.debug(OnlineLogTags.undead, "Turn %d, %s id=%d worked on %s at %s, remaining=%d",
                unit.civ.gameInfo.turns, unit.owner, unit.id, name, tile.position, tile.turnsToImprovement)
        }
    }

    @Readonly
    fun canConvert(name: String?, owner: String, captor: String) =
        (name == "Worker" || name == NAME) && (owner == "Undead" || captor == "Undead")

    /** Only this pair of workers can change hands, including recapture. Swarms are never converted. */
    fun capture(worker: MapUnit, captor: Civilization): Boolean {
        if (!canConvert(worker.name, worker.civ.nation.name, captor.nation.name)) return false
        val rules = captor.gameInfo.ruleset
        if (rules.units[NAME]?.uniqueTo != "Undead") return false
        release(worker)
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
