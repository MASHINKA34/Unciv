package com.unciv.online

import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.battle.ICombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.map.HexMath
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.models.UnitAction
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Unciv Online (after stage 8, Kirill's multiple rocket launcher): the Soviet "Katyusha" fires volleys of rockets,
 * see [UniqueType.FiresRocketVolley]. Since pack 6 of the edits (2026-12-07) the Rocket Artillery of every nation fires the same
 * volleys with 8 rockets instead of 12 - everything here works by the unique, not by the unit.
 *
 * - The target is any explored tile between the minimum and maximum distance, visible or not; one volley per turn,
 *   no normal attacks (`TargetHelper.getAttackableEnemies` is empty for such units).
 * - Precision fire costs no movement to toggle and limits the scatter to the target and its neighbours within 8 tiles of range.
 * - In standard mode the scatter zone around the target depends on the distance, like the dispersion ellipses of the M-13 rockets
 *   (decisions of the user 2026-12-06): up to [NEAR_MAX_DISTANCE] an ellipse stretched along the line of fire,
 *   up to [MIDDLE_MAX_DISTANCE] a circle of radius [CIRCLE_RADIUS], farther an ellipse stretched across the line of fire.
 *   The ellipse axes are radii: [ELLIPSE_LONG] tiles to both sides along the long axis, [ELLIPSE_SHORT] along the short one,
 *   so every zone has about 40 tiles. The zone turns with the direction of the shot.
 * - Every rocket lands on a random tile of the zone (the same tile may be hit several times) and deals exactly the
 *   volley's damage to every enemy (at war, or barbarian) non-air unit there, or to the enemy city on a city center
 *   (never below 1 HP, no capture). Own, allied and neutral units are not hit.
 * - The firing civ gets one summary notification, every hit civ one summary notification - not one per rocket.
 *
 * Every volley (target, zone, each rocket, damage, result), refusal and AI decision is logged with the tag `UncivVolley`.
 */
object RocketVolleys {

    private const val PRECISION_RANGE = 8

    /** The farthest distance of the zone stretched along the line of fire */
    const val NEAR_MAX_DISTANCE = 7
    /** The farthest distance of the round zone; farther the zone is stretched across the line of fire */
    const val MIDDLE_MAX_DISTANCE = 11
    const val CIRCLE_RADIUS = 3
    /** Radius of an elliptic zone along its long axis, in tiles */
    const val ELLIPSE_LONG = 4
    /** Radius of an elliptic zone along its short axis, in tiles */
    const val ELLIPSE_SHORT = 2
    /** Tile centres up to half a tile outside the ellipse still belong to it: the zone then covers whole tiles at its rim
     *  and is about as large as the circle (39-41 tiles against 37) */
    private const val ELLIPSE_TOLERANCE = 0.5f
    private const val HALF_SQRT3 = 0.8660254f

    /** The form of the scatter zone, by the distance of the target, see [getShape]; [description] is translatable and
     *  shown as a parameter, so it has no brackets of its own */
    enum class ZoneShape(val description: String) {
        Precision("a circle of radius 1"),
        AlongFireLine("an ellipse stretched along the line of fire"),
        Circle("a circle of radius 3"),
        AcrossFireLine("an ellipse stretched across the line of fire"),
    }

    /** One [UniqueType.FiresRocketVolley] unique: [rockets] per volley, each dealing [damage], targets [minDistance]..[maxDistance] tiles away */
    class Volley(val rockets: Int, val minDistance: Int, maxRange: Int, val damage: Int, val precision: Boolean) {
        val maxDistance = if (precision) minOf(maxRange, PRECISION_RANGE) else maxRange

        @Readonly
        fun shapeAt(distance: Int) = if (precision) ZoneShape.Precision else getShape(distance)

        override fun toString() = "volley(rockets=$rockets, distance=$minDistance..$maxDistance, damage=$damage)"
    }

    /** What one volley did: the tile every rocket landed on, how many unit and city hits there were and how many units died */
    class VolleyResult(
        val target: Tile, val shape: ZoneShape, val zone: List<Tile>, val rocketTiles: List<Tile>,
        val hits: Int, val kills: Int, val cityHits: Int,
    )

    /** Thrown by [fire] when the volley is refused; the message is translatable */
    class RocketVolleyException(message: String) : Exception(message)

    /** A position relative to a tile centre, in tiles (neighbouring centres are 1 apart): [x] to the right, [y] up */
    class Offset(val x: Float, val y: Float) {
        override fun toString() = "($x, $y)"
    }

    /** Hits one civ took from a volley, for its summary notification */
    private class CivDamage {
        var hits = 0
        var kills = 0
        val positions = LinkedHashSet<com.unciv.logic.map.HexCoord>()
    }

    //region Units and geometry

    @Readonly
    fun firesVolley(unit: MapUnit): Boolean = unit.hasUnique(UniqueType.FiresRocketVolley)

    @Readonly
    fun firesVolley(baseUnit: BaseUnit): Boolean = baseUnit.hasUnique(UniqueType.FiresRocketVolley)

    @Readonly
    fun getVolley(unit: MapUnit): Volley? = unit.getMatchingUniques(UniqueType.FiresRocketVolley).firstOrNull()
        ?.let { Volley(it.params[0].toInt(), it.params[1].toInt(), it.params[2].toInt(), it.params[3].toInt(), unit.precisionVolley) }

    fun getSwitchVolleyAction(unit: MapUnit, @Suppress("UNUSED_PARAMETER") tile: Tile): UnitAction? {
        if (!firesVolley(unit)) return null
        val title = if (unit.precisionVolley) "Switch to standard fire" else UnitActionType.SwitchVolley.value
        return UnitAction(UnitActionType.SwitchVolley, title) {
            unit.precisionVolley = !unit.precisionVolley
            Log.info(OnlineLogTags.volley, "Turn %d, %s: %s (id %d) at %s switched precision=%b, %s, movement %.1f, attacks used %d",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, unit.precisionVolley,
                getVolley(unit), unit.currentMovement, unit.attacksThisTurn)
        }
    }

    @Readonly
    fun getShape(distance: Int): ZoneShape = when {
        distance <= NEAR_MAX_DISTANCE -> ZoneShape.AlongFireLine
        distance <= MIDDLE_MAX_DISTANCE -> ZoneShape.Circle
        else -> ZoneShape.AcrossFireLine
    }

    /**
     * Where the centre of [to] lies seen from the centre of [from], in tiles (neighbouring centres are 1 apart):
     * x to the right, y up. On wrapped maps the nearer copy of [to] counts, so a zone across the date line stays whole.
     */
    @Readonly
    fun getOffset(from: Tile, to: Tile): Offset {
        val tileMap = from.tileMap
        val dx: Float
        val dy: Float
        if (tileMap.mapParameters.worldWrap) {
            val unwrapped = HexMath.getUnwrappedNearestTo(to.position, from.position, tileMap.maxLongitude)
            dx = unwrapped.x - from.position.x
            dy = unwrapped.y - from.position.y
        } else {
            dx = (to.position.x - from.position.x).toFloat()
            dy = (to.position.y - from.position.y).toFloat()
        }
        // HexCoord x points to 10 o'clock and y to 2 o'clock, both one tile long (see HexMath.hex2WorldCoords)
        return Offset(HALF_SQRT3 * (dy - dx), 0.5f * (dx + dy))
    }

    /** The tiles a volley from [from] at [target] may hit, by the distance and the direction of the shot (see [ZoneShape]) */
    @Readonly
    fun getZone(from: Tile, target: Tile, shape: ZoneShape = getShape(from.aerialDistanceTo(target))): List<Tile> {
        if (shape == ZoneShape.Precision) return target.getTilesInDistance(1).toList()
        if (shape == ZoneShape.Circle) return target.getTilesInDistance(CIRCLE_RADIUS).toList()
        val fireLine = getOffset(from, target)
        val length = sqrt(fireLine.x * fireLine.x + fireLine.y * fireLine.y)
        if (length == 0f) return listOf(target)
        val dirX = fireLine.x / length
        val dirY = fireLine.y / length
        val along = (if (shape == ZoneShape.AlongFireLine) ELLIPSE_LONG else ELLIPSE_SHORT) + ELLIPSE_TOLERANCE
        val across = (if (shape == ZoneShape.AlongFireLine) ELLIPSE_SHORT else ELLIPSE_LONG) + ELLIPSE_TOLERANCE
        return target.getTilesInDistance(ELLIPSE_LONG).filter { tile ->
            val offset = getOffset(target, tile)
            val alongPart = (offset.x * dirX + offset.y * dirY) / along
            val acrossPart = (offset.y * dirX - offset.x * dirY) / across
            alongPart * alongPart + acrossPart * acrossPart <= 1f
        }.toList()
    }

    //endregion
    //region Targets

    @Readonly
    private fun isEnemy(attackerCiv: Civilization, civ: Civilization): Boolean = civ != attackerCiv && attackerCiv.isAtWarWith(civ)

    /** The enemy city a rocket landing on [tile] hits - only on a city center, not just conquered */
    @Readonly
    fun getVictimCity(attackerCiv: Civilization, tile: Tile): City? {
        if (!tile.isCityCenter()) return null
        val city = tile.getCity() ?: return null
        return city.takeIf { isEnemy(attackerCiv, it.civ) && !it.hasJustBeenConquered }
    }

    /** The enemy units a rocket landing on [tile] hits: all non-air units of civs at war with [attackerCiv] - none on a city center,
     *  where the city takes the hit */
    @Readonly
    fun getVictimUnits(attackerCiv: Civilization, tile: Tile): List<MapUnit> {
        if (tile.isCityCenter()) return emptyList()
        return tile.getUnits().filter { !it.baseUnit.isAirUnit() && isEnemy(attackerCiv, it.civ) }.toList()
    }

    /** How many things a rocket landing on [tile] would hit */
    @Readonly
    fun countVictims(attackerCiv: Civilization, tile: Tile): Int =
        (if (getVictimCity(attackerCiv, tile) != null) 1 else 0) + getVictimUnits(attackerCiv, tile).size

    //endregion
    //region Firing

    /** Why [unit] cannot fire a volley at [target] now; `null` if it can */
    @Readonly
    fun getCannotFireReason(unit: MapUnit, target: Tile): String? {
        val volley = getVolley(unit) ?: return "This unit cannot fire volleys"
        val distance = unit.getTile().aerialDistanceTo(target)
        if (distance < volley.minDistance) return "Too close: the target must be at least [${volley.minDistance}] tiles away"
        if (distance > volley.maxDistance) return "The target is out of range"
        if (!target.isExplored(unit.civ)) return "The target tile is not explored"
        if (!unit.canAttack()) return "This unit cannot fire any more this turn"
        return null
    }

    /** `true` if [unit] fires volleys and has its attack left this turn */
    @Readonly
    fun canFire(unit: MapUnit): Boolean = firesVolley(unit) && unit.canAttack()

    /** Explored tiles in the volley distance of [unit] */
    @Readonly
    fun getTilesInFireRange(unit: MapUnit): List<Tile> {
        val volley = getVolley(unit) ?: return emptyList()
        val from = unit.getTile()
        return from.getTilesInDistance(volley.maxDistance)
            .filter { from.aerialDistanceTo(it) >= volley.minDistance && it.isExplored(unit.civ) }
            .toList()
    }

    /** The same rockets for the same game, turn, unit, target and attack: reloading the turn does not reroll the volley */
    private fun createRandom(unit: MapUnit, target: Tile): Random {
        val gameInfo = unit.civ.gameInfo
        var seed = gameInfo.gameId.hashCode().toLong()
        seed = seed * 31 + gameInfo.turns
        seed = seed * 31 + unit.id
        seed = seed * 31 + target.position.hashCode()
        seed = seed * 31 + unit.attacksThisTurn
        return Random(seed)
    }

    /**
     * Fires the volley of [unit] at [target]: every rocket lands on a random tile of [getZone] and hits what
     * [getVictimCity] / [getVictimUnits] name there with exactly the volley's damage. Then the unit's attack and movement are
     * settled once, it gets experience if anything was hit (+2, or +3 if a city was hit), and the firing civ and every hit civ
     * get one summary notification.
     * @param random where the rockets land; by default fixed for this game, turn, unit, target and attack
     * @throws RocketVolleyException if [getCannotFireReason] refuses the volley - nothing is changed then
     */
    fun fire(unit: MapUnit, target: Tile, random: Random = createRandom(unit, target)): VolleyResult {
        val civ = unit.civ
        val gameInfo = civ.gameInfo
        val from = unit.getTile()
        Log.debug(OnlineLogTags.volley, "Turn %d, %s: %s (id %d) at %s requests a volley at %s (distance %d)",
            gameInfo.turns, civ.civID, unit.name, unit.id, from.position, target.position, from.aerialDistanceTo(target))

        val reason = getCannotFireReason(unit, target)
        if (reason != null) {
            Log.warn(OnlineLogTags.volley, "Turn %d, %s: %s (id %d) at %s cannot fire a volley at %s (distance %d) - %s " +
                    "(movement=%.1f, attacksThisTurn=%d, explored=%b)",
                gameInfo.turns, civ.civID, unit.name, unit.id, from.position, target.position, from.aerialDistanceTo(target),
                reason, unit.currentMovement, unit.attacksThisTurn, target.isExplored(civ))
            throw RocketVolleyException(reason)
        }

        val volley = getVolley(unit)!!
        val distance = from.aerialDistanceTo(target)
        val shape = volley.shapeAt(distance)
        val zone = getZone(from, target, shape)
        val rocketTiles = List(volley.rockets) { zone[random.nextInt(zone.size)] }
        Log.debug(OnlineLogTags.volley, "Volley of %s (id %d): %s, distance %d, zone %s of %d tiles: %s",
            unit.name, unit.id, volley, distance, shape, zone.size, zone.joinToString(" ") { it.position.toPrettyString() })

        var hits = 0
        var kills = 0
        var cityHits = 0
        var firstVictim: ICombatant? = null
        val damageByCiv = LinkedHashMap<Civilization, CivDamage>()
        val rocketDetails = ArrayList<String>()
        for ((index, tile) in rocketTiles.withIndex()) {
            val city = getVictimCity(civ, tile)
            if (city != null) {
                val combatant = CityCombatant(city)
                if (firstVictim == null) firstVictim = combatant
                val healthBefore = city.health
                combatant.takeDamage(volley.damage)
                hits++
                cityHits++
                damageByCiv.getOrPut(city.civ) { CivDamage() }.apply { this.hits++; positions += tile.position }
                rocketDetails += "#${index + 1} ${tile.position.toPrettyString()}: city ${city.name}(${city.civ.civID}) $healthBefore -> ${city.health}"
                continue
            }
            val victims = getVictimUnits(civ, tile)
            if (victims.isEmpty()) {
                rocketDetails += "#${index + 1} ${tile.position.toPrettyString()}: nothing hit"
                continue
            }
            for (victim in victims) {
                if (firstVictim == null) firstVictim = MapUnitCombatant(victim)
                val healthBefore = victim.health
                val plague = unit.name == "Plague Rocket Artillery"
                Packs.takeAreaDamage(victim, volley.damage + if (plague) 3 else 0, "rocket of ${unit.name}", civ)
                if (plague) UndeadUnits.afterStrike(MapUnitCombatant(unit), MapUnitCombatant(victim))
                val destroyed = victim.isDestroyed || victim.health <= 0
                hits++
                if (destroyed) kills++
                damageByCiv.getOrPut(victim.civ) { CivDamage() }.apply {
                    this.hits++
                    if (destroyed) this.kills++
                    positions += tile.position
                }
                rocketDetails += "#${index + 1} ${tile.position.toPrettyString()}: ${victim.name}(${victim.civ.civID}, id ${victim.id}) " +
                    "$healthBefore -> ${victim.health}" + if (destroyed) ", destroyed" else ""
            }
        }

        RailwayGuns.settleAttack(unit, target)
        val xp = if (cityHits > 0) 3 else 2
        if (firstVictim != null) Battle.addXp(MapUnitCombatant(unit), xp, firstVictim)

        val text = if (hits == 0) "[${unit.name}] fired a volley of [${volley.rockets}] rockets: no targets were hit"
            else "[${unit.name}] fired a volley of [${volley.rockets}] rockets: hits: [$hits], destroyed: [$kills]"
        civ.addNotification(text, LocationAction(target.position, from.position), NotificationCategory.War, unit.name)
        for ((victimCiv, damage) in damageByCiv) {
            victimCiv.addNotification(
                "A volley of [${unit.name}] of [${civ.civName}] hit us [${damage.hits}] times, units lost: [${damage.kills}]",
                LocationAction(damage.positions.asSequence()), NotificationCategory.War, unit.name, NotificationIcon.War)
        }

        Log.info(OnlineLogTags.volley, "Turn %d, %s: %s (id %d) at %s fired %s at %s (distance %d, visible=%b), zone %s of %d tiles: " +
                "hits=%d (cities %d), destroyed=%d, hit civs %s, xp %s, movement left %.1f; rockets: %s",
            gameInfo.turns, civ.civID, unit.name, unit.id, from.position, volley, target.position, distance, target.isVisible(civ),
            shape, zone.size, hits, cityHits, kills, damageByCiv.keys.joinToString { it.civID },
            if (firstVictim != null) "+$xp -> ${unit.promotions.XP}" else "none", unit.currentMovement, rocketDetails.joinToString("; "))
        return VolleyResult(target, shape, zone, rocketTiles, hits, kills, cityHits)
    }

    //endregion
    //region AI

    /**
     * For AI and automated units: fires a volley at the tile whose zone holds the most visible enemies, if any are in reach.
     * Only visible tiles count - the AI does not know what is hidden. @return `true` if it fired
     */
    fun aiTryVolley(unit: MapUnit): Boolean {
        if (!canFire(unit)) return false
        val civ = unit.civ
        val volley = getVolley(unit) ?: return false
        val from = unit.getTile()
        val enemyCounts = from.getTilesInDistance(volley.maxDistance + ELLIPSE_LONG)
            .filter { it.isVisible(civ) }
            .associateWith { countVictims(civ, it) }
            .filterValues { it > 0 }
        if (enemyCounts.isEmpty()) return false

        var best: Tile? = null
        var bestExpected = 0f
        val candidates = enemyCounts.keys.asSequence()
            .flatMap { sequenceOf(it) + it.neighbors }
            .distinct()
            .filter { getCannotFireReason(unit, it) == null }
        for (candidate in candidates) {
            val zone = getZone(from, candidate, volley.shapeAt(from.aerialDistanceTo(candidate)))
            val expected = zone.sumOf { enemyCounts[it] ?: 0 } * volley.rockets.toFloat() / zone.size
            if (expected > bestExpected) {
                best = candidate
                bestExpected = expected
            }
        }
        if (best == null) {
            Log.debug(OnlineLogTags.volley, "Turn %d, %s AI: %s (id %d) at %s sees %d enemy tiles, none in volley range",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, from.position, enemyCounts.size)
            return false
        }
        Log.info(OnlineLogTags.volley, "Turn %d, %s AI: %s (id %d) at %s fires at %s, expected hits %.1f (%d visible enemy tiles)",
            civ.gameInfo.turns, civ.civID, unit.name, unit.id, from.position, best.position, bestExpected, enemyCounts.size)
        return try {
            fire(unit, best)
            true
        } catch (ex: RocketVolleyException) {
            Log.warn(OnlineLogTags.volley, "Turn %d, %s AI: volley of %s (id %d) at %s refused: %s",
                civ.gameInfo.turns, civ.civID, unit.name, unit.id, best.position, ex.message)
            false
        }
    }

    //endregion
}
