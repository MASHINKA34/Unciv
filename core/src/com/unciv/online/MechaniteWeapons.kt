package com.unciv.online

import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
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
 * Unciv Online, pack 3 (the Mechanites): weapons of the Undying and the Prefect.
 *
 * - **Switching weapons** ([UniqueType.SwitchesWeapons]): the unit is replaced by another variant of itself (Gauss and Tesla
 *   for the Undying; Scepter, Decay Blade and Particle Projector for the Prefect) with the same id, health, experience and
 *   promotions; only before it has moved or attacked this turn, and it cannot act any more this turn ([switch]).
 * - **Chain lightning** ([UniqueType.ChainLightning], the Undying with Tesla): after an attack on a unit, the given number of other
 *   enemy military non-air units next to the target take damage, the most damaged first; it never kills ([chainLightning]).
 *
 * Decisions of the user 2026-12-06. Logged with the tag `UncivMechanites`.
 */
object MechaniteWeapons {

    // region Switching weapons

    /** The variants [unit] can switch to (the civ's own version of each), in the order of its uniques */
    @Readonly
    fun getVariants(unit: MapUnit): List<BaseUnit> = unit.getMatchingUniques(UniqueType.SwitchesWeapons)
        .mapNotNull { unique -> unit.civ.gameInfo.ruleset.units[unique.params[0]]?.let { unit.civ.getEquivalentUnit(it) } }
        .filter { it.name != unit.name }
        .distinctBy { it.name }
        .toList()

    /** Why [unit] cannot switch weapons now, `null` if it can */
    @Readonly
    fun getCannotSwitchReason(unit: MapUnit): String? = when {
        !unit.hasUnique(UniqueType.SwitchesWeapons) -> "This unit cannot switch weapons"
        unit.attacksThisTurn > 0 -> "Already attacked this turn"
        unit.currentMovement < unit.getMaxMovement().toFloat() -> "Already moved this turn"
        unit.isEmbarked() -> "Not while embarked"
        unit.isTransported -> "Not while carried by another unit"
        else -> null
    }

    /** "Switch weapons: Undying (Tesla)" - one button per variant, disabled with the reason when it cannot switch now */
    fun getSwitchActions(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): Sequence<UnitAction> = sequence {
        if (!unit.hasUnique(UniqueType.SwitchesWeapons)) return@sequence
        val reason = getCannotSwitchReason(unit)
        for (variant in getVariants(unit)) {
            val title = if (reason == null) "{${UnitActionType.SwitchWeapon.value}}: {${variant.name}}"
                else "{${UnitActionType.SwitchWeapon.value}}: {${variant.name}} ({$reason})"
            yield(UnitAction(UnitActionType.SwitchWeapon, title = title.tr(), id = variant.name,
                action = { switch(unit, variant); Unit }.takeIf { reason == null }))
        }
    }

    /**
     * Replaces [unit] by [variant] on the same tile with the same id, health, experience, promotions and used abilities;
     * the new unit has no movement left this turn.
     * @return the new unit, `null` if the switch was refused or failed (then [unit] is back as it was)
     */
    fun switch(unit: MapUnit, variant: BaseUnit): MapUnit? {
        val civ = unit.civ
        val tile = unit.getTile()
        val reason = getCannotSwitchReason(unit)
            ?: if (getVariants(unit).none { it.name == variant.name }) "${unit.name} cannot switch to ${variant.name}" else null
        if (reason != null) {
            Log.warn(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) at %s cannot switch weapons to %s - %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, tile.position, variant.name, reason)
            return null
        }
        val oldName = unit.name
        val abilities = HashMap(unit.abilityToTimesUsed)
        unit.destroy(destroyTransportedUnit = false)
        val newUnit = civ.units.placeUnitNearTile(tile.position, variant, unit.id, copiedFrom = unit)
        if (newUnit == null) {
            val restored = civ.units.placeUnitNearTile(tile.position, unit.baseUnit, unit.id, copiedFrom = unit)
            restored?.abilityToTimesUsed = abilities
            Log.warn(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) at %s could not be placed as %s, restored: %s",
                civ.gameInfo.turns, civ.civID, oldName, unit.id, tile.position, variant.name, restored != null)
            return null
        }
        unit.equipmentTier?.let { Modernization.equip(newUnit, it) }
        newUnit.abilityToTimesUsed = abilities
        newUnit.currentMovement = 0f
        newUnit.updateUniques()
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: %s (id %d) at %s switched weapons to %s, %d HP, XP %d, promotions %s",
            civ.gameInfo.turns, civ.civID, oldName, newUnit.id, newUnit.getTile().position, newUnit.name, newUnit.health,
            newUnit.promotions.XP, newUnit.promotions.promotions)
        return newUnit
    }

    // endregion
    // region Chain lightning

    /** The units the chain lightning of [attackerUnit] hits around [attackedTile], most damaged first, at most [maxTargets] */
    @Readonly
    fun getLightningTargets(attackerUnit: MapUnit, defender: ICombatant, attackedTile: Tile, maxTargets: Int): List<MapUnit> =
        attackedTile.neighbors
            .flatMap { it.getUnits() }
            .filter { target ->
                target != (defender as? MapUnitCombatant)?.unit
                    && target.civ != attackerUnit.civ
                    && attackerUnit.civ.isAtWarWith(target.civ)
                    && target.isMilitary()
                    && !target.baseUnit.isAirUnit()
                    && target.health > 1
            }
            .sortedWith(compareBy<MapUnit> { it.health }.thenBy { it.id })
            .take(maxTargets)
            .toList()

    /**
     * Called by [com.unciv.logic.battle.Battle.attack] after every attack of a unit. If [attacker] has
     * [UniqueType.ChainLightning] and attacked a unit, the lightning hits the units next to [attackedTile].
     * @return how many units were hit
     */
    fun chainLightning(attacker: MapUnitCombatant, defender: ICombatant, attackedTile: Tile): Int {
        if (defender !is MapUnitCombatant) return 0
        val unique = attacker.unit.getMatchingUniques(UniqueType.ChainLightning).firstOrNull() ?: return 0
        val damage = unique.params[0].toInt()
        val maxTargets = unique.params[1].toInt()
        val civ = attacker.getCivInfo()
        val targets = getLightningTargets(attacker.unit, defender, attackedTile, maxTargets)
        if (targets.isEmpty()) {
            Log.info(OnlineLogTags.mechanites, "Turn %d, %s: chain lightning of %s (id %d) at %s - no enemy unit next to the target",
                civ.gameInfo.turns, civ.civID, attacker.unit.name, attacker.unit.id, attackedTile.position)
            return 0
        }
        val hitPerCiv = LinkedHashMap<com.unciv.logic.civilization.Civilization, ArrayList<MapUnit>>()
        for (target in targets) {
            val dealt = minOf(damage, target.health - 1)
            val before = target.health
            // stage 9: every member of a pack of the Undead is hit too, none below 1 HP
            Packs.takeAreaDamage(target, dealt, "chain lightning of ${attacker.unit.name}", civ, memberAmount = damage, memberMinHealth = 1)
            hitPerCiv.getOrPut(target.civ) { ArrayList() }.add(target)
            Log.info(OnlineLogTags.mechanites, "Turn %d, %s: chain lightning of %s (id %d) hit %s %s (id %d) at %s: %d -> %d HP",
                civ.gameInfo.turns, civ.civID, attacker.unit.name, attacker.unit.id, target.civ.civID, target.name, target.id,
                target.getTile().position, before, target.health)
        }
        for ((victimCiv, units) in hitPerCiv)
            victimCiv.addNotification("Chain lightning of [${attacker.unit.name}] ([${civ.civName}]) hit [${units.size}] of our units",
                LocationAction(units.asSequence().map { it.getTile().position }), NotificationCategory.War, attacker.unit.name)
        Log.info(OnlineLogTags.mechanites, "Turn %d, %s: chain lightning of %s (id %d) at %s hit %d units for up to %d damage",
            civ.gameInfo.turns, civ.civID, attacker.unit.name, attacker.unit.id, attackedTile.position, targets.size, damage)
        return targets.size
    }

    // endregion
}
