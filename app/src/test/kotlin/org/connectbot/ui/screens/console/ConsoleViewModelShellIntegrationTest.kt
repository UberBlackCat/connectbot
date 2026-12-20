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
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.shellintegration.ShellIntegrationState
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxPaneId
import org.connectbot.tmux.TmuxPrefix
import org.connectbot.tmux.TmuxSessionId
import org.connectbot.tmux.TmuxSessionRef
import org.connectbot.tmux.TmuxWindow
import org.connectbot.tmux.TmuxWindowId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume

/** What the console offers from shell integration, always for the terminal it shows. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConsoleViewModelShellIntegrationTest {
    private val testDispatcher = StandardTestDispatcher()
    private val dispatchers = CoroutineDispatchers(default = testDispatcher, io = testDispatcher, main = testDispatcher)
    private val terminalManager = mock(TerminalManager::class.java)
    private val savedStateHandle = mock(SavedStateHandle::class.java)
    private val bridgesFlow = MutableStateFlow<List<TerminalBridge>>(emptyList())
    private val requests = MutableStateFlow<TerminalManager.TmuxWindowRequest?>(null)

    private val session = mock(TmuxControlSession::class.java)
    private val windows = MutableStateFlow<List<TmuxWindow>>(emptyList())
    private val shown = MutableStateFlow<TmuxWindowId?>(null)
    private val current = MutableStateFlow<TmuxSessionRef?>(null)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        `when`(terminalManager.bridgesFlow).thenReturn(bridgesFlow)
        `when`(terminalManager.hostStatusChangedFlow).thenReturn(MutableSharedFlow())
        `when`(terminalManager.tmuxWindowRequest).thenReturn(requests)
        // Like the manager: one console takes a request, once.
        val placeholder = TerminalManager.TmuxWindowRequest(mock(TerminalBridge::class.java), TmuxWindowId(0))
        doAnswer { requests.compareAndSet(it.arguments[0] as TerminalManager.TmuxWindowRequest, null) }
            .`when`(terminalManager).takeTmuxWindowRequest(any(TerminalManager.TmuxWindowRequest::class.java) ?: placeholder)
        `when`(savedStateHandle.get<String>("hostId")).thenReturn(EntityIds.NONE.toString())
        `when`(session.windows).thenReturn(windows)
        `when`(session.shownWindow).thenReturn(shown)
        `when`(session.activity).thenReturn(MutableStateFlow(emptyMap()))
        `when`(session.prefix).thenReturn(TmuxPrefix())
        `when`(session.currentSession).thenReturn(current)
        doAnswer {
            shown.value = it.arguments[0] as TmuxWindowId?
            null
        }.`when`(session).showWindow(any())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun lastOutputIsOfferedOnlyAfterTheShellReportedAFinishedCommand() = runTest {
        val host = bridge(UUID(0, 1), output = "total 0")
        val viewModel = viewModel(host)
        assertNull("No command yet", viewModel.lastCommandOutput())

        host.shellIntegration.feed(START_LS)
        advanceUntilIdle()
        assertNull("The command still runs", viewModel.lastCommandOutput())

        host.shellIntegration.feed(FINISHED_OK)
        advanceUntilIdle()
        assertEquals("total 0", viewModel.lastCommandOutput())
    }

    @Test
    fun commandEndedWithoutAnExitStatusHasNoOutputToCopy() = runTest {
        val host = bridge(UUID(0, 1), output = "output of an older command")
        val viewModel = viewModel(host)

        // A new prompt without the end-of-command mark: termlib never saw this command end.
        host.shellIntegration.feed(START_LS + PROMPT)
        advanceUntilIdle()
        assertNull(viewModel.lastCommandOutput())
    }

    @Test
    fun lastOutputIsNotOfferedOnceTheScreenWasRedrawnWithoutItsMarks() = runTest {
        val host = bridge(UUID(0, 1), output = "rows termlib finds from marks left over")
        val viewModel = viewModel(host)
        host.shellIntegration.feed(START_LS + FINISHED_OK)
        advanceUntilIdle()
        assertEquals("rows termlib finds from marks left over", viewModel.lastCommandOutput())

        // A tmux capture redrew the screen: the marks no longer frame the command's output.
        host.shellIntegration.onScreenRedrawn()
        advanceUntilIdle()
        assertNull(viewModel.lastCommandOutput())

        host.shellIntegration.feed(START_LS + FINISHED_OK)
        advanceUntilIdle()
        assertEquals("The next command's output is framed again", "rows termlib finds from marks left over", viewModel.lastCommandOutput())
    }

    @Test
    fun lastOutputThatPrintedNothingIsNotOffered() = runTest {
        val host = bridge(UUID(0, 1), output = null)
        val viewModel = viewModel(host)
        host.shellIntegration.feed(START_LS + FINISHED_OK)
        advanceUntilIdle()
        assertNull(viewModel.lastCommandOutput())
    }

    @Test
    fun lastOutputComesFromTheShownTmuxWindow() = runTest {
        val host = bridge(UUID(0, 1), output = "host output", tmuxSession = session)
        val w0 = window(0, output = "w0 output")
        val w1 = window(1, output = "w1 output\n%")
        windows.value = listOf(w0, w1)
        val viewModel = viewModel(host)
        host.shellIntegration.feed(START_LS + FINISHED_OK)
        w1.bridge.shellIntegration.feed(START_LS + FINISHED_OK)
        advanceUntilIdle()

        // w0 is shown and its shell reported nothing, whatever the host's or w1's shell did.
        assertNull(viewModel.lastCommandOutput())
        verify(w1.bridge, never()).terminalEmulator

        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()
        assertEquals("w1 output", viewModel.lastCommandOutput())
        verify(host, never()).terminalEmulator
        verify(w0.bridge, never()).terminalEmulator
    }

    @Test
    fun promptSpMarkOnALineOfItsOwnIsNotCopied() {
        assertEquals("hello", copyableCommandOutput("hello\n%"))
        assertEquals("hello", copyableCommandOutput("hello\n  %  \n"))
        // Output that merely ends in a percent sign stays as it is.
        assertEquals("disk 50%", copyableCommandOutput("disk 50%"))
        assertEquals("a\n%\nb", copyableCommandOutput("a\n%\nb"))
        assertNull(copyableCommandOutput("%"))
        assertNull(copyableCommandOutput("  \n"))
        assertNull(copyableCommandOutput(null))
    }

    @Test
    fun failedCommandsAreThoseOfTheShownTerminalNewestFirst() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        val w0 = window(0)
        val w1 = window(1)
        windows.value = listOf(w0, w1)
        val viewModel = viewModel(host)
        assertTrue("Nothing failed yet", viewModel.uiState.value.currentShell?.failedCommands.orEmpty().isEmpty())

        host.shellIntegration.feed(command("host-fails", exit = 1))
        w1.bridge.shellIntegration.feed(command("first", exit = 2) + command("ok", exit = 0) + command("second", exit = 127))
        advanceUntilIdle()
        assertTrue("w0 is shown", viewModel.uiState.value.currentShell?.failedCommands.orEmpty().isEmpty())

        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()
        val failed = viewModel.uiState.value.currentShell?.failedCommands.orEmpty()
        assertEquals(listOf("second", "first"), failed.map { it.text })
        assertEquals(listOf(127, 2), failed.map { it.exitCode })
    }

    @Test
    fun failedCommandsOfAPlainHostFollowTheSelectedHost() = runTest {
        val first = bridge(UUID(0, 1))
        val second = bridge(UUID(0, 2))
        val viewModel = viewModel(first, second)
        first.shellIntegration.feed(command("make", exit = 2))
        advanceUntilIdle()
        assertEquals(listOf("make"), viewModel.uiState.value.currentShell?.failedCommands?.map { it.text })

        viewModel.selectBridge(1)
        // Before the observer caught up, the other host's list is not shown for this one.
        assertNull(viewModel.uiState.value.currentShell)
        advanceUntilIdle()
        assertSame(second, viewModel.uiState.value.currentShell?.bridge)
        assertTrue(viewModel.uiState.value.currentShell!!.failedCommands.isEmpty())
    }

    @Test
    fun tabsNameTheDirectoryOfTheirWindowsShell() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        val (w0, w1, w2) = listOf(window(0), window(1), window(2))
        windows.value = listOf(w0, w1, w2)
        val viewModel = viewModel(host)
        assertTrue(viewModel.uiState.value.tmux!!.directories.isEmpty())

        w0.bridge.shellIntegration.feed(cwd("/home/test/src%20dir"))
        w1.bridge.shellIntegration.feed(cwd("/"))
        host.shellIntegration.feed(cwd("/var/log"))
        advanceUntilIdle()
        assertEquals(mapOf(TmuxWindowId(0) to "src dir", TmuxWindowId(1) to "/"), viewModel.uiState.value.tmux!!.directories)

        w0.bridge.shellIntegration.feed(cwd("/etc/"))
        advanceUntilIdle()
        assertEquals("etc", viewModel.uiState.value.tmux!!.directories[TmuxWindowId(0)])
        assertEquals("Selection unchanged", TmuxWindowId(0), viewModel.uiState.value.tmux!!.selectedWindow)
    }

    @Test
    fun tabDirectoryIsTheLastPathSegment() {
        assertEquals("test", tmuxTabDirectory("/home/test"))
        assertEquals("test", tmuxTabDirectory("/home/test/"))
        assertEquals("/", tmuxTabDirectory("/"))
        assertEquals("/", tmuxTabDirectory("//"))
        assertNull(tmuxTabDirectory(""))
    }

    @Test
    fun notificationForATmuxWindowSelectsItsTab() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        val (w0, w1) = listOf(window(0), window(1))
        windows.value = listOf(w0, w1)
        val viewModel = viewModel(host)
        assertEquals(TmuxWindowId(0), viewModel.uiState.value.tmux?.selectedWindow)

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()

        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals("Selected locally, as by a tap on the tab", TmuxWindowId(1), shown.value)
        assertNull("Taken", requests.value)
    }

    @Test
    fun notificationForAClosedWindowJustOpensTheHost() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        val (w0, w1) = listOf(window(0), window(1))
        windows.value = listOf(w0, w1)
        val viewModel = viewModel(host)
        viewModel.selectTmuxWindow(TmuxWindowId(1))
        advanceUntilIdle()

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(9))
        advanceUntilIdle()

        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertNull(requests.value)
    }

    @Test
    fun notificationForAnotherHostIsLeftForItsConsole() = runTest {
        val shownHost = bridge(UUID(0, 1), tmuxSession = session)
        val otherHost = bridge(UUID(0, 2))
        windows.value = listOf(window(0), window(1))
        val viewModel = viewModel(shownHost, otherHost)

        val request = TerminalManager.TmuxWindowRequest(otherHost, TmuxWindowId(1))
        requests.value = request
        advanceUntilIdle()

        assertEquals(TmuxWindowId(0), viewModel.uiState.value.tmux?.selectedWindow)
        assertSame(request, requests.value)
    }

    @Test
    fun consoleOffScreenTakesTheRequestOnlyWhenItComesBack() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        val (w0, w1) = listOf(window(0), window(1))
        windows.value = listOf(w0, w1)
        val viewModel = viewModel(host)
        viewModel.setConsoleVisible(false)
        advanceUntilIdle()

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()
        assertSame(w0.bridge, viewModel.uiState.value.terminalBridge)
        assertTrue(requests.value != null)

        viewModel.setConsoleVisible(true)
        advanceUntilIdle()
        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(1), shown.value)
        assertNull(requests.value)
    }

    @Test
    fun requestWaitsUntilTmuxListsTheWindows() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        val viewModel = viewModel(host)

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()
        assertTrue("Kept while the window list is unknown", requests.value != null)

        val w1 = window(1)
        windows.value = listOf(window(0), w1)
        advanceUntilIdle()
        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertNull(requests.value)
    }

    @Test
    fun requestForAPlainHostIsDropped() = runTest {
        val host = bridge(UUID(0, 1))
        val viewModel = viewModel(host)

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()

        assertSame(host, viewModel.uiState.value.terminalBridge)
        assertNull(requests.value)
        assertFalse(viewModel.uiState.value.isLoading)
    }

    @Test
    fun requestWaitsWhileATmuxHostConnects() = runTest {
        // As after a cold start or a reconnect from the notification: control mode is not attached yet.
        val attached = MutableStateFlow<TmuxControlSession?>(null)
        val host = bridge(UUID(0, 1), tmuxSession = attached, tmuxControlMode = true)
        `when`(host.connecting).thenReturn(true)
        `when`(host.isDisconnected).thenReturn(true)
        val viewModel = viewModel(host)

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()
        assertTrue("Kept until control mode is attached", requests.value != null)

        val w1 = window(1)
        windows.value = listOf(window(0), w1)
        `when`(host.connecting).thenReturn(false)
        `when`(host.isDisconnected).thenReturn(false)
        attached.value = session
        advanceUntilIdle()
        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertNull(requests.value)
    }

    @Test
    fun requestForATmuxHostThatFellBackToAShellIsDropped() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = MutableStateFlow(null), tmuxControlMode = true)
        `when`(host.connecting).thenReturn(false)
        `when`(host.isDisconnected).thenReturn(false)
        val viewModel = viewModel(host)

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()

        assertSame(host, viewModel.uiState.value.terminalBridge)
        assertNull(requests.value)
    }

    @Test
    fun notificationAfterAReconnectShowsItsTabWithoutTheOneShownBefore() = runTest {
        val attached = MutableStateFlow<TmuxControlSession?>(session)
        val host = bridge(UUID(0, 1), tmuxSession = attached, tmuxControlMode = true)
        windows.value = listOf(window(0), window(1), window(2))
        val viewModel = viewModel(host)
        viewModel.selectTmuxWindow(TmuxWindowId(2))
        advanceUntilIdle()

        // The connection dropped; the notification of window 1 reconnects it.
        `when`(host.isDisconnected).thenReturn(true)
        attached.value = null
        advanceUntilIdle()
        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()
        `when`(host.isDisconnected).thenReturn(false)
        val again = mock(TmuxControlSession::class.java)
        val againShown = MutableStateFlow<TmuxWindowId?>(null)
        val shownRequests = mutableListOf<TmuxWindowId?>()
        val againWindows = MutableStateFlow(listOf(window(0), window(1), window(2)))
        `when`(again.windows).thenReturn(againWindows)
        `when`(again.shownWindow).thenReturn(againShown)
        `when`(again.activity).thenReturn(MutableStateFlow(emptyMap()))
        `when`(again.prefix).thenReturn(TmuxPrefix())
        `when`(again.currentSession).thenReturn(MutableStateFlow(null))
        doAnswer {
            shownRequests += it.arguments[0] as TmuxWindowId?
            againShown.value = it.arguments[0] as TmuxWindowId?
            null
        }.`when`(again).showWindow(any())
        attached.value = again
        advanceUntilIdle()

        // Window 1 straight away: the tab shown before the drop, window 2, never comes up.
        assertEquals(listOf<TmuxWindowId?>(TmuxWindowId(1)), shownRequests)
        assertEquals(TmuxWindowId(1), viewModel.uiState.value.tmux?.selectedWindow)
        assertNull(requests.value)
    }

    @Test
    fun notificationTabWinsOverAWindowOpenedJustBefore() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        val (w0, w1, w5) = listOf(window(0), window(1), window(5))
        windows.value = listOf(w0)
        `when`(session.newWindow()).thenReturn(TmuxWindowId(5))
        val viewModel = viewModel(host)
        // "+": tmux has not announced the new window yet.
        viewModel.newTmuxWindow()
        advanceUntilIdle()

        // The user taps a notification of window 1, which the tabs show with the new window.
        windows.value = listOf(w0, w1, w5)
        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()

        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(1), shown.value)
        assertNull(requests.value)
    }

    @Test
    fun windowOpenedBeforeANotificationTapDoesNotTakeOverItsTab() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        val (w0, w1, w5) = listOf(window(0), window(1), window(5))
        windows.value = listOf(w0, w1)
        // tmux's reply to new-window is still on its way.
        var reply: Continuation<Any?>? = null
        `when`(session.newWindow()).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            reply = invocation.rawArguments.last() as Continuation<Any?>
            COROUTINE_SUSPENDED
        }
        val viewModel = viewModel(host)
        viewModel.newTmuxWindow()
        advanceUntilIdle()

        // tmux answers "+" only after the user tapped the notification of window 1.
        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1))
        advanceUntilIdle()
        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        reply!!.resume(TmuxWindowId(5))
        windows.value = listOf(w0, w1, w5)
        advanceUntilIdle()

        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(1), shown.value)
    }

    @Test
    fun notificationOfAnotherTmuxSessionMovesBackAndShowsItsWindow() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        current.value = TmuxSessionRef(TmuxSessionId(0), "main")
        windows.value = listOf(window(0), window(1))
        val (w6, w7) = listOf(window(6), window(7))
        `when`(session.switchToWindow(TmuxSessionId(1), TmuxWindowId(7))).thenAnswer {
            // As the engine announces a switch: the windows first, then the session.
            windows.value = listOf(w6, w7)
            current.value = TmuxSessionRef(TmuxSessionId(1), "work")
            true
        }
        val viewModel = viewModel(host)

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(7), TmuxSessionId(1))
        advanceUntilIdle()

        assertSame(w7.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(7), shown.value)
        assertEquals(TmuxSessionId(1), viewModel.uiState.value.tmux?.currentSession?.id)
        assertNull(requests.value)
    }

    @Test
    fun notificationNeverShowsAWindowOfAnotherSessionByItsId() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        current.value = TmuxSessionRef(TmuxSessionId(0), "main")
        val (w0, w1) = listOf(window(0), window(1))
        windows.value = listOf(w0, w1)
        // Window 1 of session 1 is gone; session 0 has a window with that ID (a linked window, or a restarted server).
        `when`(session.switchToWindow(TmuxSessionId(1), TmuxWindowId(1))).thenReturn(false)
        val viewModel = viewModel(host)

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1), TmuxSessionId(1))
        advanceUntilIdle()

        verify(session).switchToWindow(TmuxSessionId(1), TmuxWindowId(1))
        assertSame("The console stays on the window it showed", w0.bridge, viewModel.uiState.value.terminalBridge)
        assertEquals(TmuxWindowId(0), shown.value)
        assertNull(requests.value)
    }

    @Test
    fun notificationOfTheShownSessionSelectsItsWindowWithoutMoving() = runTest {
        val host = bridge(UUID(0, 1), tmuxSession = session)
        current.value = TmuxSessionRef(TmuxSessionId(3), "main")
        val w1 = window(1)
        windows.value = listOf(window(0), w1)
        val viewModel = viewModel(host)

        requests.value = TerminalManager.TmuxWindowRequest(host, TmuxWindowId(1), TmuxSessionId(3))
        advanceUntilIdle()

        assertSame(w1.bridge, viewModel.uiState.value.terminalBridge)
        verify(session, never()).switchToWindow(TmuxSessionId(3), TmuxWindowId(1))
    }

    private fun TestScope.viewModel(vararg hosts: TerminalBridge): ConsoleViewModel {
        bridgesFlow.value = hosts.toList()
        val viewModel = ConsoleViewModel(savedStateHandle, dispatchers)
        viewModel.setTerminalManager(terminalManager)
        advanceUntilIdle()
        return viewModel
    }

    private fun bridge(id: UUID, output: String? = null, tmuxSession: TmuxControlSession? = null): TerminalBridge = bridge(id, output, MutableStateFlow(tmuxSession), tmuxControlMode = tmuxSession != null)

    private fun bridge(
        id: UUID,
        output: String? = null,
        tmuxSession: MutableStateFlow<TmuxControlSession?>,
        tmuxControlMode: Boolean,
    ): TerminalBridge {
        val bridge = terminalBridge(output)
        val host = Host(id = id, nickname = "test@example.com", hostname = "example.com", protocol = "ssh", username = "test", tmuxControlMode = tmuxControlMode)
        `when`(bridge.host).thenReturn(host)
        `when`(bridge.progressState).thenReturn(MutableStateFlow(null))
        `when`(bridge.networkStatusMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.tmuxSession).thenReturn(tmuxSession)
        return bridge
    }

    private fun window(index: Int, output: String? = null) = TmuxWindow(
        id = TmuxWindowId(index),
        index = index,
        name = "w$index",
        activePane = TmuxPaneId(index),
        bridge = terminalBridge(output),
    )

    private fun terminalBridge(output: String?): TerminalBridge {
        val bridge = mock(TerminalBridge::class.java)
        // TerminalEmulator is sealed; its implementation can be mocked without its native part.
        val emulator = mock(Class.forName("org.connectbot.terminal.TerminalEmulatorImpl")) as TerminalEmulator
        `when`(emulator.getLastCommandOutput()).thenReturn(output)
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.shellIntegration).thenReturn(ShellIntegrationState(clock = { 0L }, monotonicClock = { 0L }))
        return bridge
    }

    private fun ShellIntegrationState.feed(output: String) = scan(output.encodeToByteArray())

    private companion object {
        const val PROMPT = "\u001b]133;A\u0007$ \u001b]133;B\u0007"
        const val START_LS = "\u001b]633;E;ls\u0007\u001b]133;C\u0007"
        const val FINISHED_OK = "total 0\r\n\u001b]133;D;0\u0007"

        fun command(text: String, exit: Int) = "\u001b]633;E;$text\u0007\u001b]133;C\u0007\u001b]133;D;$exit\u0007"

        fun cwd(path: String) = "\u001b]7;file://example.com$path\u0007"
    }
}
