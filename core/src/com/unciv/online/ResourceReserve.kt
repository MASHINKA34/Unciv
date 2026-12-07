package com.unciv.online

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.models.Counter
import com.unciv.models.ruleset.Ruleset
import com.unciv.models.ruleset.tile.ResourceType
import com.unciv.models.ruleset.tile.TileResource
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, pack 7 of the edits after stage 8 (2026-12-07): units take their strategic resources from a stockpile.
 *
 * Before, a unit needing a strategic resource (`requiredResource` or "Consumes [N] [resource]") held it for as long as it
 * lived. Now, for every nation and every game:
 * - every turn the surplus of each reserve resource ([isReserveResource]: strategic, needed by units, not stockpiled, not city-wide) - what
 *   is left after buildings, trades and city-states - goes into [Civilization.resourceReserve], up to [CAP] of each, the
 *   rest is lost ([startTurn]); a deficit does not touch the reserve;
 * - a unit costs [COST_MULTIPLIER] times its old need from the reserve ([getUnitCost]), paid once when its construction
 *   begins ([CityConstructions.constructionBegun]) or when it is bought (always the full cost, the started one keeps its payment),
 *   and holds nothing afterwards ([getHeldRequirements] is what is still held: requirements of other kinds of resources);
 * - an upgrade or a transformation pays the difference ([getUpgradeCost]), free upgrades (ruins) pay nothing;
 * - units appearing any other way (great people, free units, armies, squads, tombs, revivals) pay nothing;
 * - buildings are as before, the stockpiled resources of the "Costs [N] [resource]" uniques (the fusion charge) too.
 *
 * Decisions of the user 2026-12-07: limit 30, paid when the construction begins, upgrades pay the difference, units of
 * running games stop holding at once. Logged with the tag `UncivResources`.
 */
object ResourceReserve {

    /** A unit costs this many times its old per-turn need */
    const val COST_MULTIPLIER = 3

    /** No more than this of each resource in the reserve */
    const val CAP = 30

    //region Rules

    /** Whether units take [resource] from the reserve instead of holding it: a strategic resource some unit needs
     *  (not the Hookahs), neither stockpiled (the fusion charge) nor city-wide */
    @Readonly
    fun isReserveResource(resource: TileResource): Boolean =
        resource.resourceType == ResourceType.Strategic && !resource.isStockpiled && !resource.isCityWide
            && resource.isNeededByUnits()

    @Readonly
    fun isReserveResource(ruleset: Ruleset, resourceName: String): Boolean {
        val resource = ruleset.tileResources[resourceName] ?: return false
        return isReserveResource(resource)
    }

    /** Barbarians need no resources at all */
    @Readonly
    fun appliesTo(civ: Civilization): Boolean = !civ.isBarbarian

    /** What [unit] takes from the reserve when built: [COST_MULTIPLIER] times its old need of every reserve resource */
    @Readonly
    fun getUnitCost(unit: BaseUnit, state: GameContext?, ruleset: Ruleset = unit.ruleset): Counter<String> {
        val cost = Counter<String>()
        for ((resourceName, amount) in unit.getResourceRequirementsPerTurn(state))
            if (amount > 0 && isReserveResource(ruleset, resourceName))
                cost.add(resourceName, amount * COST_MULTIPLIER)
        return cost
    }

    /** The per-turn needs [unit] still holds: only resources that do not go to the reserve (none in our rulesets) */
    @Readonly
    fun getHeldRequirements(unit: MapUnit): Counter<String> {
        val held = Counter<String>()
        val ruleset = unit.civ.gameInfo.ruleset
        for ((resourceName, amount) in unit.getResourceRequirementsPerTurn())
            if (!isReserveResource(ruleset, resourceName)) held.add(resourceName, amount)
        return held
    }

    /** The per-turn needs a built [unit] would hold, see [getHeldRequirements] */
    @Readonly
    fun getHeldRequirements(unit: BaseUnit, state: GameContext?): Counter<String> {
        val held = Counter<String>()
        for ((resourceName, amount) in unit.getResourceRequirementsPerTurn(state))
            if (!isReserveResource(unit.ruleset, resourceName)) held.add(resourceName, amount)
        return held
    }

    /** What upgrading or transforming [unit] into [newUnit] needs: for reserve resources the cost of [newUnit] minus the cost
     *  [unit] once paid (never negative), for other resources the additional per-turn need, as before */
    @Readonly
    fun getUpgradeCost(unit: MapUnit, newUnit: BaseUnit): Counter<String> {
        val delta = Counter<String>()
        val ruleset = unit.civ.gameInfo.ruleset
        for ((resourceName, amount) in unit.getResourceRequirementsPerTurn())
            delta.add(resourceName, -amount * multiplierOf(ruleset, resourceName))
        for ((resourceName, amount) in newUnit.getResourceRequirementsPerTurn(unit.cache.state))
            delta.add(resourceName, amount * multiplierOf(ruleset, resourceName))
        val result = Counter<String>()
        for ((resourceName, amount) in delta)
            if (amount > 0) result.add(resourceName, amount)
        return result
    }

    /** What counts as available on top of the civ's resources when [unit] upgrades: the cost it once paid for reserve resources,
     *  its per-turn need for the others - passed to [BaseUnit.getRejectionReasons] as `additionalResources` */
    @Readonly
    fun getUpgradeCredit(unit: MapUnit): Counter<String> {
        val credit = Counter<String>()
        val ruleset = unit.civ.gameInfo.ruleset
        for ((resourceName, amount) in unit.getResourceRequirementsPerTurn())
            credit.add(resourceName, amount * multiplierOf(ruleset, resourceName))
        return credit
    }

    @Readonly
    private fun multiplierOf(ruleset: Ruleset, resourceName: String): Int =
        if (isReserveResource(ruleset, resourceName)) COST_MULTIPLIER else 1

    /** How much of each reserve resource of [cost] [civ] lacks, counting [credit] as available too; empty if it can pay */
    @Readonly
    fun getShortfall(civ: Civilization, cost: Counter<String>, credit: Counter<String> = Counter.ZERO): Counter<String> {
        val shortfall = Counter<String>()
        if (!appliesTo(civ)) return shortfall
        for ((resourceName, amount) in cost) {
            if (!isReserveResource(civ.gameInfo.ruleset, resourceName)) continue
            val available = civ.resourceReserve[resourceName] + credit[resourceName]
            if (available < amount) shortfall.add(resourceName, amount - available)
        }
        return shortfall
    }

    /** Whether [city] can buy [unit] now: a purchase always pays the full cost, even when the unit is already started */
    @Readonly
    fun canPayForPurchase(city: City, unit: BaseUnit): Boolean =
        getShortfall(city.civ, getUnitCost(unit, city.state)).isEmpty()

    /** For the AI ([com.unciv.logic.automation.Automation.allowSpendingResource]): whether the reserve of [civ] pays for [unit]
     *  in [city] after the units other cities begin next (not paid yet), keeping one spaceship part's worth of space resources */
    @Readonly
    fun aiCanAfford(civ: Civilization, unit: BaseUnit, city: City?): Boolean {
        val cost = getUnitCost(unit, city?.state ?: civ.state)
        if (cost.isEmpty() || !appliesTo(civ)) return true
        for ((resourceName, amount) in cost) {
            var committed = 0
            for (otherCity in civ.cities) {
                if (otherCity == city) continue
                val other = otherCity.cityConstructions.getCurrentConstruction()
                if (other !is BaseUnit || otherCity.cityConstructions.getWorkDone(other.name) != 0) continue
                committed += getUnitCost(other, otherCity.state)[resourceName]
            }
            val margin = if (resourceName in civ.gameInfo.spaceResources) COST_MULTIPLIER else 0
            if (civ.resourceReserve[resourceName] - committed - amount < margin) return false
        }
        return true
    }

    //endregion
    //region Changes

    /** Start of [civ]'s turn: the surplus of every reserve resource goes into the reserve, up to [CAP] */
    fun startTurn(civ: Civilization) {
        if (!appliesTo(civ) || civ.isSpectator) return
        val ruleset = civ.gameInfo.ruleset
        val supply = civ.getCivResourceSupply()
        val changes = ArrayList<String>()
        for (resource in ruleset.tileResources.values) {
            if (!isReserveResource(resource)) continue
            val surplus = supply.firstOrNull { it.resource == resource }?.amount ?: 0
            if (surplus <= 0) continue
            val before = civ.resourceReserve[resource.name]
            val added = add(civ, resource.name, surplus)
            val lost = surplus - added
            changes += "${resource.name} +$surplus ($before -> ${civ.resourceReserve[resource.name]}" +
                (if (lost > 0) ", lost $lost over the limit $CAP" else "") + ")"
        }
        if (changes.isEmpty())
            Log.debug(OnlineLogTags.resources, "Turn %d, %s: no surplus of strategic resources, reserve %s",
                civ.gameInfo.turns, civ.civID, describe(civ.resourceReserve))
        else
            Log.info(OnlineLogTags.resources, "Turn %d, %s: reserve income %s",
                civ.gameInfo.turns, civ.civID, changes.joinToString())
    }

    /** Adds [amount] of [resourceName] to the reserve of [civ] up to [CAP] (a reserve already over the cap is not cut);
     *  a negative [amount] takes away, not below 0. Returns the change actually made. */
    fun add(civ: Civilization, resourceName: String, amount: Int): Int {
        val before = civ.resourceReserve[resourceName]
        val after = when {
            amount >= 0 -> maxOf(before, minOf(CAP, before + amount))
            else -> maxOf(0, before + amount)
        }
        civ.resourceReserve[resourceName] = after // a Counter drops zero entries itself
        return after - before
    }

    /** Takes [cost] from the reserve of [civ]: [what] was paid for, [where] for the log. Not below 0 - a shortfall here
     *  means a check was skipped, so it is logged as a warning. */
    fun pay(civ: Civilization, cost: Counter<String>, what: String, where: String) {
        if (!appliesTo(civ)) return
        val ruleset = civ.gameInfo.ruleset
        val paid = ArrayList<String>()
        for ((resourceName, amount) in cost) {
            if (amount <= 0 || !isReserveResource(ruleset, resourceName)) continue
            val before = civ.resourceReserve[resourceName]
            if (before < amount)
                Log.warn(OnlineLogTags.resources, "Turn %d, %s: %s needs %d %s from the reserve but only %d is there (%s) - taking what there is",
                    civ.gameInfo.turns, civ.civID, what, amount, resourceName, before, where)
            add(civ, resourceName, -amount)
            paid += "$amount $resourceName ($before -> ${civ.resourceReserve[resourceName]})"
        }
        if (paid.isEmpty()) return
        Log.info(OnlineLogTags.resources, "Turn %d, %s: paid %s from the reserve for %s (%s)",
            civ.gameInfo.turns, civ.civID, paid.joinToString(), what, where)
    }

    /** The construction of [unit] begins in [city] (or [unit] is bought there, see [reason]): pays its cost */
    fun payForConstruction(city: City, unit: BaseUnit, reason: String) {
        val cost = getUnitCost(unit, city.state)
        if (cost.isEmpty()) return
        pay(city.civ, cost, unit.name, "$reason in ${city.name}")
    }

    /** After the queue of [city] was validated: tells about units removed from it ([before] minus [after]) because the reserve
     *  lacks their resources - a notification for humans, a log line for everybody */
    fun reportDroppedUnits(city: City, before: List<String>, after: List<String>) {
        if (before.size == after.size || !appliesTo(city.civ)) return
        val remaining = after.groupingBy { it }.eachCount().toMutableMap()
        val reported = HashSet<String>()
        for (name in before) {
            val left = remaining[name] ?: 0
            if (left > 0) { remaining[name] = left - 1; continue }
            if (!reported.add(name)) continue // several copies of one unit dropped - one report
            val unit = city.getRuleset().units[name] ?: continue
            if (city.cityConstructions.getWorkDone(name) != 0) continue
            val shortfall = getShortfall(city.civ, getUnitCost(unit, city.state))
            if (shortfall.isEmpty()) continue
            Log.info(OnlineLogTags.resources, "Turn %d, %s: %s removed from the queue of %s - the reserve lacks %s (reserve %s)",
                city.civ.gameInfo.turns, city.civ.civID, name, city.name, describe(shortfall), describe(city.civ.resourceReserve))
            if (city.civ.isHuman()) {
                val missing = shortfall.entries.joinToString { "${it.value} {${it.key}}" }
                city.civ.addNotification("Not enough [$missing] in the stockpile: [$name] was removed from the queue of [${city.name}]",
                    city.location, NotificationCategory.Production, "UnitIcons/$name")
            }
        }
    }

    //endregion

    @Readonly
    fun describe(counter: Counter<String>): String =
        if (counter.isEmpty()) "empty" else counter.entries.joinToString(" ") { "${it.key}=${it.value}" }
}
