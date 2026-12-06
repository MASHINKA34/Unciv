package com.unciv.online

import com.unciv.Constants
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.models.translations.tr
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.math.roundToInt

/**
 * Unciv Online, stage 8: the swarm of the Mechanites ([UniqueType.SwarmSize], [UniqueType.RepairsAdjacentUnits]).
 *
 * - A swarm is a unit with "Swarm of size [n]": Small (1), Medium (2) and Large (3) are separate units, so the name follows the size.
 * - "Merge swarms": with an own swarm on an adjacent tile (one civilian per tile), if a swarm of the total size exists.
 *   Both are replaced by that swarm on the tile of the swarm that merges; it cannot move any more this turn.
 * - "Split the swarm": a swarm of size n becomes a swarm of size n-1 on its tile and a size 1 swarm on a free adjacent land tile;
 *   neither can move any more this turn.
 * - An improvement being built on the tile of the new swarm keeps its progress: the turns left are rescaled to its build speed.
 * - Repair ([repair]): at the end of its owner's turn a damaged unit gets the largest repair of the own swarms on its tile and the
 *   adjacent ones whose filter matches it (swarms do not add up), even if it moved or attacked. Not embarked units.
 * - AI ([automateAiSwarm]): a civilization with more swarms than cities merges adjacent swarms (or sends one to a partner nearby),
 *   a swarm with no work on tiles works on the production of the nearest own city.
 *
 * Decisions of the user 2026-12-03. Logged with the tag `UncivSwarm`.
 */
object Swarms {

    /** How far (in tiles) an AI swarm goes to merge with another one */
    const val AI_MERGE_SEARCH_RADIUS = 3

    /** Size of the swarm [baseUnit] is, 0 if it is no swarm */
    @Readonly
    fun getSize(baseUnit: BaseUnit): Int = baseUnit.getMatchingUniques(UniqueType.SwarmSize, GameContext.IgnoreConditionals)
        .maxOfOrNull { it.params[0].toInt() } ?: 0

    @Readonly fun getSize(unit: MapUnit): Int = getSize(unit.baseUnit)

    @Readonly fun isSwarm(unit: MapUnit): Boolean = getSize(unit) > 0

    /** How many workers [unit] counts for when the AI decides whether to build more: a swarm by its size, any other worker as 1 */
    @Readonly fun getWorkerWeight(unit: MapUnit): Int = getSize(unit).coerceAtLeast(1)

    /**
     * The swarm unit of [size] for [civ]: its own unique one first, then one available to all, `null` if the ruleset has none.
     * Used for merges and splits, so a swarm given to another civilization (developer panel) works the same way.
     */
    fun getSwarmUnit(civ: Civilization, size: Int): BaseUnit? {
        if (size <= 0) return null
        val candidates = civ.gameInfo.ruleset.units.values.filter { getSize(it) == size }
        return candidates.firstOrNull { it.uniqueTo == civ.civID }
            ?: candidates.firstOrNull { it.uniqueTo == null }
            ?: candidates.firstOrNull()
    }

    // region Merge

    /** The own swarm on an adjacent tile [unit] would merge with: the largest one that fits, then the lowest id; `null` if none */
    fun getMergePartner(unit: MapUnit): MapUnit? {
        val size = getSize(unit)
        if (size == 0) return null
        return unit.getTile().neighbors
            .mapNotNull { it.civilianUnit }
            .filter { it != unit && it.civ == unit.civ && getSize(it) > 0 && getSwarmUnit(unit.civ, size + getSize(it)) != null }
            .sortedWith(compareByDescending<MapUnit> { getSize(it) }.thenBy { it.id })
            .firstOrNull()
    }

    /** "Merge swarms" for a swarm with a partner on an adjacent tile; disabled without movement */
    fun getMergeAction(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): UnitAction? {
        if (!isSwarm(unit)) return null
        val partner = getMergePartner(unit) ?: return null
        val result = getSwarmUnit(unit.civ, getSize(unit) + getSize(partner)) ?: return null
        val title = "{${UnitActionType.MergeSwarm.value}}: {${partner.name}} → {${result.name}}".tr()
        return UnitAction(UnitActionType.MergeSwarm, title = title,
            action = { tryMerge(unit, partner) }.takeIf { unit.hasMovement() })
    }

    private fun tryMerge(unit: MapUnit, partner: MapUnit) {
        merge(unit, partner)
    }

    /**
     * Merges [partner] (an own swarm on an adjacent tile) into [unit]: both are replaced by the swarm of their total size
     * on the tile of [unit], which keeps the id, health and automation of [unit] and has no movement left.
     * @return the new swarm, `null` if the merge is not possible (nothing changes then, the reason is logged)
     */
    fun merge(unit: MapUnit, partner: MapUnit): MapUnit? {
        val civ = unit.civ
        val size = getSize(unit)
        val partnerSize = getSize(partner)
        val resultBase = getSwarmUnit(civ, size + partnerSize)
        val reason = when {
            size == 0 || partnerSize == 0 -> "not a swarm"
            unit.isDestroyed || partner.isDestroyed -> "the unit is gone"
            unit == partner -> "the same unit"
            partner.civ != civ -> "not an own swarm"
            unit.getTile().aerialDistanceTo(partner.getTile()) != 1 -> "the swarms are not on adjacent tiles"
            !unit.hasMovement() -> "no movement left"
            resultBase == null -> "no swarm of size ${size + partnerSize} in the ruleset"
            else -> null
        }
        if (reason != null) {
            Log.warn(OnlineLogTags.swarm, "Turn %d, %s: cannot merge %s (id %d, size %d) at %s with %s (id %d, size %d) at %s - %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, size, unit.getTile().position,
                partner.name, partner.id, partnerSize, partner.getTile().position, reason)
            return null
        }
        resultBase!!
        val tile = unit.getTile()
        val partnerTile = partner.getTile()
        val turnsBefore = getTurnsToBuildHere(unit, tile)

        partner.destroy(destroyTransportedUnit = false)
        unit.destroy(destroyTransportedUnit = false)
        val newUnit = civ.units.placeUnitNearTile(tile.position, resultBase, unit.id, copiedFrom = unit)
        if (newUnit == null || newUnit.getTile() != tile) {
            // Should not happen: the tile of the merging swarm has just been freed - put both swarms back
            Log.warn(OnlineLogTags.swarm, "Turn %d, %s: merge of %s (id %d) and %s (id %d) at %s failed - %s, restoring both",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, partner.name, partner.id, tile.position,
                if (newUnit == null) "no tile for the new swarm" else "the new swarm landed at ${newUnit.getTile().position}")
            newUnit?.destroy(destroyTransportedUnit = false)
            civ.units.placeUnitNearTile(tile.position, unit.baseUnit, unit.id, copiedFrom = unit)
            civ.units.placeUnitNearTile(partnerTile.position, partner.baseUnit, partner.id, copiedFrom = partner)
            return null
        }
        newUnit.currentMovement = 0f
        newUnit.action = null
        Log.info(OnlineLogTags.swarm, "Turn %d, %s: merged %s (id %d) at %s and %s (id %d) at %s into %s (id %d) at %s",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, tile.position, partner.name, partner.id, partnerTile.position,
            newUnit.name, newUnit.id, tile.position)
        rescaleImprovementInProgress(tile, turnsBefore, newUnit)
        return newUnit
    }

    // endregion
    // region Split

    /** The free adjacent land tile a size 1 swarm would split off to: an own tile first; `null` if there is none */
    fun getSplitTile(unit: MapUnit): Tile? {
        val tile = unit.getTile()
        return tile.neighbors
            .filter { it.isLand && !it.isImpassible() && it.civilianUnit == null && unit.movement.canMoveTo(it) }
            .sortedWith(compareByDescending<Tile> { it.getOwner() == unit.civ }.thenBy { it.position.x }.thenBy { it.position.y })
            .firstOrNull()
    }

    /** "Split the swarm" for a swarm of size 2 or more; disabled without a free adjacent tile or without movement */
    fun getSplitAction(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): UnitAction? {
        val size = getSize(unit)
        if (size < 2) return null
        val remainder = getSwarmUnit(unit.civ, size - 1) ?: return null
        val small = getSwarmUnit(unit.civ, 1) ?: return null
        val splitTile = getSplitTile(unit)
        val title = if (splitTile == null) "{${UnitActionType.SplitSwarm.value}} ({No free tile nearby})"
            else "{${UnitActionType.SplitSwarm.value}}: {${remainder.name}} + {${small.name}}"
        return UnitAction(UnitActionType.SplitSwarm, title = title.tr(),
            action = { trySplit(unit) }.takeIf { splitTile != null && unit.hasMovement() })
    }

    private fun trySplit(unit: MapUnit) {
        split(unit)
    }

    /**
     * Splits a size 1 swarm off [unit]: [unit] is replaced by the swarm of size n-1 (same id, health, automation) and a size 1
     * swarm appears on [getSplitTile]. Neither has movement left.
     * @return the remaining swarm and the new size 1 swarm, `null` if the split is not possible (nothing changes then, the reason is logged)
     */
    fun split(unit: MapUnit): Pair<MapUnit, MapUnit>? {
        val civ = unit.civ
        val size = getSize(unit)
        val remainderBase = getSwarmUnit(civ, size - 1)
        val smallBase = getSwarmUnit(civ, 1)
        val splitTile = if (size >= 2 && !unit.isDestroyed) getSplitTile(unit) else null
        val reason = when {
            unit.isDestroyed -> "the unit is gone"
            size < 2 -> "a swarm of size $size cannot split"
            !unit.hasMovement() -> "no movement left"
            remainderBase == null || smallBase == null -> "no swarm of size ${size - 1} or 1 in the ruleset"
            splitTile == null -> "no free tile nearby"
            else -> null
        }
        if (reason != null) {
            Log.warn(OnlineLogTags.swarm, "Turn %d, %s: cannot split %s (id %d, size %d) at %s - %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, size, unit.getTile().position, reason)
            return null
        }
        remainderBase!!; smallBase!!; splitTile!!
        val tile = unit.getTile()
        val turnsBefore = getTurnsToBuildHere(unit, tile)

        unit.destroy(destroyTransportedUnit = false)
        val remainder = civ.units.placeUnitNearTile(tile.position, remainderBase, unit.id, copiedFrom = unit)
        if (remainder == null || remainder.getTile() != tile) {
            Log.warn(OnlineLogTags.swarm, "Turn %d, %s: split of %s (id %d) at %s failed - %s, restoring it",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, tile.position,
                if (remainder == null) "no tile for the remaining swarm" else "the remaining swarm landed at ${remainder.getTile().position}")
            remainder?.destroy(destroyTransportedUnit = false)
            civ.units.placeUnitNearTile(tile.position, unit.baseUnit, unit.id, copiedFrom = unit)
            return null
        }
        val small = civ.units.placeUnitNearTile(splitTile.position, smallBase)
        if (small == null || small.getTile() != splitTile) {
            Log.warn(OnlineLogTags.swarm, "Turn %d, %s: split of %s (id %d) at %s failed - %s, restoring it",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, tile.position,
                if (small == null) "no tile for the small swarm" else "the small swarm landed at ${small.getTile().position} instead of ${splitTile.position}")
            small?.destroy(destroyTransportedUnit = false)
            remainder.destroy(destroyTransportedUnit = false)
            civ.units.placeUnitNearTile(tile.position, unit.baseUnit, unit.id, copiedFrom = unit)
            return null
        }
        remainder.currentMovement = 0f
        remainder.action = null
        small.currentMovement = 0f
        small.automated = unit.automated
        Log.info(OnlineLogTags.swarm, "Turn %d, %s: split %s (id %d) at %s into %s (id %d) there and %s (id %d) at %s",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, tile.position, remainder.name, remainder.id,
            small.name, small.id, splitTile.position)
        rescaleImprovementInProgress(tile, turnsBefore, remainder)
        return remainder to small
    }

    // endregion
    // region Build speed

    /** Turns [unit] would need for the whole improvement in progress on [tile], `null` if nothing that can be rescaled is built there */
    private fun getTurnsToBuildHere(unit: MapUnit, tile: Tile): Int? {
        if (tile.improvementInProgress == null || tile.improvementInProgress == Constants.repair) return null
        if (tile.turnsToImprovement <= 0) return null // negative: a marker of "Creates one improvement", not work in progress
        val improvement = tile.getTileImprovementInProgress() ?: return null
        if (!unit.canBuildImprovement(improvement, tile)) return null
        return improvement.getTurnsToBuild(unit.civ, unit)
    }

    /**
     * The improvement in progress on [tile] keeps its progress after a merge or split: the turns left are multiplied by
     * (turns [newUnit] needs for the whole improvement) / [turnsBefore] (turns the replaced swarm needed), at least 1.
     */
    private fun rescaleImprovementInProgress(tile: Tile, turnsBefore: Int?, newUnit: MapUnit) {
        if (turnsBefore == null || turnsBefore <= 0) return
        val turnsAfter = getTurnsToBuildHere(newUnit, tile) ?: return
        if (turnsAfter == turnsBefore) return
        val turnsLeft = tile.turnsToImprovement
        val newTurnsLeft = (turnsLeft.toFloat() * turnsAfter / turnsBefore).roundToInt().coerceAtLeast(1)
        tile.setTurnsToImprovementInProgress(newTurnsLeft)
        Log.info(OnlineLogTags.swarm, "Turn %d, %s: %s at %s - turns left %d -> %d (whole improvement %d -> %d turns for %s)",
            newUnit.civ.gameInfo.turns, newUnit.civ.civID, tile.improvementInProgress, tile.position,
            turnsLeft, newTurnsLeft, turnsBefore, turnsAfter, newUnit.name)
    }

    // endregion
    // region Repair

    /** HP [swarm] repairs [target] by each turn: the largest of its repair uniques whose filter matches [target], 0 if none */
    @Readonly
    fun getRepairAmount(swarm: MapUnit, target: MapUnit): Int = swarm.getMatchingUniques(UniqueType.RepairsAdjacentUnits)
        .filter { target.matchesFilter(it.params[0]) }
        .maxOfOrNull { it.params[1].toInt() } ?: 0

    /** The own unit on [target]'s tile or an adjacent one that repairs it most, with the amount; `null` if none does */
    fun getBestRepairer(target: MapUnit): Pair<MapUnit, Int>? = target.getTile().getTilesInDistance(1)
        .flatMap { it.getUnits() }
        .filter { it != target && it.civ == target.civ }
        .map { it to getRepairAmount(it, target) }
        .filter { it.second > 0 }
        .maxWithOrNull(compareBy<Pair<MapUnit, Int>> { it.second }.thenByDescending { it.first.id })

    /**
     * End of [target]'s turn (see [com.unciv.logic.map.mapunit.UnitTurnManager.endTurn]): the best swarm around repairs it,
     * whatever it did this turn. Not embarked units, not units at full health.
     * @return the HP actually repaired
     */
    fun repair(target: MapUnit): Int {
        if (target.health >= 100 || target.isEmbarked()) return 0
        val (swarm, fullAmount) = getBestRepairer(target) ?: return 0
        val amount = HealingBlocks.adjust(target, fullAmount, "repair by ${swarm.name} (id ${swarm.id})") // pack 5: healing blocks
        if (amount <= 0) return 0
        val healthBefore = target.health
        target.healBy(amount)
        Log.info(OnlineLogTags.swarm, "Turn %d, %s: %s (id %d) at %s repaired %s (id %d) at %s by %d: health %d -> %d",
            target.civ.gameInfo.turns, target.civ.civID, swarm.name, swarm.id, swarm.getTile().position,
            target.name, target.id, target.getTile().position, amount, healthBefore, target.health)
        return target.health - healthBefore
    }

    // endregion
    // region AI

    /**
     * Automation of a swarm of an AI civilization: first [aiTryMerge]; otherwise the usual worker automation ([workerAutomation]),
     * and if that left the swarm idle (same tile, same movement, nothing built here), [aiUseIdleSwarm].
     */
    fun automateAiSwarm(unit: MapUnit, workerAutomation: () -> Unit) {
        if (aiTryMerge(unit)) return
        val tileBefore = unit.getTile()
        val movementBefore = unit.currentMovement
        workerAutomation()
        if (unit.isDestroyed) return
        if (unit.getTile() == tileBefore && unit.currentMovement == movementBefore && tileBefore.improvementInProgress == null)
            aiUseIdleSwarm(unit)
    }

    /**
     * AI: when the civilization has more swarms than cities, [unit] merges with an adjacent partner, or heads for the nearest
     * partner within [AI_MERGE_SEARCH_RADIUS] tiles (only the smaller one of a pair moves, of equal ones the one with the larger id).
     * @return `true` if the unit merged or moved for it
     */
    fun aiTryMerge(unit: MapUnit): Boolean {
        val civ = unit.civ
        if (!unit.hasMovement() || !isSwarm(unit)) return false
        val swarms = civ.units.getCivUnits().filter { isSwarm(it) }.toList()
        if (swarms.size <= civ.cities.size) return false

        val partner = getMergePartner(unit)
        if (partner != null) {
            Log.info(OnlineLogTags.swarm, "Turn %d, %s AI: %d swarms for %d cities - %s (id %d) merges with %s (id %d)",
                civ.gameInfo.turns, civ.civID, swarms.size, civ.cities.size, unit.name, unit.id, partner.name, partner.id)
            return merge(unit, partner) != null
        }

        val size = getSize(unit)
        val tile = unit.getTile()
        val target = swarms.asSequence()
            .filter { it != unit && getSwarmUnit(civ, size + getSize(it)) != null }
            .filter { it.getTile().aerialDistanceTo(tile) in 2..AI_MERGE_SEARCH_RADIUS }
            .filter { getSize(it) > size || getSize(it) == size && it.id < unit.id }
            .minByOrNull { it.getTile().aerialDistanceTo(tile) } ?: return false
        val approach = target.getTile().neighbors
            .filter { it.civilianUnit == null && unit.movement.canMoveTo(it) && unit.movement.canReach(it) }
            .minByOrNull { it.aerialDistanceTo(tile) } ?: return false
        unit.movement.headTowards(approach)
        if (unit.getTile() == tile) return false
        Log.info(OnlineLogTags.swarm, "Turn %d, %s AI: %s (id %d) heads from %s to %s to merge with %s (id %d) at %s",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, tile.position, unit.getTile().position,
            target.name, target.id, target.getTile().position)
        if (unit.hasMovement() && unit.getTile().aerialDistanceTo(target.getTile()) == 1)
            merge(unit, target)
        return true
    }

    /** AI: a swarm with no work on tiles works on the production of the city it stands in, or heads to the nearest free own city */
    fun aiUseIdleSwarm(unit: MapUnit) {
        val civ = unit.civ
        if (ProductionWorkers.isWorkingOnProduction(unit)) return
        if (ProductionWorkers.getCannotWorkReason(unit) == null) {
            Log.info(OnlineLogTags.swarm, "Turn %d, %s AI: idle %s (id %d) works on the production of %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().getCity()?.name)
            ProductionWorkers.startWorking(unit)
            return
        }
        if (!unit.hasMovement()) return
        val tile = unit.getTile()
        val city = civ.cities
            .filter { val center = it.getCenterTile(); center.civilianUnit == null && unit.movement.canReach(center) }
            .minByOrNull { it.getCenterTile().aerialDistanceTo(tile) } ?: return
        unit.movement.headTowards(city.getCenterTile())
        Log.info(OnlineLogTags.swarm, "Turn %d, %s AI: idle %s (id %d) heads from %s to %s to work on its production, now at %s",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, tile.position, city.name, unit.getTile().position)
        if (unit.getTile() == city.getCenterTile())
            ProductionWorkers.startWorking(unit)
    }

    // endregion
}
