package com.unciv.logic.automation.unit

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.RelationshipLevel
import com.unciv.models.Spy
import com.unciv.models.SpyAction
import com.unciv.online.OnlineLogTags
import com.unciv.online.SpyOperations
import com.unciv.utils.Log
import kotlin.random.Random

class EspionageAutomation(val civInfo: Civilization) {
    private val civsToStealFrom: List<Civilization> by lazy {
        civInfo.getKnownCivs().filter {otherCiv -> otherCiv.isMajorCiv
            && otherCiv.cities.any { it.getCenterTile().isExplored(civInfo) && civInfo.espionageManager.getSpyAssignedToCity(it) == null }
            && civInfo.espionageManager.getTechsToSteal(otherCiv).isNotEmpty() }.toList()
    }

    private val getCivsToStealFromSorted: List<Civilization> =
        civsToStealFrom.sortedBy { otherCiv -> civInfo.espionageManager.spyList
            .count { it.isDoingWork() && it.getCityOrNull()?.civ == otherCiv }
        }

    private val cityStatesToRig: List<Civilization> by lazy {
        civInfo.getKnownCivs().filter { otherCiv -> otherCiv.isMinorCiv && otherCiv.knows(civInfo) && !civInfo.isAtWarWith(otherCiv) }.toList()
    }

    fun automateSpies() {
        val spies = civInfo.espionageManager.spyList
        spies.forEach { automateOperation(it) } // Unciv Online, stage 5: sabotage enemies at war
        val spiesToMove = spies.filter { it.isAlive() && !it.isDoingWork() }
        for (spy in spiesToMove) {
            val randomSeed = spies.size + spies.indexOf(spy) + civInfo.gameInfo.turns
            val randomAction = Random(randomSeed).nextInt(10)

            // Try each operation based on the random value and the success rate
            // If an operation was not successfull try the next one
            val capital = civInfo.getCapital()
            when {
                capital != null && spies.none { it.getCityOrNull() == capital } -> {
                    spy.moveTo(capital)
                    continue
                }
                // Unciv Online, stage 5: at war a spy stays in an enemy city (waiting for its next operation)
                // and idle spies go to enemy cities first
                spy.getCityOrNull()?.let { isEnemyCityAtWar(it) } == true -> continue
                automateSpyToEnemyCity(spy) -> continue
                randomAction <= 7 && automateSpyStealTech(spy) -> continue
                randomAction <= 9 && automateSpyRigElection(spy) -> continue
                automateSpyCounterInteligence(spy) -> continue
                // We might have been doing counter intelligence and wanted to look for something better
                spy.isDoingWork() -> continue
                // Retry initial operations one more time, without the randomAction check
                automateSpyStealTech(spy) -> continue
                automateSpyRigElection(spy) -> continue
            }
            // There is nothing for our spy to do, put it in a random city
            val chosenCity = civInfo.gameInfo.getCities().filter { spy.canMoveTo(it) }
                .maxByOrNull { it.cityStats.currentCityStats.science }
            spy.moveTo(chosenCity)
        }
        spies.forEach { checkIfShouldStageCoup(it) }
    }

    /**
     * Moves the spy to a city that we can steal a tech from
     */
    private fun automateSpyStealTech(spy: Spy): Boolean {
        if (civsToStealFrom.isEmpty()) return false
        // We want to move the spy to the city with the highest science generation
        // Players can't usually figure this out so lets do highest population instead
        val cityToMoveTo = getCivsToStealFromSorted.first().cities.filter { spy.canMoveTo(it) }
            .maxByOrNull { it.population.population }
        spy.moveTo(cityToMoveTo)
        return cityToMoveTo != null
    }

    /**
     * Moves the spy to a random city-state
     */
    private fun automateSpyRigElection(spy: Spy): Boolean {
        val cityToMoveTo = cityStatesToRig.flatMap { it.cities }
            .filter { !it.isBeingRazed && spy.canMoveTo(it)
                    && (it.civ.getDiplomacyManager(civInfo)!!.getInfluence() < 150 || it.civ.allyCiv != civInfo) }
            .maxByOrNull { it.civ.getDiplomacyManager(civInfo)!!.getInfluence() }
        spy.moveTo(cityToMoveTo)
        return cityToMoveTo != null
    }
    
    

    /**
     * Moves the spy to a random city of ours
     */
    private fun automateSpyCounterInteligence(spy: Spy): Boolean {
        val cityToMoveTo = civInfo.cities.filter { spy.canMoveTo(it) }
            .maxByOrNull { it.cityStats.currentCityStats.science }
        if (cityToMoveTo == null) return false
        spy.moveTo(cityToMoveTo)
        return true
    }

    /** Unciv Online, stage 5: a city of a major civ we are at war with */
    private fun isEnemyCityAtWar(city: City): Boolean = city.civ != civInfo && city.civ.isMajorCiv && civInfo.isAtWarWith(city.civ)

    /**
     * Unciv Online, stage 5: at war, a spy with a network in an enemy city and no cooldown destroys its garrison
     * (if it may be targeted), otherwise sabotages it. At peace nothing changes (stealing tech).
     */
    private fun automateOperation(spy: Spy) {
        if (!spy.isAlive()) return
        val city = spy.getCityOrNull() ?: return
        if (!isEnemyCityAtWar(city)) return
        if (spy.action != SpyAction.StealingTech && spy.action != SpyAction.Surveillance) return
        if (spy.operationCooldown > 0) return
        val operation = if (SpyOperations.getCannotStartReason(spy, SpyAction.DestroyGarrison) == null) SpyAction.DestroyGarrison
            else SpyAction.Sabotage
        val started = SpyOperations.startOperation(spy, operation, byAi = true)
        Log.info(OnlineLogTags.espionage, "AI %s: spy %s in enemy city %s of %s -> %s (started=%s)",
            civInfo.civID, spy.name, city.name, city.civ.civID, operation, started)
    }

    /** Unciv Online, stage 5: moves the spy to the enemy city (at war) nearest to one of our cities */
    private fun automateSpyToEnemyCity(spy: Spy): Boolean {
        if (civInfo.cities.isEmpty()) return false
        val cityToMoveTo = civInfo.gameInfo.getCities()
            .filter { isEnemyCityAtWar(it) && spy.canMoveTo(it) }
            .minByOrNull { enemyCity -> civInfo.cities.minOf { it.getCenterTile().aerialDistanceTo(enemyCity.getCenterTile()) } }
            ?: return false
        spy.moveTo(cityToMoveTo)
        Log.info(OnlineLogTags.espionage, "AI %s: spy %s sent to enemy city %s of %s", civInfo.civID, spy.name,
            cityToMoveTo.name, cityToMoveTo.civ.civID)
        return true
    }

    private fun checkIfShouldStageCoup(spy: Spy) {
        if (!spy.canDoCoup()) return
        if (spy.getCoupChanceOfSuccess(false) < .7) return
        val allyCiv = spy.getCity().civ.allyCiv
        // Don't coup city-states whose allies are out friends
        if (allyCiv != null && civInfo.getDiplomacyManager(allyCiv)?.isRelationshipLevelGE(RelationshipLevel.Friend) == true) return
        val spies = civInfo.espionageManager.spyList
        val randomSeed = spies.size + spies.indexOf(spy) + civInfo.gameInfo.turns
        val randomAction = Random(randomSeed).nextInt(100)
        if (randomAction < 20) spy.setAction(SpyAction.Coup, 1)
    }
}
