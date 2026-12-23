package com.unciv.online

import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/** Keep the national unit's identity and abilities. Only the equipment tier is stored in the save. */
object Modernization {
    private val nations = setOf("Soviet Union", "Mechanites", "Undead")

    @Readonly
    fun keepsUnit(unit: MapUnit, target: BaseUnit, isSpecial: Boolean): Boolean =
        unit.baseUnit.uniqueTo == unit.civ.nation.name && unit.isMilitary() && target.uniqueTo == null &&
            (isSpecial || unit.baseUnit.upgradesTo == target.name) && unit.civ.nation.name in nations

    /** A private definition for this unit. Shared ruleset entries must never be modified.
     * Replay the line from its start so intermediate upgrades survive a save/load or weapon switch. */
    fun definition(original: BaseUnit, tier: String): BaseUnit {
        val rules = original.ruleset
        val base = rules.units.getValue(original.name)
        // Ruins can start a different line (Ghoul -> Spearman). Never re-offer that branch after upgrading.
        fun line(start: String?): List<BaseUnit>? {
            val steps = mutableListOf<BaseUnit>()
            var current = rules.units[start]
            while (current != null && current.uniqueTo == null && current !in steps) {
                steps.add(current)
                if (current.name == tier) return steps
                current = rules.units[current.upgradesTo]
            }
            return null
        }
        val path = line(base.upgradesTo) ?: base.uniqueObjects.asSequence()
            .filter { it.type == UniqueType.RuinsUpgrade }.mapNotNull { line(it.params[0]) }.firstOrNull()
        if (path == null) {
            Log.warn(OnlineLogTags.army, "Cannot restore equipment %s for %s, keeping original", tier, original.name)
            return original
        }
        var defence = base.strength
        var attack = base.rangedStrength
        for (stage in path) {
            defence = maxOf(defence + 1, stage.strength)
            if (attack > 0) attack = maxOf(attack + 1, stage.rangedStrength.takeIf { it > 0 } ?: stage.strength)
        }
        val step = path.last()
        return BaseUnit().apply {
            name = original.name
            uniqueTo = original.uniqueTo
            replaces = original.replaces
            unitType = original.unitType
            movement = original.movement
            range = original.range
            interceptRange = original.interceptRange
            attackSound = original.attackSound
            religiousStrength = original.religiousStrength
            promotions.addAll(original.promotions)
            uniques.addAll(original.uniques)
            replacementTextForUniques = original.replacementTextForUniques
            strength = defence
            rangedStrength = attack
            cost = step.cost
            requiredTech = step.requiredTech
            requiredResource = step.requiredResource
            obsoleteTech = step.obsoleteTech
            upgradesTo = step.upgradesTo
            setRuleset(rules)
        }
    }

    fun equip(unit: MapUnit, tier: String) {
        val before = unit.baseUnit
        val result = definition(before, tier)
        if (result === before) return
        unit.equipmentTier = tier
        unit.baseUnit = result
        unit.updateUniques()
        Log.info(OnlineLogTags.army, "Turn %d, %s: %s id=%d equipped with %s, strength %d -> %d, ranged %d -> %d",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, tier, before.strength, result.strength,
            before.rangedStrength, result.rangedStrength)
    }
}
