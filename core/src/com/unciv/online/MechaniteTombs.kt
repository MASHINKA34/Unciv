package com.unciv.online

import com.unciv.logic.IsPartOfGameInfoSerialization
import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import com.unciv.utils.hashOf
import yairm210.purity.annotations.Readonly
import kotlin.random.Random

/**
 * Unciv Online (edits after stage 8, pack 4 - the idea of Danil): a tomb of the Mechanites stays under their captured cities.
 *
 * - **The tomb** ([UniqueType.LeavesTombsInLostCities] of the nation): a city that belonged to such a civilization when it was
 *   captured ([onCityCaptured], also when razed or liberated to someone else) keeps a [Tomb] in [City.mechaniteTomb] (saved with the game).
 *   It stays when the city changes hands again; it is gone when its owner takes the city back (by conquest or liberation)
 *   and with the city itself (destroyed). A tomb of a defeated civilization does nothing ([getActiveTomb]).
 * - **The chance** ([startTurn], at the start of every turn of the tomb's owner): only at war with the city's owner it grows by the
 *   first number of the unique, up to the second, then a deterministic roll (game, turn, city). At peace nothing changes.
 * - **The squad** ([rise]): for every [UniqueType.TombSquadUnits] of the owner the newest researched unit of the upgrade line
 *   (the civilization's own version, [ArmyAssembly.getBestOfLine]) on the nearest free land tiles around the city (not the center,
 *   not under foreign units, up to [SQUAD_RADIUS] tiles), without movement in that turn. The tomb is empty then.
 *   A charge of the Plastuns ([Plastuns.plantCharge]) hits every unit of the squad: damage and no healing ([HealingBlocks]).
 * - **Detection** ([getVisibleChance]): the chance is shown over the city to a civilization with a [UniqueType.DetectsTombs] unit
 *   close enough, to the tomb's owner and to spectators.
 *
 * Decisions of the user 2026-12-06. Logged with the tag `UncivTomb`.
 */
object MechaniteTombs {
    /** How far from the city the units of a rising squad may appear */
    const val SQUAD_RADIUS = 3

    private val tag = OnlineLogTags.tomb

    /** A tomb under a captured city, saved with the game ([City.mechaniteTomb]) */
    class Tomb : IsPartOfGameInfoSerialization {
        /** The civilization of the tomb (the Mechanites), the owner of the squad */
        var ownerCivId: String = ""
        /** Chance (%) of the last roll; it grows before every roll */
        var chance: Int = 0
        var createdOnTurn: Int = 0
        /** The civilization that planted a charge in the tomb, `null` if there is none */
        var chargedBy: String? = null
        /** Damage of the charge to every unit of the squad */
        var chargeDamage: Int = 0
        /** Turns without healing for every unit of the squad hit by the charge */
        var chargeNoHealingTurns: Int = 0

        fun clone(): Tomb {
            val toReturn = Tomb()
            toReturn.ownerCivId = ownerCivId
            toReturn.chance = chance
            toReturn.createdOnTurn = createdOnTurn
            toReturn.chargedBy = chargedBy
            toReturn.chargeDamage = chargeDamage
            toReturn.chargeNoHealingTurns = chargeNoHealingTurns
            return toReturn
        }

        @Readonly fun hasCharge(): Boolean = chargedBy != null

        override fun toString() = "tomb of $ownerCivId (created on turn $createdOnTurn, chance $chance%, " +
            (if (chargedBy == null) "no charge)" else "charge of $chargedBy: $chargeDamage damage, $chargeNoHealingTurns turns without healing)")
    }

    /** [step] % more every turn at war, up to [max] % */
    class TombRule(val step: Int, val max: Int) {
        override fun toString() = "+$step% per turn up to $max%"
    }

    // region Rules

    /** The tomb rule of [civ], `null` if its cities leave no tomb */
    @Readonly
    fun getRule(civ: Civilization): TombRule? = civ.getMatchingUniques(UniqueType.LeavesTombsInLostCities)
        .map { TombRule(it.params[0].toInt(), it.params[1].toInt()) }
        .firstOrNull()

    /**
     * The units of a squad rising from a tomb of [civ]: the newest researched unit of every line and how many. Lines that end in the
     * same unit (late in the game) give one group with the sum.
     */
    @Readonly
    fun getSquadGroups(civ: Civilization): List<Pair<BaseUnit, Int>> = civ.getMatchingUniques(UniqueType.TombSquadUnits)
        .mapNotNull { unique -> ArmyAssembly.getBestOfLine(civ, unique.params[1])?.let { it to unique.params[0].toInt() } }
        .groupBy({ it.first }, { it.second })
        .map { (baseUnit, counts) -> baseUnit to counts.sum() }

    /** The owner of [city]'s tomb if the tomb can still wake up: the owner exists, is not defeated and does not own the city */
    @Readonly
    fun getTombOwner(city: City): Civilization? {
        val tomb = city.mechaniteTomb ?: return null
        val owner = city.civ.gameInfo.getCivilizationOrNull(tomb.ownerCivId) ?: return null
        if (owner == city.civ || owner.isDefeated()) return null
        return owner
    }

    /** [city]'s tomb if it can still wake up (see [getTombOwner]), else `null` */
    @Readonly
    fun getActiveTomb(city: City): Tomb? = if (getTombOwner(city) == null) null else city.mechaniteTomb

    /** The chance (%) of the roll at the start of the owner's next turn: grown by the rule's step, 0 at peace */
    @Readonly
    fun getNextChance(city: City): Int {
        val tomb = getActiveTomb(city) ?: return 0
        val owner = getTombOwner(city)!!
        val rule = getRule(owner) ?: return 0
        if (!owner.isAtWarWith(city.civ)) return 0
        return grow(tomb.chance, rule)
    }

    @Readonly
    private fun grow(chance: Int, rule: TombRule): Int = if (chance >= rule.max) chance else minOf(chance + rule.step, rule.max)

    /**
     * The chance [viewer] sees over [city], `null` if it sees none: the tomb's owner, a spectator, or a civilization with a unit
     * that has [UniqueType.DetectsTombs] within its distance of the city.
     */
    @Readonly
    fun getVisibleChance(city: City, viewer: Civilization): Int? {
        val tomb = getActiveTomb(city) ?: return null
        if (viewer.isSpectator || viewer.civID == tomb.ownerCivId || canDetect(city, viewer)) return getNextChance(city)
        return null
    }

    /** Whether [viewer] has a unit with [UniqueType.DetectsTombs] close enough to [city] */
    @Readonly
    fun canDetect(city: City, viewer: Civilization): Boolean {
        val center = city.getCenterTile()
        return viewer.units.getCivUnits().any { unit ->
            unit.hasTile() && unit.getMatchingUniques(UniqueType.DetectsTombs)
                .any { unit.getTile().aerialDistanceTo(center) <= it.params[0].toInt() }
        }
    }

    // endregion
    // region Capture

    /**
     * [city] of [conqueredCiv] is being captured and goes to [receivingCiv] (from
     * [com.unciv.logic.city.managers.CityConquestFunctions], before it changes hands): creates the tomb, keeps it, or removes it
     * when its owner takes the city back.
     */
    fun onCityCaptured(city: City, conqueredCiv: Civilization, receivingCiv: Civilization) {
        val turn = city.civ.gameInfo.turns
        val existing = city.mechaniteTomb
        if (existing != null) {
            if (existing.ownerCivId == receivingCiv.civID) {
                city.mechaniteTomb = null
                Log.info(tag, "Turn %d: %s takes %s back from %s - its %s is gone", turn, receivingCiv.civID, city.name, conqueredCiv.civID, existing)
                return
            }
            Log.info(tag, "Turn %d: %s passes from %s to %s, the %s stays", turn, city.name, conqueredCiv.civID, receivingCiv.civID, existing)
            val owner = city.civ.gameInfo.getCivilizationOrNull(existing.ownerCivId)
            if (owner != null && !owner.isDefeated())
                notifyNewOwner(city, owner, receivingCiv)
            return
        }
        if (receivingCiv == conqueredCiv) return
        val rule = getRule(conqueredCiv) ?: return
        val tomb = Tomb().apply {
            ownerCivId = conqueredCiv.civID
            createdOnTurn = turn
        }
        city.mechaniteTomb = tomb
        Log.info(tag, "Turn %d: %s of %s is captured by %s for %s - a tomb stays under it (%s), squad %s",
            turn, city.name, conqueredCiv.civID, receivingCiv.civID, receivingCiv.civID, rule, describeGroups(getSquadGroups(conqueredCiv)))
        conqueredCiv.addNotification("Our tomb stays under [${city.name}]: while we are at war with [${receivingCiv.civName}], a squad of ours may rise from it",
            LocationAction(city.location), NotificationCategory.War, conqueredCiv.civName)
        notifyNewOwner(city, conqueredCiv, receivingCiv)
    }

    private fun notifyNewOwner(city: City, owner: Civilization, receivingCiv: Civilization) {
        receivingCiv.addNotification("A tomb of the [${owner.civName}] lies under [${city.name}]: while we are at war with them, a squad of theirs may rise from it",
            LocationAction(city.location), NotificationCategory.War, owner.civName)
    }

    // endregion
    // region Turn

    /**
     * Start of [civ]'s turn (see [com.unciv.logic.civilization.managers.TurnManager.startTurn], called after the start of turn of its
     * units, so a squad that rises now keeps no movement): the chance of its tombs grows, rolls
     */
    fun startTurn(civ: Civilization) {
        val cities = civ.gameInfo.getCities().filter { it.mechaniteTomb?.ownerCivId == civ.civID }.toList()
        if (cities.isEmpty()) return
        val turn = civ.gameInfo.turns
        val rule = getRule(civ)
        Log.info(tag, "Turn %d, %s: start of turn, %d tombs under %s, rule %s", turn, civ.civID, cities.size, cities.map { it.name }, rule ?: "none")
        var risen = 0
        for (city in cities) {
            val tomb = city.mechaniteTomb!!
            if (city.civ == civ) {
                city.mechaniteTomb = null
                Log.warn(tag, "Turn %d, %s: %s is ours again, its %s is removed", turn, civ.civID, city.name, tomb)
                continue
            }
            if (rule == null) {
                Log.warn(tag, "Turn %d, %s: the %s under %s sleeps - %s has no tomb unique any more", turn, civ.civID, tomb, city.name, civ.civID)
                continue
            }
            if (!civ.isAtWarWith(city.civ)) {
                Log.info(tag, "Turn %d, %s: the tomb under %s (%s) sleeps - at peace with %s, chance stays %d%%",
                    turn, civ.civID, city.name, city.civ.civID, city.civ.civID, tomb.chance)
                continue
            }
            val before = tomb.chance
            tomb.chance = grow(tomb.chance, rule)
            val roll = roll(city)
            val rises = roll < tomb.chance
            Log.info(tag, "Turn %d, %s: the tomb under %s (%s): chance %d%% -> %d%%, roll %d - %s",
                turn, civ.civID, city.name, city.civ.civID, before, tomb.chance, roll, if (rises) "a squad rises" else "nothing")
            if (rises && rise(city, civ).isNotEmpty()) risen++
        }
        Log.info(tag, "Turn %d, %s: tombs done - %d squads rose", turn, civ.civID, risen)
    }

    /** Deterministic 0..99 roll of [city]'s tomb in this turn */
    @Readonly
    fun roll(city: City): Int {
        val gameInfo = city.civ.gameInfo
        return Random(hashOf(gameInfo.gameId.hashCode(), gameInfo.turns, city.id.hashCode(), "tomb".hashCode())).nextInt(100)
    }

    /** Free land tiles around [city] for the units of a rising squad, nearest first (then by position, the same order everywhere) */
    @Readonly
    fun getSquadTiles(city: City): List<Tile> = city.getCenterTile().getTilesInDistanceRange(1..SQUAD_RADIUS)
        .filter { it.isLand && !it.isImpassible() && !it.isCityCenter() && it.militaryUnit == null && it.civilianUnit == null }
        .sortedWith(compareBy<Tile> { it.aerialDistanceTo(city.getCenterTile()) }.thenBy { it.position.x }.thenBy { it.position.y })
        .toList()

    /**
     * A squad of [owner] rises from the tomb under [city] now: the units appear around the city without movement, a charge hits them,
     * the tomb is empty. Units without a free tile are lost.
     * @return the new units; empty if [owner] has no squad units at all (the tomb stays then)
     */
    fun rise(city: City, owner: Civilization): List<MapUnit> {
        val tomb = city.mechaniteTomb ?: return emptyList()
        val turn = owner.gameInfo.turns
        val groups = getSquadGroups(owner)
        if (groups.isEmpty()) {
            Log.warn(tag, "Turn %d, %s: the tomb under %s cannot raise a squad - no units of its lines are available, it stays", turn, owner.civID, city.name)
            return emptyList()
        }
        Log.info(tag, "Turn %d, %s: a squad rises from the %s under %s (%s): %s", turn, owner.civID, tomb, city.name, city.civ.civID, describeGroups(groups))
        val freeTiles = getSquadTiles(city).toMutableList()
        val placed = ArrayList<MapUnit>()
        var lost = 0
        for ((baseUnit, count) in groups) repeat(count) {
            val unit = placeOnFreeTile(owner, baseUnit, freeTiles, city)
            if (unit == null) lost++ else placed.add(unit)
        }
        city.mechaniteTomb = null

        val charger = tomb.chargedBy?.let { owner.gameInfo.getCivilizationOrNull(it) }
        if (tomb.hasCharge()) for (unit in placed) {
            val before = unit.health
            unit.health = (unit.health - tomb.chargeDamage).coerceAtLeast(1)
            // The squad rises after the start of its units' turn (TurnManager.startTurn), so the status is not counted down before
            // this turn ends: N turn ends without healing, the first one at the end of this turn
            unit.setStatus(HealingBlocks.NO_HEALING, tomb.chargeNoHealingTurns)
            Log.info(tag, "Turn %d, %s: the charge of %s hits %s (id %d) at %s: health %d -> %d, no healing for %d turns",
                turn, owner.civID, tomb.chargedBy, unit.name, unit.id, unit.getTile().position, before, unit.health, tomb.chargeNoHealingTurns)
        }
        Log.info(tag, "Turn %d, %s: squad of the tomb under %s - %d placed (%s), %d lost, charge %s, tomb emptied",
            turn, owner.civID, city.name, placed.size, placed.joinToString { "${it.name} id ${it.id} at ${it.getTile().position}" }, lost,
            if (tomb.hasCharge()) "of ${tomb.chargedBy}" else "none")

        val positions = placed.asSequence().map { it.getTile().position } + city.location
        owner.addNotification("A squad of [${placed.size}] units rose from our tomb under [${city.name}]",
            LocationAction(positions), NotificationCategory.War, owner.civName)
        if (lost > 0)
            owner.addNotification("No room for [$lost] units of the squad - they were lost", LocationAction(city.location), NotificationCategory.War, owner.civName)
        city.civ.addNotification("A squad of the [${owner.civName}] ([${placed.size}] units) rose from the tomb under [${city.name}]!",
            LocationAction(positions), NotificationCategory.War, owner.civName)
        if (tomb.hasCharge() && placed.isNotEmpty()) {
            owner.addNotification("A charge in the tomb hit the squad: [${tomb.chargeDamage}] damage to each unit, no healing for [${tomb.chargeNoHealingTurns}] turns",
                LocationAction(positions), NotificationCategory.War, owner.civName)
            if (charger != null)
                charger.addNotification("Our charge under [${city.name}] hit the squad of the [${owner.civName}]: [${placed.size}] units, [${tomb.chargeDamage}] damage to each",
                    LocationAction(positions), NotificationCategory.War, owner.civName)
        }
        return placed
    }

    /** Places a new [baseUnit] of [owner] on the first of [freeTiles] it can stand on (removing that tile), without movement */
    private fun placeOnFreeTile(owner: Civilization, baseUnit: BaseUnit, freeTiles: MutableList<Tile>, city: City): MapUnit? {
        val turn = owner.gameInfo.turns
        while (freeTiles.isNotEmpty()) {
            val tile = freeTiles.removeAt(0)
            if (tile.militaryUnit != null || tile.civilianUnit != null) continue
            val unit = owner.units.placeUnitNearTile(tile.position, baseUnit) ?: continue
            if (unit.getTile() != tile)
                Log.warn(tag, "Turn %d, %s: %s (id %d) of the squad of %s was meant for %s but stands at %s",
                    turn, owner.civID, unit.name, unit.id, city.name, tile.position, unit.getTile().position)
            freeTiles.remove(unit.getTile())
            unit.currentMovement = 0f
            Log.info(tag, "Turn %d, %s: squad unit %s (id %d) of the tomb under %s placed at %s", turn, owner.civID, unit.name, unit.id, city.name, unit.getTile().position)
            return unit
        }
        Log.warn(tag, "Turn %d, %s: no free tile within %d of %s for %s of the squad, the unit is lost", turn, owner.civID, SQUAD_RADIUS, city.name, baseUnit.name)
        return null
    }

    @Readonly
    private fun describeGroups(groups: List<Pair<BaseUnit, Int>>): String =
        if (groups.isEmpty()) "none" else groups.joinToString { "${it.second} x ${it.first.name}" }

    // endregion
    // region Developer panel

    /** Developer panel: a tomb of [owner] under [city] (replacing one there), as if it had been captured from [owner] */
    fun createForDeveloperPanel(city: City, owner: Civilization): Tomb {
        val tomb = Tomb().apply {
            ownerCivId = owner.civID
            createdOnTurn = city.civ.gameInfo.turns
        }
        city.mechaniteTomb = tomb
        Log.info(tag, "Turn %d: developer panel - %s under %s (%s)", city.civ.gameInfo.turns, tomb, city.name, city.civ.civID)
        return tomb
    }

    /** Developer panel: the next roll of [city]'s tomb is certain (chance 100%, above the rule's maximum) */
    fun makeCertainForDeveloperPanel(city: City): Tomb? {
        val tomb = city.mechaniteTomb ?: return null
        tomb.chance = 100
        Log.info(tag, "Turn %d: developer panel - the %s under %s will raise a squad next turn of its owner at war", city.civ.gameInfo.turns, tomb, city.name)
        return tomb
    }

    // endregion
}
