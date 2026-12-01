package com.unciv.ui.screens.espionage

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.utils.Align
import com.unciv.models.Spy
import com.unciv.models.SpyAction
import com.unciv.online.OnlineLogTags
import com.unciv.online.SpyOperations
import com.unciv.ui.components.extensions.disable
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.components.extensions.toTextButton
import com.unciv.ui.components.input.onClick
import com.unciv.ui.images.ImageGetter
import com.unciv.ui.popups.Popup
import com.unciv.ui.screens.basescreen.BaseScreen
import com.unciv.utils.Log

/**
 * Unciv Online, stage 5: choice of the action of a [spy] with a network in a city of another major civ -
 * stealing tech or one of the [SpyOperations] with its preparation time and chance. Unavailable ones are greyed out
 * with the reason. [onChanged] runs after a choice (the espionage screen updates its lists).
 */
class SpyOperationsPopup(
    screen: BaseScreen,
    private val spy: Spy,
    private val onChanged: () -> Unit
) : Popup(screen, Scrollability.WithoutButtons) {

    private val city = spy.getCity()
    private val descriptionWidth = (screen.stage.width * 0.4f).coerceAtLeast(260f)

    private companion object {
        /** Icon, description, button */
        const val COLUMNS = 3
    }

    init {
        Log.debug(OnlineLogTags.espionage, "Spy operations window: spy %s (%s) in %s, action %s, cooldown %d",
            spy.name, spy.civInfo.civID, city.name, spy.action, spy.operationCooldown)
        addGoodSizedLabel("Spy [${spy.name}] in [${city.name}]", 24, hideIcons = true).colspan(COLUMNS).row()
        if (spy.operationCooldown > 0)
            addGoodSizedLabel("Next operation in [${spy.operationCooldown}] turns", color = Color.GOLD).colspan(COLUMNS).row()
        addSeparator(colSpan = COLUMNS)

        addStealTechRow()
        for (action in SpyOperations.operations) {
            addSeparator(Color.GRAY, colSpan = COLUMNS, height = 1f)
            addOperationRow(action)
        }

        addSeparator(colSpan = COLUMNS)
        val notes = listOf(
            "[-${SpyOperations.COUNTER_INTELLIGENCE_PENALTY}]% chance if the city has counter-intelligence",
            "If the operation fails, the spy is caught and killed with a [${SpyOperations.CAUGHT_CHANCE}]% chance",
            "After any operation the spy cannot start a new one for [${SpyOperations.OPERATION_COOLDOWN}] turns",
        )
        for (note in notes) addGoodSizedLabel(note, 16, color = Color.LIGHT_GRAY).colspan(COLUMNS).row()
        addCloseButton()
    }

    private fun iconOf(action: SpyAction) = when (action) {
        SpyAction.Sabotage -> ImageGetter.getImage("OtherIcons/Fire")
        SpyAction.DamageProductionLine -> ImageGetter.getStatIcon("Production")
        SpyAction.DestroyGarrison -> ImageGetter.getImage("OtherIcons/Shield")
        else -> ImageGetter.getStatIcon("Science")
    }

    private fun descriptionOf(action: SpyAction) = when (action) {
        SpyAction.Sabotage -> "50/50: destroys a random building (not a wonder or the palace) or [${SpyOperations.SABOTAGE_PRODUCTION_PERCENT}]% Production of the city for [${SpyOperations.SABOTAGE_PRODUCTION_TURNS}] turns"
        SpyAction.DamageProductionLine -> "The progress of the city's current construction is lost"
        SpyAction.DestroyGarrison -> "City strength [${SpyOperations.GARRISON_STRENGTH_PERCENT}]% for [${SpyOperations.GARRISON_DESTROYED_TURNS}] turns. The same city again only [${SpyOperations.GARRISON_RECOVERY_TURNS}] turns after the effect ends"
        else -> "Steals technologies the owner of the city knows (the default action). Cancels a prepared operation."
    }

    /** Icon, name and description; [details] below the description */
    private fun actionInfo(action: SpyAction, details: List<String>): Table = Table().apply {
        defaults().left()
        add(action.displayString.toLabel(fontSize = 20)).row()
        add(descriptionOf(action).toLabel(Color.LIGHT_GRAY, 16).apply { wrap = true }).width(descriptionWidth).row()
        for (line in details) add(line.toLabel(fontSize = 16)).row()
    }

    private fun addStealTechRow() {
        add(iconOf(SpyAction.StealingTech)).size(32f).pad(5f).top()
        add(actionInfo(SpyAction.StealingTech, emptyList())).pad(5f).left()
        val isCurrent = !SpyOperations.isOperation(spy.action)
        val button = (if (isCurrent) "Current action" else "Start operation").toTextButton()
        if (isCurrent) button.disable()
        else button.onClick {
            SpyOperations.cancelOperation(spy)
            close()
            onChanged()
        }
        add(button).pad(5f).row()
    }

    private fun addOperationRow(action: SpyAction) {
        val isCurrent = spy.action == action
        val details = mutableListOf(
            "Preparation: [${SpyOperations.getPreparationTurns(action)}] turns",
            "Chance of success: [${SpyOperations.getSuccessChance(spy, city, false)}]%",
        )
        if (isCurrent) details += "Turns left: [${spy.turnsRemainingForAction}]"
        add(iconOf(action)).size(32f).pad(5f).top()
        add(actionInfo(action, details)).pad(5f).left()

        val reason = if (isCurrent) null else SpyOperations.getCannotStartReason(spy, action)
        val cell = Table()
        val button = (if (isCurrent) "In progress" else "Start operation").toTextButton()
        when {
            isCurrent -> button.disable()
            reason != null -> button.disable()
            else -> button.onClick {
                SpyOperations.startOperation(spy, action)
                close()
                onChanged()
            }
        }
        cell.add(button).row()
        if (reason != null)
            cell.add(reason.toLabel(Color.GRAY, 14).apply { wrap = true; setAlignment(Align.center) }).width(160f)
        add(cell).pad(5f).row()
    }
}
