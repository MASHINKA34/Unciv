package com.unciv.logic.civilization

import com.unciv.Constants
import com.unciv.json.json
import com.unciv.logic.civilization.diplomacy.DiplomacyFlags
import com.unciv.logic.civilization.diplomacy.DiplomacyTurnManager.nextTurn
import com.unciv.logic.civilization.diplomacy.DiplomaticModifiers
import com.unciv.logic.map.HexCoord
import com.unciv.logic.trade.PaidAgreements
import com.unciv.logic.trade.TradeEvaluation
import com.unciv.logic.trade.TradeLogic
import com.unciv.logic.trade.TradeOffer
import com.unciv.logic.trade.TradeOfferType
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(BaseTestRunner::class)
class DiplomacyOnlineTests {
    private val game = TestGame()
    private lateinit var a: Civilization
    private lateinit var b: Civilization
    private val ab get() = a.getDiplomacyManager(b)!!
    private val ba get() = b.getDiplomacyManager(a)!!

    private fun thirdNation() = game.addCiv().also {
        game.addCity(it, game.getTile(-5, 0))
        it.diplomacyFunctions.makeCivilizationsMeet(a)
        it.diplomacyFunctions.makeCivilizationsMeet(b)
    }

    @Test
    fun `guarantor answers a direct attack but not a war started by the protected nation`() {
        val enemy = thirdNation()
        assertTrue(ab.guaranteeIndependence())
        assertFalse(ab.guaranteeIndependence())
        assertTrue(b.getDiplomacyManager(a)!!.canCallGuarantorAgainst(enemy))
        enemy.getDiplomacyManager(b)!!.declareWar()
        assertTrue(a.isAtWarWith(enemy))
        assertFalse(a.isAtWarWith(b))
    }

    @Test
    fun `guarantee is one way and expires after 25 guarantor turns`() {
        val third = thirdNation()
        assertTrue(ab.guaranteeIndependence())
        assertFalse(ab.canCallGuarantorAgainst(third))
        b.getDiplomacyManager(third)!!.declareWar()
        assertFalse(a.isAtWarWith(third))
        repeat(24) { ab.nextTurn() }
        assertEquals(1, ab.getFlag(DiplomacyFlags.IndependenceGuarantee))
        ab.nextTurn()
        assertFalse(ba.canCallGuarantorAgainst(third))
    }

    @Test
    fun `guarantee never overrides a peace treaty`() {
        val enemy = thirdNation()
        assertTrue(ab.guaranteeIndependence())
        val peace = offer(1, Constants.peaceTreaty).currentTrade
        a.getDiplomacyManager(enemy)!!.trades.add(peace)
        enemy.getDiplomacyManager(a)!!.trades.add(peace.reverse())
        assertFalse(ba.canCallGuarantorAgainst(enemy))
        enemy.getDiplomacyManager(b)!!.declareWar()
        assertFalse(a.isAtWarWith(enemy))
    }

    @Before
    fun setup() {
        game.makeHexagonalMap(8)
        a = game.addCiv()
        b = game.addCiv()
        game.addCity(a, game.getTile(HexCoord.Zero))
        game.addCity(b, game.getTile(5, 0))
        a.diplomacyFunctions.makeCivilizationsMeet(b)
        for (civ in listOf(a, b)) {
            civ.addGold(1000 - civ.gold)
            civ.tech.addTechnology("Education")
        }
        ab.signDeclarationOfFriendship()
        ab.setModifier(DiplomaticModifiers.SharedEmbassies, 3f)
        ba.setModifier(DiplomaticModifiers.SharedEmbassies, 3f)
    }

    private fun offer(amount: Int, name: String = Constants.mutualBenefit) = TradeLogic(a, b).apply {
        val proposal = TradeOffer(name, TradeOfferType.Treaty, amount, game.gameInfo.speed)
        currentTrade.ourOffers.add(proposal)
        currentTrade.theirOffers.add(proposal.copy())
    }

    @Test
    fun `only equal affordable contributions of one through five hundred are valid`() {
        fun valid(value: Int) = TradeEvaluation().isTradeValid(offer(value).currentTrade, a, b)
        assertFalse(valid(0))
        assertTrue(valid(1))
        assertTrue(valid(500))
        assertFalse(valid(501))
        val unequal = offer(250)
        unequal.currentTrade.theirOffers.single().amount = 249
        unequal.acceptTrade()
        assertEquals(1000, a.gold)
        val pair = offer(500)
        val research = offer(400, Constants.researchAgreement)
        pair.currentTrade.ourOffers.addAll(research.currentTrade.ourOffers)
        pair.currentTrade.theirOffers.addAll(research.currentTrade.theirOffers)
        assertTrue(PaidAgreements.valid(pair.currentTrade, a, b))
        a.addGold(-101)
        assertFalse(PaidAgreements.valid(pair.currentTrade, a, b))
        assertTrue(valid(500))
        b.addGold(-501)
        assertFalse(valid(500))
        ba.removeFlag(DiplomacyFlags.DeclarationOfFriendship)
        assertFalse(valid(1))
    }

    @Test
    fun `mutual benefit pays both exactly once at maturity and rounds up`() {
        assertEquals(455, PaidAgreements.payout(101, -5f, 3f))
        assertEquals(354, PaidAgreements.payout(101, 3f, -5f))
        assertEquals(404, PaidAgreements.payout(101, 3f, 3f))
        val contract = offer(101)
        assertTrue(TradeEvaluation().isTradeAcceptable(contract.currentTrade, a, b))
        // AI civilizations discard all notifications. Verify delivery to a human participant.
        a.playerType = PlayerType.Human
        contract.acceptTrade()
        assertEquals(899, a.gold)
        assertEquals(899, b.gold)
        assertFalse(PaidAgreements.valid(offer(101).currentTrade, a, b))
        repeat(game.gameInfo.speed.dealDuration - 1) { ab.nextTurn(); ba.nextTurn() }
        ab.nextTurn()
        assertEquals(899, a.gold)
        ba.nextTurn()
        ab.nextTurn()
        ba.nextTurn()
        assertEquals(1303, a.gold)
        assertEquals(1303, b.gold)
        assertTrue(ab.trades.isEmpty())
        assertEquals(1, a.notifications.count { "Mutual benefit agreement" in it.text })
    }

    @Test
    fun `science uses signing price and never exceeds twice the usual pool`() {
        val trade = offer(500, Constants.researchAgreement)
        assertTrue(PaidAgreements.valid(trade.currentTrade, a, b))
        val base = a.diplomacyFunctions.getResearchAgreementCost(b)
        trade.acceptTrade()
        assertEquals(500, a.gold)
        assertTrue("researchFactor" in json().toJson(ab.clone()))
        ab.setFlag(DiplomacyFlags.ResearchAgreement, 1)
        ba.setFlag(DiplomacyFlags.ResearchAgreement, 1)
        a.stats.statsForNextTurn.science = 100f
        b.stats.statsForNextTurn.science = 110f
        val expected = (100 * minOf(2f, 500f / base)).toInt()
        ab.nextTurn()
        ba.nextTurn()
        assertEquals(expected, a.tech.scienceFromResearchAgreements)
        assertEquals(expected, b.tech.scienceFromResearchAgreements)
    }

    @Test
    fun `war forfeits both agreements even during the last half turn`() {
        offer(55).acceptTrade()
        offer(10, Constants.researchAgreement).acceptTrade()
        assertEquals(935, b.gold)
        ab.setFlag(DiplomacyFlags.MutualBenefit, 1)
        ba.setFlag(DiplomacyFlags.MutualBenefit, 1)
        ab.nextTurn()
        ab.declareWar()
        ba.nextTurn()
        assertEquals(935, b.gold)
        assertFalse("mutualContribution" in json().toJson(ba.clone()))
        assertFalse(ab.hasFlag(DiplomacyFlags.ResearchAgreement))
        assertFalse(ba.hasFlag(DiplomacyFlags.MutualBenefit))
    }
}
