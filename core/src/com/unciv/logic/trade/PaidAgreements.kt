package com.unciv.logic.trade

import com.unciv.Constants
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.civilization.diplomacy.DiplomacyFlags
import com.unciv.logic.civilization.diplomacy.DiplomacyManager
import com.unciv.online.OnlineLogTags
import com.unciv.utils.Log
import yairm210.purity.annotations.Readonly

object PaidAgreements {
    const val MAX = 500

    @Readonly
    fun available(name: String, a: Civilization, b: Civilization): Boolean {
        if (!a.isMajorCiv || !b.isMajorCiv || a.isAtWarWith(b)) return false
        if (name == Constants.researchAgreement)
            return a.diplomacyFunctions.canSignResearchAgreementNoCostWith(b)
                && b.diplomacyFunctions.canSignResearchAgreementNoCostWith(a)
        val first = a.getDiplomacyManager(b) ?: return false
        val second = first.otherCivDiplomacy()
        return name == Constants.mutualBenefit && first.hasFlag(DiplomacyFlags.DeclarationOfFriendship)
            && second.hasFlag(DiplomacyFlags.DeclarationOfFriendship)
            && !first.hasFlag(DiplomacyFlags.MutualBenefit) && !second.hasFlag(DiplomacyFlags.MutualBenefit)
    }

    /** Incoming gold in this same offer cannot finance either contribution. */
    @Readonly
    fun remainingGold(gold: Int, offers: TradeOffersList): Int =
        (gold.toLong() - offers.filter { it.type == TradeOfferType.Gold || it.isPaidAgreement() }
            .sumOf { it.amount.coerceAtLeast(0).toLong() }).coerceAtLeast(-1).toInt()

    @Readonly
    fun valid(trade: Trade, a: Civilization, b: Civilization): Boolean {
        val ours = trade.ourOffers.filter { it.isPaidAgreement() }
        val theirs = trade.theirOffers.filter { it.isPaidAgreement() }
        if (ours.isEmpty() && theirs.isEmpty()) return true
        if (ours.size != theirs.size || ours.distinctBy { it.name }.size != ours.size) return false
        if (remainingGold(a.gold, trade.ourOffers) < 0 || remainingGold(b.gold, trade.theirOffers) < 0) return false
        return ours.all { it in theirs && it.amount in 1..MAX && it.duration == a.gameInfo.speed.dealDuration
            && available(it.name, a, b) }
    }

    fun sign(a: Civilization, b: Civilization, offer: TradeOffer) {
        val research = offer.name == Constants.researchAgreement
        val flag = if (research) DiplomacyFlags.ResearchAgreement else DiplomacyFlags.MutualBenefit
        val base = a.diplomacyFunctions.getResearchAgreementCost(b).coerceAtLeast(1)
        val factor = (offer.amount.toFloat() / base).coerceAtMost(2f)
        for (manager in listOf(a.getDiplomacyManager(b)!!, b.getDiplomacyManager(a)!!)) {
            manager.civInfo.addGold(-offer.amount)
            manager.setFlag(flag, offer.duration)
            if (research) manager.researchFactor = factor
            else manager.mutualContribution = offer.amount
        }
        Log.info(OnlineLogTags.diplomacy, "Turn %d, %s and %s signed %s for %d turns, paid %d each, research factor %s",
            a.gameInfo.turns, a.civID, b.civID, offer.name, offer.duration, offer.amount, if (research) factor else "n/a")
    }

    /** Twice the multiplier, so even an odd contribution rounds up without floating point error. */
    @Readonly
    fun payout(amount: Int, income: Float, partnerIncome: Float): Int {
        val rate = when {
            income < partnerIncome -> 9
            income > partnerIncome -> 7
            else -> 8
        }
        return (amount * rate + 1) / 2
    }

    fun settle(manager: DiplomacyManager) {
        val other = manager.otherCivDiplomacy()
        val amount = manager.mutualContribution
        if (amount <= 0 || other.hasFlag(DiplomacyFlags.MutualBenefit)) return
        val a = manager.civInfo
        val b = manager.otherCiv
        manager.mutualContribution = 0
        other.mutualContribution = 0
        if (a.isAtWarWith(b)) return
        val incomeA = a.stats.statsForNextTurn.gold
        val incomeB = b.stats.statsForNextTurn.gold
        fun pay(civ: Civilization, partner: Civilization, gold: Int) {
            civ.addGold(gold)
            civ.addNotification("Mutual benefit agreement with [${partner.civName}] paid [$gold] Gold",
                NotificationCategory.Trade, partner.civName, NotificationIcon.Trade)
            Log.info(OnlineLogTags.diplomacy, "Turn %d, %s and %s settled, incomes %s/%s, %s paid in %d and received %d",
                a.gameInfo.turns, a.civID, b.civID, incomeA, incomeB, civ.civID, amount, gold)
        }
        pay(a, b, payout(amount, incomeA, incomeB))
        pay(b, a, payout(amount, incomeB, incomeA))
    }

    fun cancel(manager: DiplomacyManager) {
        val other = manager.otherCivDiplomacy()
        if (manager.mutualContribution != 0 || manager.hasFlag(DiplomacyFlags.ResearchAgreement) || other.hasFlag(DiplomacyFlags.ResearchAgreement))
            Log.info(OnlineLogTags.diplomacy, "Turn %d, %s vs %s: war cancelled agreements, no payout",
                manager.civInfo.gameInfo.turns, manager.civInfo.civID, manager.otherCiv.civID)
        for (side in listOf(manager, other)) {
            side.removeFlag(DiplomacyFlags.ResearchAgreement)
            side.removeFlag(DiplomacyFlags.MutualBenefit)
            side.totalOfScienceDuringRA = 0
            side.researchFactor = 1f
            side.mutualContribution = 0
        }
    }
}
