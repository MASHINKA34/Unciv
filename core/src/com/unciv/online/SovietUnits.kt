package com.unciv.online

import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.CombatAction
import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.ShellCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.civilization.diplomacy.DiplomacyFlags
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.Counter
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online (edits after stage 8, pack 5 - the Soviet units of Kirill; decisions of the user 2026-12-06):
 *
 * - **B-4** (instead of Artillery): [UniqueType.StrikesWholeZone] - every attack also strikes every other enemy unit in the 4-tile zone
 *   ([AreaStrikes.getZone]) with the same Strength; [UniqueType.LeavesScorchedEarth] ([HealingBlocks]); [UniqueType.NeedsCrewToAttack];
 *   [UniqueType.MinimumAttackRange]; [UniqueType.IgnoresTargetDefenseBonuses]; [UniqueType.DamageTakenPercent] ("fragile").
 * - **S-60** (instead of the Anti-Aircraft Gun): [UniqueType.InterceptsParadropsFarther] (see [getParadropInterceptChance], used by
 *   [Paradrops]); the escort of tanks - [UniqueType.StrengthAuraForOwnUnits].
 * - **ZiS-3** (instead of the Anti-Tank Gun): [UniqueType.IgnoresTargetSupportBonuses], the position ([isInPosition],
 *   `<when it has held its position for a whole turn>`), [UniqueType.CannotAttackAfterMoving].
 * - **Guards** (extra unit): `<vs units below [50] HP>` (finishing), [UniqueType.KillsCannotBeRevived] ([preventsRevival]),
 *   [UniqueType.ThrowsGrenade], [UniqueType.DamageForFallenComrades].
 * - **KV-2** (instead of the Landship): [UniqueType.HighExplosiveSplash].
 * - **Political officer** (extra civilian): [UniqueType.OfficerSupport] ("For the Motherland!"),
 *   [UniqueType.PreventsWithdrawals] ("Not one step back"), [UniqueType.NegatesUnhappinessPenalty], [UniqueType.DiesWhenTileAttacked].
 *
 * Hooks: `Battle.attack` ([afterStrike], [preventsWithdrawal]), `BattleDamage` ([getAuraModifiers], [getExtraDamagePercent],
 * [getDamageTakenFactor], [reduceDefenceBonus], [ignoresSupport]), `MapUnit.canAttack` ([getCannotAttackReason]), `TargetHelper`
 * ([isTooClose], [attacksOnlyFromItsTile]), `UnitTurnManager` ([startTurn], [endTurn]), `UnitMovement.moveToTile` ([onMoved]).
 * Everything is logged with the tag `UncivSoviet`.
 */
object SovietUnits {
    private val tag = OnlineLogTags.soviet
    /** How far to look for units whose auras may reach a unit - the largest aura radius in use is 2 */
    const val AURA_SEARCH_RADIUS = 3
    /** The modifier against the Strength penalty of unhappiness ([UniqueType.NegatesUnhappinessPenalty]), translatable */
    const val MORALE_MODIFIER = "Morale"

    //region Attack restrictions: crew, moving, minimum range

    /** Own units on adjacent tiles that crew [unit] for [UniqueType.NeedsCrewToAttack] with [filter] */
    @Readonly
    fun getCrewCount(unit: MapUnit, filter: String): Int = unit.getTile().neighbors
        .mapNotNull { it.militaryUnit }
        .count { it.civ == unit.civ && it != unit && it.matchesFilter(filter) }

    /** (needed, filter) of the crew [unit] needs to attack, `null` if it needs none */
    @Readonly
    fun getCrewNeeded(unit: MapUnit): Pair<Int, String>? = unit.getMatchingUniques(UniqueType.NeedsCrewToAttack)
        .firstOrNull()?.let { it.params[0].toInt() to it.params[1] }

    /**
     * Why [unit] cannot attack now because of the uniques of pack 5, `null` if they allow it (other rules are checked by
     * `MapUnit.canAttack`): it moved this turn ([UniqueType.CannotAttackAfterMoving]) or lacks its crew ([UniqueType.NeedsCrewToAttack]).
     * The text is translatable.
     */
    @Readonly
    fun getCannotAttackReason(unit: MapUnit): String? {
        if (unit.turnsInPosition < 0 && unit.hasUnique(UniqueType.CannotAttackAfterMoving)) return "Cannot attack after moving this turn"
        val (needed, filter) = getCrewNeeded(unit) ?: return null
        val crew = getCrewCount(unit, filter)
        if (crew < needed) return "Needs a crew: [$crew]/[$needed] own [$filter] units on adjacent tiles"
        return null
    }

    /** The minimum distance of [unit]'s targets ([UniqueType.MinimumAttackRange]), 0 if any */
    @Readonly
    fun getMinimumRange(unit: MapUnit): Int = unit.getMatchingUniques(UniqueType.MinimumAttackRange)
        .maxOfOrNull { it.params[0].toInt() } ?: 0

    /** `true` if [target] is too close for [unit] attacking from [from] ([UniqueType.MinimumAttackRange]) */
    @Readonly
    fun isTooClose(unit: MapUnit, from: Tile, target: Tile): Boolean {
        val minimum = getMinimumRange(unit)
        return minimum > 0 && from.aerialDistanceTo(target) < minimum
    }

    /** `true` for units that may attack only from the tile they stand on, without moving first ([UniqueType.CannotAttackAfterMoving]) */
    @Readonly
    fun attacksOnlyFromItsTile(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.CannotAttackAfterMoving)

    //endregion
    //region Position (ZiS-3)

    /** `true` if [unit] has not moved through its whole previous turn and this turn so far */
    @Readonly
    fun isInPosition(unit: MapUnit): Boolean = unit.turnsInPosition >= 1

    /** `UnitMovement.moveToTile`: [unit] moved - it loses its position and may not attack this turn if it cannot attack after moving */
    fun onMoved(unit: MapUnit) {
        if (unit.turnsInPosition >= 0 && attacksOnlyFromItsTile(unit))
            Log.info(tag, "Turn %d, %s: %s (id %d) moved from %s: position lost (held %d turns), no attack this turn",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, unit.turnsInPosition)
        unit.turnsInPosition = -1
    }

    /** End of [unit]'s turn: a turn without moving counts towards its position */
    fun endTurn(unit: MapUnit) {
        val before = unit.turnsInPosition
        unit.turnsInPosition = if (before < 0) 0 else minOf(before + 1, 99)
        if (before == 0 && attacksOnlyFromItsTile(unit))
            Log.info(tag, "Turn %d, %s: %s (id %d) at %s held its position for a whole turn - in position",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position)
    }

    //endregion
    //region Combat modifiers (BattleDamage)

    class OfficerBonus(val damage: Int, val support: Int)

    /** Combat and healing use the current position. Movement is fixed at the start of the recipient's turn. */
    @Readonly
    fun officerBonus(unit: MapUnit, tile: Tile = unit.getTile()): OfficerBonus? {
        var damage = 0
        var support = 0
        tile.forEachTileInDistance(AURA_SEARCH_RADIUS) { nearby ->
            val officer = nearby.civilianUnit ?: return@forEachTileInDistance
            if (officer == unit || !officer.hasUnique(UniqueType.OfficerSupport)) return@forEachTileInDistance
            val owner = officer.civ
            if (owner != unit.civ && !(unit.civ.isCityState && unit.civ.allyCiv == owner)
                && !(owner.isCityState && owner.allyCiv == unit.civ)
                && owner.getDiplomacyManager(unit.civ)?.hasFlag(DiplomacyFlags.DefensivePact) != true)
                return@forEachTileInDistance
            officer.forEachMatchingUnique(UniqueType.OfficerSupport) { unique ->
                if (nearby.aerialDistanceTo(tile) <= unique.params[0].toInt()) {
                    val cap = unique.params[3].toInt()
                    damage = minOf(cap, damage + unique.params[1].toInt())
                    support = minOf(cap, support + unique.params[2].toInt())
                }
            }
        }
        return if (damage == 0 && support == 0) null else OfficerBonus(damage, support)
    }

    /** `true` if [enemy] attacks [CombatAction.Defend]ing units that get no support bonuses ([UniqueType.IgnoresTargetSupportBonuses]) */
    @Readonly
    fun ignoresSupport(enemy: ICombatant, combatAction: CombatAction): Boolean =
        combatAction == CombatAction.Defend && enemy is MapUnitCombatant && enemy.unit.hasUnique(UniqueType.IgnoresTargetSupportBonuses)

    @Readonly
    private fun getContext(combatant: MapUnitCombatant, enemy: ICombatant, combatAction: CombatAction): GameContext =
        GameContext(combatant.getCivInfo(), ourCombatant = combatant, theirCombatant = enemy, combatAction = combatAction,
            attackedTile = if (combatAction == CombatAction.Attack) enemy.getTile() else combatant.getTile())

    /** Own units near [unit] that may give it an aura of [type] - the largest bonus per unit name, by name */
    @Readonly
    private fun getAuraBonuses(unit: MapUnit, type: UniqueType, context: GameContext): Map<String, Int> {
        val tile = unit.getTile()
        val bonuses = HashMap<String, Int>()
        val sources = tile.getTilesInDistance(AURA_SEARCH_RADIUS)
            .flatMap { it.getUnits() }
            .filter { it != unit && it.civ == unit.civ }
        for (source in sources)
            for (unique in source.getMatchingUniques(type, context)) {
                if (source.getTile().aerialDistanceTo(tile) > unique.params[2].toInt() || !unit.matchesFilter(unique.params[1])) continue
                val bonus = unique.params[0].toInt()
                val best = bonuses[source.name]
                if (best == null || bonus > best) bonuses[source.name] = bonus
            }
        return bonuses
    }

    /**
     * Strength modifiers of [combatant] from own units nearby: [UniqueType.StrengthAuraForOwnUnits] (by the name of the giving unit)
     * and [MORALE_MODIFIER] against the unhappiness penalty ([UniqueType.NegatesUnhappinessPenalty]). None if [enemy] ignores support.
     */
    @Readonly
    fun getAuraModifiers(combatant: MapUnitCombatant, enemy: ICombatant, combatAction: CombatAction): Counter<String> {
        val modifiers = Counter<String>()
        if (ignoresSupport(enemy, combatAction)) return modifiers
        val unit = combatant.unit
        val context = getContext(combatant, enemy, combatAction)
        for ((source, bonus) in getAuraBonuses(unit, UniqueType.StrengthAuraForOwnUnits, context))
            modifiers.add(source, bonus)
        if (combatAction == CombatAction.Defend)
            officerBonus(unit)?.let { modifiers.add("Politruk", it.support) }

        val penalty = getUnhappinessPenalty(unit, context)
        if (penalty < 0 && hasMoraleSupport(unit)) modifiers.add(MORALE_MODIFIER, -penalty)
        return modifiers
    }

    /**
     * The (negative) Strength [unit] loses from the unhappiness of its civilization now, 0 if none: every Strength malus that
     * applies `<when below [x] [Happiness]>` (in Civ V rulesets "[-33]% Strength <for [All] units> <when below [-10] [Happiness]>"
     * of the global uniques)
     */
    @Readonly
    private fun getUnhappinessPenalty(unit: MapUnit, context: GameContext): Int =
        unit.getMatchingUniques(UniqueType.Strength, context, checkCivInfoUniques = true)
            .filter { unique ->
                unique.params[0].toInt() < 0 &&
                    unique.modifiers.any { it.type == UniqueType.ConditionalWhenBelowAmountStatResource && it.params[1] == "Happiness" }
            }
            .sumOf { it.params[0].toInt() }

    /** `true` if an own unit with [UniqueType.NegatesUnhappinessPenalty] for [unit] is near enough */
    @Readonly
    private fun hasMoraleSupport(unit: MapUnit): Boolean {
        val tile = unit.getTile()
        return tile.getTilesInDistance(AURA_SEARCH_RADIUS)
            .flatMap { it.getUnits() }
            .filter { it != unit && it.civ == unit.civ }
            .any { source ->
                source.getMatchingUniques(UniqueType.NegatesUnhappinessPenalty)
                    .any { source.getTile().aerialDistanceTo(tile) <= it.params[1].toInt() && unit.matchesFilter(it.params[0]) }
            }
    }

    /**
     * Extra damage percent [dealer] deals to [receiver] ([combatAction] is the dealer's): [UniqueType.DamageAuraForOwnUnits] of
     * own units nearby and [UniqueType.DamageForFallenComrades] of the dealer itself.
     */
    @Readonly
    fun getExtraDamagePercent(dealer: MapUnitCombatant, receiver: ICombatant, combatAction: CombatAction): Int {
        val unit = dealer.unit
        val context = getContext(dealer, receiver, combatAction)
        var percent = 0
        if (combatAction == CombatAction.Attack)
            percent += officerBonus(unit)?.damage ?: 0
        if (!ignoresSupport(receiver, combatAction))
            percent += getAuraBonuses(unit, UniqueType.DamageAuraForOwnUnits, context).values.sum()
        percent += getFallenComradesBonus(unit)
        return percent
    }

    /** The damage percent [unit] gets for its fallen comrades now ([UniqueType.DamageForFallenComrades]) */
    @Readonly
    fun getFallenComradesBonus(unit: MapUnit): Int {
        if (unit.fallenComrades <= 0) return 0
        val unique = unit.getMatchingUniques(UniqueType.DamageForFallenComrades).firstOrNull() ?: return 0
        return minOf(unit.fallenComrades * unique.params[0].toInt(), unique.params[3].toInt())
    }

    /** The factor on the damage [receiver] takes from [dealer] ([UniqueType.DamageTakenPercent]; [receiverAction] is the receiver's) */
    @Readonly
    fun getDamageTakenFactor(receiver: ICombatant, dealer: ICombatant, receiverAction: CombatAction): Float {
        if (receiver !is MapUnitCombatant) return 1f
        val context = getContext(receiver, dealer, receiverAction)
        val percent = receiver.unit.getMatchingUniques(UniqueType.DamageTakenPercent, context, checkCivInfoUniques = true)
            .sumOf { it.params[0].toInt() }
        return (1f + percent / 100f).coerceAtLeast(0f)
    }

    /** A defence bonus (terrain or fortification) of the target of [attacker], reduced by [UniqueType.IgnoresTargetDefenseBonuses] */
    @Readonly
    fun reduceDefenceBonus(attacker: ICombatant, bonus: Int): Int {
        if (bonus <= 0 || attacker !is MapUnitCombatant) return bonus
        val ignored = attacker.unit.getMatchingUniques(UniqueType.IgnoresTargetDefenseBonuses).sumOf { it.params[0].toInt() }.coerceAtMost(100)
        return bonus * (100 - ignored) / 100
    }

    //endregion
    //region After an attack (Battle.attack)

    /**
     * Called by `Battle.attack` right after the damage of an attack of [attacker] on [defender] at [attackedTile], before the attacker
     * moves in: records killed units ([onUnitKilled]), kills political officers on the tile ([UniqueType.DiesWhenTileAttacked]),
     * then - for normal attacks of units, not the extra strikes of a zone - the zone strike and scorched earth of the B-4,
     * the high-explosive splash of the KV-2 and the grenade of the Guards.
     */
    fun afterStrike(attacker: ICombatant, defender: ICombatant, attackedTile: Tile) {
        if (defender is MapUnitCombatant && defender.isDefeated()) onUnitKilled(defender.unit, attacker)
        if (attacker is MapUnitCombatant && attacker.isDefeated()) onUnitKilled(attacker.unit, defender)
        killPoliticalOfficers(attackedTile, attacker.getCivInfo(), attacker.getName(), (defender as? MapUnitCombatant)?.unit)

        if (attacker !is MapUnitCombatant || attacker is ShellCombatant) return
        val unit = attacker.unit
        val hasZoneEffect = unit.hasUnique(UniqueType.StrikesWholeZone) || unit.hasUnique(UniqueType.LeavesScorchedEarth)
            || unit.hasUnique(UniqueType.HighExplosiveSplash) || unit.hasUnique(UniqueType.ThrowsGrenade)
        if (!hasZoneEffect) return

        val zone = AreaStrikes.getZone(unit.getTile(), attackedTile)
        Log.info(tag, "Turn %d, %s: %s (id %d) at %s attacked %s at %s (defender %s, hp %d): zone %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, defender.getName(),
            attackedTile.position, if (defender.isDefeated()) "defeated" else "alive", defender.getHealth(),
            zone.joinToString(" ") { it.position.toPrettyString() })
        if (unit.hasUnique(UniqueType.StrikesWholeZone)) strikeZone(unit, attackedTile, zone)
        unit.getMatchingUniques(UniqueType.LeavesScorchedEarth).firstOrNull()?.let { scorchZone(unit, zone, it.params[0].toInt()) }
        unit.getMatchingUniques(UniqueType.HighExplosiveSplash).firstOrNull()?.let {
            highExplosiveSplash(unit, defender, attackedTile, zone, it.params[0].toInt(), it.params[1], it.params[2].toInt())
        }
        unit.getMatchingUniques(UniqueType.ThrowsGrenade).firstOrNull()?.let {
            throwGrenade(unit, zone, it.params[0].toInt(), it.params[1].toInt())
        }
    }

    /** Enemy military land units of [attackerCiv] on [tile] a zone effect may hit: none on city centers (the city shields them) */
    @Readonly
    fun getZoneVictims(attackerCiv: Civilization, tile: Tile): List<MapUnit> {
        if (tile.isCityCenter()) return emptyList()
        val unit = tile.militaryUnit ?: return emptyList()
        if (unit.baseUnit.isAirUnit() || unit.civ == attackerCiv || !attackerCiv.isAtWarWith(unit.civ)) return emptyList()
        return listOf(unit)
    }

    /** The B-4: every other enemy unit in the zone is attacked with the same Strength ([UniqueType.StrikesWholeZone]) */
    private fun strikeZone(unit: MapUnit, attackedTile: Tile, zone: List<Tile>) {
        val strength = if (unit.baseUnit.isRanged()) unit.baseUnit.rangedStrength else unit.baseUnit.strength
        var hits = 0
        var kills = 0
        val details = ArrayList<String>()
        for (tile in zone) {
            if (tile == attackedTile) continue
            for (victim in getZoneVictims(unit.civ, tile)) {
                val healthBefore = victim.health
                Battle.attack(ShellCombatant(unit, strength), MapUnitCombatant(victim))
                hits++
                if (victim.isDestroyed || victim.health <= 0) kills++
                details += "${victim.name}(${victim.civ.civID}, id ${victim.id}) at ${tile.position.toPrettyString()} $healthBefore -> ${victim.health}"
            }
        }
        Log.info(tag, "Turn %d, %s: zone strike of %s (id %d), Strength %d: %d more units hit, %d destroyed%s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, strength, hits, kills,
            if (details.isEmpty()) "" else ": " + details.joinToString("; "))
        if (hits > 0)
            unit.civ.addNotification("[${unit.name}] also hit [$hits] enemy units in its zone, destroyed: [$kills]",
                LocationAction(attackedTile.position, unit.getTile().position), NotificationCategory.War, unit.name, NotificationIcon.War)
    }

    /** Scorched earth on the zone ([UniqueType.LeavesScorchedEarth]); the civs with units there are told */
    private fun scorchZone(unit: MapUnit, zone: List<Tile>, turns: Int) {
        for (tile in zone) HealingBlocks.scorch(tile, unit.civ, turns)
        val civsThere = zone.flatMap { it.getUnits().toList() }.map { it.civ }.filter { it != unit.civ }.distinct()
        Log.info(tag, "Turn %d, %s: %s (id %d) left scorched earth for %d turns on %s; units of %s there",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, turns, zone.joinToString(" ") { it.position.toPrettyString() },
            civsThere.joinToString { it.civID }.ifEmpty { "nobody else" })
        for (civ in civsThere)
            civ.addNotification("[${unit.name}] of [${unit.civ.civName}] left scorched earth: no unit heals there for [$turns] turns",
                LocationAction(zone.map { it.position }.asSequence()), NotificationCategory.War, unit.name, NotificationIcon.War)
    }

    /** The KV-2 ([UniqueType.HighExplosiveSplash]): other enemy [filter] units in the zone take [damage], they and the target heal half as much */
    private fun highExplosiveSplash(unit: MapUnit, defender: ICombatant, attackedTile: Tile, zone: List<Tile>,
                                    damage: Int, filter: String, turns: Int) {
        val hit = ArrayList<MapUnit>()
        val details = ArrayList<String>()
        var kills = 0
        if (defender is MapUnitCombatant && !defender.isDefeated()) {
            HealingBlocks.halveHealing(defender.unit, turns)
            hit += defender.unit
            details += "target ${defender.unit.name}(${defender.unit.civ.civID}, id ${defender.unit.id}) heals half for $turns turns"
        }
        for (tile in zone) {
            if (tile == attackedTile) continue
            for (victim in getZoneVictims(unit.civ, tile)) {
                if (!victim.matchesFilter(filter)) continue
                val healthBefore = victim.health
                dealZoneDamage(unit, victim, damage) // the killer is known to Revival
                hit += victim
                if (victim.isDestroyed || victim.health <= 0) {
                    kills++
                    onUnitKilled(victim, MapUnitCombatant(unit))
                } else HealingBlocks.halveHealing(victim, turns)
                killPoliticalOfficers(tile, unit.civ, unit.name, victim)
                details += "${victim.name}(${victim.civ.civID}, id ${victim.id}) at ${tile.position.toPrettyString()} $healthBefore -> ${victim.health}"
            }
        }
        Log.info(tag, "Turn %d, %s: high-explosive shell of %s (id %d): %d damage to [%s] units, healing halved for %d turns: %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, damage, filter, turns,
            details.joinToString("; ").ifEmpty { "nothing hit" })
        val splashed = hit.size - (if (defender is MapUnitCombatant && !defender.isDefeated()) 1 else 0)
        if (splashed > 0)
            unit.civ.addNotification("High-explosive shell of [${unit.name}]: [$splashed] more enemy units hit, destroyed: [$kills]",
                LocationAction(attackedTile.position, unit.getTile().position), NotificationCategory.War, unit.name, NotificationIcon.War)
        notifyVictims(hit, unit) { count ->
            "A high-explosive shell of [${unit.name}] of [${unit.civ.civName}] hit [$count] of our units, they heal half as much for [$turns] turns"
        }
    }

    /**
     * Damage of a zone effect outside a battle (splash, grenade): [Revival] is told the killer, so a unit killed by the grenade
     * of the Guards is not revived ([preventsRevival]), as a unit killed by their attack itself
     */
    private fun dealZoneDamage(unit: MapUnit, victim: MapUnit, damage: Int) {
        Revival.beginCombat(MapUnitCombatant(unit), MapUnitCombatant(victim))
        try {
            Packs.takeAreaDamage(victim, damage, "zone effect of ${unit.name}", unit.civ) // stage 9: every member of a pack
        } finally {
            Revival.endCombat()
        }
    }

    /** The Guards ([UniqueType.ThrowsGrenade]): if the grenade is charged and someone is in the zone, [damage] to every enemy unit there */
    private fun throwGrenade(unit: MapUnit, zone: List<Tile>, damage: Int, turns: Int) {
        if (unit.grenadeThrown || unit.isDestroyed) {
            Log.debug(tag, "Turn %d, %s: %s (id %d) has no grenade (thrown %b, destroyed %b)",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.grenadeThrown, unit.isDestroyed)
            return
        }
        val victims = zone.flatMap { getZoneVictims(unit.civ, it) }
        if (victims.isEmpty()) {
            Log.info(tag, "Turn %d, %s: %s (id %d) keeps its grenade - no enemy unit in the zone", unit.civ.gameInfo.turns,
                unit.civ.civID, unit.name, unit.id)
            return
        }
        unit.grenadeThrown = true
        var kills = 0
        val details = ArrayList<String>()
        for (victim in victims) {
            val tile = victim.getTile()
            val healthBefore = victim.health
            dealZoneDamage(unit, victim, damage) // the killer is known to Revival
            if (victim.isDestroyed || victim.health <= 0) {
                kills++
                onUnitKilled(victim, MapUnitCombatant(unit))
            } else HealingBlocks.blockHealing(victim, turns)
            killPoliticalOfficers(tile, unit.civ, unit.name, victim)
            details += "${victim.name}(${victim.civ.civID}, id ${victim.id}) at ${tile.position.toPrettyString()} $healthBefore -> ${victim.health}"
        }
        Log.info(tag, "Turn %d, %s: %s (id %d) at %s threw a grenade: %d damage, no healing for %d turns: %s",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, damage, turns, details.joinToString("; "))
        unit.civ.addNotification("[${unit.name}] threw a grenade: [${victims.size}] enemy units hit, destroyed: [$kills]",
            LocationAction(zone.first().position, unit.getTile().position), NotificationCategory.War, unit.name, NotificationIcon.War)
        notifyVictims(victims, unit) { count ->
            "A grenade of [${unit.name}] of [${unit.civ.civName}] hit [$count] of our units, they cannot heal for [$turns] turns"
        }
    }

    /** One notification to every civilization with units in [victims] */
    private fun notifyVictims(victims: List<MapUnit>, attacker: MapUnit, text: (Int) -> String) {
        for ((civ, units) in victims.groupBy { it.civ })
            civ.addNotification(text(units.size), LocationAction(units.map { it.getTile().position }.distinct().asSequence()),
                NotificationCategory.War, attacker.name, NotificationIcon.War)
    }

    /** Civilians with [UniqueType.DiesWhenTileAttacked] on [tile] die when an enemy of theirs ([attackerCiv]) attacks it */
    private fun killPoliticalOfficers(tile: Tile, attackerCiv: Civilization, attackerName: String, defender: MapUnit?) {
        val officer = tile.civilianUnit ?: return
        if (officer == defender || officer.isDestroyed || !officer.hasUnique(UniqueType.DiesWhenTileAttacked)) return
        if (officer.civ == attackerCiv || !attackerCiv.isAtWarWith(officer.civ)) return
        Log.info(tag, "Turn %d: %s (id %d) of %s at %s dies - its tile was attacked by %s of %s",
            attackerCiv.gameInfo.turns, officer.name, officer.id, officer.civ.civID, tile.position, attackerName, attackerCiv.civID)
        officer.civ.addNotification("Our [${officer.name}] was killed in an attack on its tile by [$attackerName] ([${attackerCiv.civName}])",
            tile.position, NotificationCategory.War, officer.name, NotificationIcon.Death)
        attackerCiv.addNotification("Our [$attackerName] killed the enemy [${officer.name}]", tile.position,
            NotificationCategory.War, attackerName, NotificationIcon.Death, officer.name)
        officer.destroy()
    }

    //endregion
    //region Deaths: fallen comrades, revival

    /**
     * [victim] was killed in combat by [killer]: every own unit with [UniqueType.DamageForFallenComrades] near it counts a fallen comrade.
     * Also logs whether the killer prevents a revival ([preventsRevival]).
     */
    fun onUnitKilled(victim: MapUnit, killer: ICombatant?) {
        val tile = victim.getTile()
        val turn = victim.civ.gameInfo.turns
        if (preventsRevival(killer))
            Log.info(tag, "Turn %d: %s (id %d) of %s at %s was killed by %s of %s - it cannot be revived",
                turn, victim.name, victim.id, victim.civ.civID, tile.position, killer!!.getName(), killer.getCivInfo().civID)
        for (comrade in tile.getTilesInDistance(AURA_SEARCH_RADIUS).flatMap { it.getUnits() }.toList()) {
            if (comrade == victim || comrade.civ != victim.civ) continue
            val unique = comrade.getMatchingUniques(UniqueType.DamageForFallenComrades).firstOrNull() ?: continue
            if (comrade.getTile().aerialDistanceTo(tile) > unique.params[2].toInt() || !victim.matchesFilter(unique.params[1])) continue
            val bonusBefore = getFallenComradesBonus(comrade)
            if (bonusBefore >= unique.params[3].toInt()) continue
            comrade.fallenComrades++
            Log.info(tag, "Turn %d, %s: %s (id %d) at %s saw %s (id %d) fall at %s: fallen comrades %d, damage +%d%% -> +%d%%",
                turn, comrade.civ.civID, comrade.name, comrade.id, comrade.getTile().position, victim.name, victim.id, tile.position,
                comrade.fallenComrades, bonusBefore, getFallenComradesBonus(comrade))
        }
    }

    /**
     * `true` if a unit killed by [killer] must not be revived ([UniqueType.KillsCannotBeRevived], the Guards).
     * A revival mechanic (pack 3 of the Mechanites) must ask this before bringing a killed unit back.
     */
    @Readonly
    fun preventsRevival(killer: ICombatant?): Boolean =
        killer is MapUnitCombatant && preventsRevival(killer.unit)

    @Readonly
    fun preventsRevival(killer: MapUnit?): Boolean = killer != null && killer.hasUnique(UniqueType.KillsCannotBeRevived)

    //endregion
    //region Turn start, withdrawals, paradrops

    /** Start of [unit]'s turn: a thrown grenade is recharged in own territory */
    fun startTurn(unit: MapUnit) {
        if (!unit.grenadeThrown) return
        val owner = unit.getTile().getOwner()
        if (owner != unit.civ) {
            Log.debug(tag, "Turn %d, %s: %s (id %d) at %s cannot recharge its grenade - not own territory (owner %s)",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, owner?.civID ?: "none")
            return
        }
        unit.grenadeThrown = false
        Log.info(tag, "Turn %d, %s: %s (id %d) at %s recharged its grenade in own territory",
            unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position)
    }

    /**
     * Called by `Battle.hasWithdrawnFromMelee` before [defender] withdraws from the melee attack of [attacker]: `true` if a unit with
     * [UniqueType.PreventsWithdrawals] of either side is near enough to the defender ("Not one step back").
     */
    fun preventsWithdrawal(attacker: ICombatant, defender: MapUnitCombatant): Boolean {
        val tile = defender.getTile()
        val civs = setOf(attacker.getCivInfo(), defender.getCivInfo())
        val officer = tile.getTilesInDistance(AURA_SEARCH_RADIUS)
            .flatMap { it.getUnits() }
            .filter { it.civ in civs }
            .firstOrNull { source ->
                source.getMatchingUniques(UniqueType.PreventsWithdrawals).any { source.getTile().aerialDistanceTo(tile) <= it.params[0].toInt() }
            } ?: return false
        Log.info(tag, "Turn %d: %s (%s) at %s does not withdraw from %s (%s) - %s (id %d) of %s at %s is near",
            tile.tileMap.gameInfo.turns, defender.getName(), defender.getCivInfo().civID, tile.position, attacker.getName(),
            attacker.getCivInfo().civID, officer.name, officer.id, officer.civ.civID, officer.getTile().position)
        return true
    }

    /**
     * The chance of [interceptor] to intercept a paradrop onto [destination] (see [Paradrops]), 0 if it cannot: its normal interception
     * chance within its interception range, beyond it [UniqueType.InterceptsParadropsFarther] (the S-60). Interceptions left are required.
     */
    @Readonly
    fun getParadropInterceptChance(interceptor: MapUnit, destination: Tile): Int {
        if (!interceptor.canIntercept()) return 0
        if (interceptor.canIntercept(destination)) return interceptor.interceptChance()
        val distance = interceptor.getTile().aerialDistanceTo(destination)
        return interceptor.getMatchingUniques(UniqueType.InterceptsParadropsFarther)
            .filter { distance <= it.params[0].toInt() }
            .maxOfOrNull { it.params[1].toInt() } ?: 0
    }

    //endregion
    //region UI and AI

    /** Lines about the pack 5 abilities of [unit] for the unit panel (translatable) */
    @Readonly
    fun getStatusLines(unit: MapUnit): List<String> {
        val lines = ArrayList<String>()
        officerBonus(unit)?.let { lines += "Politruk: damage +[${it.damage}]%, defense and healing +[${it.support}]%" }
        if (unit.officerMovementPercent > 0) lines += "Politruk: movement +[${unit.officerMovementPercent}]% this turn"
        getCrewNeeded(unit)?.let { (needed, filter) -> lines += "Crew: [${getCrewCount(unit, filter)}]/[$needed]" }
        if (attacksOnlyFromItsTile(unit)) lines += when {
            unit.turnsInPosition < 0 -> "Moved this turn: cannot attack"
            isInPosition(unit) -> "In position"
            else -> "Not in position yet"
        }
        if (unit.hasUnique(UniqueType.ThrowsGrenade))
            lines += if (unit.grenadeThrown) "Grenade: recharges in own territory" else "Grenade: ready"
        val fallen = getFallenComradesBonus(unit)
        if (fallen > 0) lines += "Fallen comrades: [+$fallen]% damage"
        val scorched = HealingBlocks.getScorchedTurnsLeft(unit.getTile(), unit.civ)
        val noHealing = unit.getStatus(HealingBlocks.NO_HEALING)?.turnsLeft ?: 0
        val halfHealing = unit.getStatus(HealingBlocks.HALF_HEALING)?.turnsLeft ?: 0
        when {
            noHealing > 0 -> lines += "No healing: [${noHealing - 1}] turns"
            scorched > 0 -> lines += "Scorched earth: no healing, [$scorched] turns"
            halfHealing > 0 -> lines += "Half healing: [${halfHealing - 1}] turns"
        }
        return lines
    }

    /** `true` for units the AI should not build: the political officer (the AI has no use for it) */
    @Readonly
    fun aiShouldAvoid(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.NegatesUnhappinessPenalty)

    //endregion
}
