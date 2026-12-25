package com.unciv.logic.civilization.diplomacy

import com.unciv.Constants
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.trade.TradeLogic
import com.unciv.logic.trade.TradeOffer
import com.unciv.logic.trade.TradeOfferType
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.OnlineLogTags
import com.unciv.online.ResourceReserve
import com.unciv.ui.screens.victoryscreen.RankingType
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

/** An ultimatum lives on the recipient's side. It cannot be edited or countered as a trade. */
object Ultimatums {
    const val religion = "No missionaries or Great Prophets in our cities"

    @Readonly
    fun pending(civ: Civilization) = civ.diplomacy.values.firstOrNull { it.pendingUltimatum.isNotEmpty() }

    @Readonly
    fun canDeclare(sender: Civilization, recipient: Civilization): Boolean =
        sender != recipient && sender.isMajorCiv && recipient.isMajorCiv &&
            !sender.gameInfo.ruleset.modOptions.hasUnique(UniqueType.DiplomaticRelationshipsCannotChange) &&
            sender.getDiplomacyManager(recipient)?.canDeclareWar() == true &&
            recipient.getDiplomacyManager(sender)?.canDeclareWar() == true

    @Readonly
    fun canSend(sender: Civilization, recipient: Civilization): Boolean =
        canDeclare(sender, recipient) && recipient.getDiplomacyManager(sender)!!.pendingUltimatum.isEmpty()

    fun choices(sender: Civilization, recipient: Civilization): List<TradeOffer> {
        if (!canDeclare(sender, recipient)) return emptyList()
        val choices = TradeLogic(sender, recipient).theirAvailableOffers.filterTo(ArrayList()) {
            it.isTradable() && when (it.type) {
                TradeOfferType.Gold, TradeOfferType.City, TradeOfferType.Luxury_Resource,
                TradeOfferType.Stockpiled_Resource, TradeOfferType.PeaceProposal -> true
                TradeOfferType.Agreement -> it.name == Constants.openBorders
                TradeOfferType.Strategic_Resource -> !ResourceReserve.isReserveResource(sender.gameInfo.ruleset, it.name)
                else -> false
            }
        }
        // Strategic reserves are transferred once. Do not promise resources beyond the receiving capacity.
        for ((resource, stock) in recipient.resourceReserve) {
            if (!ResourceReserve.isReserveResource(sender.gameInfo.ruleset, resource)) continue
            val maximum = minOf(stock, ResourceReserve.CAP - sender.resourceReserve[resource])
            if (maximum > 0) choices.add(TradeOffer(resource, TradeOfferType.Stockpiled_Resource, maximum, -1))
        }
        if (sender.gameInfo.isReligionEnabled() &&
            !recipient.getDiplomacyManager(sender)!!.hasFlag(DiplomacyFlags.ReligiousUltimatum))
            choices.add(TradeOffer(religion, TradeOfferType.Agreement, speed = sender.gameInfo.speed))
        return choices
    }

    private fun valid(sender: Civilization, recipient: Civilization, terms: List<TradeOffer>): Boolean {
        if (terms.isEmpty() || terms.size > 1 && terms.any { it.type != TradeOfferType.City }) return false
        if (terms.distinctBy { it.name }.size != terms.size) return false
        val available = choices(sender, recipient)
        return terms.all { term -> available.any {
            it.type == term.type && it.name == term.name && it.duration == term.duration && term.amount in 1..it.amount
        } }
    }

    fun send(sender: Civilization, recipient: Civilization, terms: List<TradeOffer>): Boolean {
        if (!canSend(sender, recipient) || !valid(sender, recipient, terms)) {
            Log.warn(OnlineLogTags.diplomacy, "Turn %d, %s to %s: invalid or duplicate ultimatum %s",
                sender.gameInfo.turns, sender.civID, recipient.civID, terms)
            return false
        }
        recipient.getDiplomacyManager(sender)!!.pendingUltimatum.addAll(terms.map { it.copy() })
        Log.info(OnlineLogTags.diplomacy, "Turn %d, %s sent ultimatum to %s: %s",
            sender.gameInfo.turns, sender.civID, recipient.civID, terms)
        return true
    }

    private fun cancel(sender: Civilization, recipient: Civilization) {
        Log.info(OnlineLogTags.diplomacy, "Turn %d, %s to %s: ultimatum cancelled, terms or war no longer available",
            sender.gameInfo.turns, sender.civID, recipient.civID)
        for ((civ, partner) in listOf(sender to recipient, recipient to sender))
            civ.addNotification("The ultimatum involving [${partner.civName}] is no longer valid",
                NotificationCategory.Diplomacy, partner.civName, NotificationIcon.Diplomacy)
    }

    /** Re-check even when answering a saved request, or after accepting a different demand. */
    fun answer(manager: DiplomacyManager, accept: Boolean) {
        val recipient = manager.civInfo
        val sender = manager.otherCiv
        val terms = manager.pendingUltimatum.toList()
        if (terms.isEmpty()) return
        manager.pendingUltimatum.clear()
        if (!valid(sender, recipient, terms)) return cancel(sender, recipient)
        Log.info(OnlineLogTags.diplomacy, "Turn %d, %s answered ultimatum from %s: accepted=%s terms=%s",
            sender.gameInfo.turns, recipient.civID, sender.civID, accept, terms)
        if (!accept) {
            sender.addNotification("[${recipient.civName}] rejected our ultimatum", NotificationCategory.Diplomacy,
                recipient.civName, NotificationIcon.War)
            sender.getDiplomacyManager(recipient)!!.declareWar()
            return
        }
        val term = terms.first()
        when {
            term.type == TradeOfferType.Agreement && term.name == religion ->
                manager.setFlag(DiplomacyFlags.ReligiousUltimatum, term.duration)
            term.type == TradeOfferType.Stockpiled_Resource && ResourceReserve.isReserveResource(sender.gameInfo.ruleset, term.name) -> {
                ResourceReserve.add(recipient, term.name, -term.amount)
                ResourceReserve.add(sender, term.name, term.amount)
            }
            else -> {
                val logic = TradeLogic(recipient, sender)
                logic.currentTrade.ourOffers.addAll(terms)
                logic.acceptTrade(applyGifts = false)
            }
        }
        sender.addNotification("[${recipient.civName}] accepted our ultimatum",
            NotificationCategory.Diplomacy, recipient.civName, NotificationIcon.Diplomacy)
    }

    fun startTurn(recipient: Civilization) {
        for (manager in recipient.diplomacy.values.filter { it.pendingUltimatum.isNotEmpty() }) {
            if (!valid(manager.otherCiv, recipient, manager.pendingUltimatum)) {
                manager.pendingUltimatum.clear()
                cancel(manager.otherCiv, recipient)
            } else if (recipient.isAI()) answer(manager, aiAccepts(manager))
        }
    }

    private fun aiAccepts(manager: DiplomacyManager): Boolean {
        val civ = manager.civInfo
        val sender = manager.otherCiv
        val pressure = sender.getStatForRanking(RankingType.Force).toFloat() /
            civ.getStatForRanking(RankingType.Force).coerceAtLeast(1)
        val price = manager.pendingUltimatum.sumOf { term ->
            when (term.type) {
                TradeOfferType.City -> 100 + 20 * civ.cities.first { it.id == term.name }.population.population
                TradeOfferType.Gold -> (100L * term.amount / civ.gold.coerceAtLeast(1)).toInt()
                TradeOfferType.PeaceProposal -> 60
                TradeOfferType.Agreement -> 25
                else -> 10 * term.amount.coerceAtMost(30)
            }
        }
        val accept = pressure >= 1f + price / 100f
        Log.info(OnlineLogTags.diplomacy, "Turn %d, %s evaluates ultimatum from %s: strength ratio %s, price %d, accept=%s",
            civ.gameInfo.turns, civ.civID, sender.civID, pressure, price, accept)
        return accept
    }

    fun onSpreadReligion(owner: Civilization, visitor: Civilization) {
        val manager = visitor.getDiplomacyManager(owner) ?: return
        if (!manager.hasFlag(DiplomacyFlags.ReligiousUltimatum)) return
        manager.removeFlag(DiplomacyFlags.ReligiousUltimatum)
        if (!canDeclare(owner, visitor)) return cancel(owner, visitor)
        Log.info(OnlineLogTags.diplomacy, "Turn %d, %s violated religious ultimatum by %s, declaring war",
            owner.gameInfo.turns, visitor.civID, owner.civID)
        owner.addNotification("[${visitor.civName}] violated our religious ultimatum", NotificationCategory.Diplomacy,
            visitor.civName, NotificationIcon.War)
        owner.getDiplomacyManager(visitor)!!.declareWar()
    }
}
