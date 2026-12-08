package com.unciv.online

import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.MapUnitAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.models.translations.tr
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online (stage 9 - the Undead): the possession of the Banshee ([UniqueType.Possesses]).
 *
 * Action "Possess" ([getPossessActions], one button per enemy unit next to it): an adjacent military land unit of a civilization
 * at war, matching the filter, with at most the given HP, not on a city center and not a pack, joins the civilization of the
 * possessing unit (`MapUnit.capturedBy`: HP, experience and promotions stay, no movement this turn). The possessing unit is gone.
 * The AI possesses whatever it can next to it and walks its Banshees to weak enemies ([automateAi]).
 *
 * Logged with the tag `UncivUndead`.
 */
object Possession {
    private val tag = OnlineLogTags.undead

    /** The filter and the largest HP of the units [unit] may possess, `null` if it cannot possess */
    @Readonly
    private fun getRule(unit: MapUnit): Pair<String, Int>? = unit.getMatchingUniques(UniqueType.Possesses)
        .map { it.params[0] to it.params[1].toInt() }
        .maxByOrNull { it.second }

    @Readonly fun canPossess(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.Possesses)
    @Readonly fun canPossess(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.Possesses)

    /** Why [unit] cannot possess [target] now (translatable), `null` if it can */
    @Readonly
    fun getCannotPossessReason(unit: MapUnit, target: MapUnit): String? {
        val (filter, maxHealth) = getRule(unit) ?: return "Cannot possess"
        return when {
            target.isDestroyed || !target.hasTile() -> "The unit is gone"
            target.civ == unit.civ -> "Not an enemy unit"
            !unit.civ.isAtWarWith(target.civ) -> "Not at war with its owner"
            !target.isMilitary() || !target.baseUnit.isLandUnit -> "Only military land units"
            !target.matchesFilter(filter) -> "Cannot possess this unit"
            target.getTile().aerialDistanceTo(unit.getTile()) != 1 -> "Not adjacent"
            target.getTile().isCityCenter() -> "The unit is in a city"
            Packs.isPack(target) -> "A pack cannot be possessed"
            target.health > maxHealth -> "Too healthy: at most [$maxHealth] HP"
            !unit.hasMovement() -> "No movement left"
            else -> null
        }
    }

    /** One "Possess" button per enemy military land unit next to [unit], greyed out with the reason when it cannot */
    fun getPossessActions(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): Sequence<UnitAction> = sequence {
        if (getRule(unit) == null) return@sequence
        val targets = unit.getTile().neighbors
            .mapNotNull { it.militaryUnit }
            .filter { it.civ != unit.civ && it.civ.isAtWarWith(unit.civ) && it.baseUnit.isLandUnit }
            .sortedBy { it.id }
            .toList()
        for (target in targets) {
            val reason = getCannotPossessReason(unit, target)
            val title = if (reason == null) "{${UnitActionType.Possess.value}}: {${target.name}} ${target.health}♡"
                else "{${UnitActionType.Possess.value}}: {${target.name}} ${target.health}♡ ({$reason})"
            yield(UnitAction(UnitActionType.Possess, title = title.tr(), id = target.id.toString(),
                action = { possess(unit, target); Unit }.takeIf { reason == null }))
        }
    }

    /**
     * [unit] possesses [target]: it joins the civilization of [unit] and [unit] is destroyed.
     * @return `false` if it is not allowed (nothing changes then, the reason is logged)
     */
    fun possess(unit: MapUnit, target: MapUnit): Boolean {
        val civ = unit.civ
        val turn = civ.gameInfo.turns
        val reason = getCannotPossessReason(unit, target)
        if (reason != null) {
            Log.warn(tag, "Turn %d, %s: %s (id %d) at %s cannot possess %s %s (id %d, %d HP) - %s",
                turn, civ.civID, unit.name, unit.id, unit.getTile().position.toPrettyString(), target.civ.civID, target.name,
                target.id, target.health, reason)
            return false
        }
        val formerCiv = target.civ
        val tile = target.getTile()
        target.action = null
        target.automated = false
        target.capturedBy(civ)
        target.currentMovement = 0f
        unit.destroy()
        civ.cache.updateViewableTiles()
        formerCiv.cache.updateViewableTiles()
        Log.info(tag, "Turn %d, %s: %s (id %d) possessed %s %s (id %d, %d HP, %d XP) at %s - it joins %s without movement, the %s is gone",
            turn, civ.civID, unit.name, unit.id, formerCiv.civID, target.name, target.id, target.health, target.promotions.XP,
            tile.position.toPrettyString(), civ.civID, unit.name)
        civ.addNotification("Our [${unit.name}] possessed an enemy [${target.name}]: it joins us",
            MapUnitAction(target), NotificationCategory.War, unit.name, target.name)
        formerCiv.addNotification("An enemy [${unit.name}] possessed our [${target.name}]: it joined [${civ.civName}]",
            LocationAction(tile.position), NotificationCategory.War, unit.name, NotificationIcon.Death, target.name)
        return true
    }

    // region AI

    /** How many possessing units an AI civilization at war wants */
    const val AI_MAX_POSSESSORS = 2

    /**
     * An AI (or automated) possessing unit: possesses the weakest enemy it can next to it; otherwise walks towards the weakest enemy
     * it could possess within 5 tiles; otherwise stays with the own military unit nearest to an enemy.
     * @return `true` if this handled the unit's turn
     */
    fun automateAi(unit: MapUnit): Boolean {
        if (!canPossess(unit)) return false
        val civ = unit.civ
        val (filter, maxHealth) = getRule(unit) ?: return false
        val adjacent = unit.getTile().neighbors.mapNotNull { it.militaryUnit }
            .filter { getCannotPossessReason(unit, it) == null }
            .minByOrNull { it.health }
        if (adjacent != null) {
            Log.info(tag, "Turn %d, %s AI: %s (id %d) possesses the adjacent %s %s (id %d, %d HP)",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, adjacent.civ.civID, adjacent.name, adjacent.id, adjacent.health)
            possess(unit, adjacent)
            return true
        }
        val prey = unit.getTile().getTilesInDistance(5)
            .mapNotNull { it.militaryUnit }
            .filter { it.civ != civ && civ.isAtWarWith(it.civ) && it.isMilitary() && it.baseUnit.isLandUnit && it.health <= maxHealth
                && it.matchesFilter(filter) && !it.getTile().isCityCenter() && !Packs.isPack(it) && it.isVisibleTo(civ) }
            .sortedBy { it.getTile().aerialDistanceTo(unit.getTile()) }
            .firstOrNull { target -> target.getTile().neighbors.any { unit.movement.canMoveTo(it) && unit.movement.canReach(it) } }
        if (prey != null) {
            val spot = prey.getTile().neighbors
                .filter { unit.movement.canMoveTo(it) && unit.movement.canReach(it) }
                .minByOrNull { unit.getTile().aerialDistanceTo(it) }!!
            unit.movement.headTowards(spot)
            Log.info(tag, "Turn %d, %s AI: %s (id %d) heads to %s next to %s %s (id %d, %d HP), now at %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, spot.position.toPrettyString(), prey.civ.civID, prey.name, prey.id,
                prey.health, unit.getTile().position.toPrettyString())
            if (getCannotPossessReason(unit, prey) == null) possess(unit, prey)
            return true
        }
        return Necromancy.aiFollowArmy(unit)
    }

    // endregion
}
