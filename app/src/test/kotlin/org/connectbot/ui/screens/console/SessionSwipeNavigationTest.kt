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

import org.connectbot.data.EntityIds
import org.connectbot.service.TerminalBridge
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxPaneId
import org.connectbot.tmux.TmuxWindow
import org.connectbot.tmux.TmuxWindowId
import org.connectbot.util.HostConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.util.UUID

class SessionSwipeNavigationTest {
    @Test
    fun sessionSwipeTarget_leftSwipe_selectsNextSession() {
        assertEquals(
            1,
            sessionSwipeTarget(
                currentIndex = 0,
                sessionCount = 3,
                dragX = -220f,
                dragY = 20f,
                viewportWidth = 1000,
                touchSlop = 20f,
            ),
        )
    }

    @Test
    fun sessionSwipeTarget_rightSwipe_selectsPreviousSession() {
        assertEquals(
            1,
            sessionSwipeTarget(
                currentIndex = 2,
                sessionCount = 3,
                dragX = 220f,
                dragY = 20f,
                viewportWidth = 1000,
                touchSlop = 20f,
            ),
        )
    }

    @Test
    fun sessionSwipeTarget_doesNotMovePastBounds() {
        assertNull(
            sessionSwipeTarget(
                currentIndex = 0,
                sessionCount = 3,
                dragX = 220f,
                dragY = 20f,
                viewportWidth = 1000,
                touchSlop = 20f,
            ),
        )

        assertNull(
            sessionSwipeTarget(
                currentIndex = 2,
                sessionCount = 3,
                dragX = -220f,
                dragY = 20f,
                viewportWidth = 1000,
                touchSlop = 20f,
            ),
        )
    }

    @Test
    fun sessionSwipeTarget_ignoresSmallOrVerticalDrags() {
        assertNull(
            sessionSwipeTarget(
                currentIndex = 1,
                sessionCount = 3,
                dragX = -100f,
                dragY = 0f,
                viewportWidth = 1000,
                touchSlop = 20f,
            ),
        )

        assertNull(
            sessionSwipeTarget(
                currentIndex = 1,
                sessionCount = 3,
                dragX = -220f,
                dragY = 180f,
                viewportWidth = 1000,
                touchSlop = 20f,
            ),
        )
    }

    @Test
    fun sessionSwipeTarget_ignoresDragsWhileSelectionActive() {
        assertNull(
            sessionSwipeTarget(
                currentIndex = 1,
                sessionCount = 3,
                dragX = -220f,
                dragY = 20f,
                viewportWidth = 1000,
                touchSlop = 20f,
                selectionActive = true,
            ),
        )
    }

    @Test
    fun shouldShowSoftwareKeyboardForSessionOpen_showsOnlyForSameBridgeOpening() {
        assertTrue(
            shouldShowSoftwareKeyboardForSessionOpen(
                previousBridgeId = UUID(0, 1),
                previousSessionOpen = false,
                currentBridgeId = UUID(0, 1),
                sessionOpen = true,
                hasHardwareKeyboard = false,
            ),
        )

        assertFalse(
            shouldShowSoftwareKeyboardForSessionOpen(
                previousBridgeId = UUID(0, 1),
                previousSessionOpen = true,
                currentBridgeId = UUID(0, 2),
                sessionOpen = true,
                hasHardwareKeyboard = false,
            ),
        )
    }

    @Test
    fun shouldShowSoftwareKeyboardForSessionOpen_ignoresHardwareKeyboard() {
        assertFalse(
            shouldShowSoftwareKeyboardForSessionOpen(
                previousBridgeId = UUID(0, 1),
                previousSessionOpen = false,
                currentBridgeId = UUID(0, 1),
                sessionOpen = true,
                hasHardwareKeyboard = true,
            ),
        )
    }

    @Test
    fun shouldPreserveSoftwareKeyboardForBridgeChange_preservesOnlyVisibleSoftKeyboard() {
        assertTrue(
            shouldPreserveSoftwareKeyboardForBridgeChange(
                previousBridgeId = UUID(0, 1),
                currentBridgeId = UUID(0, 2),
                showSoftwareKeyboard = true,
                hasHardwareKeyboard = false,
            ),
        )

        assertFalse(
            shouldPreserveSoftwareKeyboardForBridgeChange(
                previousBridgeId = UUID(0, 1),
                currentBridgeId = UUID(0, 2),
                showSoftwareKeyboard = false,
                hasHardwareKeyboard = false,
            ),
        )

        assertFalse(
            shouldPreserveSoftwareKeyboardForBridgeChange(
                previousBridgeId = UUID(0, 1),
                currentBridgeId = UUID(0, 2),
                showSoftwareKeyboard = true,
                hasHardwareKeyboard = true,
            ),
        )
    }

    @Test
    fun softKeyboardStaysWhenTheTmuxTabChangesWithoutATap() {
        // The shown window closed on the server, or the tmux prefix chose another tab.
        assertTrue(
            shouldPreserveSoftwareKeyboardForBridgeChange(
                previousBridgeId = TmuxWindowId(1),
                currentBridgeId = TmuxWindowId(0),
                showSoftwareKeyboard = true,
                hasHardwareKeyboard = false,
            ),
        )
        // The first tab of a host, and the same tab again, are no change.
        assertFalse(shouldPreserveSoftwareKeyboardForBridgeChange(null, TmuxWindowId(0), showSoftwareKeyboard = true, hasHardwareKeyboard = false))
        assertFalse(shouldPreserveSoftwareKeyboardForBridgeChange(TmuxWindowId(0), TmuxWindowId(0), showSoftwareKeyboard = true, hasHardwareKeyboard = false))
        assertFalse(shouldPreserveSoftwareKeyboardForBridgeChange(TmuxWindowId(1), TmuxWindowId(0), showSoftwareKeyboard = false, hasHardwareKeyboard = false))
    }

    @Test
    fun swipeOnATmuxHostMovesBetweenItsTabsAndStopsAtTheLast() {
        val windows = (0..2).map { TmuxWindow(TmuxWindowId(it), it, "w$it", TmuxPaneId(it), mock(TerminalBridge::class.java)) }
        val hosts = listOf(mock(TerminalBridge::class.java), mock(TerminalBridge::class.java))
        val state = ConsoleUiState(
            bridges = hosts,
            currentBridgeIndex = 0,
            tmux = ConsoleTmuxState(hosts[0], mock(TmuxControlSession::class.java), windows, selectedWindow = TmuxWindowId(2)),
        )
        val pages = state.swipePages()
        assertEquals(SwipePages(current = 2, count = 3), pages)

        // At the last tab a further swipe does not reach the next host.
        assertNull(sessionSwipeTarget(pages.current, pages.count, dragX = -220f, dragY = 0f, viewportWidth = 1000, touchSlop = 20f))
        assertEquals(1, sessionSwipeTarget(pages.current, pages.count, dragX = 220f, dragY = 0f, viewportWidth = 1000, touchSlop = 20f))
    }

    @Test
    fun swipeOnATmuxHostWithOneTabGoesNowhere() {
        val window = TmuxWindow(TmuxWindowId(0), 0, "w0", TmuxPaneId(0), mock(TerminalBridge::class.java))
        val hosts = listOf(mock(TerminalBridge::class.java), mock(TerminalBridge::class.java))
        val state = ConsoleUiState(
            bridges = hosts,
            tmux = ConsoleTmuxState(hosts[0], mock(TmuxControlSession::class.java), listOf(window), selectedWindow = window.id),
        )
        assertEquals(SwipePages(current = 0, count = 1), state.swipePages())
    }

    @Test
    fun swipeWithoutTmuxMovesBetweenHosts() {
        val state = ConsoleUiState(bridges = listOf(mock(TerminalBridge::class.java), mock(TerminalBridge::class.java)), currentBridgeIndex = 1)
        assertEquals(SwipePages(current = 1, count = 2), state.swipePages())
    }
}
