package com.unciv.logic.civilization

import com.unciv.UncivGame
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.ui.screens.worldscreen.WorldScreen
import com.unciv.ui.screens.worldscreen.status.NextTurnAction
import com.unciv.view.GameView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

@RunWith(BaseTestRunner::class)
class PendingTurnActionsTest {
    @Test
    fun `a dismissed policy is still due and idle checks follow player settings`() {
        val game = TestGame()
        game.makeHexagonalMap(4)
        val civ = game.addCiv(isPlayer = true)
        game.addCity(civ, game.getTile(0, 0))
        val unit = game.addUnit("Warrior", civ, game.getTile(1, 0))
        val view = GameView(game.gameInfo, civ)
        val screen = mock(WorldScreen::class.java)
        `when`(screen.selectedGameView).thenReturn(view)
        `when`(screen.game).thenReturn(UncivGame.Current)
        assertFalse(NextTurnAction.PickPolicy.isChoice(screen))
        civ.policies.addCulture(civ.policies.getCultureNeededForNextPolicy())
        view.civView.tryDismissPolicyPicker()
        assertTrue(NextTurnAction.PickPolicy.isChoice(screen))
        screen.game.settings.checkForDueUnits = true
        assertTrue(NextTurnAction.NextUnit.isChoice(screen))
        screen.game.settings.checkForDueUnits = false
        assertFalse(NextTurnAction.NextUnit.isChoice(screen))
        screen.game.settings.checkForDueUnits = true
        unit.due = false
        assertFalse(NextTurnAction.NextUnit.isChoice(screen))
    }
}
