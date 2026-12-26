package com.unciv.online

import com.unciv.logic.IsPartOfGameInfoSerialization
import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.ShellCombatant
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.MapUnitAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.Unique
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/** A military land unit that died where the necromancers of a civilization may raise it - see [Necromancy] */
class Grave : IsPartOfGameInfoSerialization {
    /** The unit that died */
    var unitName: String = ""
    /** Its civilization */
    var ownerCivID: String = ""
    var position: HexCoord = HexCoord.Zero
    /** The game turn of the death */
    var turn: Int = 0

    fun clone(): Grave {
        val toReturn = Grave()
        toReturn.unitName = unitName
        toReturn.ownerCivID = ownerCivID
        toReturn.position = position
        toReturn.turn = turn
        return toReturn
    }
}

/**
 * Unciv Online (stage 9 - the Undead): the dead rise as Skeletons.
 *
 * - **Graves** - every military land unit (of any civilization) that really died ([Revival.onUnitKilled] after a reanimation
 *   did not happen, and every fallen member of a pack, [Packs]) leaves a grave in [Civilization.graves] of each civilization that has
 *   a unit with [UniqueType.RaisesSkeletons] (the Necromancer). The raised unit itself (the Skeleton) leaves none.
 * - **The Necromancer** - at the start of its civilization's turn ([startTurn], after the units' start of turn, so the risen have no
 *   movement) every such unit raises the named unit at the graves within its distance, nearest first, up to the number per turn.
 *   Then all graves of the civilization are gone: only deaths since the last turn count.
 * - **The Reaper** ([UniqueType.RaisesKilledAsSkeletons]) - an enemy military land unit it kills rises for its civilization right
 *   after the battle ([afterBattle], the end of `Battle.attack`: a melee Reaper first moves into the tile it took). It leaves no grave.
 *
 * Logged with the tag `UncivUndead`.
 */
object Necromancy {
    private val tag = OnlineLogTags.undead

    private class PendingRaise(val civ: Civilization, val baseUnit: BaseUnit, val position: HexCoord, val victim: String,
                               val raiserName: String, val raiserId: Int)

    /** Units killed by a Reaper in the battle being resolved now - they rise at its end ([afterBattle]) */
    private val pendingRaises = ThreadLocal<ArrayList<PendingRaise>>()

    const val ARCHER = "Summoned Archer"

    fun raise(civ: Civilization, position: HexCoord, base: BaseUnit, random: kotlin.random.Random? = null): MapUnit? {
        val game = civ.gameInfo
        if (base.name != "Skeleton" || ARCHER !in game.ruleset.units)
            return civ.units.placeUnitNearTile(position, base)
        val seed = (game.gameId.hashCode().toLong() * 31 + civ.civID.hashCode()) * 31 + civ.summonCount
        val roll = (random ?: kotlin.random.Random(seed)).nextInt(100)
        val chosen = if (roll < 50) base else game.ruleset.units.getValue(ARCHER)
        val risen = civ.units.placeUnitNearTile(position, chosen)
        if (risen != null) civ.summonCount++
        Log.info(tag, "Turn %d, %s: raise at %s roll %d/50 %s result id=%s count=%d",
            game.turns, civ.civID, position, roll, chosen.name, risen?.id, civ.summonCount)
        return risen
    }

    // region Rules

    @Readonly
    private fun getRaising(unit: MapUnit): Unique? = unit.getMatchingUniques(UniqueType.RaisesSkeletons).firstOrNull()

    @Readonly
    fun raisesSkeletons(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.RaisesSkeletons)

    @Readonly
    fun raisesSkeletons(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.RaisesSkeletons)

    /** The units the necromancers of [civ] raise; empty if it has none */
    @Readonly
    fun getRaisedUnitNames(civ: Civilization): Set<String> = civ.units.getCivUnits()
        .flatMap { it.getMatchingUniques(UniqueType.RaisesSkeletons) }
        .map { it.params[0] }
        .toSet()

    // endregion
    // region Deaths

    /** [unit] really died (killed by [killer], if known): see the class description. Called by [Revival.onUnitKilled]. */
    fun onUnitDied(unit: MapUnit, killer: ICombatant?, cause: String) {
        if (!unit.hasTile()) return
        onDeath(unit.name, unit.baseUnit, unit.civ, unit.getTile(), killer, cause, "id ${unit.id}")
    }

    /** A member [memberId] of the pack of [unit] fell. Called by [Packs]. */
    fun onPackMemberDied(unit: MapUnit, memberId: Int, killer: ICombatant?, cause: String) {
        if (!unit.hasTile()) return
        onDeath(unit.name, unit.baseUnit, unit.civ, unit.getTile(), killer, cause, "pack member id $memberId")
    }

    private fun onDeath(name: String, baseUnit: BaseUnit, civ: Civilization, tile: Tile, killer: ICombatant?, cause: String, who: String) {
        if (!baseUnit.isMilitary || !baseUnit.isLandUnit || name == ARCHER || name == "Skeleton") return
        val gameInfo = civ.gameInfo
        val turn = gameInfo.turns
        val where = tile.position.toPrettyString()

        val reaper = (killer as? MapUnitCombatant)?.takeIf { it !is ShellCombatant }?.unit
        val reaperRaises = reaper?.getMatchingUniques(UniqueType.RaisesKilledAsSkeletons)?.firstOrNull()?.params?.get(0)
        if (reaper != null && reaperRaises != null && reaper.civ != civ && reaperRaises != name) {
            val raised = gameInfo.ruleset.units[reaperRaises]
            if (raised == null) {
                Log.warn(tag, "Turn %d, %s: %s (%s) killed by %s at %s should rise as %s, but there is no such unit in the ruleset",
                    turn, civ.civID, name, who, reaper.name, where, reaperRaises)
            } else {
                val list = pendingRaises.get() ?: ArrayList<PendingRaise>().also { pendingRaises.set(it) }
                list += PendingRaise(reaper.civ, raised, tile.position, "${civ.civID} $name ($who)", reaper.name, reaper.id)
                Log.info(tag, "Turn %d, %s: %s (%s) killed at %s by %s %s (id %d) (%s) - rises as %s of %s after the battle, no grave",
                    turn, civ.civID, name, who, where, reaper.civ.civID, reaper.name, reaper.id, cause, reaperRaises, reaper.civ.civID)
                return
            }
        }

        for (necromancerCiv in gameInfo.civilizations) {
            if (necromancerCiv.isBarbarian || !necromancerCiv.isAlive()) continue
            val raisedNames = getRaisedUnitNames(necromancerCiv)
            if (raisedNames.isEmpty()) continue
            if (name in raisedNames) {
                Log.info(tag, "Turn %d, %s: %s (%s) died at %s (%s) - a raised unit leaves no grave for %s",
                    turn, civ.civID, name, who, where, cause, necromancerCiv.civID)
                continue
            }
            val grave = Grave()
            grave.unitName = name
            grave.ownerCivID = civ.civID
            grave.position = tile.position
            grave.turn = turn
            necromancerCiv.graves.add(grave)
            Log.info(tag, "Turn %d, %s: %s (%s) died at %s (%s) - a grave for the necromancers of %s, %d graves now",
                turn, civ.civID, name, who, where, cause, necromancerCiv.civID, necromancerCiv.graves.size)
        }
    }

    /** End of `Battle.attack`: the units killed by a Reaper in it rise, each on the nearest free tile, without movement */
    fun afterBattle() {
        val list = pendingRaises.get() ?: return
        if (list.isEmpty()) return
        val raises = ArrayList(list)
        list.clear()
        for (raise in raises) {
            val civ = raise.civ
            if (!civ.isAlive()) continue
            val risen = raise(civ, raise.position, raise.baseUnit)
            if (risen == null) {
                Log.warn(tag, "Turn %d, %s: %s killed by %s (id %d) at %s cannot rise as %s - no free tile around",
                    civ.gameInfo.turns, civ.civID, raise.victim, raise.raiserName, raise.raiserId, raise.position.toPrettyString(), raise.baseUnit.name)
                continue
            }
            risen.currentMovement = 0f
            Log.info(tag, "Turn %d, %s: %s killed by %s (id %d) rose as %s (id %d) at %s, no movement this turn",
                civ.gameInfo.turns, civ.civID, raise.victim, raise.raiserName, raise.raiserId, risen.name, risen.id,
                risen.getTile().position.toPrettyString())
            civ.addNotification("An enemy killed by our [${raise.raiserName}] rose as our [${risen.name}]",
                MapUnitAction(risen), NotificationCategory.War, raise.raiserName, risen.name)
        }
    }

    // endregion
    // region Turns

    /**
     * Start of [civ]'s turn (`TurnManager.startTurn`, after the units' start of turn): its necromancers raise the graves near them,
     * then all its graves are gone.
     */
    fun startTurn(civ: Civilization) {
        afterBattle() // nothing should be left; a leftover from an interrupted battle rises now
        if (civ.graves.isEmpty()) return
        val turn = civ.gameInfo.turns
        val graves = ArrayList(civ.graves)
        civ.graves.clear()
        val necromancers = civ.units.getCivUnits().filter { raisesSkeletons(it) }.sortedBy { it.id }.toList()
        Log.info(tag, "Turn %d, %s: start of turn - %d graves since the last turn, %d necromancers: %s",
            turn, civ.civID, graves.size, necromancers.size,
            necromancers.joinToString(", ") { "${it.name} (id ${it.id}) at ${it.getTile().position.toPrettyString()}" })

        for (necromancer in necromancers) {
            val unique = getRaising(necromancer) ?: continue
            val baseUnit = civ.gameInfo.ruleset.units[unique.params[0]]
            if (baseUnit == null) {
                Log.warn(tag, "Turn %d, %s: %s (id %d) raises %s, but there is no such unit in the ruleset",
                    turn, civ.civID, necromancer.name, necromancer.id, unique.params[0])
                continue
            }
            val radius = unique.params[1].toInt()
            val perTurn = unique.params[2].toInt()
            val center = necromancer.getTile()
            val near = graves
                .filter { civ.gameInfo.tileMap[it.position].aerialDistanceTo(center) <= radius }
                .sortedWith(compareBy({ civ.gameInfo.tileMap[it.position].aerialDistanceTo(center) }, { it.turn }))
                .take(perTurn)
            val raised = linkedMapOf<String, Int>()
            for (grave in near) {
                graves.remove(grave)
                val risen = raise(civ, grave.position, baseUnit)
                if (risen == null) {
                    Log.warn(tag, "Turn %d, %s: %s (id %d) cannot raise %s of %s at %s - no free tile around",
                        turn, civ.civID, necromancer.name, necromancer.id, grave.unitName, grave.ownerCivID, grave.position.toPrettyString())
                    continue
                }
                risen.currentMovement = 0f
                raised[risen.name] = (raised[risen.name] ?: 0) + 1
                Log.info(tag, "Turn %d, %s: %s (id %d) at %s raised %s of %s (died on turn %d at %s) as %s (id %d) at %s, no movement",
                    turn, civ.civID, necromancer.name, necromancer.id, center.position.toPrettyString(), grave.unitName, grave.ownerCivID,
                    grave.turn, grave.position.toPrettyString(), risen.name, risen.id, risen.getTile().position.toPrettyString())
            }
            for ((type, count) in raised)
                civ.addNotification("Our [${necromancer.name}] raised [$count] [$type] from the dead",
                    LocationAction(center.position), NotificationCategory.Units, necromancer.name, type)
        }
        if (graves.isNotEmpty())
            Log.info(tag, "Turn %d, %s: %d graves expired outside raising range or beyond the per-turn limit: %s", turn, civ.civID, graves.size,
                graves.joinToString(", ") { "${it.ownerCivID} ${it.unitName} at ${it.position.toPrettyString()}" })
    }

    // endregion
    // region UI and AI

    /** Lines for the unit panel of a necromancer: graves near it now and how many rise at the start of the next turn (translatable) */
    @Readonly
    fun getStatusLines(unit: MapUnit): List<String> {
        val unique = getRaising(unit) ?: return emptyList()
        if (!unit.hasTile()) return emptyList()
        val radius = unique.params[1].toInt()
        val perTurn = unique.params[2].toInt()
        val near = unit.civ.graves.count { unit.civ.gameInfo.tileMap[it.position].aerialDistanceTo(unit.getTile()) <= radius }
        return listOf("Graves nearby: [$near], [${minOf(near, perTurn)}] rise at the start of our next turn")
    }

    /** How many necromancers an AI civilization at war wants: one per 3 cities (at least one) */
    @Readonly
    fun aiWantedNecromancers(civ: Civilization): Int = if (!civ.isAtWar()) 0 else maxOf(1, (civ.cities.size + 2) / 3)

    /** An AI (or automated) necromancer follows the army ([aiFollowArmy]). @return `true` if this handled the unit's turn */
    fun automateAi(unit: MapUnit): Boolean = raisesSkeletons(unit) && aiFollowArmy(unit)

    /**
     * An AI civilian of the Undead (necromancer, banshee) goes to the tile of the own military land unit nearest to it that has
     * a visible enemy within 3 tiles - protected there and near the dead; with no such unit, to the own military land unit nearest to it.
     * @return `false` if there is no own military land unit it could join (the usual civilian automation goes on)
     */
    fun aiFollowArmy(unit: MapUnit): Boolean {
        val civ = unit.civ
        val escorts = civ.units.getCivUnits()
            .filter { it != unit && it.isMilitary() && it.baseUnit.isLandUnit && it.hasTile()
                && (it.getTile().civilianUnit == null || it.getTile().civilianUnit == unit) }
            .toList()
        if (escorts.isEmpty()) return false
        val atFront = escorts.filter { escort ->
            escort.getTile().getTilesInDistance(3).any { tile ->
                val enemy = tile.militaryUnit
                enemy != null && enemy.civ.isAtWarWith(civ) && enemy.isVisibleTo(civ)
            }
        }
        // nearest first: the path is searched only until the first reachable one
        val escort = (atFront.ifEmpty { escorts })
            .sortedBy { it.getTile().aerialDistanceTo(unit.getTile()) }
            .firstOrNull { it.getTile() == unit.getTile() || unit.movement.canReach(it.getTile()) } ?: return false
        if (escort.getTile() == unit.getTile()) {
            Log.debug(tag, "Turn %d, %s AI: %s (id %d) stays with %s (id %d) at %s", civ.gameInfo.turns, civ.civID, unit.name, unit.id,
                escort.name, escort.id, unit.getTile().position.toPrettyString())
            return true
        }
        val from = unit.getTile().position.toPrettyString()
        unit.movement.headTowards(escort.getTile())
        Log.info(tag, "Turn %d, %s AI: %s (id %d) follows %s (id %d) at %s%s: %s -> %s", civ.gameInfo.turns, civ.civID, unit.name, unit.id,
            escort.name, escort.id, escort.getTile().position.toPrettyString(), if (atFront.isEmpty()) "" else " at the front",
            from, unit.getTile().position.toPrettyString())
        return true
    }

    // endregion
}
