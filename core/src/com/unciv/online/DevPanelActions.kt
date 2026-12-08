package com.unciv.online

import com.unciv.logic.GameInfo
import com.unciv.logic.city.City
import com.unciv.logic.city.CityFlags
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.RoadStatus
import com.unciv.logic.map.tile.Tile
import com.unciv.models.Spy
import com.unciv.models.stats.Stat
import com.unciv.utils.Log

/**
 * Unciv Online: the actions of the developer panel ([com.unciv.ui.screens.devconsole.DevPanelPopup]) on the game state.
 * UI-free so it can be tested.
 *
 * Every successful action is logged (tag `UncivDevPanel`) and reported to all human players of the game as the notification
 * "[civ] (developer panel): [what was done]", linked to the tile when there is one. The changes are part of the game state,
 * so they reach the server with the acting player's turn - the panel only allows actions in the player's own turn.
 *
 * Invalid input throws [DevPanelException] with a translatable message, nothing is changed then.
 *
 * @param actor the civilization of the player using the panel (named in notifications)
 */
class DevPanelActions(private val gameInfo: GameInfo, private val actor: Civilization) {

    class DevPanelException(message: String) : Exception(message)

    companion object {
        const val NOTIFICATION_ICON = "OtherIcons/Settings"
        const val FORT = "Fort"
    }

    private val ruleset get() = gameInfo.ruleset

    private fun fail(message: String, logDetails: String): Nothing {
        Log.warn(OnlineLogTags.devPanel, "Turn %d, %s: action refused - %s", gameInfo.turns, actor.civID, logDetails)
        throw DevPanelException(message)
    }

    private fun Tile.label() = "${position.x},${position.y}"

    //region Units

    fun spawnUnit(civ: Civilization, unitName: String, tile: Tile): MapUnit {
        val baseUnit = ruleset.units[unitName] ?: fail("Unknown unit", "unknown unit '$unitName'")
        val unit = civ.units.placeUnitNearTile(tile.position, baseUnit)
            ?: fail("No free tile for this unit nearby", "no place for $unitName of ${civ.civID} near ${tile.position}")
        record("created unit [$unitName] for [${civ.civName}] at [${unit.getTile().label()}]", unit.getTile(),
            "spawnUnit unit=$unitName civ=${civ.civID} requestedTile=${tile.position} placedAt=${unit.getTile().position} unitId=${unit.id}")
        return unit
    }

    fun removeUnit(unit: MapUnit) {
        val tile = unit.getTile()
        val details = "removeUnit unit=${unit.name} civ=${unit.civ.civID} tile=${tile.position} unitId=${unit.id}"
        unit.destroy()
        record("removed unit [${unit.name}] of [${unit.civ.civName}] at [${tile.label()}]", tile, details)
    }

    /** Pack 3: kills [unit] as damage would (reanimation and revival apply), unlike [removeUnit] */
    fun killUnit(unit: MapUnit) {
        val tile = unit.getTile()
        val details = "killUnit unit=${unit.name} civ=${unit.civ.civID} tile=${tile.position} unitId=${unit.id} health=${unit.health}"
        unit.takeDamage(unit.health)
        record("killed unit [${unit.name}] of [${unit.civ.civName}] at [${tile.label()}]", tile, details)
    }

    /** Pack 3: every pending revival of [civ] happens at the start of its next turn. @return how many are waiting */
    fun shortenRevivals(civ: Civilization): Int {
        val count = Revival.shortenAll(civ)
        if (count == 0) fail("[${civ.civName}] has no units waiting to rise again", "shortenRevivals civ=${civ.civID}: none pending")
        record("[$count] units of [${civ.civName}] will rise again next turn", null,
            "shortenRevivals civ=${civ.civID} pending=${civ.revivals.pending}")
        return count
    }

    fun healUnit(unit: MapUnit) {
        val before = unit.health
        unit.health = 100
        record("healed unit [${unit.name}] of [${unit.civ.civName}]", unit.getTile(),
            "healUnit unit=${unit.name} civ=${unit.civ.civID} health=$before->100")
    }

    fun addXp(unit: MapUnit, amount: Int) {
        if (amount <= 0) fail("Enter a positive number", "addXp amount=$amount")
        val before = unit.promotions.XP
        unit.promotions.XP += amount
        record("gave [$amount] XP to unit [${unit.name}] of [${unit.civ.civName}]", unit.getTile(),
            "addXp unit=${unit.name} civ=${unit.civ.civID} xp=$before->${unit.promotions.XP}")
    }

    fun restoreMovement(unit: MapUnit) {
        val before = unit.currentMovement
        unit.currentMovement = unit.getMaxMovement().toFloat()
        unit.attacksThisTurn = 0
        unit.freePillagesUsed = 0
        record("restored movement of unit [${unit.name}] of [${unit.civ.civName}]", unit.getTile(),
            "restoreMovement unit=${unit.name} civ=${unit.civ.civID} movement=$before->${unit.currentMovement}")
    }

    //endregion
    //region Cities

    fun foundCity(civ: Civilization, tile: Tile): City {
        if (!civ.isMajorCiv && !civ.isCityState) fail("Cities can only be founded for nations and city-states", "foundCity civ=${civ.civID} is neither")
        if (tile.isCityCenter()) fail("This tile already has a city", "foundCity tile=${tile.position} is a city center")
        if (tile.isWater || tile.isImpassible()) fail("A city cannot be founded on this tile", "foundCity tile=${tile.position} water=${tile.isWater}")
        civ.addCity(tile.position)
        val city = tile.getCity() ?: fail("A city cannot be founded on this tile", "foundCity tile=${tile.position}: no city after addCity")
        record("founded city [${city.name}] for [${civ.civName}] at [${tile.label()}]", tile,
            "foundCity civ=${civ.civID} city=${city.name} tile=${tile.position}")
        return city
    }

    fun removeCity(city: City) {
        val tile = city.getCenterTile()
        val details = "removeCity city=${city.name} civ=${city.civ.civID} tile=${tile.position}"
        val civName = city.civ.civName
        city.destroyCity(overrideSafeties = true)
        record("removed city [${city.name}] of [$civName]", tile, details)
    }

    /**
     * Stage 7: blows the city up like a captured city with a Fusion Reactor ([FusionDetonation]) - with its own explosives,
     * or with 50 damage within 1 tile when it has none. The city stays.
     */
    fun detonateCity(city: City): FusionDetonation.Result {
        val tile = city.getCenterTile()
        val result = FusionDetonation.detonateForDeveloperPanel(city)
        record("detonated the city [${city.name}] of [${city.civ.civName}]", tile,
            "detonateCity city=${city.name} civ=${city.civ.civID} damage=${result.damage} radius=${result.radius} " +
                "unitsHit=${result.unitsHit} unitsKilled=${result.unitsKilled} tilesPillaged=${result.tilesPillaged} source=${result.source}")
        return result
    }

    /** Pack 4: a tomb of the Mechanites (the first other living civilization whose cities leave tombs) under [city] */
    fun createTomb(city: City): MechaniteTombs.Tomb {
        val owner = gameInfo.civilizations.firstOrNull { it != city.civ && !it.isDefeated() && MechaniteTombs.getRule(it) != null }
            ?: fail("No other nation leaves tombs (the Mechanites)", "createTomb city=${city.name} civ=${city.civ.civID}: no other civ with a tomb unique")
        val tomb = MechaniteTombs.createForDeveloperPanel(city, owner)
        record("created a tomb of [${owner.civName}] under [${city.name}]", city.getCenterTile(),
            "createTomb city=${city.name} civ=${city.civ.civID} tomb=$tomb")
        return tomb
    }

    /** Pack 4: removes the tomb under [city] */
    fun removeTomb(city: City) {
        val tomb = city.mechaniteTomb ?: fail("There is no tomb under [${city.name}]", "removeTomb city=${city.name}: no tomb")
        city.mechaniteTomb = null
        record("removed the tomb under [${city.name}]", city.getCenterTile(), "removeTomb city=${city.name} civ=${city.civ.civID} tomb=$tomb")
    }

    /** Pack 4: the squad rises from the tomb under [city] at the next turn of its owner at war (chance 100%) */
    fun makeTombCertain(city: City) {
        val tomb = MechaniteTombs.makeCertainForDeveloperPanel(city)
            ?: fail("There is no tomb under [${city.name}]", "makeTombCertain city=${city.name}: no tomb")
        record("the squad rises from the tomb under [${city.name}] next turn", city.getCenterTile(),
            "makeTombCertain city=${city.name} civ=${city.civ.civID} tomb=$tomb")
    }

    /** Adds the building, or one more copy of a repeatable one */
    fun addBuilding(city: City, buildingName: String) {
        val building = ruleset.buildings[buildingName] ?: fail("Unknown building", "unknown building '$buildingName'")
        val constructions = city.cityConstructions
        if (constructions.isBuilt(buildingName) && !building.isRepeatable())
            fail("This building is already built", "addBuilding $buildingName already built in ${city.name}")
        constructions.addBuilding(building)
        record("added building [$buildingName] in [${city.name}]", city.getCenterTile(),
            "addBuilding city=${city.name} civ=${city.civ.civID} building=$buildingName count=${constructions.getBuiltCount(buildingName)}")
    }

    /** Removes the building, or one copy of a repeatable one */
    fun removeBuilding(city: City, buildingName: String) {
        val building = ruleset.buildings[buildingName] ?: fail("Unknown building", "unknown building '$buildingName'")
        val constructions = city.cityConstructions
        if (!constructions.isBuilt(buildingName)) fail("This building is not built in the city", "removeBuilding $buildingName not built in ${city.name}")
        constructions.removeBuildingCopy(building)
        record("removed building [$buildingName] in [${city.name}]", city.getCenterTile(),
            "removeBuilding city=${city.name} civ=${city.civ.civID} building=$buildingName countLeft=${constructions.getBuiltCount(buildingName)}")
    }

    //endregion
    //region Civilizations

    /** Gold, culture, science or faith; a negative [amount] takes it away */
    fun addStat(civ: Civilization, stat: Stat, amount: Int) {
        if (amount == 0) fail("Enter a positive number", "addStat amount=0")
        if (stat !in Stat.statsWithCivWideField) fail("This stat cannot be given", "addStat stat=$stat not civ-wide")
        civ.addStat(stat, amount)
        val action = if (amount > 0) "gave [$amount] [${stat.name}] to [${civ.civName}]" else "took [${-amount}] [${stat.name}] from [${civ.civName}]"
        record(action, null, "addStat civ=${civ.civID} stat=$stat amount=$amount")
    }

    /** Stockpiled resources go into the stockpile, all others into the permanent [Civilization.developerResourceSupply]; negative takes away */
    fun addResource(civ: Civilization, resourceName: String, amount: Int) {
        if (amount == 0) fail("Enter a positive number", "addResource amount=0")
        val resource = ruleset.tileResources[resourceName] ?: fail("Unknown resource", "unknown resource '$resourceName'")
        val where: String
        if (resource.isStockpiled) {
            civ.gainStockpiledResource(resource, amount)
            where = "stockpile=${civ.resourceStockpiles[resourceName]}"
        } else {
            civ.developerResourceSupply.add(resourceName, amount)
            if (civ.developerResourceSupply[resourceName] == 0) civ.developerResourceSupply.remove(resourceName)
            where = "developerSupply=${civ.developerResourceSupply[resourceName]}"
        }
        civ.cache.updateCivResources()
        val action = if (amount > 0) "gave [$amount] [$resourceName] to [${civ.civName}]" else "took [${-amount}] [$resourceName] from [${civ.civName}]"
        record(action, null, "addResource civ=${civ.civID} resource=$resourceName amount=$amount $where total=${civ.getResourceAmount(resourceName)}")
    }

    /** Pack 7: puts a strategic resource straight into the reserve units are paid from (up to its limit); negative takes away */
    fun addToReserve(civ: Civilization, resourceName: String, amount: Int) {
        if (amount == 0) fail("Enter a positive number", "addToReserve amount=0")
        val resource = ruleset.tileResources[resourceName] ?: fail("Unknown resource", "unknown resource '$resourceName'")
        if (!ResourceReserve.isReserveResource(resource))
            fail("Only strategic resources have a stockpile for units", "addToReserve $resourceName is not a reserve resource")
        val before = civ.resourceReserve[resourceName]
        val changed = ResourceReserve.add(civ, resourceName, amount)
        val action = if (amount > 0) "put [$changed] [$resourceName] into the stockpile of [${civ.civName}]"
            else "took [${-changed}] [$resourceName] from the stockpile of [${civ.civName}]"
        record(action, null, "addToReserve civ=${civ.civID} resource=$resourceName asked=$amount changed=$changed " +
            "reserve $before -> ${civ.resourceReserve[resourceName]} (limit ${ResourceReserve.CAP})")
    }

    fun addTechnology(civ: Civilization, techName: String) {
        if (techName !in ruleset.technologies) fail("Unknown technology", "unknown tech '$techName'")
        if (civ.tech.isResearched(techName)) fail("Already researched", "addTechnology ${civ.civID} already has $techName")
        civ.tech.addTechnology(techName, false)
        civ.popupAlerts.clear()
        record("gave technology [$techName] to [${civ.civName}]", null, "addTechnology civ=${civ.civID} tech=$techName")
    }

    fun removeTechnology(civ: Civilization, techName: String) {
        if (techName !in ruleset.technologies) fail("Unknown technology", "unknown tech '$techName'")
        if (!civ.tech.isResearched(techName)) fail("Not researched", "removeTechnology ${civ.civID} does not have $techName")
        civ.tech.techsResearched.removeAll { it == techName } // as the console does: researchable techs can be there several times
        civ.tech.setTransients(civ)
        civ.cache.updateSightAndResources()
        record("took technology [$techName] from [${civ.civName}]", null, "removeTechnology civ=${civ.civID} tech=$techName")
    }

    fun addAllTechnologies(civ: Civilization) {
        val missing = ruleset.technologies.keys.filter { !civ.tech.isResearched(it) }
        for (tech in missing) civ.tech.addTechnology(tech, false)
        civ.popupAlerts.clear()
        civ.cache.updateSightAndResources()
        record("gave all technologies to [${civ.civName}]", null, "addAllTechnologies civ=${civ.civID} added=${missing.size}")
    }

    fun declareWar(civ: Civilization, otherCiv: Civilization) {
        checkTwoLivingCivs(civ, otherCiv)
        if (civ.knows(otherCiv) && civ.isAtWarWith(otherCiv)) fail("They are already at war", "declareWar ${civ.civID}/${otherCiv.civID} already at war")
        civ.getDiplomacyManagerOrMeet(otherCiv).declareWar(DeclareWarReason(WarType.DirectWar))
        record("declared war between [${civ.civName}] and [${otherCiv.civName}]", null, "declareWar civ=${civ.civID} other=${otherCiv.civID}")
    }

    fun makePeace(civ: Civilization, otherCiv: Civilization) {
        checkTwoLivingCivs(civ, otherCiv)
        if (!civ.knows(otherCiv) || !civ.isAtWarWith(otherCiv)) fail("They are not at war", "makePeace ${civ.civID}/${otherCiv.civID} not at war")
        civ.getDiplomacyManager(otherCiv)!!.makePeace()
        record("made peace between [${civ.civName}] and [${otherCiv.civName}]", null, "makePeace civ=${civ.civID} other=${otherCiv.civID}")
    }

    private fun checkTwoLivingCivs(civ: Civilization, otherCiv: Civilization) {
        if (civ == otherCiv) fail("Choose two different sides", "diplomacy with itself: ${civ.civID}")
        if (civ.isDefeated() || otherCiv.isDefeated()) fail("Both sides must be alive", "diplomacy with a defeated civ: ${civ.civID}/${otherCiv.civID}")
        if (civ.isSpectator || otherCiv.isSpectator) fail("Both sides must be alive", "diplomacy with a spectator")
    }

    //endregion
    //region Tiles

    fun removeImprovement(tile: Tile) {
        val improvement = tile.improvement ?: fail("There is no improvement on this tile", "removeImprovement tile=${tile.position}: none")
        if (tile.isCityCenter()) fail("The city center cannot be removed this way", "removeImprovement tile=${tile.position}: city center")
        tile.removeImprovement()
        tile.getCity()?.reassignPopulation()
        record("removed improvement [$improvement] at [${tile.label()}]", tile, "removeImprovement tile=${tile.position} improvement=$improvement")
    }

    /**
     * Lays a Railroad on [tile], or removes the road if it already has an unpillaged Railroad.
     * Works without the Railroad technology. City connections of every civ are recalculated afterwards.
     * @return `true` if a Railroad was laid, `false` if it was removed
     */
    fun toggleRailroad(tile: Tile): Boolean {
        if (!tile.isLand) fail("A railroad cannot be laid on water", "toggleRailroad tile=${tile.position}: water")
        if (tile.isCityCenter()) fail("The city center cannot be changed this way", "toggleRailroad tile=${tile.position}: city center")
        val before = tile.roadStatus
        val laid = !(before == RoadStatus.Railroad && !tile.roadIsPillaged)
        if (laid) tile.setRoadStatus(RoadStatus.Railroad, tile.getOwner() ?: actor)
        else tile.removeRoad()
        for (civ in gameInfo.civilizations)
            if (civ.isAlive() && !civ.isSpectator) civ.cache.updateCitiesConnectedToCapital()
        if (laid) record("laid a railroad at [${tile.label()}]", tile, "toggleRailroad tile=${tile.position} before=$before pillaged=${tile.roadIsPillaged} -> Railroad")
        else record("removed the railroad at [${tile.label()}]", tile, "toggleRailroad tile=${tile.position} before=$before -> None")
        return laid
    }

    /**
     * Stage 4: puts a Fort (an air base for 4 air units, see [AirBases]) on [tile], or removes it if the tile has one.
     * Works without the Engineering technology and replaces any other improvement.
     * @return `true` if a Fort was put, `false` if it was removed
     */
    fun toggleFort(tile: Tile): Boolean {
        if (!tile.isLand) fail("A fort cannot be built on water", "toggleFort tile=${tile.position}: water")
        if (tile.isCityCenter()) fail("The city center cannot be changed this way", "toggleFort tile=${tile.position}: city center")
        if (gameInfo.ruleset.tileImprovements[FORT] == null) fail("There is no Fort in this ruleset", "toggleFort: no $FORT")
        val before = tile.improvement
        val put = before != FORT
        if (put) tile.setImprovement(FORT, tile.getOwner() ?: actor)
        else tile.removeImprovement()
        tile.getCity()?.reassignPopulation()
        if (put) record("built a fort at [${tile.label()}]", tile, "toggleFort tile=${tile.position} before=$before -> $FORT, airBaseCapacity=${AirBases.getCapacity(tile)}")
        else record("removed the fort at [${tile.label()}]", tile, "toggleFort tile=${tile.position} before=$before -> none, based air units left=${AirBases.getBasedUnits(tile).size}")
        return put
    }

    //region Mines (stage 6)

    /** Lays a mine of [civ] on [tile] - any land tile but city centers and impassable terrain, even under a foreign unit (it goes off
     *  only when somebody enters), see [Mines] */
    fun layMine(civ: Civilization, tile: Tile) {
        if (!Mines.canHoldMine(tile))
            fail("A mine cannot lie on this tile", "layMine tile=${tile.position} land=${tile.isLand} cityCenter=${tile.isCityCenter()} impassable=${tile.isImpassible()}")
        if (tile.mineOwner != null) fail("There is already a mine on this tile", "layMine tile=${tile.position}: mine of ${tile.mineOwner}")
        tile.mineOwner = civ.civID
        record("laid a mine of [${civ.civName}] at [${tile.label()}]", tile,
            "layMine civ=${civ.civID} tile=${tile.position} territory=${tile.getOwner()?.civID} units=${tile.getUnits().map { it.name + "/" + it.civ.civID }.toList()}")
    }

    fun removeMine(tile: Tile) {
        val ownerId = tile.mineOwner ?: fail("There is no mine on this tile", "removeMine tile=${tile.position}: none")
        tile.mineOwner = null
        val ownerName = gameInfo.getCivilizationOrNull(ownerId)?.civName ?: ownerId
        record("removed the mine of [$ownerName] at [${tile.label()}]", tile, "removeMine tile=${tile.position} owner=$ownerId")
    }

    /** Switches [Civilization.developerShowsAllMines] of the acting civ
     *  @return `true` if it sees all mines now */
    fun toggleShowAllMines(): Boolean {
        actor.developerShowsAllMines = !actor.developerShowsAllMines
        val mines = gameInfo.tileMap.values.count { it.mineOwner != null }
        if (actor.developerShowsAllMines) record("now sees all mines ([$mines] on the map)", null, "toggleShowAllMines -> on, mines on the map=$mines")
        else record("no longer sees all mines", null, "toggleShowAllMines -> off, mines on the map=$mines")
        return actor.developerShowsAllMines
    }

    /** Gives a sapper back all the mines it can hold */
    fun refillMines(unit: MapUnit) {
        if (!Mines.isSapper(unit)) fail("This unit cannot lay mines", "refillMines unit=${unit.name} is no sapper")
        val before = Mines.getStock(unit)
        unit.minesSpent = 0
        record("refilled the mines of [${unit.name}] of [${unit.civ.civName}]", unit.getTile(),
            "refillMines unit=${unit.name} civ=${unit.civ.civID} unitId=${unit.id} stock=$before->${Mines.getStock(unit)}/${Mines.getCapacity(unit)}")
    }

    //endregion

    //region Spies (stage 5)

    private fun requireEspionage(civ: Civilization) {
        if (!gameInfo.isEspionageEnabled()) fail("Espionage is disabled in this game", "espionage disabled, civ=${civ.civID}")
        if (!civ.isMajorCiv) fail("Only for major civilizations", "spies for non-major civ ${civ.civID}")
    }

    private fun livingSpies(civ: Civilization) = civ.espionageManager.spyList.filter { it.isAlive() }

    fun giveSpy(civ: Civilization): Spy {
        requireEspionage(civ)
        val spy = civ.espionageManager.addSpy()
        spy.addNotification("We have recruited [${spy.name}] as a spy!")
        record("gave a spy [${spy.name}] to [${civ.civName}]", null,
            "giveSpy civ=${civ.civID} spy=${spy.name} rank=${spy.rank} spies=${civ.espionageManager.spyList.size}")
        return spy
    }

    /** Moving, establishing a network and preparing an operation end with the civ's next turn end */
    fun finishSpyCountdowns(civ: Civilization): Int {
        requireEspionage(civ)
        val spies = livingSpies(civ).filter { it.action.hasCountdownTurns && it.turnsRemainingForAction > 1 }
        if (spies.isEmpty()) fail("No spy is moving, establishing a network or preparing an operation", "finishSpyCountdowns: nothing for ${civ.civID}")
        val details = spies.joinToString { "${it.name}:${it.action}:${it.turnsRemainingForAction}" }
        for (spy in spies) spy.setTurnsRemainingForDevPanel(1)
        record("shortened spy countdowns of [${civ.civName}] to 1 turn ([${spies.size}] spies)", null,
            "finishSpyCountdowns civ=${civ.civID} spies(name:action:turnsBefore)=[$details]")
        return spies.size
    }

    fun resetSpyCooldowns(civ: Civilization): Int {
        requireEspionage(civ)
        val spies = livingSpies(civ).filter { it.operationCooldown > 0 }
        if (spies.isEmpty()) fail("No spy has an operation cooldown", "resetSpyCooldowns: nothing for ${civ.civID}")
        val details = spies.joinToString { "${it.name}:${it.operationCooldown}" }
        for (spy in spies) spy.operationCooldown = 0
        record("reset operation cooldowns of [${civ.civName}] ([${spies.size}] spies)", null,
            "resetSpyCooldowns civ=${civ.civID} spies(name:cooldownBefore)=[$details]")
        return spies.size
    }

    fun levelUpSpies(civ: Civilization): Int {
        requireEspionage(civ)
        val maxRank = ruleset.modOptions.constants.maxSpyRank
        val spies = livingSpies(civ).filter { it.rank < maxRank }
        if (spies.isEmpty()) fail("All spies already have the highest rank", "levelUpSpies: nothing for ${civ.civID}")
        val details = spies.joinToString { "${it.name}:${it.rank}" }
        for (spy in spies) spy.levelUpSpy()
        record("raised spy ranks of [${civ.civName}] ([${spies.size}] spies)", null,
            "levelUpSpies civ=${civ.civID} spies(name:rankBefore)=[$details]")
        return spies.size
    }

    /** Effects of spy operations in all cities of the game run out at the next turn start of their owners */
    fun shortenSpyEffects(): Int {
        val flags = listOf(CityFlags.SabotagedProduction, CityFlags.GarrisonDestroyed, CityFlags.GarrisonRecovering)
        val changed = mutableListOf<String>()
        for (city in gameInfo.getCities()) {
            for (flag in flags) {
                if (!city.hasFlag(flag) || city.getFlag(flag) <= 1) continue
                changed += "${city.name}(${city.civ.civID}):$flag:${city.getFlag(flag)}"
                city.setFlag(flag, 1)
            }
        }
        if (changed.isEmpty()) fail("No city has effects of spy operations", "shortenSpyEffects: nothing to shorten")
        record("shortened spy effects in cities to 1 turn ([${changed.size}] effects)", null,
            "shortenSpyEffects effects(city:flag:turnsBefore)=$changed")
        return changed.size
    }

    //endregion

    /** A command typed into the console of a developer mode game (panel field or the console popup) */
    fun reportConsoleCommand(command: String, tile: Tile?) {
        // Square brackets would be taken for translation placeholders in the notification
        val shown = command.replace('[', '(').replace(']', ')')
        record("ran console command [$shown]", tile, "console command='$command' selectedTile=${tile?.position}")
    }

    private fun record(action: String, tile: Tile?, logDetails: String) {
        Log.info(OnlineLogTags.devPanel, "Turn %d, %s (player %s): %s", gameInfo.turns, actor.civID, actor.playerId, logDetails)
        val text = "[${actor.civName}] (developer panel): [$action]"
        var notified = 0
        for (civ in gameInfo.civilizations) {
            if (!civ.isHuman() || civ.isSpectator) continue
            if (tile != null) civ.addNotification(text, LocationAction(tile.position), NotificationCategory.General, NOTIFICATION_ICON)
            else civ.addNotification(text, NotificationCategory.General, NOTIFICATION_ICON)
            notified++
        }
        Log.debug(OnlineLogTags.devPanel, "Notified %d human players: %s", notified, text)
    }
}
