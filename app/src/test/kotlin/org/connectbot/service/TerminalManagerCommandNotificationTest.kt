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

package org.connectbot.service

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.shellintegration.ShellCommand
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxSessionId
import org.connectbot.tmux.TmuxWindowId
import org.connectbot.tmux.TmuxWindowTransport
import org.connectbot.util.PreferenceConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.spy
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TerminalManagerCommandNotificationTest {
    private val dispatcher = StandardTestDispatcher()
    private val hostA = Host(id = UUID(0, 1), nickname = "hostA")
    private val hostB = Host(id = UUID(0, 2), nickname = "hostB")
    private val tmuxHost = Host(id = UUID(0, 3), nickname = "tmuxHost")
    private val long = ShellCommand("make", startedAt = 0L, finishedAt = 60_000L, exitCode = 0, durationMillis = 60_000L)
    private lateinit var manager: TerminalManager
    private lateinit var bridgeA: TerminalBridge
    private lateinit var bridgeB: TerminalBridge
    private lateinit var tmuxHostBridge: TerminalBridge
    private lateinit var windowOne: TerminalBridge
    private val shownWindow = MutableStateFlow<TmuxWindowId?>(null)

    @Before
    fun setUp() {
        manager = spy(TerminalManager())
        manager.dispatchers = CoroutineDispatchers(default = dispatcher, io = dispatcher, main = dispatcher)
        manager.prefs = RuntimeEnvironment.getApplication().getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
        manager.connectionNotifier = mock(ConnectionNotifier::class.java)
        doReturn(true).`when`(manager).isUiVisible
        bridgeA = bridge(hostA)
        bridgeB = bridge(hostB)
        tmuxHostBridge = bridge(tmuxHost)
        val session = mock(TmuxControlSession::class.java)
        `when`(session.shownWindow).thenReturn(shownWindow)
        `when`(tmuxHostBridge.tmuxSession).thenReturn(MutableStateFlow(session))
        windowOne = bridge(tmuxHost)
        `when`(windowOne.notificationSessionId).thenReturn("window-session")
        `when`(windowOne.tmuxHostBridge).thenReturn(tmuxHostBridge)
        `when`(windowOne.transport).thenReturn(TmuxWindowTransport(TmuxWindowId(1), session))
        `when`(session.sessionOf(TmuxWindowId(1))).thenReturn(TmuxSessionId(3))
    }

    private fun session(host: Host) = NotificationSession("session-${host.id}", host, connected = true)

    @Test
    fun longCommandInAnotherHostsConsoleIsNotified() = runTest(dispatcher) {
        manager.setVisibleConsole(Any(), bridgeB)
        manager.onCommandFinished(bridgeA, long)
        advanceUntilIdle()
        verify(manager.connectionNotifier).showCommandFinished(manager, session(hostA), long)
    }

    @Test
    fun longCommandInTheVisibleConsoleIsNotNotified() = runTest(dispatcher) {
        manager.setVisibleConsole(Any(), bridgeA)
        manager.onCommandFinished(bridgeA, long)
        advanceUntilIdle()
        verifyNoCommandNotification()
    }

    @Test
    fun longCommandInTheVisibleConsoleIsNotifiedWhileTheAppIsInTheBackground() = runTest(dispatcher) {
        manager.setVisibleConsole(Any(), bridgeA)
        doReturn(false).`when`(manager).isUiVisible
        manager.onCommandFinished(bridgeA, long)
        advanceUntilIdle()
        verify(manager.connectionNotifier).showCommandFinished(manager, session(hostA), long)
    }

    @Test
    fun shortCommandIsNotNotified() = runTest(dispatcher) {
        manager.onCommandFinished(bridgeA, long.copy(durationMillis = 9_999L))
        advanceUntilIdle()
        verifyNoCommandNotification()
    }

    @Test
    fun configuredThresholdIsUsed() = runTest(dispatcher) {
        manager.prefs.edit { putString(PreferenceConstants.COMMAND_NOTIFICATION_SECONDS, "2") }
        val short = long.copy(durationMillis = 2_000L, exitCode = 1)
        manager.onCommandFinished(bridgeA, short)
        advanceUntilIdle()
        verify(manager.connectionNotifier).showCommandFinished(manager, session(hostA), short)
    }

    @Test
    fun disabledSettingSuppressesTheNotification() = runTest(dispatcher) {
        manager.prefs.edit { putBoolean(PreferenceConstants.COMMAND_NOTIFICATIONS, false) }
        manager.onCommandFinished(bridgeA, long)
        advanceUntilIdle()
        verifyNoCommandNotification()
    }

    @Test
    fun commandOfAReplacedConnectionIsNotNotified() = runTest(dispatcher) {
        manager.onCommandFinished(bridgeA, long)
        `when`(bridgeA.notificationSessionId).thenReturn("reconnected")
        advanceUntilIdle()
        verifyNoCommandNotification()
    }

    @Test
    fun tmuxWindowShownInTheVisibleConsoleIsInView() = runTest(dispatcher) {
        manager.setVisibleConsole(Any(), tmuxHostBridge)
        shownWindow.value = TmuxWindowId(1)
        manager.onCommandFinished(windowOne, long)
        advanceUntilIdle()
        verifyNoCommandNotification()
    }

    @Test
    fun tmuxWindowBehindAnotherTabIsNotifiedForItsHost() = runTest(dispatcher) {
        manager.setVisibleConsole(Any(), tmuxHostBridge)
        shownWindow.value = TmuxWindowId(2)
        manager.onCommandFinished(windowOne, long)
        advanceUntilIdle()
        // The notification belongs to the host's connection, so tapping it opens that console and the
        // window's tab, in the tmux session the window was in.
        verify(manager.connectionNotifier).showCommandFinished(manager, session(tmuxHost), long, TmuxWindowId(1), TmuxSessionId(3))
    }

    @Test
    fun tmuxWindowIsNotifiedWhileAnotherHostIsShown() = runTest(dispatcher) {
        manager.setVisibleConsole(Any(), bridgeA)
        shownWindow.value = TmuxWindowId(1)
        manager.onCommandFinished(windowOne, long)
        advanceUntilIdle()
        verify(manager.connectionNotifier).showCommandFinished(manager, session(tmuxHost), long, TmuxWindowId(1), TmuxSessionId(3))
    }

    @Test
    fun tmuxWindowIsNotifiedWhileTheAppIsInTheBackground() = runTest(dispatcher) {
        manager.setVisibleConsole(Any(), tmuxHostBridge)
        shownWindow.value = TmuxWindowId(1)
        doReturn(false).`when`(manager).isUiVisible
        manager.onCommandFinished(windowOne, long)
        advanceUntilIdle()
        verify(manager.connectionNotifier).showCommandFinished(manager, session(tmuxHost), long, TmuxWindowId(1), TmuxSessionId(3))
    }

    @Test
    fun bellInATmuxWindowNotifiesForItsHostWithTheWindowAndItsSession() = runTest(dispatcher) {
        doNothing().`when`(manager).playBeep()
        doNothing().`when`(manager).sendActivityNotification(tmuxHostBridge, TmuxWindowId(1), TmuxSessionId(3))
        manager.setVisibleConsole(Any(), tmuxHostBridge)

        // The host's console is in view: a beep, as for the host's own terminal.
        manager.onBell(windowOne)
        advanceUntilIdle()
        verify(manager).playBeep()

        doReturn(false).`when`(manager).isUiVisible
        manager.onBell(windowOne)
        advanceUntilIdle()
        verify(manager).sendActivityNotification(tmuxHostBridge, TmuxWindowId(1), TmuxSessionId(3))
        verify(manager, never()).sendActivityNotification(windowOne)
    }

    @Test
    fun tmuxWindowRequestIsTakenOnceAndANewerOneReplacesIt() {
        manager.requestTmuxWindow(tmuxHostBridge, TmuxWindowId(1))
        val older = manager.tmuxWindowRequest.value!!
        manager.requestTmuxWindow(tmuxHostBridge, TmuxWindowId(2))
        val newer = manager.tmuxWindowRequest.value!!

        assertFalse("Replaced", manager.takeTmuxWindowRequest(older))
        assertTrue(manager.takeTmuxWindowRequest(newer))
        assertFalse("Taken by another console already", manager.takeTmuxWindowRequest(newer))
        assertNull(manager.tmuxWindowRequest.value)
        assertEquals(TmuxWindowId(2), newer.window)
        assertSame(tmuxHostBridge, newer.hostBridge)
    }

    @Test
    fun closedBridgeDropsItsTmuxWindowRequestOnly() {
        manager.requestTmuxWindow(tmuxHostBridge, TmuxWindowId(1))
        val request = manager.tmuxWindowRequest.value

        manager.onDisconnected(bridgeA)
        assertSame("Another host's request stays", request, manager.tmuxWindowRequest.value)

        manager.onDisconnected(tmuxHostBridge)
        assertNull("Not kept, and the closed bridge not with it", manager.tmuxWindowRequest.value)
    }

    private fun verifyNoCommandNotification() {
        verify(manager.connectionNotifier, never()).showCommandFinished(
            any(Context::class.java) ?: manager,
            any(NotificationSession::class.java) ?: session(hostA),
            any(ShellCommand::class.java) ?: long,
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
        )
    }

    private fun bridge(host: Host): TerminalBridge {
        val bridge = mock(TerminalBridge::class.java)
        `when`(bridge.host).thenReturn(host)
        `when`(bridge.notificationSessionId).thenReturn("session-${host.id}")
        `when`(bridge.sessionAttention).thenReturn(SessionAttention())
        return bridge
    }
}
