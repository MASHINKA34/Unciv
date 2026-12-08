package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.math.roundToInt

/**
 * Unciv Online (edits after stage 8, pack 5 - the Soviet units of Kirill): one place that blocks or reduces the healing of units.
 *
 * - **Scorched earth** on a tile ([UniqueType.LeavesScorchedEarth][com.unciv.models.ruleset.unique.UniqueType.LeavesScorchedEarth],
 *   the B-4): no unit heals there at the end of its turn - own and allied units too - for the given number of each civilization's turns.
 *   A civilization that plays after the firing one in the turn order (or the firing one itself) counts the turn of the shot as the first.
 * - Status [NO_HEALING] (the grenade of the Guards): the unit does not heal.
 * - Status [HALF_HEALING] (the high-explosive shell of the KV-2): the unit heals half as much.
 *
 * [healingFactor] is THE check: every per-turn healing calls [adjust] - normal healing (`UnitTurnManager.healUnit`), the Recovery
 * Protocol ([RecoveryProtocol]) and the repair by swarms ([Swarms.repair]). Instant heals (pillage, after a kill, promotions) are not
 * per-turn healing and are not blocked. A new per-turn healing must call [adjust] too.
 *
 * Statuses count down at the start of the unit's turn, so a status for N turns is set as N + 1 (it must still be on at the end of
 * the N-th turn). Every block, reduction and scorching is logged with the tag `UncivSoviet`.
 */
object HealingBlocks {
    /** Status (hidden promotion in UnitPromotions.json) of a unit that does not heal */
    const val NO_HEALING = "No healing"
    /** Status (hidden promotion in UnitPromotions.json) of a unit that heals half as much */
    const val HALF_HEALING = "Half healing"

    private val tag = OnlineLogTags.soviet

    //region Scorched earth

    /** Leaves scorched earth for [turns] turns of every civilization on [tile], fired by [firer] now */
    fun scorch(tile: Tile, firer: Civilization, turns: Int) {
        tile.scorchedTurn = firer.gameInfo.turns
        tile.scorchedBy = firer.civID
        tile.scorchedTurns = turns
    }

    /**
     * How many of [civ]'s turn ends (this one included, if it is [civ]'s turn now) scorched earth on [tile] still blocks healing;
     * 0 if there is none or it has burnt out.
     */
    @Readonly
    fun getScorchedTurnsLeft(tile: Tile, civ: Civilization): Int {
        if (tile.scorchedTurn < 0 || tile.scorchedTurns <= 0) return 0
        val gameInfo = civ.gameInfo
        val firer = tile.scorchedBy?.let { gameInfo.getCivilizationOrNull(it) }
        val civIndex = gameInfo.civilizations.indexOf(civ)
        val firerIndex = if (firer == null) -1 else gameInfo.civilizations.indexOf(firer)
        // Turn ends of this civ since the shot, counting the current round's one if this civ plays after the firer
        val playsAfterFirer = firer == null || civIndex >= firerIndex
        val firstRound = if (playsAfterFirer) tile.scorchedTurn else tile.scorchedTurn + 1
        val lastRound = firstRound + tile.scorchedTurns - 1
        val turns = gameInfo.turns
        // Before this civ's turn of the current round, its turn end of this round is still ahead
        return if (turns > lastRound) 0 else lastRound - maxOf(turns, firstRound) + 1
    }

    @Readonly
    fun isScorched(tile: Tile, civ: Civilization): Boolean = getScorchedTurnsLeft(tile, civ) > 0

    //endregion
    //region Statuses

    /** [unit] does not heal for its next [turns] turn ends */
    fun blockHealing(unit: MapUnit, turns: Int) = unit.setStatus(NO_HEALING, turns + 1)

    /** [unit] heals half as much for its next [turns] turn ends */
    fun halveHealing(unit: MapUnit, turns: Int) = unit.setStatus(HALF_HEALING, turns + 1)

    //endregion
    //region The check

    /** Healing of [unit] at the end of its turn on its tile: 0 (blocked), 0.5 (halved) or 1 */
    @Readonly
    fun healingFactor(unit: MapUnit): Float = when {
        unit.hasStatus(NO_HEALING) -> 0f
        isScorched(unit.getTile(), unit.civ) -> 0f
        unit.hasStatus(HALF_HEALING) -> 0.5f
        Blight.getHostileBlight(unit) != null -> 0.5f // stage 9: the Blight of the Undead
        else -> 1f
    }

    /** Why [unit] heals less now, `null` if it heals normally - for logs and the unit panel */
    @Readonly
    fun getReason(unit: MapUnit): String? = when {
        unit.hasStatus(NO_HEALING) -> "status $NO_HEALING (${unit.getStatus(NO_HEALING)!!.turnsLeft} turns left)"
        isScorched(unit.getTile(), unit.civ) -> "scorched earth at ${unit.getTile().position} by ${unit.getTile().scorchedBy} " +
            "(${getScorchedTurnsLeft(unit.getTile(), unit.civ)} turns left)"
        unit.hasStatus(HALF_HEALING) -> "status $HALF_HEALING (${unit.getStatus(HALF_HEALING)!!.turnsLeft} turns left)"
        Blight.getHostileBlight(unit) != null -> "Blight of ${Blight.getHostileBlight(unit)!!.civID} at ${unit.getTile().position}"
        else -> null
    }

    /**
     * The healing [unit] gets from [source] instead of [amount]: [amount] × [healingFactor], rounded.
     * Every path of per-turn healing calls it before `healBy`.
     */
    fun adjust(unit: MapUnit, amount: Int, source: String): Int {
        if (amount <= 0) return amount
        val factor = healingFactor(unit)
        if (factor >= 1f) return amount
        val adjusted = (amount * factor).roundToInt()
        Log.info(tag, "Turn %d, %s: healing of %s (id %d) at %s by %s reduced %d -> %d: %s (health %d)",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, source, amount, adjusted,
            getReason(unit), unit.health)
        return adjusted
    }

    //endregion
}
