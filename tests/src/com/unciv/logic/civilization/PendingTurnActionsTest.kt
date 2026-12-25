package com.unciv.logic.civilization

import com.unciv.UncivGame
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.ui.screens.worldscreen.WorldScreen
import com.unciv.ui.screens.worldscreen.status.NextTurnAction
import com.unciv.ui.screens.worldscreen.unit.AutoPlay
import com.unciv.view.GameView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

@RunWith(BaseTestRunner::class)
class PendingTurnActionsTest {
    @Test
    fun `a dismissed policy is still due and idle priority follows player settings`() {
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
        game.addUnit("Warrior", civ, game.getTile(2, 0)).automated = true
        screen.game.settings.checkForDueUnits = true
        assertTrue(NextTurnAction.NextUnit.isChoice(screen))
        screen.game.settings.checkForDueUnits = false
        assertFalse(NextTurnAction.NextUnit.isChoice(screen))
        assertTrue(NextTurnAction.MoveAutomatedUnits.isChoice(screen))
        civ.hasMovedAutomatedUnits = true
        assertTrue(NextTurnAction.NextUnit.isChoice(screen))
        screen.game.settings.checkForDueUnits = true
        unit.due = false
        assertFalse(NextTurnAction.NextUnit.isChoice(screen))
    }

    @Test
    fun `72 idle units block normal turn submission even with idle checking disabled`() {
        val game = TestGame()
        game.makeHexagonalMap(6)
        val civ = game.addCiv(isPlayer = true)
        val units = game.tileMap.values.take(72).map { game.addUnit("Warrior", civ, it) }
        val view = GameView(game.gameInfo, civ)
        val screen = mock(WorldScreen::class.java)
        val autoPlay = mock(AutoPlay::class.java)
        `when`(screen.autoPlay).thenReturn(autoPlay)
        `when`(screen.gameInfo).thenReturn(game.gameInfo)
        `when`(screen.selectedGameView).thenReturn(view)
        `when`(screen.game).thenReturn(UncivGame.Current)
        `when`(screen.isPlayersTurn).thenReturn(true)
        screen.game.settings.apply {
            checkForDueUnits = false
            checkForDueUnitsCycles = false
            confirmNextTurn = false
            tutorialTasksCompleted.add("Pass a turn") // Don't write settings to disk.
        }
        val action = NextTurnAction.current(screen)
        assertEquals(NextTurnAction.NextUnit, action)
        assertEquals("[72] units idle", action.getSubText(screen))
        action.action(screen)
        verify(screen).switchToNextUnit(true)
        // Even a stale end-turn action must recheck the queue.
        NextTurnAction.NextTurn.action(screen)
        verify(screen, never()).nextTurn()

        units.drop(1).forEach { it.due = false }
        screen.game.settings.checkForDueUnitsCycles = true
        game.gameInfo.gameParameters.isOnlineMultiplayer = true
        val last = NextTurnAction.current(screen)
        assertEquals(NextTurnAction.NextUnit, last)
        assertEquals("[1] units idle", last.getSubText(screen))
        last.action(screen)
        verify(screen).switchToNextUnit(false)
        verify(screen, never()).nextTurn()

        units.first().currentMovement = 0f
        val end = NextTurnAction.current(screen)
        assertEquals(NextTurnAction.NextTurn, end)
        end.action(screen)
        verify(screen).nextTurn()
    }
}
