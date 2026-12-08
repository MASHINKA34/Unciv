package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.Unique
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online (stage 9 - the Undead): the Blight ([UniqueType.BlightedLand]).
 *
 * On a tile owned by a civilization with the unique, within the given distance of one of that civilization's city centers:
 * - its own units heal the given number of HP more when they heal normally (added in `MapUnit.healingAmountForTile`);
 * - units of civilizations at war with it heal half as much - every per-turn healing, through [HealingBlocks.healingFactor].
 *
 * Healing reduced by the Blight is logged by [HealingBlocks.adjust] (tag `UncivSoviet`, reason "Blight of ..."),
 * the extra healing of own units by [logOwnHealing] (tag `UncivUndead`).
 */
object Blight {
    private val tag = OnlineLogTags.undead

    /** The Blight on [tile]: its owner and the unique, `null` if the tile is not blighted */
    @Readonly
    fun getBlight(tile: Tile): Pair<Civilization, Unique>? {
        val owner = tile.getOwner() ?: return null
        val unique = owner.getMatchingUniques(UniqueType.BlightedLand).firstOrNull() ?: return null
        val radius = unique.params[0].toInt()
        if (owner.cities.none { it.getCenterTile().aerialDistanceTo(tile) <= radius }) return null
        return owner to unique
    }

    /** Extra HP [unit] heals on [tile] from the Blight of its own civilization, 0 if none */
    @Readonly
    fun getOwnHealBonus(unit: MapUnit, tile: Tile): Int {
        val (owner, unique) = getBlight(tile) ?: return 0
        if (owner != unit.civ) return 0
        return unique.params[1].toInt()
    }

    /** The civilization whose Blight halves the healing of [unit] on its tile (it is at war with it), `null` if none */
    @Readonly
    fun getHostileBlight(unit: MapUnit): Civilization? {
        val (owner, _) = getBlight(unit.getTile()) ?: return null
        if (owner == unit.civ || !unit.civ.isAtWarWith(owner)) return null
        return owner
    }

    /** Logs the normal healing of [unit] by [healed] HP if the Blight of its civilization added to it */
    fun logOwnHealing(unit: MapUnit, healed: Int) {
        if (healed <= 0) return
        val bonus = getOwnHealBonus(unit, unit.getTile())
        if (bonus <= 0) return
        Log.info(tag, "Turn %d, %s: %s (id %d) at %s healed %d HP, %d of them from the Blight (health now %d)",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, healed, bonus, unit.health)
    }
}
