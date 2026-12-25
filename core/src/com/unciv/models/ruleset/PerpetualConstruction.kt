package com.unciv.models.ruleset

import com.unciv.logic.city.City
import com.unciv.logic.city.CityConstructions
import com.unciv.models.Counter
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.stats.Stat
import com.unciv.models.translations.tr
import com.unciv.online.OnlineLogTags
import com.unciv.online.ResourceReserve
import com.unciv.ui.components.fonts.Fonts
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly
import kotlin.math.roundToInt

sealed class PerpetualConstruction(override var name: String, val description: String) : IConstruction {
    @Readonly
    abstract fun getProductionTooltip(city: City, withIcon: Boolean = false): String

    abstract class StatConversion(
        val stat: Stat
    ) : PerpetualConstruction(stat.name, "Convert production to [${stat.name}] at a rate of [rate] to 1") {
        override fun getProductionTooltip(city: City, withIcon: Boolean) : String
            = "\r\n${(city.cityStats.currentCityStats.production / getConversionRate(city)).roundToInt()}${if (withIcon) stat.character else ""}/${Fonts.turn}"

        @Readonly
        fun getConversionRate(city: City) : Int = (1 / city.cityStats.getStatConversionRate(stat)).roundToInt()

        override fun isBuildable(cityConstructions: CityConstructions): Boolean {
            val city = cityConstructions.city
            if (stat == Stat.Faith && !city.civ.gameInfo.isReligionEnabled())
                return false

            val context = city.state
            @Suppress("DEPRECATION") // forEachMatchingUnique doesn't allow a `return true` exit
            return city.civ.getMatchingUniques(UniqueType.EnablesStatProduction, context)
                .any { it.params[0] == stat.name }
        }
    }

    @Readonly
    override fun shouldBeDisplayed(cityConstructions: CityConstructions, queue: List<String>) = isBuildable(cityConstructions)
    @Readonly
    override fun getStockpiledResourceRequirements(state: GameContext) = Counter.ZERO
    @Readonly
    override fun getResourceRequirementsPerTurn(state: GameContext?) = Counter.ZERO
    @Readonly
    override fun requiredResources(state: GameContext): Set<String> = emptySet()

    class ResourceProject(val resource: String, val cost: Int) : PerpetualConstruction(
        "Produce [$resource]",
        "Every [$cost] production adds 1 [$resource] to the stockpile. Requires [$MIN_POPULATION] population. Production stops at [${ResourceReserve.CAP}] in stock."
    ) {
        companion object {
            const val MIN_POPULATION = 5
        }

        override fun isBuildable(cityConstructions: CityConstructions): Boolean {
            val city = cityConstructions.city
            val tileResource = city.getRuleset().tileResources[resource] ?: return false
            return city.population.population >= MIN_POPULATION && city.civ.tech.isRevealed(tileResource)
                && ResourceReserve.appliesTo(city.civ) && ResourceReserve.isReserveResource(tileResource)
                && city.civ.resourceReserve[resource] < ResourceReserve.CAP
        }

        override fun getProductionTooltip(city: City, withIcon: Boolean): String {
            val work = city.cityConstructions.getWorkDone(name)
            val reserve = "Reserve [${city.civ.resourceReserve[resource]}]/[${ResourceReserve.CAP}]".tr()
            return "\n$work/$cost${Fonts.production}  $reserve"
        }

        /** Progress belongs to this city and resource, including while another project is selected. */
        fun advance(orders: CityConstructions, production: Int) {
            val city = orders.city
            val civ = city.civ
            val previous = orders.getWorkDone(name)
            val total = previous + production.coerceAtLeast(0)
            val added = ResourceReserve.add(civ, resource, total / cost)
            val remainder = total % cost
            if (remainder == 0) orders.inProgressConstructions.remove(name)
            else orders.inProgressConstructions[name] = remainder
            Log.info(OnlineLogTags.resources, "Turn %d, %s: %s produced %s, work %d + %d at cost %d, remaining %d, added %d, reserve %d",
                civ.gameInfo.turns, civ.civID, city.name, resource, previous, production, cost, remainder, added, civ.resourceReserve[resource])
        }
    }

    object Science : StatConversion(Stat.Science)
    object Gold : StatConversion(Stat.Gold)
    object Culture : StatConversion(Stat.Culture)
    object Faith : StatConversion(Stat.Faith)
    object Food : StatConversion(Stat.Food)
    object Idle : PerpetualConstruction("Nothing", "The city will not produce anything.") {
        override fun getProductionTooltip(city: City, withIcon: Boolean) = ""
        override fun isBuildable(cityConstructions: CityConstructions) = true
    }

    private object Mapper {
        /** Map of names to instances: Cannot be part of the companion due to initialization order injustice - a companion is nobility, members are peasants */
        val perpetualConstructionsMap: Map<String, PerpetualConstruction> =
            listOf(
                Science, Gold, Culture, Faith, Food,
                ResourceProject("Horses", 20), ResourceProject("Iron", 30), ResourceProject("Coal", 40),
                ResourceProject("Oil", 50), ResourceProject("Aluminum", 60), ResourceProject("Uranium", 80),
                Idle
            ).associateBy { it.name }
    }

    companion object {
        val perpetualConstructionsMap get() = Mapper.perpetualConstructionsMap
        /** @return whether [name] represents a PerpetualConstruction - note "" is translated to Nothing in the queue so `isNamePerpetual("")==true` */
        fun isNamePerpetual(name: String) = name.isEmpty() || name in Mapper.perpetualConstructionsMap
    }
}
