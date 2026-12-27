package com.unciv.online

import com.unciv.Constants
import com.unciv.logic.IsPartOfGameInfoSerialization
import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.BattleConstants
import com.unciv.logic.battle.BattleDamage
import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.ShellCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.MapUnitAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UnitPromotions
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.tile.ResourceSupplyList
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.translations.tr
import com.unciv.ui.components.fonts.Fonts
import com.unciv.utils.Log
import yairm210.purity.annotations.LocalState
import yairm210.purity.annotations.Readonly
import kotlin.math.roundToInt

/**
 * Unciv Online (stage 9): a member of a pack other than the one in front - what differs between identical units.
 * Everything else (tile, movement, orders, statuses) is shared by the whole pack and lives on the [MapUnit], see [Packs].
 */
class PackMember : IsPartOfGameInfoSerialization {
    var id: Int = Constants.NO_ID
    var health: Int = 100
    var instanceName: String? = null
    var attacksThisTurn: Int = 0
    var secondShot = 0
    var promotions = UnitPromotions()
    /** The last turn this member took part in a merge or a split */
    var packLockTurn: Int = -1

    @Readonly
    fun clone(unit: MapUnit): PackMember {
        @LocalState val copy = PackMember()
        copy.id = id
        copy.health = health
        copy.instanceName = instanceName
        copy.attacksThisTurn = attacksThisTurn
        copy.secondShot = secondShot
        copy.promotions = promotions.clone(unit)
        copy.packLockTurn = packLockTurn
        return copy
    }

    /** One line about the member for logs */
    @Readonly
    fun describe(): String = "id $id ${health}hp xp ${promotions.XP} promotions ${promotions.numberOfPromotions}"
}

/**
 * Unciv Online (stage 9): packs of the Undead ([UniqueType.FormsPacks]).
 *
 * A pack is one [MapUnit] on the map with up to N-1 [PackMember]s in [MapUnit.packMembers]; the unit itself is the member in front.
 * Bringing a member to the front swaps the data that differs ([swapWithFront]), so every upstream rule keeps working on the front.
 * - **Merge** ([merge]): with an own unit (or pack) of the same kind on an adjacent tile, free, the pack stays on the tile of the
 *   selected unit with the lesser movement left and the statuses of both;
 * - **Split** ([split]): one member goes to a free adjacent tile, free;
 *   a unit takes part in one merge or split per turn ([PackMember.packLockTurn], [MapUnit.packLockTurn]);
 * - **Battle** ([attack], called at the top of [Battle.attack]): a pack attacks with every member that still can, healthiest first,
 *   until the target is gone; it defends with its healthiest member, the next one takes over when it falls ([onFrontMemberDown]);
 *   area attacks (railway gun shells, zone strikes, volleys, mines, nukes, chain lightning, citadels, terrain) hit every member
 *   ([takeAreaDamage], [hitOtherMembers]);
 * - **Upkeep, supply, held resources, upgrade gold** count every member ([getSize], [getSupplyUsed], [subtractMemberResources]);
 *   strategic resources come from the reserve of pack 7 ([ResourceReserve]): each member paid when it was built, members hold
 *   nothing, and the upgrade of a whole pack takes from the reserve as much as the upgrade of one unit (decision of the user 2026-12-08);
 * - **Healing** - every member on its own ([healMembers]).
 * Units that come back after death (the Mechanites' revival and reanimation) do not form packs.
 * Logs: tag `UncivPack`.
 */
object Packs {
    private val tag = OnlineLogTags.pack

    // region Rules

    /** How many units a pack of [civ] may hold, 0 if its units cannot form packs */
    @Suppress("DEPRECATION")
    @Readonly
    fun getMaxSize(civ: Civilization): Int =
        civ.getMatchingUniques(UniqueType.FormsPacks).maxOfOrNull { it.params[0].toInt() } ?: 0

    /** Units in the pack of [unit], 1 for a lone unit */
    @Readonly fun getSize(unit: MapUnit): Int = 1 + unit.packMembers.size

    @Readonly fun isPack(unit: MapUnit): Boolean = unit.packMembers.isNotEmpty()

    /**
     * Whether [unit] may be in a pack: a military land unit of a civilization with [UniqueType.FormsPacks], without
     * [UniqueType.CannotJoinPacks] and without revival or reanimation (they work on lone units only).
     */
    @Readonly
    fun canFormPacks(unit: MapUnit): Boolean {
        if (unit.isCivilian() || !unit.baseUnit.isLandUnit) return false
        if (unit.hasUnique(UniqueType.CannotJoinPacks)) return false
        if (unit.hasUnique(UniqueType.RevivesAfterDeath) || unit.hasUnique(UniqueType.ReanimatesWhenKilled)) return false
        return getMaxSize(unit.civ) >= 2
    }

    /** Whether [unit] or one of its members took part in a merge or a split this turn */
    @Readonly
    fun isLocked(unit: MapUnit): Boolean {
        val turn = unit.civ.gameInfo.turns
        return unit.packLockTurn == turn || unit.packMembers.any { it.packLockTurn == turn }
    }

    /** Units [civ] counts against its unit supply: every member of a pack, nothing for [UniqueType.NoUnitSupply] units */
    @Readonly
    fun getSupplyUsed(civ: Civilization): Int = civ.units.getCivUnits()
        .sumOf { if (it.hasUnique(UniqueType.NoUnitSupply)) 0 else getSize(it) }

    /** Whether a member of the pack of [unit] (not the front) can still attack this turn - the front is checked by [MapUnit.canAttack] */
    @Readonly
    fun anyMemberCanAttack(unit: MapUnit): Boolean {
        if (unit.packMembers.isEmpty()) return false
        return unit.packMembers.any { it.attacksThisTurn < unit.maxAttacksPerTurn(it.secondShot) }
    }

    // endregion
    // region Front

    /** Exchanges the data that differs between [unit] (the front) and [member]: afterwards [member] is in front and the old front is in [member] */
    fun swapWithFront(unit: MapUnit, member: PackMember) {
        val id = unit.id; unit.id = member.id; member.id = id
        val health = unit.health; unit.health = member.health; member.health = health
        val name = unit.instanceName; unit.instanceName = member.instanceName; member.instanceName = name
        val attacks = unit.attacksThisTurn; unit.attacksThisTurn = member.attacksThisTurn; member.attacksThisTurn = attacks
        val shot = unit.secondShot
        unit.secondShot = member.secondShot
        member.secondShot = shot
        val lock = unit.packLockTurn; unit.packLockTurn = member.packLockTurn; member.packLockTurn = lock
        val promotions = unit.promotions; unit.promotions = member.promotions; member.promotions = promotions
        unit.promotions.setTransients(unit)
        member.promotions.setTransients(unit)
        unit.updateUniques()
    }

    /** Brings the member with id [memberId] to the front (UI: to promote it); `false` if there is no such member */
    fun bringToFront(unit: MapUnit, memberId: Int): Boolean {
        val member = unit.packMembers.firstOrNull { it.id == memberId } ?: return false
        swapWithFront(unit, member)
        Log.info(tag, "Turn %d, %s: pack of %s at %s - member id %d brought to the front (%d HP), id %d steps back",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.getTile().position, unit.id, unit.health, member.id)
        return true
    }

    /** Brings the healthiest member to the front if it is healthier than the front (a pack defends with it) */
    private fun bringHealthiestToFront(unit: MapUnit) {
        val healthiest = unit.packMembers.maxByOrNull { it.health } ?: return
        if (healthiest.health > unit.health) swapWithFront(unit, healthiest)
    }

    /** Runs [action] once for every member, each brought to the front for it, and puts the front back */
    fun forEachMemberInFront(unit: MapUnit, action: () -> Unit) {
        for (member in unit.packMembers.toList()) {
            if (member !in unit.packMembers) continue
            swapWithFront(unit, member)
            try {
                action()
            } finally {
                swapWithFront(unit, member)
            }
        }
    }

    /** Copies the members of [from] to [to] when a unit is replaced (upgrade): each gets the free promotions of the new unit */
    fun copyPackTo(from: MapUnit, to: MapUnit) {
        if (from.packMembers.isEmpty()) return
        val freePromotions = to.promotions.promotions.toList()
        to.packMembers = ArrayList(from.packMembers.map { it.clone(to) })
        for (member in to.packMembers)
            for (promotion in freePromotions) member.promotions.promotions.add(promotion)
        Log.info(tag, "Turn %d, %s: pack of %s (id %d) becomes %s (id %d) with %d members, free promotions %s",
            from.civ.gameInfo.turns, from.civ.civID, from.name, from.id, to.name, to.id, to.packMembers.size, freePromotions)
    }

    /** After loading: the promotions of every member need the unit */
    fun setTransients(unit: MapUnit) {
        for (member in unit.packMembers) member.promotions.setTransients(unit)
    }

    // endregion
    // region Merge

    /** Why [unit] cannot merge with [partner] now (a translatable text), `null` if it can */
    @Readonly
    fun getCannotMergeReason(unit: MapUnit, partner: MapUnit): String? = when {
        unit.isDestroyed || partner.isDestroyed -> "The unit is gone"
        unit == partner -> "The same unit"
        partner.civ != unit.civ -> "Not an own unit"
        partner.name != unit.name || partner.equipmentTier != unit.equipmentTier -> "Not the same kind of unit"
        !canFormPacks(unit) || !canFormPacks(partner) -> "Cannot form packs"
        unit.getTile().aerialDistanceTo(partner.getTile()) != 1 -> "Not on an adjacent tile"
        unit.isEmbarked() || partner.isEmbarked() || unit.isTransported || partner.isTransported -> "Embarked units cannot form packs"
        getSize(unit) + getSize(partner) > getMaxSize(unit.civ) -> "A pack holds at most [${getMaxSize(unit.civ)}] units"
        isLocked(unit) || isLocked(partner) -> "Already merged or split this turn"
        else -> null
    }

    /** "Merge into a pack" - one button for every own unit of the same kind on an adjacent tile */
    fun getMergeActions(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): Sequence<UnitAction> = sequence {
        if (!canFormPacks(unit)) return@sequence
        val partners = unit.getTile().neighbors
            .mapNotNull { it.militaryUnit }
            .filter { it.civ == unit.civ && it.name == unit.name && canFormPacks(it) }
            .sortedBy { it.id }
            .toList()
        for (partner in partners) {
            val reason = getCannotMergeReason(unit, partner)
            val total = getSize(unit) + getSize(partner)
            val title = if (reason == null) "{${UnitActionType.MergePack.value}}: {${partner.name}} ×$total"
                else "{${UnitActionType.MergePack.value}}: {${partner.name}} ×$total ({$reason})"
            yield(UnitAction(UnitActionType.MergePack, title = title.tr(), id = partner.id.toString(),
                action = { merge(unit, partner); Unit }.takeIf { reason == null }))
        }
    }

    /**
     * Merges [partner] (an own unit or pack of the same kind on an adjacent tile) into [unit]: the pack stays on the tile of [unit]
     * with the lesser movement left of the two and the statuses of both; nobody of them may merge or split again this turn.
     * @return `false` if the merge is not allowed (nothing changes then, the reason is logged)
     */
    fun merge(unit: MapUnit, partner: MapUnit): Boolean {
        val civ = unit.civ
        val reason = getCannotMergeReason(unit, partner)
        if (reason != null) {
            Log.warn(tag, "Turn %d, %s: cannot merge %s (id %d, pack of %d) at %s with %s (id %d, pack of %d) at %s - %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, getSize(unit), unit.getTile().position,
                partner.name, partner.id, getSize(partner), partner.getTile().position, reason)
            return false
        }
        val turn = civ.gameInfo.turns
        val partnerTile = partner.getTile()
        val movementBefore = unit.currentMovement
        @LocalState val joined = PackMember()
        joined.id = partner.id
        joined.health = partner.health
        joined.instanceName = partner.instanceName
        joined.attacksThisTurn = partner.attacksThisTurn
        joined.secondShot = partner.secondShot
        unit.poisonPerTurn = maxOf(unit.poisonPerTurn, partner.poisonPerTurn)
        joined.promotions = partner.promotions.clone(unit)
        unit.packMembers.add(joined)
        for (member in partner.packMembers) unit.packMembers.add(member.clone(unit))

        unit.currentMovement = minOf(unit.currentMovement, partner.currentMovement)
        for (status in partner.statusMap.values.toList()) unit.setStatus(status.name, status.turnsLeft)
        unit.packLockTurn = turn
        for (member in unit.packMembers) member.packLockTurn = turn

        partner.packMembers.clear()
        partner.destroy(destroyTransportedUnit = false)
        unit.updateUniques()
        civ.cache.updateCivResources()
        Log.info(tag, "Turn %d, %s: %s (id %d) at %s merged with id %d from %s - pack of %d now, movement %s -> %s, statuses %s, members: %s",
            turn, civ.civID, unit.name, unit.id, unit.getTile().position, joined.id, partnerTile.position, getSize(unit),
            movementBefore, unit.currentMovement, unit.statusMap.keys, unit.packMembers.joinToString("; ") { it.describe() })
        return true
    }

    // endregion
    // region Split

    /** The free adjacent tile a member would split off to: an own land tile first; `null` if there is none */
    fun getSplitTile(unit: MapUnit): Tile? = unit.getTile().neighbors
        .filter { it.isLand && !it.isImpassible() && it.militaryUnit == null && unit.movement.canMoveTo(it) }
        .sortedWith(compareByDescending<Tile> { it.getOwner() == unit.civ }.thenBy { it.position.x }.thenBy { it.position.y })
        .firstOrNull()

    /** "Split off" - one button for every unit of the pack, the front first */
    fun getSplitActions(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): Sequence<UnitAction> = sequence {
        if (!isPack(unit)) return@sequence
        val turn = unit.civ.gameInfo.turns
        val splitTile = getSplitTile(unit)
        val entries = listOf(Triple(unit.id, unit.health, unit.packLockTurn)) +
            unit.packMembers.map { Triple(it.id, it.health, it.packLockTurn) }
        for ((id, health, lockTurn) in entries) {
            val reason = when {
                splitTile == null -> "No free tile nearby"
                lockTurn == turn -> "Already merged or split this turn"
                else -> null
            }
            val title = if (reason == null) "{${UnitActionType.SplitPack.value}}: {${unit.name}} $health${Fonts.health}"
                else "{${UnitActionType.SplitPack.value}}: {${unit.name}} $health${Fonts.health} ({$reason})"
            yield(UnitAction(UnitActionType.SplitPack, title = title.tr(), id = id.toString(),
                action = { split(unit, id); Unit }.takeIf { reason == null }))
        }
    }

    /**
     * Splits the unit with id [memberId] (the front or a member) off the pack of [unit] onto [getSplitTile]: it keeps its health,
     * experience, promotions and attacks, gets the movement left and the statuses of the pack and may not merge or split again this turn.
     * @return the new unit, `null` if the split is not allowed (nothing changes then, the reason is logged)
     */
    fun split(unit: MapUnit, memberId: Int): MapUnit? {
        val civ = unit.civ
        val turn = civ.gameInfo.turns
        val splitTile = if (isPack(unit) && !unit.isDestroyed) getSplitTile(unit) else null
        val isKnown = unit.id == memberId || unit.packMembers.any { it.id == memberId }
        val lockTurn = if (unit.id == memberId) unit.packLockTurn else unit.packMembers.firstOrNull { it.id == memberId }?.packLockTurn
        val reason = when {
            unit.isDestroyed -> "the unit is gone"
            !isPack(unit) -> "not a pack"
            !isKnown -> "no member with id $memberId"
            lockTurn == turn -> "already merged or split this turn"
            splitTile == null -> "no free tile nearby"
            else -> null
        }
        if (reason != null) {
            Log.warn(tag, "Turn %d, %s: cannot split id %d off the pack of %s (id %d, %d units) at %s - %s",
                turn, civ.civID, memberId, unit.name, unit.id, getSize(unit), unit.getTile().position, reason)
            return null
        }
        splitTile!!
        // the one leaving must be a member: the front swaps places with the healthiest member first
        if (unit.id == memberId) swapWithFront(unit, unit.packMembers.maxByOrNull { it.health }!!)
        val member = unit.packMembers.first { it.id == memberId }

        val newUnit = civ.gameInfo.tileMap.placeUnitNearTile(splitTile.position, unit.baseUnit, civ, member.id)
        if (newUnit == null || newUnit.getTile() != splitTile) {
            Log.warn(tag, "Turn %d, %s: split of id %d off the pack of %s at %s failed - %s, it stays in the pack",
                turn, civ.civID, member.id, unit.name, unit.getTile().position,
                if (newUnit == null) "no tile for it" else "it landed at ${newUnit.getTile().position} instead of ${splitTile.position}")
            newUnit?.destroy(destroyTransportedUnit = false)
            return null
        }
        unit.packMembers.remove(member)
        unit.equipmentTier?.let { Modernization.equip(newUnit, it) }
        newUnit.health = member.health
        newUnit.instanceName = member.instanceName
        newUnit.attacksThisTurn = member.attacksThisTurn
        newUnit.secondShot = member.secondShot
        newUnit.poisonPerTurn = unit.poisonPerTurn
        newUnit.promotions = member.promotions.clone(newUnit)
        newUnit.currentMovement = unit.currentMovement
        newUnit.packLockTurn = turn
        newUnit.automated = unit.automated
        newUnit.turnsInPosition = -1
        for (status in unit.statusMap.values.toList()) newUnit.setStatus(status.name, status.turnsLeft)
        newUnit.updateUniques()
        newUnit.updateVisibleTiles()
        civ.cache.updateCivResources()
        Log.info(tag, "Turn %d, %s: id %d (%d HP) split off the pack of %s at %s to %s - %d left there (front id %d), movement %s, statuses %s",
            turn, civ.civID, newUnit.id, newUnit.health, unit.name, unit.getTile().position, splitTile.position,
            getSize(unit), unit.id, newUnit.currentMovement, newUnit.statusMap.keys)
        return newUnit
    }

    // endregion
    // region Battle

    /** Set right before [attack] calls [Battle.attack] itself, cleared at its top: that call is a single strike */
    private val strikeInProgress = ThreadLocal<Boolean>()
    /** Packs in a battle run by [attack]: their front falling waits until the strike is over ([onFrontMemberDown]) */
    private val inBattle = ThreadLocal<HashSet<MapUnit>>()

    private fun battleUnits(): HashSet<MapUnit> = inBattle.get() ?: HashSet<MapUnit>().also { inBattle.set(it) }

    /**
     * Called at the top of [Battle.attack]. Runs the battle when a pack attacks or is attacked: the attacking pack strikes with every
     * member that can still attack, healthiest first, until the target is gone; the defending pack puts its healthiest member in front
     * before each strike; an area attack hits every other member with the same damage.
     * @return the damage dealt, `null` when [Battle.attack] should go on as usual (no pack, or this is one strike of a pack battle)
     */
    fun attack(attacker: ICombatant, defender: ICombatant): Battle.DamageDealt? {
        if (strikeInProgress.get() == true) {
            strikeInProgress.set(false)
            return null
        }
        val attackerUnit = if (attacker is MapUnitCombatant && attacker !is ShellCombatant) attacker.unit else null
        val defenderUnit = (defender as? MapUnitCombatant)?.unit
        val attackerIsPack = attackerUnit != null && isPack(attackerUnit)
        val defenderIsPack = defenderUnit != null && isPack(defenderUnit)
        if (!attackerIsPack && !defenderIsPack) return null
        return if (attackerIsPack) attackWithPack(attacker as MapUnitCombatant, defender)
            else strike(attacker, defender)
    }

    /** The attacking pack: every member that can still attack strikes in turn, healthiest first, until the target is gone */
    private fun attackWithPack(attacker: MapUnitCombatant, firstDefender: ICombatant): Battle.DamageDealt {
        val unit = attacker.unit
        val civ = unit.civ
        val tile = unit.getTile()
        val targetTile = firstDefender.getTile()
        val movementBefore = unit.currentMovement
        val struck = HashSet<Int>()
        val log = ArrayList<String>()
        var total = Battle.DamageDealt.None
        var defender: ICombatant? = firstDefender
        Log.info(tag, "Turn %d, %s: pack of %s (%d units) at %s attacks %s %s at %s, movement %s",
            civ.gameInfo.turns, civ.civID, unit.name, getSize(unit), tile.position, firstDefender.getCivInfo().civID,
            firstDefender.getName(), targetTile.position, movementBefore)
        while (defender != null) {
            val nextId = pickNextStriker(unit, struck) ?: break
            if (nextId != unit.id) swapWithFront(unit, unit.packMembers.first { it.id == nextId })
            struck += unit.id
            unit.currentMovement = movementBefore
            val healthBefore = defender.getHealth()
            val strikerHealthBefore = unit.health
            total += strike(attacker, defender)
            log += "id $nextId ($strikerHealthBefore -> ${if (unit.id == nextId && !unit.isDestroyed) unit.health else 0} HP): " +
                "${defender.getName()} $healthBefore -> ${defender.getHealth()}"
            if (unit.isDestroyed || unit.getTile() != tile) break // gone, or moved into the tile it took
            defender = Battle.getMapCombatantOfTile(targetTile)
                ?.takeIf { !it.isDefeated() && it.getCivInfo() != civ }
        }
        val anyCanStillAttack = !unit.isDestroyed && (unit.attacksThisTurn < unit.maxAttacksPerTurn() || anyMemberCanAttack(unit))
        if (!unit.isDestroyed && unit.getTile() == tile && anyCanStillAttack) {
            // A Golem may have regained movement while the target tile is still occupied.
            val restored = unit.name == "Bone Golem" && unit.id in struck && unit.currentMovement == unit.getTurnMovement()
            val secondShot = unit.secondShot == 1 && unit.attacksThisTurn == 1 ||
                unit.packMembers.any { it.secondShot == 1 && it.attacksThisTurn == 1 }
            if (!restored) unit.currentMovement = (movementBefore - 1f).coerceAtLeast(if (secondShot) 1f else 0f)
        }
        Log.info(tag, "Turn %d, %s: pack of %s at %s struck %d times at %s: %s; pack now %s, movement %s",
            civ.gameInfo.turns, civ.civID, unit.name, tile.position, struck.size, targetTile.position, log.joinToString("; "),
            if (unit.isDestroyed) "destroyed" else "${getSize(unit)} units at ${unit.getTile().position}",
            if (unit.isDestroyed) "-" else unit.currentMovement.toString())
        return total
    }

    /** The id of the healthiest unit of the pack that has not struck in this battle and can still attack, the front first on a tie */
    private fun pickNextStriker(unit: MapUnit, struck: Set<Int>): Int? {
        var bestId: Int? = null
        var bestHealth = -1
        if (unit.id !in struck && unit.attacksThisTurn < unit.maxAttacksPerTurn() && unit.health > 0) {
            bestId = unit.id
            bestHealth = unit.health
        }
        for (member in unit.packMembers)
            if (member.id !in struck && member.attacksThisTurn < unit.maxAttacksPerTurn(member.secondShot) && member.health > bestHealth) {
                bestId = member.id
                bestHealth = member.health
            }
        return bestId
    }

    /** One strike of a pack battle: the defending pack puts its healthiest member in front, an area attack hits the others first */
    private fun strike(attacker: ICombatant, defender: ICombatant): Battle.DamageDealt {
        val attackerUnit = (attacker as? MapUnitCombatant)?.unit
        val defenderUnit = (defender as? MapUnitCombatant)?.unit
        if (defenderUnit != null && isPack(defenderUnit)) {
            bringHealthiestToFront(defenderUnit)
            if (isAreaAttack(attacker)) hitOtherMembers(attacker, defender, defenderUnit)
        }
        // while the strike runs, a fallen front stays (at 0 HP) so that the battle sees the defeat; a strike started inside
        // this one (a zone strike) leaves the units of this one to it
        val units = battleUnits()
        val added = listOfNotNull(attackerUnit, defenderUnit).filter { units.add(it) }
        strikeInProgress.set(true)
        try {
            return Battle.attack(attacker, defender)
        } finally {
            strikeInProgress.set(false)
            units.removeAll(added.toSet())
            for (unit in added) resolveFallenFront(unit, "battle", if (unit == attackerUnit) defender else attacker)
            if (units.isEmpty()) Necromancy.afterBattle()
        }
    }

    /** Railway gun shells and zone strikes ([UniqueType.StrikesWholeZone]) hit every member of a pack */
    @Readonly
    private fun isAreaAttack(attacker: ICombatant): Boolean =
        attacker is ShellCombatant || (attacker is MapUnitCombatant && attacker.unit.hasUnique(UniqueType.StrikesWholeZone))

    /** An area attack on a pack: every member but the front takes the damage the front is about to take */
    private fun hitOtherMembers(attacker: ICombatant, defender: ICombatant, unit: MapUnit) {
        val damage = BattleDamage.calculateDamageToDefender(attacker, defender)
        damageMembers(unit, damage, 0, "area attack of ${attacker.getCivInfo().civID} ${attacker.getName()}", attacker.getCivInfo())
    }

    /**
     * Area damage to [unit] that is not a battle with it: every member takes [memberAmount] (not below [memberMinHealth]),
     * then the front takes [amount] through [MapUnit.takeDamage]. A lone unit just takes [amount].
     * @param source what dealt the damage, for the log and notifications
     * @param attackerCiv who dealt it, `null` for terrain and the like
     */
    fun takeAreaDamage(unit: MapUnit, amount: Int, source: String, attackerCiv: Civilization? = null,
                       memberAmount: Int = amount, memberMinHealth: Int = 0) {
        if (isPack(unit)) damageMembers(unit, memberAmount, memberMinHealth, source, attackerCiv)
        unit.takeDamage(amount)
    }

    private fun damageMembers(unit: MapUnit, amount: Int, minHealth: Int, source: String, attackerCiv: Civilization?) {
        if (amount <= 0) return
        val details = ArrayList<String>()
        for (member in unit.packMembers.toList()) {
            val dealt = minOf(amount, member.health - minHealth).coerceAtLeast(0)
            val before = member.health
            member.health -= dealt
            details += "id ${member.id} $before -> ${member.health}"
            if (member.health <= 0) removeFallenMember(unit, member, source, attackerCiv, null)
        }
        Log.info(tag, "Turn %d, %s: %s hit the other members of the pack of %s at %s for %d: %s; %d units left",
            unit.civ.gameInfo.turns, unit.civ.civID, source, unit.name, unit.getTile().position, amount,
            details.joinToString(", "), getSize(unit))
    }

    /**
     * Called by [MapUnit.takeDamage] when the front of [unit] falls. In a battle run by [attack] it waits until the strike is over
     * (the battle must see the defeat), otherwise the healthiest member takes the front at once.
     * @return `true` if the pack lives on (the unit must not be destroyed), `false` for a lone unit
     */
    fun onFrontMemberDown(unit: MapUnit): Boolean {
        if (unit.packMembers.none { it.health > 0 }) return false
        if (unit in battleUnits()) {
            Log.debug(tag, "Turn %d, %s: front id %d of the pack of %s fell in battle - replaced after the strike",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.id, unit.name)
            return true
        }
        promoteNextMember(unit, "damage", null, Revival.getCombatKiller(unit))
        return true
    }

    /** After a strike: a fallen front is replaced by the healthiest member, or the unit dies with its last member */
    private fun resolveFallenFront(unit: MapUnit, cause: String, killer: ICombatant?) {
        if (unit.isDestroyed || unit.health > 0) return
        if (unit in battleUnits()) return // still in a battle of an outer [attack]
        if (unit.packMembers.none { it.health > 0 }) {
            Log.info(tag, "Turn %d, %s: the last unit of the pack of %s (id %d) at %s fell - the pack is destroyed",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position)
            unit.destroy()
            Revival.onUnitKilled(unit, killer)
            return
        }
        promoteNextMember(unit, cause, killer?.getCivInfo(), killer)
    }

    /** The front of [unit] fell: the healthiest member takes its place, the fallen one leaves the pack */
    private fun promoteNextMember(unit: MapUnit, cause: String, attackerCiv: Civilization?, killer: ICombatant?) {
        val next = unit.packMembers.maxByOrNull { it.health } ?: return
        swapWithFront(unit, next)
        removeFallenMember(unit, next, cause, attackerCiv, killer)
    }

    /** A member of the pack of [unit] fell: it leaves the pack, the owner (and the attacker, if known) are told */
    private fun removeFallenMember(unit: MapUnit, member: PackMember, cause: String, attackerCiv: Civilization?, killer: ICombatant?) {
        unit.packMembers.remove(member)
        DeathScience.award(unit, member.id, cause)
        Necromancy.onPackMemberDied(unit, member.id, killer, cause) // a grave for the necromancers, or it rises for a Reaper
        unit.civ.cache.updateCivResources()
        val left = getSize(unit)
        Log.info(tag, "Turn %d, %s: member id %d of the pack of %s at %s fell (%s) - %d left, front id %d (%d HP)",
            unit.civ.gameInfo.turns, unit.civ.civID, member.id, unit.name, unit.getTile().position, cause, left, unit.id, unit.health)
        unit.civ.addNotification("Our pack of [${unit.name}] lost a unit, [$left] left",
            MapUnitAction(unit), NotificationCategory.War, unit.name, NotificationIcon.Death)
        if (attackerCiv != null && attackerCiv != unit.civ)
            attackerCiv.addNotification("An enemy pack of [${unit.name}] lost a unit, [$left] left",
                MapUnitAction(unit), NotificationCategory.War, unit.name, NotificationIcon.Death)
    }

    // endregion
    // region Battle preview

    /**
     * What a battle with a pack would do ([getBattlePreview]): each side as a whole and the strikes of the attacking pack,
     * from the best and the worst roll for the attacker.
     */
    class BattlePreview(val attacker: SidePreview, val defender: SidePreview, val minStrikes: Int, val maxStrikes: Int)

    /** One side of a [BattlePreview]: [health] of all its units now (at most [maxHealth]), what is left after the battle; units now and left */
    class SidePreview(val isPack: Boolean, val health: Int, val maxHealth: Int, val minRemaining: Int, val maxRemaining: Int,
                      val units: Int, val minUnitsLeft: Int, val maxUnitsLeft: Int)

    /**
     * The battle preview when a pack attacks or is attacked (before 2026-12-08 the preview showed one strike of the front only):
     * the battle of [attack] is played out on copies of the units, once with the most damage to the defender and the least to the
     * attacker and once the other way round. The attacking pack strikes with every member that can attack, healthiest first, until
     * the target is gone; a defending pack defends with its healthiest member, the next one takes over when it falls; an area attack
     * hits every member; a city stops at 1 HP. Like the preview of one unit, both sides take the whole damage of every strike.
     * @return `null` when neither side is a pack (the usual preview), or the target is a civilian
     */
    @Readonly @Suppress("purity") // plays the battle on copies of the units (makeProbe) and its own maps: nothing on the map changes
    fun getBattlePreview(attacker: ICombatant, defender: ICombatant, tileToAttackFrom: Tile): BattlePreview? {
        val attackerUnit = if (attacker is MapUnitCombatant && attacker !is ShellCombatant) attacker.unit else null
        val defenderUnit = (defender as? MapUnitCombatant)?.unit
        val attackerIsPack = attackerUnit != null && isPack(attackerUnit)
        val defenderIsPack = defenderUnit != null && isPack(defenderUnit)
        if (!attackerIsPack && !defenderIsPack) return null
        if (defenderUnit != null && defenderUnit.isCivilian()) return null
        val best = simulate(attacker, attackerUnit, defender, defenderUnit, tileToAttackFrom, 1f, 0f)
        val worst = simulate(attacker, attackerUnit, defender, defenderUnit, tileToAttackFrom, 0f, 1f)
        val preview = BattlePreview(
            sidePreview(attacker, attackerUnit, best.attackerHealth, worst.attackerHealth, best.attackerUnits, worst.attackerUnits),
            sidePreview(defender, defenderUnit, best.defenderHealth, worst.defenderHealth, best.defenderUnits, worst.defenderUnits),
            minOf(best.strikes, worst.strikes), maxOf(best.strikes, worst.strikes))
        val civ = attacker.getCivInfo()
        Log.debug(tag, "Turn %d: battle preview %s %s (%d units, %d HP) -> %s %s (%d units, %d HP) from %s: strikes %d-%d, " +
                "attacker left %d-%d HP in %d-%d units, defender left %d-%d HP in %d-%d units",
            civ.gameInfo.turns, civ.civID, attacker.getName(), preview.attacker.units, preview.attacker.health,
            defender.getCivInfo().civID, defender.getName(), preview.defender.units, preview.defender.health, tileToAttackFrom.position,
            preview.minStrikes, preview.maxStrikes, preview.attacker.minRemaining, preview.attacker.maxRemaining,
            preview.attacker.minUnitsLeft, preview.attacker.maxUnitsLeft, preview.defender.minRemaining, preview.defender.maxRemaining,
            preview.defender.minUnitsLeft, preview.defender.maxUnitsLeft)
        return preview
    }

    private fun sidePreview(combatant: ICombatant, unit: MapUnit?, healthA: Int, healthB: Int, unitsA: Int, unitsB: Int): SidePreview {
        val size = if (unit == null) 1 else getSize(unit)
        val health = if (unit == null) combatant.getHealth() else unit.health + unit.packMembers.sumOf { it.health }
        return SidePreview(unit != null && isPack(unit), health, combatant.getMaxHealth() * size,
            minOf(healthA, healthB), maxOf(healthA, healthB), size, minOf(unitsA, unitsB), maxOf(unitsA, unitsB))
    }

    /** One side of a simulated battle: health of every unit by id (the front first); copies of the units of a pack for the damage */
    private class SimSide(val combatant: ICombatant, val unit: MapUnit?) {
        val isPack = unit != null && isPack(unit)
        /** id -> health; a city has one entry */
        val health = LinkedHashMap<Int, Int>()
        private val probes = HashMap<Int, MapUnitCombatant>()

        init {
            if (unit == null) health[0] = combatant.getHealth()
            else {
                health[unit.id] = unit.health
                for (member in unit.packMembers) health[member.id] = member.health
            }
        }

        fun firstId(): Int = health.keys.first()

        /** The combatant that strikes or is struck as the unit [id] with its health so far: a copy for a pack, the unit itself otherwise */
        fun combatantFor(id: Int): ICombatant {
            if (!isPack) return combatant
            val probe = probes.getOrPut(id) { MapUnitCombatant(makeProbe(unit!!, id)) }
            probe.unit.health = health[id]!!
            return probe
        }
    }

    private class SimResult(val attackerHealth: Int, val attackerUnits: Int, val defenderHealth: Int, val defenderUnits: Int, val strikes: Int)

    /** Plays out the battle of [attack] on the healths of [SimSide]; the randomness is that of [BattleDamage.calculateDamageToDefender] */
    private fun simulate(attacker: ICombatant, attackerUnit: MapUnit?, defender: ICombatant, defenderUnit: MapUnit?,
                         tileToAttackFrom: Tile, defenderRandomness: Float, attackerRandomness: Float): SimResult {
        val att = SimSide(attacker, attackerUnit)
        val def = SimSide(defender, defenderUnit)
        var defenderFront = def.firstId()
        var strikes = 0
        for (strikerId in getStrikeOrder(att, attackerUnit)) {
            if (def.isPack) { // the healthiest member defends
                val healthiest = def.health.entries.filter { it.key != defenderFront }.maxByOrNull { it.value }
                if (healthiest != null && healthiest.value > def.health[defenderFront]!!) defenderFront = healthiest.key
            }
            val striker = att.combatantFor(strikerId)
            val target = def.combatantFor(defenderFront)
            val toDefender = BattleDamage.calculateDamageToDefender(striker, target, tileToAttackFrom, defenderRandomness)
            var toAttacker = BattleDamage.calculateDamageToAttacker(striker, target, tileToAttackFrom, attackerRandomness)
            if (!def.isPack && defenderUnit != null)
                toAttacker = rescaleForHealth(toAttacker, defenderUnit, def.health[defenderFront]!!)
            strikes++

            if (def.isPack && isAreaAttack(striker))
                for (id in def.health.keys.toList()) {
                    if (id == defenderFront) continue
                    val left = def.health[id]!! - toDefender
                    if (left <= 0) def.health.remove(id) else def.health[id] = left
                }
            val targetLeft = def.health[defenderFront]!! - toDefender
            val strikerLeft = att.health[strikerId]!! - toAttacker
            if (strikerLeft <= 0) att.health.remove(strikerId) else att.health[strikerId] = strikerLeft

            if (defender.isCity()) {
                def.health[defenderFront] = maxOf(1, targetLeft)
                if (targetLeft <= 1) break // defeated: taken by a melee attacker, nothing more to strike for a ranged one
            } else if (targetLeft <= 0) {
                def.health.remove(defenderFront)
                if (def.health.isEmpty()) break // the last unit fell
                defenderFront = def.health.entries.maxBy { it.value }.key
            } else def.health[defenderFront] = targetLeft
            if (att.health.isEmpty()) break
        }
        return SimResult(att.health.values.sum(), att.health.size, def.health.values.sum(), def.health.size, strikes)
    }

    /**
     * The order the units of the attacking side strike in ([pickNextStriker]): every unit of a pack that can still attack,
     * healthiest first, the front first on a tie; when none can (the preview of a pack that already attacked), every unit.
     */
    private fun getStrikeOrder(side: SimSide, unit: MapUnit?): List<Int> {
        if (unit == null || !side.isPack) return listOf(side.firstId())
        val remaining = HashMap<Int, Int>()
        remaining[unit.id] = unit.maxAttacksPerTurn() - unit.attacksThisTurn
        for (member in unit.packMembers)
            remaining[member.id] = unit.maxAttacksPerTurn(member.secondShot) - member.attacksThisTurn
        val alive = side.health.entries.filter { it.value > 0 }
        val ready = alive.filter { remaining[it.key]!! > 0 }.ifEmpty { alive }
        return ready.sortedByDescending { it.value }.map { it.key } // a stable sort: the front stays first on a tie
    }

    /** What a lone unit at [health] deals back instead of at its health on the map: each 3 HP lost is 1% less, as in [BattleDamage] */
    private fun rescaleForHealth(damage: Int, unit: MapUnit, health: Int): Int {
        if (health == unit.health || unit.hasUnique(UniqueType.NoDamagePenaltyWoundedUnits, checkCivInfoUniques = true)) return damage
        fun ratio(hp: Int) = 1 - (100 - hp) / BattleConstants.DAMAGE_REDUCTION_WOUNDED_UNIT_RATIO_PERCENTAGE
        return (damage * ratio(health) / ratio(unit.health)).roundToInt()
    }

    /** A copy of [unit] with the unit [id] of its pack in front, on the same tile: the unit on the map is not touched */
    private fun makeProbe(unit: MapUnit, id: Int): MapUnit {
        val probe = unit.clone()
        probe.currentTile = unit.getTile()
        probe.promotions.setTransients(probe)
        setTransients(probe)
        for (status in probe.statusMap.values) status.setTransients(probe)
        val member = probe.packMembers.firstOrNull { it.id == id }
        if (member != null) swapWithFront(probe, member) else probe.updateUniques()
        return probe
    }

    // endregion
    // region Turns

    /** Start of turn: every member may attack again */
    fun startTurn(unit: MapUnit) {
        for (member in unit.packMembers) {
            member.attacksThisTurn = 0
            member.secondShot = 0
        }
    }

    /**
     * End of turn: every member heals on its own, like the front - [heal] is the usual healing of the front, called with the member
     * in front when it may heal (did not attack; the pack did not move, or it heals even after an action).
     */
    fun healMembers(unit: MapUnit, heal: () -> Int) {
        if (!isPack(unit)) return
        val healed = ArrayList<String>()
        forEachMemberInFront(unit) {
            if ((!unit.hasUnitMovedThisTurn() && unit.attacksThisTurn == 0) || unit.hasUnique(UniqueType.HealsEvenAfterAction)) {
                val before = unit.health
                val amount = heal()
                if (amount > 0) healed += "id ${unit.id} $before -> ${unit.health}"
            }
        }
        if (healed.isNotEmpty())
            Log.info(tag, "Turn %d, %s: members of the pack of %s at %s healed: %s",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.getTile().position, healed.joinToString(", "))
    }

    /** Subtracts the resources every member (beyond the front, counted as a unit) still holds, in the "Units" entry: like any unit,
     *  only what does not come from the reserve of pack 7 ([ResourceReserve.getHeldRequirements]) - strategic resources are not held */
    fun subtractMemberResources(civ: Civilization, resources: ResourceSupplyList) {
        for (unit in civ.units.getCivUnits()) {
            if (unit.packMembers.isEmpty()) continue
            val requirements = ResourceReserve.getHeldRequirements(unit)
            if (requirements.isEmpty()) continue
            resources.subtractResourceRequirements(requirements.times(unit.packMembers.size), civ.gameInfo.ruleset, "Units")
        }
    }

    // endregion
    // region UI

    /** A unit of a pack for the unit panel */
    class MemberInfo(val id: Int, val isFront: Boolean, val health: Int, val xp: Int, val promotionCount: Int)

    /** Every unit of the pack of [unit], the front first; empty for a lone unit */
    @Readonly
    fun getMemberInfos(unit: MapUnit): List<MemberInfo> {
        if (unit.packMembers.isEmpty()) return emptyList()
        return listOf(MemberInfo(unit.id, true, unit.health, unit.promotions.XP, unit.promotions.numberOfPromotions)) +
            unit.packMembers.map { MemberInfo(it.id, false, it.health, it.promotions.XP, it.promotions.numberOfPromotions) }
    }

    // endregion
    // region AI

    /** AI: merges [unit] with an own unit of the same kind on an adjacent tile when they fit into one pack; `true` if it did */
    fun aiTryMerge(unit: MapUnit): Boolean {
        if (!canFormPacks(unit) || unit.isDestroyed) return false
        val partner = unit.getTile().neighbors
            .mapNotNull { it.militaryUnit }
            .filter { it.civ == unit.civ && it.name == unit.name && getCannotMergeReason(unit, it) == null }
            .sortedWith(compareByDescending<MapUnit> { getSize(it) }.thenBy { it.id })
            .firstOrNull() ?: return false
        Log.info(tag, "Turn %d, %s: AI merges %s (id %d) at %s with id %d at %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, partner.id, partner.getTile().position)
        return merge(unit, partner)
    }

    // endregion
}
