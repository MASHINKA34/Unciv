package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionConfirmation
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.Unique
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.models.translations.tr
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, pack 3 (the Mechanites): squads of units.
 *
 * - **The squad conditional** ([UniqueType.ConditionalSquad], "when at least [2] other [{Military} {Land}] units of yours are within [1]
 *   tiles"): the Undying and the Prefect are stronger and may rise again on the spot only inside such a squad ([isInSquad]).
 * - **Summoning** ([UniqueType.SummonsSquad], the Eternal Commander): once per unit, the units of every such unique appear on the
 *   nearest free tiles around it ([summon]); only units whose technology is researched. The summoner stays, its movement is spent,
 *   the new units cannot move this turn. [placeSquad] is reusable for anything that brings a group of units onto the map (pack 4).
 *
 * Decisions of the user 2026-12-06. Logged with the tag `UncivMechanites`.
 */
object Squads {

    /** Key of the summon in [MapUnit.abilityToTimesUsed]: the summon happens once per unit (kept when it rises again) */
    const val SUMMON_ABILITY = "Summon a squad"

    // region Squad conditional

    /** Own units of [unit]'s civilization (not [unit] itself) matching [filter] on tiles within [distance] of [tile] */
    @Readonly
    fun countSquadMates(unit: MapUnit, tile: Tile, filter: String, distance: Int): Int =
        tile.getTilesInDistance(distance).sumOf { other ->
            other.getUnits().count { it != unit && it.civ == unit.civ && it.matchesFilter(filter) }
        }

    /** [UniqueType.ConditionalSquad] for [state]'s unit, at its own tile (not the attacked one) */
    @Readonly
    fun isInSquad(state: GameContext, conditional: Unique): Boolean {
        val unit = state.relevantUnit ?: return false
        if (!unit.hasTile()) return false
        return countSquadMates(unit, unit.getTile(), conditional.params[1], conditional.params[2].toInt()) >= conditional.params[0].toInt()
    }

    // endregion
    // region Summoning

    /** One unique of the summoner: [count] units of [unitName]; [unit] is the civ's version of it, `null` if not researched yet */
    class SquadGroup(val unitName: String, val count: Int, val unit: BaseUnit?) {
        override fun toString() = "$count x ${unit?.name ?: "$unitName (not available)"}"
    }

    /** The groups of [UniqueType.SummonsSquad] of [unit] */
    @Readonly
    fun getGroups(unit: MapUnit): List<SquadGroup> = unit.getMatchingUniques(UniqueType.SummonsSquad)
        .map { unique ->
            val baseUnit = unit.civ.gameInfo.ruleset.units[unique.params[1]]?.let { unit.civ.getEquivalentUnit(it) }
            SquadGroup(unique.params[1], unique.params[0].toInt(), baseUnit?.takeIf { unit.civ.tech.isResearched(it) })
        }
        .toList()

    /** "2 Mechanite Warrior, 1 Undying (Gauss)" in the player's language */
    @Readonly
    fun describe(groups: List<SquadGroup>): String = groups.filter { it.unit != null }
        .joinToString(", ") { "${it.count} ${it.unit!!.name.tr()}" }

    @Readonly
    fun hasSummoned(unit: MapUnit): Boolean = (unit.abilityToTimesUsed[SUMMON_ABILITY] ?: 0) > 0

    /** Why [unit] cannot summon its squad now, `null` if it can */
    @Readonly
    fun getCannotSummonReason(unit: MapUnit): String? = when {
        !unit.hasUnique(UniqueType.SummonsSquad) -> "This unit cannot summon a squad"
        hasSummoned(unit) -> "The squad has already been summoned"
        !unit.hasMovement() -> "No movement left"
        getGroups(unit).all { it.unit == null } -> "No units of the squad are available yet"
        else -> null
    }

    /** "Summon a squad: 2 Mechanite Warrior, ..." with a confirmation; disabled with the reason; hidden once summoned */
    fun getSummonSquadAction(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): UnitAction? {
        if (!unit.hasUnique(UniqueType.SummonsSquad)) return null
        if (hasSummoned(unit)) return null
        val reason = getCannotSummonReason(unit)
        val summary = describe(getGroups(unit))
        val title = if (reason != null) "{${UnitActionType.SummonSquad.value}} ({$reason})"
            else "{${UnitActionType.SummonSquad.value}}: $summary"
        return UnitAction(UnitActionType.SummonSquad, title = title.tr(),
            confirmation = UnitActionConfirmation(
                "Summon a squad ([$summary])? This can be done only once.", UnitActionType.SummonSquad.value),
            action = { summon(unit); Unit }.takeIf { reason == null })
    }

    /**
     * [summoner] summons its squad: the units appear around it, its movement is spent, the summon is used up.
     * @return the new units; empty if the action was refused (nothing changed then)
     */
    fun summon(summoner: MapUnit): List<MapUnit> {
        val civ = summoner.civ
        val position = summoner.getTile().position
        val reason = getCannotSummonReason(summoner)
        val groups = getGroups(summoner)
        if (reason != null) {
            Log.warn(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) at %s cannot summon a squad - %s (groups %s)",
                civ.gameInfo.turns, civ.civID, summoner.name, summoner.id, position, reason, groups)
            return emptyList()
        }
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) at %s summons a squad: %s",
            civ.gameInfo.turns, civ.civID, summoner.name, summoner.id, position, groups)
        summoner.abilityToTimesUsed[SUMMON_ABILITY] = (summoner.abilityToTimesUsed[SUMMON_ABILITY] ?: 0) + 1
        summoner.currentMovement = 0f
        val placed = placeSquad(civ, position, groups.mapNotNull { group -> group.unit?.let { it to group.count } }, "squad of ${summoner.name}")
        val lost = groups.sumOf { if (it.unit == null) 0 else it.count } - placed.size

        civ.addNotification("[${summoner.name}] has summoned a squad of [${placed.size}] units",
            LocationAction(placed.asSequence().map { it.getTile().position } + position), NotificationCategory.Units, summoner.name)
        if (lost > 0)
            civ.addNotification("No room for [$lost] units of the squad - they were lost",
                LocationAction(position), NotificationCategory.Units, summoner.name)
        return placed
    }

    /**
     * Places the [groups] (unit and how many) on the free tiles nearest to [position]; the new units cannot move this turn.
     * Units that find no tile are lost (logged). Reusable for anything that brings a group of units onto the map (pack 4).
     * @param what for the log
     * @return the placed units
     */
    fun placeSquad(civ: Civilization, position: HexCoord, groups: List<Pair<BaseUnit, Int>>, what: String): List<MapUnit> {
        val placed = ArrayList<MapUnit>()
        var lost = 0
        for ((baseUnit, count) in groups) {
            repeat(count) {
                val newUnit = civ.units.placeUnitNearTile(position, baseUnit)
                if (newUnit == null) {
                    lost++
                    Log.warn(OnlineLogTags.mechanites, "Turn %d, %s: no free tile near %s for %s of the %s, the unit is lost",
                        civ.gameInfo.turns, civ.civID, position, baseUnit.name, what)
                } else {
                    newUnit.currentMovement = 0f
                    placed.add(newUnit)
                    Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s unit %s (id %d) placed at %s",
                        civ.gameInfo.turns, civ.civID, what, newUnit.name, newUnit.id, newUnit.getTile().position)
                }
            }
        }
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s near %s - %d placed, %d lost, units now %d, supply %d",
            civ.gameInfo.turns, civ.civID, what, position, placed.size, lost, civ.units.getCivUnitsSize(), civ.stats.getUnitSupply())
        return placed
    }

    /**
     * AI (and autoplay): a summoner summons its squad as soon as its civilization is at war and something is available.
     * @return true if it summoned (its movement is spent then)
     */
    fun aiTrySummon(unit: MapUnit): Boolean {
        if (!unit.hasUnique(UniqueType.SummonsSquad) || hasSummoned(unit)) return false
        if (!unit.civ.isAtWar()) return false
        val reason = getCannotSummonReason(unit)
        if (reason != null) {
            Log.debug(OnlineLogTags.mechanites, "AI %s: %s (id %d) does not summon - %s", unit.civ.civID, unit.name, unit.id, reason)
            return false
        }
        Log.info(OnlineLogTags.mechanites, "AI %s: %s (id %d) summons its squad, the civilization is at war", unit.civ.civID, unit.name, unit.id)
        return summon(unit).isNotEmpty()
    }

    // endregion
}
