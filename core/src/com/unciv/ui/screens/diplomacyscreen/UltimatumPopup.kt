package com.unciv.ui.screens.diplomacyscreen

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DiplomacyManager
import com.unciv.logic.civilization.diplomacy.Ultimatums
import com.unciv.logic.trade.TradeOffer
import com.unciv.logic.trade.TradeOfferType
import com.unciv.models.translations.tr
import com.unciv.ui.components.extensions.isEnabled
import com.unciv.ui.components.fonts.Fonts
import com.unciv.ui.components.extensions.toTextButton
import com.unciv.ui.components.input.onClick
import com.unciv.ui.popups.AskNumberPopup
import com.unciv.ui.popups.ConfirmPopup
import com.unciv.ui.popups.Popup
import com.unciv.ui.screens.worldscreen.WorldScreen

class UltimatumPopup(private val screen: DiplomacyScreen, private val recipient: Civilization) : Popup(screen) {
    private val sender = screen.viewingCiv

    init {
        addGoodSizedLabel("Choose one demand. Refusal means war.").pad(8f).row()
        val choices = Ultimatums.choices(sender, recipient)
        for (term in choices.filterNot { it.type == TradeOfferType.City }) {
            val label = when (term.type) {
                TradeOfferType.Stockpiled_Resource -> "Demand [${term.name}] from the stockpile".tr() + " (${term.amount})"
                TradeOfferType.Agreement -> if (term.name == Ultimatums.religion)
                    term.name.tr() + "\n" + term.duration + Fonts.turn else term.getOfferText()
                else -> term.getOfferText()
            }
            val button = label.toTextButton()
            button.onClick {
                close()
                if (term.amount == 1) confirm(listOf(term))
                else AskNumberPopup(screen.stage, label = label, defaultValue = 1,
                    amountButtons = if (term.type == TradeOfferType.Gold) listOf(1, 50, 100) else listOf(1, 5),
                    bounds = 1..term.amount, validate = { it in 1..term.amount },
                    actionOnOk = { confirm(listOf(term.copy(amount = it))) }).open()
            }
            add(button).pad(5f).row()
        }

        val cities = choices.filter { it.type == TradeOfferType.City }
        if (cities.isNotEmpty()) {
            val selected = mutableListOf<TradeOffer>()
            val submit = "Demand selected cities".toTextButton()
            submit.isEnabled = false
            for (city in cities) {
                val label = city.getOfferText()
                val choice = "○ $label".toTextButton()
                choice.onClick {
                    if (!selected.remove(city)) selected.add(city)
                    choice.setText(if (city in selected) "● $label" else "○ $label")
                    submit.isEnabled = selected.isNotEmpty()
                }
                add(choice).pad(4f).row()
            }
            submit.onClick {
                close()
                confirm(selected)
            }
            add(submit).pad(6f).row()
        }
        addCloseButton()
    }

    private fun confirm(terms: List<TradeOffer>) {
        val summary = terms.joinToString("\n") { it.getOfferText() }
        val warning = "Declare war if [${recipient.civName}] refuses?".tr()
        ConfirmPopup(screen, "$summary\n$warning", "Send ultimatum") {
            val sent = Ultimatums.send(sender, recipient, terms)
            screen.updateRightSide(recipient)
            Popup(screen).apply {
                addGoodSizedLabel(if (sent) "Ultimatum sent" else "The ultimatum involving [${recipient.civName}] is no longer valid").row()
                addCloseButton()
                open()
            }
        }.open()
    }
}

class UltimatumAnswerPopup(world: WorldScreen, manager: DiplomacyManager) : Popup(world) {
    init {
        addGoodSizedLabel("Ultimatum from [${manager.otherCiv.civName}]").pad(10f).row()
        for (term in manager.pendingUltimatum) {
            val text = if (term.type == TradeOfferType.Agreement && term.name == Ultimatums.religion)
                "Do not spread religion in their cities for [${term.duration}] turns. Breaking the promise means war."
            else term.getOfferText()
            addGoodSizedLabel(text).pad(6f).row()
        }
        addGoodSizedLabel("Refusing this ultimatum will start a war.").pad(10f).row()
        fun answer(accept: Boolean) {
            Ultimatums.answer(manager, accept)
            close()
            world.shouldUpdate = true
        }
        addButton("Accept") { answer(true) }.row()
        addButton("Refuse and go to war") { answer(false) }.row()
    }
}
