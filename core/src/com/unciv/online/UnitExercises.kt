package com.unciv.online

import com.unciv.logic.civilization.MapUnitAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionType
import com.unciv.models.translations.tr
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.math.max
import kotlin.math.min

/**
 * Unciv Online, stage 4: "Exercises" (training while idle) for military land units in own territory.
 *
 * - The unit stays in place: [MapUnit.action] is [UnitActionType.Exercises]. Every end of its turn without a move or an attack it
 *   loses [HEALTH_LOSS_PER_TURN] HP (never below [MIN_HEALTH], it never dies of it) and gains [XP_PER_TURN] XP until its total XP
 *   (spent on promotions included) reaches [MAX_TOTAL_XP] - then the exercises end by themselves with a notification. No healing meanwhile.
 * - The status [STATUS] (a hidden promotion in UnitPromotions.json, "[-10]% Strength") is on during the exercises and
 *   [PENALTY_TURNS_AFTER] turns after them, see [refreshPenalty].
 * - Another order, a move or an attack ends them (moveToTile and Battle reset the action), as does the tile no longer being own
 *   territory at the start of a turn ([checkAtTurnStart]). An enemy nearby does not.
 *
 * Decisions of the user 2026-11-29. Logged with the tag `UncivArmy`.
 */
object UnitExercises {
    /** Name of the status (and of the hidden promotion that gives its uniques) */
    const val STATUS = "Exercises"
    const val HEALTH_LOSS_PER_TURN = 5
    const val MIN_HEALTH = 10
    const val XP_PER_TURN = 2
    const val MAX_TOTAL_XP = 30
    /** The penalty stays this many turns after the exercises end */
    const val PENALTY_TURNS_AFTER = 2

    @Readonly
    fun isExercising(unit: MapUnit): Boolean = unit.action == UnitActionType.Exercises.value

    /** Military land units only, whatever their state */
    @Readonly
    fun mayEverExercise(unit: MapUnit): Boolean = unit.isMilitary() && unit.baseUnit.isLandUnit

    /** Why [unit] cannot start exercises now, `null` if it can */
    @Readonly
    fun getCannotStartReason(unit: MapUnit): String? = when {
        !mayEverExercise(unit) -> "Only military land units can hold exercises"
        unit.isEmbarked() -> "Not while embarked"
        unit.getTile().getOwner() != unit.civ -> "Only in your own territory"
        unit.promotions.totalXpProduced() >= MAX_TOTAL_XP -> "The unit already has [$MAX_TOTAL_XP] XP"
        !unit.hasMovement() -> "No movement left"
        else -> null
    }

    /** "Exercises" in own territory; disabled when the XP limit is reached; the current action while exercising */
    fun getExercisesActions(unit: MapUnit, tile: Tile): Sequence<UnitAction> {
        if (!mayEverExercise(unit) || unit.isEmbarked()) return emptySequence()
        val xp = "${unit.promotions.totalXpProduced()}/$MAX_TOTAL_XP"
        if (isExercising(unit))
            return sequenceOf(UnitAction(UnitActionType.Exercises,
                title = "{${UnitActionType.Exercises.value}} ({XP} $xp)".tr(), isCurrentAction = true))
        if (tile.getOwner() != unit.civ) return emptySequence()
        val reason = getCannotStartReason(unit)
        return sequenceOf(UnitAction(UnitActionType.Exercises,
            title = "{${UnitActionType.Exercises.value}} ({XP} $xp)".tr(),
            action = { start(unit); Unit }.takeIf { reason == null }))
    }

    /** Starts the exercises; the penalty applies at once */
    fun start(unit: MapUnit): Boolean {
        val reason = getCannotStartReason(unit)
        val civ = unit.civ
        if (reason != null) {
            Log.warn(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s cannot start exercises - %s (hp=%d, totalXp=%d)",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, reason,
                unit.health, unit.promotions.totalXpProduced())
            return false
        }
        unit.action = UnitActionType.Exercises.value
        refreshPenalty(unit)
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s started exercises (hp=%d, totalXp=%d)",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, unit.health, unit.promotions.totalXpProduced())
        return true
    }

    /**
     * Statuses count down at the start of the unit's turn: setting this turn + [PENALTY_TURNS_AFTER] while exercising keeps
     * the penalty on for the turn the exercises end in and the next one.
     */
    private fun refreshPenalty(unit: MapUnit) {
        unit.setStatus(STATUS, PENALTY_TURNS_AFTER + 1)
    }

    /**
     * At the end of the unit's turn, before healing.
     * @return `true` if the unit was exercising this turn - it does not heal then
     */
    fun endTurn(unit: MapUnit): Boolean {
        if (!isExercising(unit)) return false
        val civ = unit.civ
        refreshPenalty(unit)
        if (unit.hasUnitMovedThisTurn() || unit.attacksThisTurn > 0) {
            Log.debug(OnlineLogTags.army, "Turn %d, %s: %s (id %d) moved or attacked this turn, no training",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id)
            return true
        }
        val healthBefore = unit.health
        val xpBefore = unit.promotions.totalXpProduced()
        val healthLoss = min(HEALTH_LOSS_PER_TURN, max(0, unit.health - MIN_HEALTH))
        if (healthLoss > 0) unit.takeDamage(healthLoss)
        val xpGain = min(XP_PER_TURN, max(0, MAX_TOTAL_XP - xpBefore))
        unit.promotions.XP += xpGain
        val totalXp = unit.promotions.totalXpProduced()
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s exercised: hp %d -> %d, totalXp %d -> %d",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, unit.getTile().position, healthBefore, unit.health, xpBefore, totalXp)
        if (totalXp >= MAX_TOTAL_XP) {
            unit.action = null
            civ.addNotification("Exercises finished: [${unit.shortDisplayName()}] ([$MAX_TOTAL_XP] XP)",
                MapUnitAction(unit), NotificationCategory.Units, unit.name)
            Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) finished exercises at %d XP",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, totalXp)
        }
        return true
    }

    /** At the start of the unit's turn: exercises on a tile that is no longer own territory stop */
    fun checkAtTurnStart(unit: MapUnit) {
        if (!isExercising(unit)) return
        if (unit.getTile().getOwner() == unit.civ) return
        unit.action = null
        unit.civ.addNotification("Exercises of [${unit.shortDisplayName()}] stopped: the tile is no longer ours",
            MapUnitAction(unit), NotificationCategory.Units, unit.name)
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s stopped exercises - the tile belongs to %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, unit.getTile().getOwner()?.civID)
    }
}
