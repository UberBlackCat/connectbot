/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.connectbot.ui.screens.console

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.connectbot.data.EntityIds
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.shellintegration.ShellIntegrationState
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxPaneId
import org.connectbot.tmux.TmuxPrefix
import org.connectbot.tmux.TmuxPrefixKey
import org.connectbot.tmux.TmuxSessionId
import org.connectbot.tmux.TmuxSessionInfo
import org.connectbot.tmux.TmuxSessionRef
import org.connectbot.tmux.TmuxWindow
import org.connectbot.tmux.TmuxWindowActivity
import org.connectbot.tmux.TmuxWindowId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.io.IOException
import java.util.UUID

/** The tmux tabs of a host in control mode, as the console view model keeps them. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConsoleViewModelTmuxTest {
    private val testDispatcher = StandardTestDispatcher()
    private val dispatchers = CoroutineDispatchers(default = testDispatcher, io = testDispatcher, main = testDispatcher)
    private lateinit var terminalManager: TerminalManager
    private lateinit var savedStateHandle: SavedStateHandle
    private val bridgesFlow = MutableStateFlow<List<TerminalBridge>>(emptyList())

    private val session = mock(TmuxControlSession::class.java)
    private val windows = MutableStateFlow<List<TmuxWindow>>(emptyList())
    private val shown = MutableStateFlow<TmuxWindowId?>(null)
    private val activity = MutableStateFlow<Map<TmuxWindowId, TmuxWindowActivity>>(emptyMap())
    private val shownRequests = mutableListOf<TmuxWindowId?>()
    private val prefix = TmuxPrefix()
    private val currentSession = MutableStateFlow<TmuxSessionRef?>(null)
    private val sessionsVersion = MutableStateFlow(0L)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        terminalManager = mock(TerminalManager::class.java)
        savedStateHandle = mock(SavedStateHandle::class.java)
        `when`(terminalManager.bridgesFlow).thenReturn(bridgesFlow)
        `when`(terminalManager.hostStatusChangedFlow).thenReturn(MutableSharedFlow())
        `when`(terminalManager.tmuxWindowRequest).thenReturn(MutableStateFlow(null))
        `when`(savedStateHandle.get<String>("hostId")).thenReturn(EntityIds.NONE.toString())
        `when`(session.windows).thenReturn(windows)
        `when`(session.shownWindow).thenReturn(shown)
        `when`(session.activity).thenReturn(activity)
        `when`(session.prefix).thenReturn(prefix)
        `when`(session.currentSession).thenReturn(currentSession)
        `when`(session.sessionsVersion).thenReturn(sessionsVersion)
        // Like the engine: the shown window is whatever the app asked for last. Bounded, so
        // that two consoles undoing each other's window end the test instead of looping.
        doAnswer { invocation ->
            val window = invocation.arguments[0] as TmuxWindowId?
            shownRequests += window
            if (shownRequests.size < MAX_SHOW_REQUESTS) shown.value = window
            null
        }.`when`(session).showWindow(org.mockito.ArgumentMatchers.any())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun hostInControlModeShowsItsFirstWindow() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w1) = listOf(window(0), window(1))
        windows.value = listOf(w0, w1)
        val viewModel = viewModel(host)

        val state = viewModel.uiState.value
        assertEquals(listOf(w0, w1), state.tmux?.windows)
        assertEquals(TmuxWindowId(0), state.tmux?.selectedWindow)
        assertSame(w0.bridge, state.terminalBridge)
        assertEquals(listOf<TmuxWindowId?>(TmuxWindowId(0)), shownRequests)
    }

    @Test
    fun hostWithoutControlModeHasNoTabs() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(null))
        val viewModel = viewModel(host)

        assertNull(viewModel.uiState.value.tmux)
        assertSame(host, viewModel.uiState.value.terminalBridge)
        verify(session, never()).showWindow(org.mockito.ArgumentMatchers.any())
    }

    @Test
    fun selectingATabShowsItsWindowAndItsTerminal() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w1) = listOf(window(0), window(1))
        windows.value = listOf(w0, w1)
        val viewModel = viewModel(host)

        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(1), shown.value)
        // Swiping or tapping a tab that tmux does not know is ignored.
        viewModel.selectTmuxWindow(TmuxWindowId(9))
        advanceUntilIdle()
        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
    }

    @Test
    fun closedWindowShowsItsLeftNeighbourElseItsRightOne() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w1, w2, w3) = listOf(window(0), window(1), window(2), window(3))
        windows.value = listOf(w0, w1, w2, w3)
        val viewModel = viewModel(host)

        // Left neighbour: w1, not the first window w0.
        viewModel.selectTmuxWindow(TmuxWindowId(2))
        advanceUntilIdle()
        shown.value = null // the engine forgets the shown window when it closes
        windows.value = listOf(w0, w1, w3)
        advanceUntilIdle()
        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(1), shown.value)

        // No left neighbour: the right one, w1, not the last window w3.
        viewModel.selectTmuxWindow(TmuxWindowId(0))
        advanceUntilIdle()
        shown.value = null
        windows.value = listOf(w1, w3)
        advanceUntilIdle()
        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(1), shown.value)
    }

    @Test
    fun closingAnotherWindowKeepsTheShownOne() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w1, w2) = listOf(window(0), window(1), window(2))
        windows.value = listOf(w0, w1, w2)
        val viewModel = viewModel(host)
        viewModel.selectTmuxWindow(TmuxWindowId(2))
        advanceUntilIdle()

        windows.value = listOf(w1, w2)
        advanceUntilIdle()
        assertSame(w2.bridge, viewModel.uiState.value.terminalBridge)
    }

    @Test
    fun neighbourOfAClosedWindowIsLeftThenRight() {
        val (a, b, c, d) = listOf(TmuxWindowId(1), TmuxWindowId(2), TmuxWindowId(3), TmuxWindowId(4))
        assertEquals(b, tmuxNeighbourWindow(listOf(a, b, c, d), listOf(a, b, d), c))
        // Both left neighbours closed at once: the nearest left one that remains, else right.
        assertEquals(a, tmuxNeighbourWindow(listOf(a, b, c, d), listOf(a, d), c))
        assertEquals(d, tmuxNeighbourWindow(listOf(a, b, c, d), listOf(d), c))
        assertEquals(b, tmuxNeighbourWindow(listOf(a, b), listOf(b), a))
        assertNull(tmuxNeighbourWindow(listOf(a), emptyList(), a))
    }

    @Test
    fun newWindowIsShownOnceTmuxAnnouncesIt() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val w0 = window(0)
        val w5 = window(5)
        windows.value = listOf(w0)
        `when`(session.newWindow()).thenReturn(TmuxWindowId(5))
        val viewModel = viewModel(host)

        viewModel.newTmuxWindow()
        advanceUntilIdle()
        assertSame("Not shown before tmux lists it", w0.bridge, viewModel.uiState.value.terminalBridge)

        windows.value = listOf(w0, w5)
        advanceUntilIdle()
        assertSame(w5.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(5), shown.value)
    }

    @Test
    fun newWindowAlreadyListedIsShownAtOnce() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w5) = listOf(window(0), window(5))
        windows.value = listOf(w0)
        `when`(session.newWindow()).thenAnswer {
            windows.value = listOf(w0, w5)
            TmuxWindowId(5)
        }
        val viewModel = viewModel(host)

        viewModel.newTmuxWindow()
        advanceUntilIdle()
        assertSame(w5.bridge, viewModel.uiState.value.terminalBridge)
    }

    @Test
    fun closeKillsTheWindowOnTheServer() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1))
        val viewModel = viewModel(host)

        viewModel.closeTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        verify(session).killWindow(TmuxWindowId(1))
        verify(session, never()).killWindow(TmuxWindowId(0))
        assertNull(viewModel.uiState.value.tmux?.failure)
    }

    @Test
    fun failedTmuxCommandsAreReported() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0))
        `when`(session.newWindow()).thenAnswer { throw IOException("tmux: no space for new window") }
        `when`(session.killWindow(TmuxWindowId(0))).thenAnswer { throw IOException("tmux: can't find window") }
        val viewModel = viewModel(host)

        viewModel.newTmuxWindow()
        advanceUntilIdle()
        val first = viewModel.uiState.value.tmux?.failure
        assertEquals(TmuxAction.NEW_WINDOW, first?.action)

        viewModel.closeTmuxWindow(TmuxWindowId(0))
        advanceUntilIdle()
        val second = viewModel.uiState.value.tmux?.failure
        assertEquals(TmuxAction.CLOSE_WINDOW, second?.action)
        assertFalse(first == second)
    }

    @Test
    fun endOfControlModeReturnsToTheHostTerminal() = runTest {
        val tmuxSession = MutableStateFlow<TmuxControlSession?>(session)
        val host = hostBridge(UUID(0, 1), tmuxSession)
        windows.value = listOf(window(0))
        val viewModel = viewModel(host)
        assertTrue(viewModel.uiState.value.tmux != null)

        tmuxSession.value = null
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.tmux)
        assertSame(host, viewModel.uiState.value.terminalBridge)
    }

    @Test
    fun tabsFollowTheSelectedHost() = runTest {
        val tmuxHost = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val plainHost = hostBridge(UUID(0, 2), MutableStateFlow(null))
        windows.value = listOf(window(0))
        val viewModel = viewModel(tmuxHost, plainHost)
        assertTrue(viewModel.uiState.value.tmux != null)

        viewModel.selectBridge(1)
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.tmux)
        assertSame(plainHost, viewModel.uiState.value.terminalBridge)

        viewModel.selectBridge(0)
        advanceUntilIdle()
        assertEquals(TmuxWindowId(0), viewModel.uiState.value.tmux?.selectedWindow)
    }

    @Test
    fun leavingATmuxHostGivesBackTheWindowSizeAndReturningShowsTheSameTab() = runTest {
        val tmuxHost = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val plainHost = hostBridge(UUID(0, 2), MutableStateFlow(null))
        val (w0, w1, w2) = listOf(window(0), window(1), window(2))
        windows.value = listOf(w0, w1, w2)
        val viewModel = viewModel(tmuxHost, plainHost)
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        viewModel.selectBridge(1)
        advanceUntilIdle()
        assertNull("The phone no longer sizes a window it does not show", shown.value)

        viewModel.selectBridge(0)
        advanceUntilIdle()
        assertEquals(TmuxWindowId(1), shown.value)
        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
    }

    @Test
    fun closedConsoleGivesBackTheWindowSizeAndReopeningShowsTheSameTab() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1))
        val viewModel = viewModel(host)
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        viewModel.setConsoleVisible(false)
        advanceUntilIdle()
        assertNull(shown.value)
        // Changes while closed do not size anything.
        windows.value = listOf(window(0), window(1), window(2))
        advanceUntilIdle()
        assertNull(shown.value)

        viewModel.setConsoleVisible(true)
        advanceUntilIdle()
        assertEquals(TmuxWindowId(1), shown.value)
    }

    @Test
    fun tabsOfAnotherHostAreNeverShownForTheCurrentHost() = runTest {
        val tmuxHost = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val plainHost = hostBridge(UUID(0, 2), MutableStateFlow(null))
        windows.value = listOf(window(0))
        val viewModel = viewModel(tmuxHost, plainHost)

        // Before the tmux observer caught up with the switch.
        viewModel.selectBridge(1)
        val state = viewModel.uiState.value
        assertSame(plainHost, state.terminalBridge)
        assertNull(state.currentTmux)
        assertEquals(SwipePages(current = 1, count = 2), state.swipePages())
    }

    @Test
    fun fontSizeIsSavedForTheShownWindowOnly() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w1) = listOf(window(0), window(1))
        windows.value = listOf(w0, w1)
        val profile = TerminalBridge.ActiveProfile(UUID(0, 3), UUID(0, 3))
        `when`(w0.bridge.saveFontSize(profile, 16)).thenReturn(true)
        val viewModel = viewModel(host)

        assertTrue(viewModel.saveFontSize(w0.bridge, profile, 16))
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        assertFalse(viewModel.saveFontSize(w0.bridge, profile, 16))
    }

    @Test
    fun renameTargetsTheLongPressedWindowNotTheShownOne() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1))
        val viewModel = viewModel(host)
        assertEquals(TmuxWindowId(0), viewModel.uiState.value.tmux?.selectedWindow)

        viewModel.renameTmuxWindow(TmuxWindowId(1), "  build\n\u0007 ")
        advanceUntilIdle()

        verify(session).renameWindow(TmuxWindowId(1), "build")
        verify(session, never()).renameWindow(TmuxWindowId(0), "build")
        assertNull(viewModel.uiState.value.tmux?.failure)
    }

    @Test
    fun emptyNameLetsTmuxNameTheWindowAgain() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1))
        val viewModel = viewModel(host)

        viewModel.renameTmuxWindow(TmuxWindowId(1), " \t ")
        advanceUntilIdle()

        verify(session).renameWindow(TmuxWindowId(1), null)
    }

    @Test
    fun windowNamesAreCutToWhatTmuxShouldGet() {
        assertEquals("ab", tmuxWindowNameInput("a\r\nb\u001b"))
        assertEquals("x".repeat(TMUX_WINDOW_NAME_MAX_LENGTH), tmuxWindowNameInput("x".repeat(100)))
        assertEquals("älter ✓", tmuxWindowNameInput("älter ✓"))
        // A character outside the BMP at the limit stays whole: kept when it is the 64th, dropped when the 65th.
        val emoji = "\uD83D\uDE80"
        assertEquals("x".repeat(63) + emoji, tmuxWindowNameInput("x".repeat(63) + emoji + "y"))
        assertEquals("x".repeat(64), tmuxWindowNameInput("x".repeat(64) + emoji))
        assertEquals(emoji.repeat(64), tmuxWindowNameInput(emoji.repeat(70)))
    }

    @Test
    fun failedRenameIsReported() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1))
        `when`(session.renameWindow(TmuxWindowId(1), "build")).thenAnswer { throw IOException("tmux: can't find window") }
        val viewModel = viewModel(host)

        viewModel.renameTmuxWindow(TmuxWindowId(1), "build")
        advanceUntilIdle()

        assertEquals(TmuxAction.RENAME_WINDOW, viewModel.uiState.value.tmux?.failure?.action)
    }

    @Test
    fun tabLabelFollowsTheNameTmuxAnnounced() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w1) = listOf(window(0), window(1))
        windows.value = listOf(w0, w1)
        val viewModel = viewModel(host)
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        windows.value = listOf(w0, w1.copy(name = "build"))
        advanceUntilIdle()

        val tmux = viewModel.uiState.value.tmux
        assertEquals(listOf("w0", "build"), tmux?.windows?.map { it.name })
        assertEquals(TmuxWindowId(1), tmux?.selectedWindow)
    }

    @Test
    fun reconnectShowsTheTabShownBefore() = runTest {
        val tmuxSession = MutableStateFlow<TmuxControlSession?>(session)
        val host = hostBridge(UUID(0, 1), tmuxSession)
        windows.value = listOf(window(0), window(1), window(2))
        val viewModel = viewModel(host)
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        // The connection drops; the reconnect attaches a new session, whose windows come later.
        tmuxSession.value = null
        advanceUntilIdle()
        val again = FakeSession()
        tmuxSession.value = again.session
        advanceUntilIdle()
        again.windows.value = listOf(window(0), window(1), window(2))
        advanceUntilIdle()

        assertEquals(TmuxWindowId(1), viewModel.uiState.value.tmux?.selectedWindow)
        assertEquals(listOf<TmuxWindowId?>(TmuxWindowId(1)), again.shownRequests)
    }

    @Test
    fun newBridgeForTheSameHostShowsTheTabShownBefore() = runTest {
        val first = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1))
        val viewModel = viewModel(first)
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        val again = FakeSession()
        again.windows.value = listOf(window(0), window(1))
        bridgesFlow.value = listOf(hostBridge(UUID(0, 1), MutableStateFlow(again.session)))
        advanceUntilIdle()

        assertEquals(TmuxWindowId(1), viewModel.uiState.value.tmux?.selectedWindow)
        assertEquals(TmuxWindowId(1), again.shown.value)
    }

    @Test
    fun reconnectShowsTheFirstTabWhenTheOneShownBeforeIsGone() = runTest {
        val tmuxSession = MutableStateFlow<TmuxControlSession?>(session)
        val host = hostBridge(UUID(0, 1), tmuxSession)
        windows.value = listOf(window(0), window(1), window(2))
        val viewModel = viewModel(host)
        viewModel.selectTmuxWindow(TmuxWindowId(2))
        advanceUntilIdle()

        tmuxSession.value = null
        advanceUntilIdle()
        val again = FakeSession()
        again.windows.value = listOf(window(0), window(1))
        tmuxSession.value = again.session
        advanceUntilIdle()

        assertEquals(TmuxWindowId(0), viewModel.uiState.value.tmux?.selectedWindow)
        assertEquals(TmuxWindowId(0), again.shown.value)
    }

    @Test
    fun anotherHostDoesNotTakeTheTabOfTheFirst() = runTest {
        val firstHost = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1))
        val other = FakeSession()
        other.windows.value = listOf(window(0), window(1))
        val secondHost = hostBridge(UUID(0, 2), MutableStateFlow(other.session))
        val viewModel = viewModel(firstHost, secondHost)
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        viewModel.selectBridge(1)
        advanceUntilIdle()

        assertEquals(TmuxWindowId(0), viewModel.uiState.value.tmux?.selectedWindow)
    }

    @Test
    fun tabsShowWhatHappenedInWindowsThatAreNotInView() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1), window(2))
        val viewModel = viewModel(host)

        activity.value = mapOf(TmuxWindowId(1) to TmuxWindowActivity.OUTPUT, TmuxWindowId(2) to TmuxWindowActivity.BELL)
        advanceUntilIdle()
        assertEquals(
            mapOf(TmuxWindowId(1) to TmuxWindowActivity.OUTPUT, TmuxWindowId(2) to TmuxWindowActivity.BELL),
            viewModel.uiState.value.tmux?.tabMarks,
        )

        // Output in the window in view, reported before the engine saw the switch, marks no tab.
        viewModel.selectTmuxWindow(TmuxWindowId(2))
        advanceUntilIdle()
        assertEquals(mapOf(TmuxWindowId(1) to TmuxWindowActivity.OUTPUT), viewModel.uiState.value.tmux?.tabMarks)

        // The engine clears the mark of the window it shows; leaving the tab does not bring it back.
        activity.value = mapOf(TmuxWindowId(1) to TmuxWindowActivity.OUTPUT)
        viewModel.selectTmuxWindow(TmuxWindowId(0))
        advanceUntilIdle()
        assertEquals(mapOf(TmuxWindowId(1) to TmuxWindowActivity.OUTPUT), viewModel.uiState.value.tmux?.tabMarks)
    }

    @Test
    fun keysAfterThePrefixMoveBetweenTabsLikeTmuxWithoutWrapping() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w1, w3) = listOf(window(0), window(1), window(3))
        windows.value = listOf(w0, w1, w3)
        prefix.use(TmuxPrefixKey.parse("C-j"))
        val viewModel = viewModel(host)
        fun selected() = viewModel.uiState.value.tmux?.selectedWindow

        typeAfterPrefix("n")
        assertEquals(TmuxWindowId(1), selected())
        typeAfterPrefix("n")
        assertEquals(TmuxWindowId(3), selected())
        // Like a swipe: the last tab stays.
        typeAfterPrefix("n")
        assertEquals(TmuxWindowId(3), selected())
        typeAfterPrefix("p")
        typeAfterPrefix("p")
        assertEquals(TmuxWindowId(0), selected())
        typeAfterPrefix("p")
        assertEquals(TmuxWindowId(0), selected())
        assertEquals(TmuxWindowId(0), shown.value)

        // A number is the tmux index; an index without a window changes nothing.
        typeAfterPrefix("3")
        assertEquals(TmuxWindowId(3), selected())
        assertSame(w3.bridge, viewModel.uiState.value.terminalBridge)
        typeAfterPrefix("2")
        assertEquals(TmuxWindowId(3), selected())
        // Tab: the tab shown before, back and forth.
        typeAfterPrefix("\t")
        assertEquals(TmuxWindowId(0), selected())
        typeAfterPrefix("\t")
        assertEquals(TmuxWindowId(3), selected())
        // Local only: tmux is never asked to change its current window.
        verify(session, never()).newWindow()
    }

    @Test
    fun prefixOpensAWindowAndDetachesLikeTheConsole() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        val (w0, w5) = listOf(window(0), window(5))
        windows.value = listOf(w0)
        `when`(session.newWindow()).thenAnswer {
            windows.value = listOf(w0, w5)
            TmuxWindowId(5)
        }
        prefix.use(TmuxPrefixKey.parse("C-j"))
        val viewModel = viewModel(host)

        typeAfterPrefix("c")
        assertSame(w5.bridge, viewModel.uiState.value.terminalBridge)
        verify(host, never()).dispatchDisconnect(DisconnectReason.USER_REQUESTED)

        typeAfterPrefix("d")
        verify(host).dispatchDisconnect(DisconnectReason.USER_REQUESTED)
    }

    @Test
    fun chipShowsWhileThePrefixWaitsForItsKey() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0))
        prefix.use(TmuxPrefixKey.parse("C-j"))
        val viewModel = viewModel(host)
        assertFalse(viewModel.uiState.value.tmux!!.prefixPending)

        prefix.onTyped(byteArrayOf(0x0a), ctrlKey = true)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.tmux!!.prefixPending)
        prefix.onTyped(byteArrayOf(0x1b))
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.tmux!!.prefixPending)
    }

    @Test
    fun twoConsolesOnOneHostNeverUndoEachOthersTab() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0), window(1))
        prefix.use(TmuxPrefixKey.parse("C-j"))
        val outgoing = viewModel(host)
        assertEquals(listOf<TmuxWindowId?>(TmuxWindowId(0)), shownRequests)

        // A second console of the same host comes on screen while the first still shows.
        val incoming = ConsoleViewModel(savedStateHandle, dispatchers)
        incoming.setConsoleVisible(true)
        incoming.setTerminalManager(terminalManager)
        advanceUntilIdle()
        incoming.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()
        activity.value = mapOf(TmuxWindowId(0) to TmuxWindowActivity.OUTPUT)
        advanceUntilIdle()
        assertEquals(listOf<TmuxWindowId?>(TmuxWindowId(0), TmuxWindowId(1)), shownRequests)
        assertEquals(TmuxWindowId(0), outgoing.uiState.value.tmux?.selectedWindow)

        // Only the console with the display acts on the prefix.
        typeAfterPrefix("p")
        assertEquals(TmuxWindowId(0), incoming.uiState.value.tmux?.selectedWindow)
        assertEquals(TmuxWindowId(0), outgoing.uiState.value.tmux?.selectedWindow)
        assertEquals(TmuxWindowId(0), shown.value)

        // The outgoing console leaving the screen does not take the size from the incoming one.
        shownRequests.clear()
        outgoing.setConsoleVisible(false)
        advanceUntilIdle()
        assertEquals(emptyList<TmuxWindowId?>(), shownRequests)
        assertEquals(TmuxWindowId(0), shown.value)
    }

    @Test
    fun switchedSessionReplacesTheTabsAndShowsItsFirstWindow() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        currentSession.value = TmuxSessionRef(TmuxSessionId(0), "main")
        windows.value = listOf(window(0), window(1))
        val viewModel = viewModel(host)
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()
        assertEquals(TmuxSessionRef(TmuxSessionId(0), "main"), viewModel.uiState.value.tmux?.currentSession)

        // The engine forgets the windows of the session left, then names the new one.
        shown.value = null
        val (w5, w6) = listOf(window(5), window(6))
        windows.value = listOf(w5, w6)
        currentSession.value = TmuxSessionRef(TmuxSessionId(2), "work")
        advanceUntilIdle()

        val tmux = viewModel.uiState.value.tmux!!
        assertEquals(listOf(w5, w6), tmux.windows)
        assertEquals(TmuxWindowId(5), tmux.selectedWindow)
        assertSame(w5.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(5), shown.value)
        assertEquals(TmuxSessionRef(TmuxSessionId(2), "work"), tmux.currentSession)
    }

    @Test
    fun sessionsAreListedOnlyWhileWatchedAndFollowEveryChange() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0))
        val first = listOf(sessionInfo(0, "main", current = true))
        val second = first + sessionInfo(1, "work")
        `when`(session.listSessions()).thenReturn(first, second)
        val viewModel = viewModel(host)
        verify(session, never()).listSessions()
        assertNull(viewModel.uiState.value.tmux?.sessions)

        viewModel.watchTmuxSessions(true)
        advanceUntilIdle()
        assertEquals(first, viewModel.uiState.value.tmux?.sessions)

        // tmux announced a change: listed again; later tab updates keep the list.
        sessionsVersion.value++
        advanceUntilIdle()
        assertEquals(second, viewModel.uiState.value.tmux?.sessions)
        windows.value = listOf(window(0), window(1))
        advanceUntilIdle()
        assertEquals(second, viewModel.uiState.value.tmux?.sessions)

        viewModel.watchTmuxSessions(false)
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.tmux?.sessions)
        sessionsVersion.value++
        advanceUntilIdle()
        verify(session, org.mockito.Mockito.times(2)).listSessions()
    }

    @Test
    fun newSessionIsCreatedThenShown() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0))
        val calls = mutableListOf<String>()
        `when`(session.newSession("build")).thenAnswer {
            calls += "new"
            TmuxSessionId(7)
        }
        `when`(session.switchSession(TmuxSessionId(7))).thenAnswer { calls += "switch" }
        val viewModel = viewModel(host)

        viewModel.newTmuxSession("  build\n")
        advanceUntilIdle()

        assertEquals(listOf("new", "switch"), calls)
        assertNull(viewModel.uiState.value.tmux?.failure)
    }

    @Test
    fun sessionNamesTmuxWouldChangeAreNeverSent() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0))
        val viewModel = viewModel(host)

        for (name in listOf("", "   ", "a:b", "v1.2")) {
            viewModel.newTmuxSession(name)
            viewModel.renameTmuxSession(TmuxSessionId(0), name)
        }
        advanceUntilIdle()

        verify(session, never()).newSession(org.mockito.ArgumentMatchers.anyString())
        verify(session, never()).renameSession(TmuxSessionId(org.mockito.ArgumentMatchers.anyInt()), org.mockito.ArgumentMatchers.anyString())
        viewModel.renameTmuxSession(TmuxSessionId(0), " -my work ")
        advanceUntilIdle()
        verify(session).renameSession(TmuxSessionId(0), "-my work")
    }

    @Test
    fun sessionNameRules() {
        assertTrue(isValidTmuxSessionName("main"))
        assertTrue(isValidTmuxSessionName("älter ✓ #1"))
        assertFalse(isValidTmuxSessionName(""))
        assertFalse(isValidTmuxSessionName(" "))
        assertFalse(isValidTmuxSessionName("a:b"))
        assertFalse(isValidTmuxSessionName("a.b"))
    }

    @Test
    fun switchAndKillTargetTheChosenSession() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0))
        `when`(session.killSession(TmuxSessionId(3), false)).thenReturn(true)
        `when`(session.killSession(TmuxSessionId(0), true)).thenReturn(true)
        val viewModel = viewModel(host)

        viewModel.switchTmuxSession(TmuxSessionId(2))
        viewModel.killTmuxSession(TmuxSessionId(3), allowLast = false)
        viewModel.killTmuxSession(TmuxSessionId(0), allowLast = true)
        advanceUntilIdle()

        verify(session).switchSession(TmuxSessionId(2))
        verify(session).killSession(TmuxSessionId(3), false)
        verify(session).killSession(TmuxSessionId(0), true)
        assertNull(viewModel.uiState.value.tmux?.failure)
    }

    @Test
    fun killNotDoneBecauseTheSessionTurnedOutLastIsReported() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0))
        `when`(session.killSession(TmuxSessionId(0), false)).thenReturn(false)
        `when`(session.switchSession(TmuxSessionId(9))).thenAnswer { throw IOException("tmux: can't find session") }
        val viewModel = viewModel(host)

        viewModel.killTmuxSession(TmuxSessionId(0), allowLast = false)
        advanceUntilIdle()
        assertEquals(TmuxAction.KILL_SESSION, viewModel.uiState.value.tmux?.failure?.action)

        viewModel.switchTmuxSession(TmuxSessionId(9))
        advanceUntilIdle()
        assertEquals(TmuxAction.SWITCH_SESSION, viewModel.uiState.value.tmux?.failure?.action)
    }

    @Test
    fun aFailureIsReportedOnce() = runTest {
        val host = hostBridge(UUID(0, 1), MutableStateFlow(session))
        windows.value = listOf(window(0))
        `when`(session.newWindow()).thenAnswer { throw IOException("tmux: no space for new window") }
        val viewModel = viewModel(host)
        viewModel.newTmuxWindow()
        advanceUntilIdle()
        val failure = viewModel.uiState.value.tmux?.failure!!

        viewModel.tmuxFailureShown(failure)
        assertNull(viewModel.uiState.value.tmux?.failure)
        // Later updates of the tabs do not bring it back.
        windows.value = listOf(window(0), window(1))
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.tmux?.failure)
    }

    /** Types the prefix and then [key], as a user does in the shown window. */
    private fun TestScope.typeAfterPrefix(key: String) {
        prefix.onTyped(byteArrayOf(0x0a), ctrlKey = true)
        prefix.onTyped(key.encodeToByteArray())
        advanceUntilIdle()
    }

    /** A second engine whose shown window is whatever the app asked for last. */
    private class FakeSession {
        val session: TmuxControlSession = mock(TmuxControlSession::class.java)
        val windows = MutableStateFlow<List<TmuxWindow>>(emptyList())
        val shown = MutableStateFlow<TmuxWindowId?>(null)
        val shownRequests = mutableListOf<TmuxWindowId?>()

        init {
            `when`(session.windows).thenReturn(windows)
            `when`(session.shownWindow).thenReturn(shown)
            `when`(session.activity).thenReturn(MutableStateFlow(emptyMap()))
            `when`(session.prefix).thenReturn(TmuxPrefix())
            `when`(session.currentSession).thenReturn(MutableStateFlow(null))
            doAnswer { invocation ->
                val window = invocation.arguments[0] as TmuxWindowId?
                shownRequests += window
                shown.value = window
                null
            }.`when`(session).showWindow(org.mockito.ArgumentMatchers.any())
        }
    }

    private companion object {
        const val MAX_SHOW_REQUESTS = 20
    }

    private fun TestScope.viewModel(vararg hosts: TerminalBridge): ConsoleViewModel {
        bridgesFlow.value = hosts.toList()
        val viewModel = ConsoleViewModel(savedStateHandle, dispatchers)
        viewModel.setTerminalManager(terminalManager)
        advanceUntilIdle()
        return viewModel
    }

    private fun hostBridge(id: UUID, tmuxSession: MutableStateFlow<TmuxControlSession?>): TerminalBridge {
        val bridge = mock(TerminalBridge::class.java)
        `when`(bridge.host).thenReturn(Host(id = id, nickname = "test@example.com", hostname = "example.com", protocol = "ssh", username = "test"))
        `when`(bridge.progressState).thenReturn(MutableStateFlow(null))
        `when`(bridge.networkStatusMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.tmuxSession).thenReturn(tmuxSession)
        `when`(bridge.shellIntegration).thenReturn(ShellIntegrationState(clock = { 0L }, monotonicClock = { 0L }))
        return bridge
    }

    private fun sessionInfo(id: Int, name: String, current: Boolean = false) = TmuxSessionInfo(TmuxSessionId(id), name, 1, 0, 0L, current)

    private fun window(index: Int) = TmuxWindow(
        id = TmuxWindowId(index),
        index = index,
        name = "w$index",
        activePane = TmuxPaneId(index),
        bridge = mock(TerminalBridge::class.java).also {
            `when`(it.shellIntegration).thenReturn(ShellIntegrationState(clock = { 0L }, monotonicClock = { 0L }))
        },
    )
}
