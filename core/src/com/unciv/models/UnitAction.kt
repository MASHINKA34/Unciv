package com.unciv.models

import com.unciv.Constants
import com.unciv.logic.map.mapunit.PossibleUpgrade
import com.unciv.models.ruleset.unique.Unique
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.ui.components.fonts.Fonts
import com.unciv.utils.hashOf


/** Asks the player to confirm before a unit action is executed. Handled by the UI, direct invocation (e.g. automation) skips it.
 *  @param question The text shown in the popup
 *  @param confirmText The text for the confirm button
 */
class UnitActionConfirmation(
    val question: String,
    val confirmText: String
)

/** Unit Actions - class - carries dynamic data and actual execution.
 * Static properties are in [UnitActionType].
 * Note this is for the buttons offering actions, not the ongoing action stored with a [MapUnit][com.unciv.logic.map.mapunit.MapUnit]
 */
open class UnitAction(
    val type: UnitActionType,
    val title: String = type.value,
    val isCurrentAction: Boolean = false,
    /** The unique this action stems from, if any - the UI takes its `UnitActionPriority` modifiers from here */
    val associatedUnique: Unique? = null,
    /** If not null, the UI asks for confirmation before invoking [action] */
    val confirmation: UnitActionConfirmation? = null,
    /** Distinguishes between several actions of the same [type] - `null` for types that yield at most one action.
     *  Stable between calls, so the view API can look the action up again by ([type], [id]) to invoke it. */
    val id: String? = null,
    /** Action is Null if this unit *can* execute the action but *not right now* - it's embarked, out of moves, etc */
    val action: (() -> Unit)? = null
) {
    //TODO remove once sure they're unused
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UnitAction) return false

        if (type != other.type) return false
        if (isCurrentAction != other.isCurrentAction) return false
        if (action != other.action) return false

        return true
    }

    override fun hashCode(): Int = hashOf(type.hashCode(), isCurrentAction.hashCode(), action.hashCode())

    override fun toString(): String {
        return "UnitAction(type=$type, title='$title', isCurrentAction=$isCurrentAction)"
    }
}

/** Specialized [UnitAction] for upgrades
 *
 *  Transports [unitToUpgradeTo] from [creation][com.unciv.logic.map.mapunit.actions.UnitActionsUpgrade.getUpgradeActions]
 *  to [UI][com.unciv.ui.screens.worldscreen.unit.actions.UnitActionsTable.update]
 */
class UpgradeUnitAction(
    title: String,
    val upgrade: PossibleUpgrade,
    action: (() -> Unit)?,
) : UnitAction(UnitActionType.Upgrade, title, associatedUnique = upgrade.unique, id = upgrade.upgradedUnit.name, action = action) {
    val unitToUpgradeTo: BaseUnit get() = upgrade.upgradedUnit
}

/**
 * Unit Actions - generic enum with static, UI-independent properties
 * (icon, sound, key binding and page preference are in the UI layer, see `UiUnitActionType`)
 *
 * Note for Creators of new UnitActions:
 * - If your action uses a dynamic label overriding `UnitActionType.value`,
 *   then make sure `value` is the required translation template (if it requires multiple templates, leave it empty or use any example template).
 * - If you use `tr()` language, make sure you use **at most one** pair of `{}` curly braces.
 * - Add a matching entry to `UiUnitActionType`.
 *
 * Reason: `TranslationTests.allUnitActionsHaveTemplate` will check the existence of a matching template.
 *
 * @param value _default_ label to display, can be overridden in UnitAction instantiation. In that case, this must be the translation template or empty.
*/
enum class UnitActionType(val value: String) {
    StopEscortFormation("Stop Escort formation"),
    EscortFormation("Escort formation"),
    Automate("Automate"),
    StopAutomation("Stop automation"),
    StopMovement("Stop movement"),
    Sleep("Sleep"),
    SleepUntilHealed("Sleep until healed"),
    Fortify("Fortify"),
    FortifyUntilHealed("Fortify until healed"),
    Guard("Guard"),
    Explore("Explore"),
    StopExploration("Stop exploration"),
    Upgrade("Upgrade to [unitType] ([goldCost] gold)"),
    Transform("Transform"),
    Pillage("Pillage"),
    Paradrop("Paradrop"),
    AirSweep("Air Sweep"),
    SetUp("Set up"),
    FoundCity("Found city"),
    Repair(Constants.repair),
    CreateImprovement("Create"),
    HurryResearch("{Hurry Research} (${Fonts.death})"),
    HurryPolicy("{Hurry Policy} (${Fonts.death})"),
    HurryWonder("{Hurry Wonder} (${Fonts.death})"),
    HurryBuilding("{Hurry Construction} (${Fonts.death})"),
    ConductTradeMission("{Conduct Trade Mission} (${Fonts.death})"),
    FoundReligion("Found a Religion"),
    TriggerUnique("Trigger unique"),
    SpreadReligion("Spread [religionName]"),
    RemoveHeresy("Remove Heresy"),
    EnhanceReligion("Enhance a Religion"),
    GiftUnit("Gift unit"),
    Skip("Skip turn"),
    AddInCapital("Add in capital"),
    /** Unciv Online: a shell unit is loaded into an adjacent railway gun, see [com.unciv.online.RailwayGuns.getLoadShellAction] */
    LoadShell("Load the shell"),
    SwitchVolley("Switch to precision fire"),
    /** Unciv Online (stage 4): a military land unit trains in place, see [com.unciv.online.UnitExercises] */
    Exercises("Exercises"),
    /** Unciv Online (stage 4): a worker stays in a city center for a Production bonus, see [com.unciv.online.ProductionWorkers] */
    WorkOnProduction("Work on production"),
    /** Unciv Online (stage 4): a great general is replaced by an army, see [com.unciv.online.ArmyAssembly] */
    AssembleArmy("Assemble an army"),
    /** Unciv Online (stage 8): a swarm merges with an adjacent own swarm, see [com.unciv.online.Swarms.getMergeAction] */
    MergeSwarm("Merge swarms"),
    /** Unciv Online (stage 8): a size 1 swarm splits off onto an adjacent tile, see [com.unciv.online.Swarms.getSplitAction] */
    SplitSwarm("Split the swarm"),
    /** Unciv Online (pack 3): the Undying and the Prefect switch to another weapon, see [com.unciv.online.MechaniteWeapons] */
    SwitchWeapon("Switch weapons"),
    /** Unciv Online (pack 3): the Eternal Commander summons its squad once, see [com.unciv.online.Squads] */
    SummonSquad("Summon a squad"),
    /** Unciv Online (pack 4): the Plastuns plant a charge in the tomb under an own city, see [com.unciv.online.Plastuns] */
    PlantCharge("Plant a charge"),
    /** Unciv Online (stage 9): a unit of the Undead joins an adjacent own unit of the same kind in a pack, see [com.unciv.online.Packs] */
    MergePack("Merge into a pack"),
    /** Unciv Online (stage 9): a unit leaves the pack for an adjacent tile, see [com.unciv.online.Packs] */
    SplitPack("Split off"),
    /** Unciv Online (stage 9): the Banshee takes over an adjacent weak enemy unit and is gone, see [com.unciv.online.Possession] */
    Possess("Possess")
}
