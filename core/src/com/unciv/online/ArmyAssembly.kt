package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionConfirmation
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.Ruleset
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.models.translations.tr
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, stage 4: a Great General (and the Mongol Khan) "assembles an army" ([UniqueType.AssemblesArmy]).
 *
 * Every unique names how many units and the first unit of an upgrade line (Warrior, Horseman, Catapult in Gods & Kings).
 * From each line the newest unit whose technologies the civ has researched is taken ([getBestOfLine]), replaced by the
 * civ's unique unit ([Civilization.getEquivalentUnit], e.g. Red Army Soldier and Super-Heavy Tank for the Soviet Union);
 * strategic resources are not needed. A line without a researched unit gives nothing. The general is consumed, the units
 * appear on the nearest free tiles and cannot move this turn; units that find no tile are lost (the owner is told).
 * Only in own territory, with movement left, after a confirmation.
 *
 * Decisions of the user 2026-11-29. Logged with the tag `UncivArmy`.
 */
object ArmyAssembly {

    /** One unique of the general: [count] units of the line starting with [lineStart]; [unit] is null if none is available */
    class ArmyGroup(val lineStart: String, val count: Int, val unit: BaseUnit?) {
        override fun toString() = "$count x ${unit?.name ?: "none"} (line $lineStart)"
    }

    /** The upgrade line starting with [lineStart]: the unit, what it upgrades to, and so on (the base units, no national ones) */
    @Readonly
    fun getUpgradeLine(ruleset: Ruleset, lineStart: String): List<BaseUnit> {
        val line = ArrayList<BaseUnit>()
        var current = ruleset.units[lineStart]
        while (current != null && line.none { it.name == current!!.name }) {
            line.add(current)
            current = current.upgradesTo?.let { ruleset.units[it] }
        }
        return line
    }

    /** The newest unit of the line [civ] has the technologies for, as the civ's own version of it */
    @Readonly
    fun getBestOfLine(civ: Civilization, lineStart: String): BaseUnit? =
        getUpgradeLine(civ.gameInfo.ruleset, lineStart)
            .map { civ.getEquivalentUnit(it) }
            .lastOrNull { civ.tech.isResearched(it) }

    @Readonly
    fun getGroups(unit: MapUnit): List<ArmyGroup> = unit.getMatchingUniques(UniqueType.AssemblesArmy)
        .map { ArmyGroup(it.params[1], it.params[0].toInt(), getBestOfLine(unit.civ, it.params[1])) }
        .toList()

    /** "3 Rifleman, 1 Cavalry, 1 Cannon" in the player's language */
    @Readonly
    fun describe(groups: List<ArmyGroup>): String = groups.filter { it.unit != null }
        .joinToString(", ") { "${it.count} ${it.unit!!.name.tr()}" }

    /** Why [unit] cannot assemble an army now, `null` if it can */
    @Readonly
    fun getCannotAssembleReason(unit: MapUnit): String? = when {
        !unit.hasUnique(UniqueType.AssemblesArmy) -> "This unit cannot assemble an army"
        unit.getTile().getOwner() != unit.civ -> "Only in your own territory"
        !unit.hasMovement() -> "No movement left"
        getGroups(unit).all { it.unit == null } -> "No units of these lines are available yet"
        else -> null
    }

    /** "Assemble an army: 3 Rifleman, 1 Cavalry, 1 Cannon" in own territory, with a confirmation; disabled with the reason otherwise */
    fun getAssembleArmyActions(unit: MapUnit, tile: Tile): Sequence<UnitAction> {
        if (!unit.hasUnique(UniqueType.AssemblesArmy)) return emptySequence()
        if (tile.getOwner() != unit.civ) return emptySequence()
        val reason = getCannotAssembleReason(unit)
        val summary = describe(getGroups(unit))
        val title = if (reason != null) "{${UnitActionType.AssembleArmy.value}} ({$reason})"
            else "{${UnitActionType.AssembleArmy.value}}: $summary"
        return sequenceOf(UnitAction(UnitActionType.AssembleArmy, title = title.tr(),
            confirmation = UnitActionConfirmation(
                "Assemble an army ([$summary])? The [${unit.name}] will be gone.", UnitActionType.AssembleArmy.value),
            action = { assemble(unit); Unit }.takeIf { reason == null }))
    }

    /**
     * Consumes [general] and places its army around its tile.
     * @return the new units; empty if the action was refused (nothing changed then)
     */
    fun assemble(general: MapUnit): List<MapUnit> {
        val civ = general.civ
        val reason = getCannotAssembleReason(general)
        val tile = general.getTile()
        if (reason != null) {
            Log.warn(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s cannot assemble an army - %s (groups %s)",
                civ.gameInfo.turns, civ.civID, general.name, general.id, tile.position, reason, getGroups(general))
            return emptyList()
        }
        val groups = getGroups(general)
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s (id %d) at %s assembles an army: %s",
            civ.gameInfo.turns, civ.civID, general.name, general.id, tile.position, groups)
        val generalName = general.name
        general.consume()

        val placed = ArrayList<MapUnit>()
        var lost = 0
        for (group in groups) {
            val baseUnit = group.unit ?: continue
            repeat(group.count) {
                val newUnit = civ.units.placeUnitNearTile(tile.position, baseUnit)
                if (newUnit == null) {
                    lost++
                    Log.warn(OnlineLogTags.army, "Turn %d, %s: no free tile near %s for %s of the army, the unit is lost",
                        civ.gameInfo.turns, civ.civID, tile.position, baseUnit.name)
                } else {
                    newUnit.currentMovement = 0f
                    placed.add(newUnit)
                    Log.info(OnlineLogTags.army, "Turn %d, %s: army unit %s (id %d) placed at %s",
                        civ.gameInfo.turns, civ.civID, newUnit.name, newUnit.id, newUnit.getTile().position)
                }
            }
        }

        val locations = LocationAction(placed.asSequence().map { it.getTile().position })
        civ.addNotification("[$generalName] has assembled an army of [${placed.size}] units",
            locations, NotificationCategory.Units, generalName)
        if (lost > 0)
            civ.addNotification("No room for [$lost] units of the army - they were lost",
                LocationAction(tile.position), NotificationCategory.Units, generalName)
        Log.info(OnlineLogTags.army, "Turn %d, %s: army of %s assembled, %d placed, %d lost, units now %d, supply %d",
            civ.gameInfo.turns, civ.civID, generalName, placed.size, lost, civ.units.getCivUnitsSize(), civ.stats.getUnitSupply())
        return placed
    }
}
