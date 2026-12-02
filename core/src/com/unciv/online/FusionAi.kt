package com.unciv.online

import com.unciv.logic.civilization.Civilization
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.IConstruction
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import yairm210.purity.annotations.Readonly

/**
 * Unciv Online, stage 7: the AI and the fusion chain - Fusion Reactor → Fusion Charge Assembly → Thermonuclear Missile.
 * The generic construction choice leaves these alone ([isFusionConstruction] in `ConstructionAutomation.shouldAvoidConstruction`);
 * `ConstructionAutomation.addFusionChoice` asks [nextFusionStep] instead. The missile is then used by the usual nuke
 * automation (`AirUnitAutomation.automateNukes`: only at war, never where it would declare war on someone else).
 *
 * Only at war and only with nuclear weapons available: one reactor in the civ, at most [AI_MAX_MISSILES] thermonuclear
 * missiles (built and being built), and a charge is assembled only when the stock is empty.
 * The objects are recognised by their uniques, not by name.
 */
object FusionAi {
    const val AI_MAX_MISSILES = 2

    enum class Step { Reactor, ChargeAssembly, Missile }

    /** A building that explodes with its city - the Fusion Reactor */
    @Readonly
    fun isReactor(building: Building): Boolean = building.hasUnique(UniqueType.ExplodesOnCityLoss)

    /** A one-time building that gives a stockpiled resource - the Fusion Charge Assembly */
    @Readonly
    fun isChargeAssembly(building: Building): Boolean = building.hasUnique(UniqueType.RemovedAfterConstruction)
        && building.hasUnique(UniqueType.OneTimeProvideResources)

    /** A nuke that costs a stockpiled resource - the Thermonuclear Missile */
    @Readonly
    fun isFusionMissile(unit: BaseUnit): Boolean = unit.hasUnique(UniqueType.NuclearWeapon) && unit.hasUnique(UniqueType.CostsResources)

    @Readonly
    fun isFusionConstruction(construction: IConstruction): Boolean = when (construction) {
        is Building -> isReactor(construction) || isChargeAssembly(construction)
        is BaseUnit -> isFusionMissile(construction)
        else -> false
    }

    /**
     * What the AI of [civ] should build next in the fusion chain, or null: nothing at peace or without nuclear weapons.
     * @param cityHasReactor whether the city deciding has a reactor
     * @param chargeStock the civ's stock of the resource the missile costs
     */
    @Readonly
    fun nextFusionStep(civ: Civilization, cityHasReactor: Boolean, chargeStock: Int, reactorAnywhere: Boolean,
                       reactorInProduction: Boolean, missiles: Int): Step? {
        if (!civ.gameInfo.gameParameters.nuclearWeaponsEnabled || !civ.isAtWar()) return null
        if (!civ.hasUnique(UniqueType.EnablesNuclearWeapons)) return null
        if (missiles >= AI_MAX_MISSILES) return null
        if (chargeStock > 0) return Step.Missile
        if (cityHasReactor) return Step.ChargeAssembly
        if (!reactorAnywhere && !reactorInProduction) return Step.Reactor
        return null
    }

    /** Thermonuclear missiles of [civ], built or being built */
    @Readonly
    fun missileCount(civ: Civilization, missileNames: Set<String>): Int =
        civ.units.getCivUnits().count { it.baseUnit.name in missileNames } +
            civ.cities.count { it.cityConstructions.currentConstructionName() in missileNames }
}
