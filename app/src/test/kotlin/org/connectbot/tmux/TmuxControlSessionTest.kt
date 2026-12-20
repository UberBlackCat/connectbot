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

package org.connectbot.tmux

import android.app.Application
import android.content.ClipboardManager
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.Profile
import org.connectbot.data.entity.TmuxBackgroundWindows
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalKeyListener
import org.connectbot.service.TerminalManager
import org.connectbot.shellintegration.ShellCommand
import org.connectbot.sshlib.SshSession
import org.connectbot.terminal.TerminalDimensions
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalKeyCatalog
import org.connectbot.terminal.VTermKey
import org.connectbot.transport.SSH
import org.connectbot.transport.TmuxControlSsh
import org.connectbot.util.TerminalKeyModifiers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.MockedConstruction
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TmuxControlSessionTest {
    private val scheduler = TestCoroutineScheduler()
    private val io = StandardTestDispatcher(scheduler)
    private val dispatchers = CoroutineDispatchers(io, io, io)
    private val engineScope = CoroutineScope(SupervisorJob() + io)

    private val sent = mutableListOf<String>()

    /** Every write to tmux, each a list of the command lines in it. */
    private val writes = mutableListOf<List<String>>()

    /** How long the write with this number takes; tmux's connection is not always ready at once. */
    private var writeDelay: (Int) -> Long = { 0L }
    private val client = TmuxControlClient { bytes ->
        val lines = bytes.decodeToString().removeSuffix("\n").split('\n')
        writeDelay(writes.size).takeIf { it > 0 }?.let { delay(it) }
        writes += lines
        sent += lines
    }
    private var replyNumber = 1000L
    private var finished: Boolean? = null

    private lateinit var emulators: MockedConstruction<*>
    private val emulatorCallbacks = HashMap<Any, List<Any?>>()
    private lateinit var manager: TerminalManager
    private lateinit var hostBridge: TerminalBridge
    private lateinit var session: TmuxControlSession

    @Before
    fun setUp() {
        // Avoid loading the native terminal renderer on the JVM.
        emulators = mockConstruction(Class.forName("org.connectbot.terminal.TerminalEmulatorImpl")) { emulator, context ->
            `when`((emulator as TerminalEmulator).dimensions).thenReturn(TerminalDimensions(24, 80))
            emulatorCallbacks[emulator] = context.arguments()
            // Keys the app dispatches come back through the keyboard callback, as libvterm writes them.
            doAnswer {
                keyboardOf(emulator)(libvtermKey(it.arguments[1] as Int))
                null
            }.`when`(emulator).dispatchKey(anyInt(), anyInt())
            doAnswer {
                keyboardOf(emulator)(libvtermCharacter(it.arguments[0] as Int, it.arguments[1] as Int))
                null
            }.`when`(emulator).dispatchCharacter(anyInt(), anyInt())
        }
        manager = mock(TerminalManager::class.java, RETURNS_DEEP_STUBS)
        val profile = Profile(name = "test")
        `when`(manager.profileRepository.getByIdOrDefaultBlocking(null)).thenReturn(profile)
        `when`(manager.colorRepository.getColorsForSchemeBlocking(profile.colorSchemeId)).thenReturn(IntArray(256))
        `when`(manager.colorRepository.getDefaultColorsForSchemeBlocking(profile.colorSchemeId)).thenReturn(intArrayOf(7, 0))
        hostBridge = TerminalBridge(manager, Host(nickname = "test", isTemporary = true, profileId = null), dispatchers)
        session = TmuxControlSession("main", client, engineScope, hostBridge::createTmuxWindowBridge) { finished = it }
    }

    @After
    fun tearDown() {
        engineScope.cancel()
        emulators.close()
    }

    @Test
    fun attachListsWindowsFromRecordedTranscript() = runTest(io) {
        val lines = transcriptLines()
        session.start()
        // With pause-after set, tmux sends output as %extended-output.
        feed(lines.takeWhile { !it.decodeToString().startsWith("%extended-output") })

        assertEquals(
            listOf(
                TmuxCommands.clientFlags(TmuxControlSession.PAUSE_AFTER_SECONDS),
                TmuxCommands.listWindows(),
                TmuxCommands.paneState(),
            ) + captureCommands(0, 0) + captureCommands(2, 1),
            sent,
        )
        // Each capture batch goes out in one write, so no output can come between its replies.
        assertEquals(captureCommands(0, 0), writes[2])
        assertEquals(captureCommands(2, 1), writes[3])
        val windows = session.windows.value
        assertEquals(listOf(TmuxWindowId(0), TmuxWindowId(1)), windows.map { it.id })
        assertEquals(listOf(0, 1), windows.map { it.index })
        assertEquals(listOf("zsh", "zsh"), windows.map { it.name })
        assertEquals(listOf(TmuxPaneId(0), TmuxPaneId(2)), windows.map { it.activePane })
        assertEquals(2, windows.map { it.bridge }.distinct().size)
        assertTrue(windows.none { it.bridge === hostBridge })
    }

    @Test
    fun recordedOutputReachesTheWindowOfTheActivePaneOnly() = runTest(io) {
        val lines = transcriptLines()
        session.start()
        feed(lines.takeWhile { !it.decodeToString().startsWith("%exit") })

        val (first, second) = session.windows.value.map { emulatorText(it.bridge) }
        // The captured screen comes first, with the cursor where tmux reported it (x 21, y 3).
        assertTrue(first, first.startsWith("$RESET_SCREEN" + "echo first"))
        assertTrue(first, "\u001b[4;22H\u001b[?25h" in first)
        assertTrue(first, "zero\r\n" in first)
        assertFalse(first, "two\r\n" in first)
        assertTrue(second, "two\r\n" in second)
        // %1 is not the active pane of @1, so its output is not shown.
        assertFalse(second, "hidden" in second)
        assertFalse(second, "zero" in second)
    }

    @Test
    fun serverExitClosesEveryWindowBridge() = runTest(io) {
        val lines = transcriptLines()
        session.start()
        val beforeExit = lines.takeWhile { !it.decodeToString().startsWith("%exit") }
        feed(beforeExit)
        val bridges = session.windows.value.map { it.bridge }
        assertEquals(2, bridges.size)
        assertNull(finished)

        feed(lines.drop(beforeExit.size))

        assertEquals(true, finished)
        assertTrue(session.windows.value.isEmpty())
        assertTrue(bridges.all { it.isDisconnected && it.isAwaitingClose() })
        assertFalse(hostBridge.isDisconnected)
        // A window bridge never reports a session of its own.
        val managerCalls = mockingDetails(manager).invocations.map { it.method.name }
        assertFalse("onSessionEnded" in managerCalls)
        assertFalse("requestReconnect" in managerCalls)
    }

    @Test
    fun outputBeforeTheCaptureIsDroppedAndOutputAfterItIsShown() = runTest(io) {
        attachTwoWindows(beforeCapture = { feed("%output %0 early\\015\\012") })
        feed("%output %0 late")

        val text = emulatorText(window(0).bridge)
        assertFalse(text, "early" in text)
        assertTrue(text, text.endsWith("late"))
    }

    @Test
    fun clipboardWritesOfAWindowThatIsNotShownReachTheClipboard() = runTest(io) {
        val clipboard = checkNotNull(RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java))
        `when`(manager.getSystemService(ClipboardManager::class.java)).thenReturn(clipboard)
        // An OSC 52 tmux sent before the capture is history, not a new copy: it is not replayed.
        attachTwoWindows(beforeCapture = { feed("%output %0 \\033]52;c;b2xk\\007") })
        session.showWindow(TmuxWindowId(0))
        runCurrent()
        assertFalse(emulatorText(window(0).bridge).contains("]52;"))

        // `printf '\e]52;c;%s\a' "$(printf hi | base64)"` in window 1, which is not shown.
        feed("%output %2 \\033]52;c;aGk=\\007")
        val background = window(1).bridge
        assertTrue(emulatorText(background).endsWith("\u001b]52;c;aGk=\u0007"))
        // termlib decodes it and hands the text to the window's bridge, which copies it as the shown one would.
        clipboardOf(background.terminalEmulator)("hi")
        settle()
        assertEquals("hi", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun passthroughSequencesReachTheEmulatorUnwrapped() = runTest(io) {
        attachTwoWindows()

        // A program inside tmux wraps `ESC ] 4;1;? ESC \` for the outer terminal, doubling its ESCs.
        feed("%output %0 \\033Ptmux;\\033\\033]4;1;?\\033\\033\\134\\033\\134after")

        val text = emulatorText(window(0).bridge)
        assertTrue(text, text.endsWith("\u001b]4;1;?\u001b\\after"))
        assertFalse(text, "Ptmux;" in text)
    }

    @Test
    fun windowBridgeNeverOpensAConnectionOfItsOwn() = runTest(io) {
        attachTwoWindows()
        val windowBridge = window(0).bridge
        val transport = windowBridge.transport

        // For example TerminalManager.requestReconnect(windowBridge) from a console.
        windowBridge.startConnection()
        runCurrent()

        assertSame(transport, windowBridge.transport)
        assertFalse(windowBridge.isConnecting)
        assertTrue(transport!!.isConnected())
    }

    @Test
    fun automationDoesNotRunOnTmuxControlModeConnections() = runTest(io) {
        // SSH bridges capture the network on connect; there is none in this test.
        `when`(manager.connectivityMonitor.getCurrentNetworkInfo()).thenReturn(null)
        val tmuxBridge = newHostBridge()
        tmuxBridge.transport = TmuxControlSsh().also { openSession(it) }
        tmuxBridge.onConnected()
        runCurrent()
        assertFalse("getAutomation" in hostRepositoryCalls())

        // The same bridge path on a plain SSH connection does run it.
        val sshBridge = newHostBridge()
        sshBridge.transport = SSH().also { openSession(it) }
        sshBridge.onConnected()
        runCurrent()
        assertTrue("getAutomation" in hostRepositoryCalls())
    }

    @Test
    fun inputIsSentAsHexKeysToTheActivePane() = runTest(io) {
        attachTwoWindows()
        val transport = window(1).bridge.transport as TmuxWindowTransport
        sent.clear()

        transport.write("ls\r".encodeToByteArray())
        runCurrent()
        assertEquals(listOf("send-keys -H -t %2 6c 73 0d"), sent)

        feed("%window-pane-changed @1 %1")
        noAlternateScreen()
        reply("captured")
        reply(pane(1, 1, active = true))
        sent.clear()
        transport.write(byteArrayOf(0x1b))
        runCurrent()
        assertEquals(listOf("send-keys -H -t %1 1b"), sent)
    }

    @Test
    fun typingInAWindowBridgeReachesItsPane() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val keyboard = keyboardOf(window(0).bridge.terminalEmulator)
        keyboard("q".encodeToByteArray())
        runCurrent()

        assertEquals(listOf("send-keys -H -t %0 71"), sent)
    }

    @Test
    fun onlyTheShownWindowTakesTheTerminalSize() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        session.onWindowResized(TmuxWindowId(0), 100, 30)
        session.onWindowResized(TmuxWindowId(1), 90, 40)
        runCurrent()
        assertEquals(emptyList<String>(), sent)

        session.showWindow(TmuxWindowId(1))
        runCurrent()
        assertEquals(listOf("refresh-client -C @1:90x40"), sent)
        assertEquals(TmuxWindowId(1), session.shownWindow.value)

        sent.clear()
        session.onWindowResized(TmuxWindowId(0), 101, 30)
        session.onWindowResized(TmuxWindowId(1), 91, 40)
        runCurrent()
        assertEquals(listOf("refresh-client -C @1:91x40"), sent)

        sent.clear()
        session.showWindow(TmuxWindowId(0))
        runCurrent()
        assertEquals(listOf("refresh-client -C @1:", "refresh-client -C @0:101x30"), sent)

        sent.clear()
        session.showWindow(null)
        runCurrent()
        assertEquals(listOf("refresh-client -C @0:"), sent)
        // A tab switch is local: no command may change the session's current window or pane.
        assertTrue(sent.none { it.startsWith("select-") })
    }

    @Test
    fun closedWindowDisposesItsBridge() = runTest(io) {
        attachTwoWindows()
        val closing = window(1).bridge
        session.showWindow(TmuxWindowId(1))
        runCurrent()

        // tmux 3.6 announces a window killed in this session as unlinked.
        feed("%unlinked-window-close @1")

        assertEquals(listOf(TmuxWindowId(0)), session.windows.value.map { it.id })
        assertTrue(closing.isDisconnected)
        assertTrue(closing.isAwaitingClose())
        assertFalse(window(0).bridge.isDisconnected)
        assertNull(session.shownWindow.value)
        assertNull(finished)
    }

    @Test
    fun capturedRowsThatLookLikeNotificationsAreOnlyShown() = runTest(io) {
        // @0's history holds protocol lines, e.g. from `cat` of a control mode log.
        attachTwoWindows(screenZero = listOf("%layout-change @0 x", "%window-close @1", "%exit", "screen zero"))

        // One batch per window and nothing else: no pane query for the "layout", no second capture.
        assertEquals(
            listOf(TmuxCommands.clientFlags(TmuxControlSession.PAUSE_AFTER_SECONDS), TmuxCommands.listWindows(), TmuxCommands.paneState()) +
                captureCommands(0, 0) + captureCommands(2, 1),
            sent,
        )
        // Nothing was closed or ended; the rows are on @0's screen.
        assertEquals(listOf(TmuxWindowId(0), TmuxWindowId(1)), session.windows.value.map { it.id })
        assertFalse(window(1).bridge.isDisconnected)
        assertNull(finished)
        assertTrue("%layout-change @0 x$ROW%window-close @1$ROW%exit" in emulatorText(window(0).bridge))
    }

    @Test
    fun addedWindowGetsBridgeWithItsScreen() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        feed("%window-add @2")
        assertEquals(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState(TmuxWindowId(2))), sent)
        reply("@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh", "@1\t1\t0\tx\tx\tlogs", "@2\t2\t0\tx\tx\tnew")
        reply(pane(3, 2, active = true))
        assertEquals(captureCommands(3, 2), sent.drop(2))
        noAlternateScreen()
        reply("new screen")
        reply(pane(3, 2, active = true, x = 4, y = 0))

        val added = session.windows.value.single { it.id == TmuxWindowId(2) }
        assertEquals("new", added.name)
        assertEquals(TmuxPaneId(3), added.activePane)
        val text = emulatorText(added.bridge)
        assertTrue(text, text.startsWith(RESET_SCREEN + "new screen\u001b[0m"))
        assertTrue(text, text.endsWith("\u001b[1;5H\u001b[?25h"))
    }

    @Test
    fun renameAndPaneChangesKeepTheWindowListCurrent() = runTest(io) {
        attachTwoWindows()

        feed("%window-renamed @1 build")
        assertEquals("build", window(1).name)

        // The active pane %2 is gone from the layout: ask tmux which pane is active now.
        sent.clear()
        feed("%layout-change @1 a1de,60x20,0,0,1 a1de,60x20,0,0,1 *")
        assertEquals(listOf(TmuxCommands.paneState(TmuxWindowId(1))), sent)
        reply(pane(1, 1, active = true, width = 60, height = 20))
        noAlternateScreen()
        reply("pane one")
        reply(pane(1, 1, active = true, width = 60, height = 20))

        assertEquals(TmuxPaneId(1), window(1).activePane)
        feed("%output %1 shown", "%output %2 gone")
        val text = emulatorText(window(1).bridge)
        assertTrue(text, (RESET_SCREEN + "pane one\u001b[0m") in text)
        assertTrue(text, text.endsWith("\u001b[1;1H\u001b[?25hshown"))
    }

    @Test
    fun renamingAWindowWaitsForTmuxToAnnounceTheName() = runTest(io) {
        attachTwoWindows()

        sent.clear()
        val renaming = async { session.renameWindow(TmuxWindowId(1), "build #1") }
        runCurrent()
        assertEquals(listOf("rename-window -t @1 -- 'build ##1'"), sent)
        reply()
        runCurrent()
        assertTrue(renaming.isCompleted)
        // The tab keeps the old name until tmux announces the new one.
        assertEquals("logs", window(1).name)
        feed("%window-renamed @1 build #1")
        assertEquals("build #1", window(1).name)

        sent.clear()
        val automatic = async { session.renameWindow(TmuxWindowId(1), null) }
        runCurrent()
        assertEquals(listOf("set-window-option -u -t @1 automatic-rename"), sent)
        reply()
        runCurrent()
        assertTrue(automatic.isCompleted)
        feed("%window-renamed @1 sleep")
        assertEquals("sleep", window(1).name)
    }

    @Test
    fun failedRenameIsReportedToTheCaller() = runTest(io) {
        attachTwoWindows()

        val renaming = async { runCatching { session.renameWindow(TmuxWindowId(1), "build") } }
        runCurrent()
        val number = replyNumber++
        feed("%begin 1 $number 1", "can't find window: @1", "%error 1 $number 1")
        assertTrue(renaming.await().exceptionOrNull() is TmuxCommandException)
        assertEquals("logs", window(1).name)
    }

    @Test
    fun resizedPaneIsCapturedAgain() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        feed("%layout-change @0 b25d,80x24,0,0,0 b25d,80x24,0,0,0 *")
        assertEquals(emptyList<String>(), sent)

        // The terminal had reported no size when @0 was captured, so whether it holds the rows
        // tmux now pulls from the history onto the screen is unknown: history and screen again.
        session.onWindowResized(TmuxWindowId(0), 60, 20)
        feed("%layout-change @0 a1dd,60x20,0,0,0 a1dd,60x20,0,0,0 *")
        assertEquals(captureCommands(0, 0), sent)
        noAlternateScreen()
        reply("small")
        reply(pane(0, 0, active = true, width = 60, height = 20))

        // Now terminal and pane had 20 rows: both move the same rows on a resize (keyboard shown
        // or hidden, rotation), so only the screen is taken again and the scrollback stays.
        sent.clear()
        session.onWindowResized(TmuxWindowId(0), 80, 24)
        feed("%layout-change @0 b25d,80x24,0,0,0 b25d,80x24,0,0,0 *")
        assertEquals(captureCommands(0, 0, history = 0), sent)
        noAlternateScreen()
        reply("resized")
        reply(pane(0, 0, active = true))
        val text = emulatorText(window(0).bridge)
        val recapture = text.substring(text.lastIndexOf("\u001b[?1049l"))
        assertTrue(recapture, recapture.startsWith("\u001b[?1049l\u001b[!p\u001b[H\u001b[2Jresized\u001b[0m"))
    }

    @Test
    fun historyIsPushedIntoTheScrollbackSoTheScreenStartsAtTheTop() {
        val lines = listOf("h1", "h2", "h3", "s1", "s2").map { it.encodeToByteArray() }
        val state = TmuxControlSession.PaneInfo(TmuxPaneId(0), TmuxWindowId(0), true, 80, 2, 0, 1, true)

        // However tall the terminal is: in a two-row region at the top, h1 leaves for the scrollback
        // at the second line feed, h2 and h3 at the two after the last row; then the pane's rows start at row 1.
        val text = TmuxControlSession.screen(lines, emptyList(), state).decodeToString()
        assertTrue(text, text.startsWith(RESET_SCREEN + "\u001b[1;2rh1${ROW}h2${ROW}h3\u001b[0m\r\n\r\n\u001b[rs1${ROW}s2\u001b[0m"))
        assertTrue(text, text.endsWith("\u001b[2;1H\u001b[?25h"))

        // Without history, nothing is pushed and the scrollback is kept.
        val screenOnly = TmuxControlSession.screen(lines.takeLast(2), emptyList(), state, withHistory = false).decodeToString()
        assertTrue(screenOnly, screenOnly.startsWith("\u001b[?1049l\u001b[!p\u001b[H\u001b[2Js1${ROW}s2\u001b[0m"))
    }

    @Test
    fun capturedRowsStartOnTheDefaultBackgroundAndKeepTheColoursTmuxCarriedOver() {
        // capture-pane -e resets nothing at the end of a row: "green" ends on a green background,
        // which must not fill the unused cells of "plain", and tmux draws "more" in the red that
        // "red" left set.
        val rows = listOf("\u001b[42mgreen", "plain", "\u001b[31mred", "more")
        for (alternate in listOf(false, true)) {
            val saved = if (alternate) rows else emptyList()
            val modes = TmuxControlSession.PaneModes(alternateOn = alternate)
            val text = TmuxControlSession.screen(
                rows.map { it.encodeToByteArray() },
                saved.map { it.encodeToByteArray() },
                TmuxControlSession.PaneInfo(TmuxPaneId(0), TmuxWindowId(0), true, 80, 4, 0, 3, true, modes),
            ).decodeToString()
            val pen = PenModel()
            // The rows of the screen shown last: on the alternate screen, after the saved main screen.
            pen.run(if (alternate) text.substringAfter("\u001b[?1049h") else text)
            assertEquals("$alternate", listOf<Int?>(null, null, null, null), pen.rowFill.takeLast(4))
            assertEquals("$alternate", listOf(null, null, 31, 31), pen.rowForeground.takeLast(4))
            assertEquals("$alternate", listOf("green", "plain", "red", "more"), pen.rowText.takeLast(4))
        }
    }

    /**
     * What a terminal does with the colours of the sequences [TmuxControlSession.screen] writes:
     * a line feed and `ESC [ 2 K` fill a row with the current background, and SGR sets the pen.
     * As in libvterm, `ESC 7` and entering the alternate screen (1049) save the position and the
     * pen into one slot, which `ESC 8` and leaving the alternate screen restore.
     */
    private class PenModel {
        var foreground: Int? = null
        var background: Int? = null

        /** The cursor, counted from 0, as far as [screen][TmuxControlSession.screen] moves it. */
        var row = 0
        var column = 0

        /** The one slot `ESC 7`, `ESC 8` and the alternate screen (1049) share: position and pen. */
        private var saved = listOf<Int?>(0, 0, null, null)

        /** Background of each row's unused cells, foreground of its first character, its text. */
        val rowFill = mutableListOf<Int?>(null)
        val rowForeground = mutableListOf<Int?>(null)
        val rowText = mutableListOf("")

        fun run(text: String) {
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '\u001b' && text.getOrNull(i + 1) == '[' -> {
                        var end = i + 2
                        while (text[end].code !in 0x40..0x7e) end++
                        csi(text.substring(i + 2, end), text[end])
                        i = end
                    }

                    c == '\u001b' && text.getOrNull(i + 1) == '7' -> {
                        save()
                        i++
                    }

                    c == '\u001b' && text.getOrNull(i + 1) == '8' -> {
                        restore()
                        i++
                    }

                    // Other two-byte escapes, such as the keypad modes, leave the colours alone.
                    c == '\u001b' -> i++

                    c == '\n' -> {
                        row++
                        rowFill += background
                        rowForeground += null
                        rowText += ""
                    }

                    c == '\r' -> column = 0

                    else -> {
                        column++
                        if (rowText[rowText.lastIndex].isEmpty()) rowForeground[rowForeground.lastIndex] = foreground
                        rowText[rowText.lastIndex] += c
                    }
                }
                i++
            }
        }

        private fun save() {
            saved = listOf(row, column, foreground, background)
        }

        private fun restore() {
            row = saved[0]!!
            column = saved[1]!!
            foreground = saved[2]
            background = saved[3]
        }

        private fun csi(parameters: String, final: Char) {
            when (final) {
                'H' -> {
                    val position = parameters.split(';').map { it.toIntOrNull() ?: 1 }
                    row = position.getOrElse(0) { 1 } - 1
                    column = position.getOrElse(1) { 1 } - 1
                }

                // The scroll region also homes the cursor.
                'r' -> {
                    row = 0
                    column = 0
                }

                'h' -> if (parameters == "?1049") save()

                'l' -> if (parameters == "?1049") restore()

                'm' -> for (p in parameters.split(';').map { it.toIntOrNull() ?: 0 }) {
                    when (p) {
                        0 -> {
                            foreground = null
                            background = null
                        }

                        in 30..37 -> foreground = p

                        39 -> foreground = null

                        in 40..47 -> background = p

                        49 -> background = null
                    }
                }

                'K' -> if (parameters == "2") rowFill[rowFill.lastIndex] = background

                // A cleared screen starts the rows again.
                'J' -> if (parameters == "2") {
                    rowFill.clear()
                    rowFill += background
                    rowForeground.clear()
                    rowForeground += null
                    rowText.clear()
                    rowText += ""
                }
            }
        }
    }

    @Test
    fun leavingACapturedAlternateScreenRestoresTheCursorAndPenTheProgramSaved() {
        // vim saved the cursor at row 3, column 6 when it entered the alternate screen; its last row is red.
        val modes = TmuxControlSession.PaneModes(alternateOn = true, alternateSavedX = 5, alternateSavedY = 2)
        val text = TmuxControlSession.screen(
            listOf("~", "\u001b[31m-- INSERT --").map { it.encodeToByteArray() },
            listOf("$ vim", "").map { it.encodeToByteArray() },
            TmuxControlSession.PaneInfo(TmuxPaneId(0), TmuxWindowId(0), true, 80, 2, 0, 1, true, modes),
        ).decodeToString()
        val pen = PenModel()
        // The program quits after the attach.
        pen.run(text + "\u001b[?1049l")
        assertEquals(2 to 5, pen.row to pen.column)
        assertEquals(null to null, pen.foreground to pen.background)

        // On the main screen, a stray restore finds what a reset terminal has: the top, the default pen.
        val main = TmuxControlSession.screen(
            listOf("\u001b[41mred", "plain").map { it.encodeToByteArray() },
            emptyList(),
            TmuxControlSession.PaneInfo(TmuxPaneId(0), TmuxWindowId(0), true, 80, 2, 5, 1, true),
        ).decodeToString()
        val plain = PenModel()
        plain.run(main + "\u001b8")
        assertEquals(0 to 0, plain.row to plain.column)
        assertEquals(null to null, plain.foreground to plain.background)
    }

    @Test
    fun otherWindowsAreCapturedBetweenTheEventsTheyWouldHoldBack() = runTest(io) {
        feed("\u001bP1000p%begin 1 1 0", "%end 1 1 0")
        startSession()
        reply(
            "@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh",
            "@1\t1\t0\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tlogs",
            "@2\t2\t0\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tbuild",
        )
        reply(pane(0, 0, active = true), pane(1, 1, active = true), pane(2, 2, active = true))
        noAlternateScreen()
        reply("zero")
        reply(pane(0, 0, active = true))
        // @1's batch is out; meanwhile the shown window gets output and its size.
        assertEquals(captureCommands(1, 1), sent.takeLast(3))
        feed("%output %0 live")
        session.onWindowResized(TmuxWindowId(0), 100, 30)
        session.showWindow(TmuxWindowId(0))
        runCurrent()
        sent.clear()
        noAlternateScreen()
        reply("one")
        reply(pane(1, 1, active = true))

        // Both are handled before @2's batch goes out.
        assertTrue(emulatorText(window(0).bridge).endsWith("live"))
        assertEquals(listOf("refresh-client -C @0:100x30") + captureCommands(2, 2), sent)
    }

    @Test
    fun windowBridgeReportsToItsHostBridge() = runTest(io) {
        attachTwoWindows()
        val windowBridge = window(0).bridge

        // The bell callback is the only parameterless function the emulator receives.
        @Suppress("UNCHECKED_CAST")
        val bell = emulatorCallbacks.getValue(windowBridge.terminalEmulator).single { it is Function0<*> } as () -> Unit
        bell()
        // The manager stands the host bridge in for it and names the window and its session.
        verify(manager).onBell(windowBridge)
        val transport = windowBridge.transport as TmuxWindowTransport
        assertEquals(TmuxWindowId(0), transport.window)
        assertEquals(TmuxSessionId(0), transport.tmuxSession)

        windowBridge.onOutputReceived()
        assertTrue(hostBridge.sessionAttention.snapshot().unreadOutput)

        // Disconnecting from a window detaches the whole connection.
        windowBridge.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
        assertTrue(hostBridge.isDisconnected)
        verify(manager).onSessionEnded(hostBridge, DisconnectReason.USER_REQUESTED)
        verify(manager, never()).onSessionEnded(windowBridge, DisconnectReason.USER_REQUESTED)
    }

    @Test
    fun stopClosesWindowBridgesWithoutServerExit() = runTest(io) {
        attachTwoWindows()
        val bridges = session.windows.value.map { it.bridge }

        val stopping = launch { session.stop(1_000) }
        runCurrent()
        stopping.join()

        assertEquals(false, finished)
        assertTrue(session.windows.value.isEmpty())
        assertTrue(bridges.all { it.isDisconnected })
    }

    @Test
    fun historyGoesAboveTheScreenInOrderWithItsColours() = runTest(io) {
        val lines = transcriptLines("engine_attach_history")
        session.start()
        feed(lines.takeWhile { !it.decodeToString().startsWith("%exit") })

        // Window 0 ran `seq 1 5000`: the capture is the last 1000 history rows, then the 24 screen rows.
        val text = emulatorText(window(0).bridge)
        assertTrue(text, text.startsWith(RESET_SCREEN))
        // History rows go through the two-row region into the scrollback, then the screen from the top.
        val pushed = text.removePrefix(RESET_SCREEN + "\u001b[1;2r")
        val historyRows = pushed.substringBefore("\u001b[0m\r\n\r\n\u001b[r").split(ROW)
        assertEquals(TmuxControlSession.HISTORY_LINES, historyRows.size)
        val screenRows = pushed.substringAfter("\u001b[0m\r\n\r\n\u001b[r").substringBefore("\u001b[0m").split(ROW)
        assertEquals(24, screenRows.size)
        val rows = (historyRows + screenRows).map { it.trimEnd() }
        // tmux captured 3977..5000 and the prompt: every number once, in order, none missing.
        val numbers = rows.mapNotNull { it.toIntOrNull() }
        assertEquals((numbers.first()..5000).toList(), numbers)
        assertEquals(5000 - TmuxControlSession.HISTORY_LINES - 24 + 2, numbers.first())
        assertTrue(rows.last(), rows.last().endsWith("%"))

        // Window 1: colours of history rows survive as SGR sequences.
        val alternate = emulatorText(window(1).bridge)
        assertTrue(alternate, "\u001b[31mred\u001b[39m" in alternate.substringBefore("\u001b[?1049h"))
    }

    @Test
    fun alternateScreenIsRestoredAboveTheMainScreenAndItsHistory() = runTest(io) {
        val lines = transcriptLines("engine_attach_history")
        session.start()
        feed(lines.takeWhile { !it.decodeToString().startsWith("%exit") })

        // Window 1 shows `less` on the alternate screen; seq 1 30 is in its main screen and history.
        val text = emulatorText(window(1).bridge)
        val main = text.removePrefix(RESET_SCREEN).substringBefore("\u001b[0m\u001b[")
        val alternate = text.substringAfter("\u001b[?1049h\u001b[H")
        assertTrue(main, "seq 1 100 | less" in main)
        val mainRows = main.replace(Regex("\u001b(\\[[0-9;]*[A-Za-z]|[78])"), "\n").split(Regex("\r?\n")).map { it.trim() }
        assertTrue(main, mainRows.containsAll((1..30).map { "$it" }))
        // The main screen is left with the cursor tmux saved for it (row 24, column 1).
        assertTrue(text, "\u001b[0m\u001b[24;1H\u001b[?1049h\u001b[H" in text)
        // less: application cursor keys and keypad on, its pager screen drawn on the alternate screen.
        val altRows = alternate.substringBefore("\u001b[0m\u001b[?1h").split(ROW).map { it.trimEnd() }
        assertEquals(24, altRows.size)
        assertEquals((1..23).map { "$it" }, altRows.take(23))
        assertTrue(alternate, "\u001b[?1h\u001b=" in alternate)
        // Output after the capture (less scrolling one line on `j`) follows the restored screen.
        assertTrue(alternate, alternate.endsWith("\u001b[24;2H\u001b[?25h\r\u001b[K24\r\n:\u001b[K"))
    }

    @Test
    fun everyPaneModeMapsToItsEscapeSequence() {
        val off = TmuxControlSession.modeSequences(TmuxControlSession.PaneModes())
        assertEquals("\u001b[?1l\u001b>\u001b[4l\u001b[?7h\u001b[?1000l\u001b[?1002l\u001b[?1003l\u001b[?1005l\u001b[?1006l\u001b[r\u001b[?6l", off)

        val on = mapOf(
            TmuxControlSession.PaneModes(applicationCursorKeys = true) to ("\u001b[?1l" to "\u001b[?1h"),
            TmuxControlSession.PaneModes(applicationKeypad = true) to ("\u001b>" to "\u001b="),
            TmuxControlSession.PaneModes(insert = true) to ("\u001b[4l" to "\u001b[4h"),
            TmuxControlSession.PaneModes(wrap = false) to ("\u001b[?7h" to "\u001b[?7l"),
            TmuxControlSession.PaneModes(mouseUtf8 = true) to ("\u001b[?1005l" to "\u001b[?1005h"),
            TmuxControlSession.PaneModes(mouseSgr = true) to ("\u001b[?1006l" to "\u001b[?1006h"),
            TmuxControlSession.PaneModes(scrollRegion = 1..3) to ("\u001b[r" to "\u001b[2;4r"),
            TmuxControlSession.PaneModes(origin = true) to ("\u001b[?6l" to "\u001b[?6h"),
        )
        for ((modes, change) in on) {
            assertEquals(modes.toString(), off.replace(change.first, change.second), TmuxControlSession.modeSequences(modes))
        }
        // Mouse tracking: every mode off first, since turning one off ends tracking, then the ones on.
        assertEquals(
            "\u001b[?1000l\u001b[?1003l\u001b[?1002h",
            TmuxControlSession.modeSequences(TmuxControlSession.PaneModes(mouseButton = true)).substringAfter("\u001b[?7h").substringBefore("\u001b[?1005"),
        )
        assertEquals(
            "\u001b[?1002l\u001b[?1003l\u001b[?1000h",
            TmuxControlSession.modeSequences(TmuxControlSession.PaneModes(mouseStandard = true)).substringAfter("\u001b[?7h").substringBefore("\u001b[?1005"),
        )
        assertEquals(
            "\u001b[?1000l\u001b[?1002l\u001b[?1003h",
            TmuxControlSession.modeSequences(TmuxControlSession.PaneModes(mouseAll = true)).substringAfter("\u001b[?7h").substringBefore("\u001b[?1005"),
        )
    }

    @Test
    fun paneStateRowsBecomeModes() {
        val result = TmuxCommandResult(0, 0, 1, true, listOf(pane(1, 0, active = true, height = 5, x = 3, y = 2, modes = mapOf(8 to "1", 9 to "4", 10 to "1", 11 to "1", 12 to "3", 13 to "1", 14 to "1", 15 to "1", 16 to "0", 18 to "1", 20 to "1", 23 to "1", 24 to "1"))).map { it.encodeToByteArray() })
        val state = TmuxControlSession.parsePanes(result).single()
        assertEquals(
            TmuxControlSession.PaneModes(
                alternateOn = true,
                alternateSavedX = 4,
                alternateSavedY = 1,
                scrollRegion = 1..3,
                insert = true,
                applicationCursorKeys = true,
                applicationKeypad = true,
                wrap = false,
                mouseStandard = true,
                mouseUtf8 = true,
                mouseSgr = true,
                origin = true,
            ),
            state.modes,
        )
        // Origin mode counts cursor rows from the top of the scroll region; the cursor stays hidden if tmux hides it.
        val screen = TmuxControlSession.screen(emptyList(), emptyList(), state).decodeToString()
        assertTrue(screen, screen.endsWith("\u001b[?6h\u001b[2;4H\u001b[?25h"))
        // A full-screen region is reported as "no region", so a taller terminal is not cut short.
        val plain = TmuxControlSession.parsePanes(TmuxCommandResult(0, 0, 1, true, listOf(pane(1, 0, active = true).encodeToByteArray()))).single()
        assertNull(plain.modes.scrollRegion)
        assertTrue(plain.modes.wrap)
    }

    @Test
    fun outputRacingACaptureIsShownExactlyOnce() = runTest(io) {
        feed("\u001bP1000p%begin 1 1 0", "%end 1 1 0")
        startSession()
        reply("@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh")
        reply(pane(0, 0, active = true))
        // tmux writes output between the replies of the batch: the history capture holds what came before it.
        feed("%output %0 before-saved")
        noAlternateScreen()
        feed("%output %0 before-content")
        val history = (1..TmuxControlSession.HISTORY_LINES).map { "history $it" }.toTypedArray()
        reply(*history, "screen", "before-saved", "before-content")
        sent.clear()
        // Output between the capture and the pane state: the cursor tmux reports already
        // includes it, so the batch does not fit together and is taken again.
        feed("%output %0 between")
        reply(pane(0, 0, active = true))
        assertEquals(captureCommands(0, 0), sent)
        assertEquals("", emulatorText(window(0).bridge))

        noAlternateScreen()
        reply(*history, "screen", "before-saved", "before-content", "between")
        reply(pane(0, 0, active = true))
        feed("%output %0 after")

        val text = emulatorText(window(0).bridge)
        for (output in listOf("before-saved", "before-content", "between")) {
            assertEquals(output, 1, Regex(output).findAll(text).count())
        }
        assertTrue(text, text.endsWith("\u001b[?25hafter"))
        assertEquals(1, Regex("history 1\r\n").findAll(text).count())
    }

    @Test
    fun paneSwitchingScreensDuringTheCaptureIsCapturedAgain() = runTest(io) {
        feed("\u001bP1000p%begin 1 1 0", "%end 1 1 0")
        startSession()
        reply("@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh")
        sent.clear()
        reply(pane(0, 0, active = true))
        // No alternate screen when tmux saved the main screen, but on it by the time it reported the modes.
        noAlternateScreen()
        reply("shell")
        reply(pane(0, 0, active = true, modes = mapOf(8 to "1")))
        assertEquals(captureCommands(0, 0) + captureCommands(0, 0), sent)
        assertEquals("", emulatorText(window(0).bridge))

        reply("main screen")
        reply("alternate screen")
        reply(pane(0, 0, active = true, height = 1, modes = mapOf(8 to "1", 10 to "0")))
        val text = emulatorText(window(0).bridge)
        assertTrue(text, text.startsWith(RESET_SCREEN + "main screen\u001b[0m\u001b[1;1H\u001b[?1049h\u001b[Halternate screen\u001b[0m"))
    }

    @Test
    fun shownWindowIsCapturedFirstOneWindowAtATime() = runTest(io) {
        feed("\u001bP1000p%begin 1 1 0", "%end 1 1 0")
        startSession()
        reply(
            "@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh",
            "@1\t1\t0\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tlogs",
            "@2\t2\t0\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tbuild",
        )
        // The console picks a window as soon as the list is published, before the captures are answered.
        session.showWindow(TmuxWindowId(2))
        sent.clear()
        reply(pane(0, 0, active = true), pane(1, 1, active = true), pane(2, 2, active = true))
        assertEquals(captureCommands(2, 2), sent)

        sent.clear()
        session.showWindow(TmuxWindowId(1))
        noAlternateScreen()
        reply("two")
        reply(pane(2, 2, active = true))
        // The window switches are handled before the next capture: @2 gives up its size, then @1 is captured.
        assertEquals(listOf("refresh-client -C @2:") + captureCommands(1, 1), sent)

        sent.clear()
        reply()
        noAlternateScreen()
        reply("one")
        reply(pane(1, 1, active = true))
        assertEquals(captureCommands(0, 0), sent.take(3))
    }

    @Test
    fun pausedPaneIsContinuedAndCapturedAgainWithItsHistory() = runTest(io) {
        attachTwoWindows()
        sent.clear()
        writes.clear()

        feed("%pause %0")
        assertEquals(listOf(TmuxCommands.paneOutput(TmuxPaneId(0), TmuxCommands.PaneOutput.CONTINUE)) + captureCommands(0, 0), sent)
        assertEquals(captureCommands(0, 0), writes.last())

        // Output tmux sent before the capture is part of it; output after it is live.
        reply()
        feed("%extended-output %0 12 : before")
        noAlternateScreen()
        reply("fresh screen")
        reply(pane(0, 0, active = true))
        feed("%extended-output %0 0 : after")
        val text = emulatorText(window(0).bridge)
        assertTrue(text, text.substringAfterLast(RESET_SCREEN).startsWith("fresh screen"))
        assertFalse(text, "before" in text)
        assertTrue(text, text.endsWith("after"))

        // A pane the app does not show is only continued.
        sent.clear()
        feed("%pause %1")
        assertEquals(listOf(TmuxCommands.paneOutput(TmuxPaneId(1), TmuxCommands.PaneOutput.CONTINUE)), sent)
    }

    @Test
    fun terminalFallingBehindPausesThePaneOnceAndCapturesItAgain() = runTest(io) {
        attachTwoWindows()
        sent.clear()
        val chunk = "y".repeat(64 * 1024)
        val transport = window(0).bridge.transport as TmuxWindowTransport

        // A flood the terminal cannot take as fast as it arrives: 20 x 64 KiB.
        feedAtOnce(List(20) { "%extended-output %0 0 : $chunk" })
        assertTrue(transport.queuedOutputBytes <= TmuxWindowTransport.MAX_QUEUED_OUTPUT_BYTES)
        // Output still in flight after the pause is dropped as well.
        feedAtOnce(List(5) { "%extended-output %0 0 : $chunk" })
        assertTrue(transport.queuedOutputBytes <= TmuxWindowTransport.MAX_QUEUED_OUTPUT_BYTES)

        // One pause, and once the terminal took what was in hand, one continue and a full capture.
        assertEquals(listOf(pause(0), resume(0)) + captureCommands(0, 0), sent)
        reply()
        reply()
        feed("%extended-output %0 0 : before-capture")
        noAlternateScreen()
        reply("caught up")
        reply(pane(0, 0, active = true))
        feed("%extended-output %0 0 : after")
        val text = emulatorText(window(0).bridge)
        val latest = text.substringAfterLast(RESET_SCREEN)
        assertTrue(latest, latest.startsWith("caught up"))
        assertFalse(latest, "before-capture" in latest)
        assertTrue(latest, latest.endsWith("after"))
        // Less than the flood reached the terminal: the screen skipped ahead.
        assertTrue(text.length < 20 * chunk.length)
        assertEquals(listOf(pause(0), resume(0)) + captureCommands(0, 0), sent)
    }

    @Test
    fun ownPauseEchoedBeforeItsReplyIsNotContinuedAgain() = runTest(io) {
        attachTwoWindows()
        sent.clear()
        val chunk = "y".repeat(64 * 1024)
        feedAtOnce(List(20) { "%extended-output %0 0 : $chunk" })
        // The terminal caught up before tmux answered the pause: continued and captured once.
        assertEquals(listOf(pause(0), resume(0)) + captureCommands(0, 0), sent)

        // A tmux that echoes the pause before its reply: still this client's own pause.
        feed("%pause %0")
        assertEquals(listOf(pause(0), resume(0)) + captureCommands(0, 0), sent)
        reply()
        reply()
        noAlternateScreen()
        reply("caught up")
        reply(pane(0, 0, active = true))
        assertEquals(listOf(pause(0), resume(0)) + captureCommands(0, 0), sent)

        // A pause tmux sends after that reply is its own: continued and captured.
        sent.clear()
        feed("%pause %0")
        assertEquals(listOf(resume(0)) + captureCommands(0, 0), sent)
    }

    @Test
    fun typedKeysGoThroughThePrefixAndPastedTextDoesNot() = runTest(io) {
        attachTwoWindows()
        session.prefix.use(TmuxPrefixKey.parse("C-j"))
        val commands = mutableListOf<TmuxPrefixCommand>()
        engineScope.launch { session.prefix.commands.collect { commands += it } }
        runCurrent()
        val bridge = window(0).bridge
        val keyboard = keyboardOf(bridge.terminalEmulator)
        sent.clear()

        // Typed in the terminal (libvterm's C-j), then c: the app's new window; nothing reaches the pane.
        keyboard(CTRL_J)
        runCurrent()
        assertTrue(session.prefix.pending.value)
        keyboard("c".encodeToByteArray())
        runCurrent()
        assertEquals(emptyList<String>(), sent)
        assertEquals(listOf<TmuxPrefixCommand>(TmuxPrefixCommand.NewWindow), commands)
        assertFalse(session.prefix.pending.value)

        // Pasted text is never taken for the prefix, nor for the key after it.
        bridge.injectString("\n")
        runCurrent()
        assertEquals(listOf("send-keys -H -t %0 0a"), sent)
        assertFalse(session.prefix.pending.value)
        keyboard(CTRL_J)
        bridge.injectString("c")
        runCurrent()
        assertTrue("Still waiting for a typed key", session.prefix.pending.value)
        // Typed twice: the prefix itself reaches the pane.
        keyboard(CTRL_J)
        runCurrent()
        assertEquals(listOf("send-keys -H -t %0 0a", "send-keys -H -t %0 63", "send-keys -H -t %0 0a"), sent)

        // Ctrl on the key bar and a key bar key are typed too.
        sent.clear()
        bridge.keyHandler.metaPress(TerminalKeyListener.CTRL_ON, forceSticky = true)
        bridge.sendConfiguredKey(TerminalKeyCatalog.characterKey('j').target)
        runCurrent()
        assertTrue(session.prefix.pending.value)
        keyboard("x".encodeToByteArray())
        runCurrent()
        // An unknown key follows the prefix to the pane.
        assertEquals(listOf("send-keys -H -t %0 0a 78"), sent)
        assertEquals(1, commands.size)
    }

    @Test
    fun enterIsNeverTheCtrlJPrefix() = runTest(io) {
        attachTwoWindows()
        session.prefix.use(TmuxPrefixKey.parse("C-j"))
        runCurrent()
        val bridge = window(0).bridge
        val keyboard = keyboardOf(bridge.terminalEmulator)
        sent.clear()

        // Enter from a keyboard is CR; a newline the keyboard commits as text arrives as a lone LF.
        keyboard(byteArrayOf(0x0d))
        keyboard(byteArrayOf(0x0a))
        runCurrent()
        // The key bar's Enter.
        bridge.sendConfiguredKey("enter")
        settle()
        assertEquals(listOf("send-keys -H -t %0 0d", "send-keys -H -t %0 0a", "send-keys -H -t %0 0d"), sent)
        assertFalse(session.prefix.pending.value)

        // While the prefix waits, Enter has no command: it follows the prefix, and the chip goes.
        sent.clear()
        keyboard(CTRL_J)
        runCurrent()
        assertTrue(session.prefix.pending.value)
        keyboard(byteArrayOf(0x0a))
        runCurrent()
        assertEquals(listOf("send-keys -H -t %0 0a 0a"), sent)
        assertFalse(session.prefix.pending.value)
        keyboard(CTRL_J)
        bridge.sendConfiguredKey("enter")
        settle()
        assertEquals(listOf("send-keys -H -t %0 0a 0a", "send-keys -H -t %0 0a 0d"), sent)
        assertFalse(session.prefix.pending.value)
    }

    @Test
    fun terminalRepliesLeaveAPendingPrefixWaiting() = runTest(io) {
        attachTwoWindows()
        session.prefix.use(TmuxPrefixKey.parse("C-j"))
        val commands = mutableListOf<TmuxPrefixCommand>()
        engineScope.launch { session.prefix.commands.collect { commands += it } }
        runCurrent()
        val keyboard = keyboardOf(window(0).bridge.terminalEmulator)
        sent.clear()

        keyboard(CTRL_J)
        runCurrent()
        // Meanwhile the program in the pane asked for the device attributes and the cursor position.
        keyboard("\u001b[?1;2c\u001b[5;10R".encodeToByteArray())
        runCurrent()
        assertTrue("A reply is no key after the prefix", session.prefix.pending.value)
        // The replies reach the pane as they are, without the prefix.
        assertEquals(listOf("send-keys -H -t %0 1b 5b 3f 31 3b 32 63 1b 5b 35 3b 31 30 52"), sent)

        keyboard("c".encodeToByteArray())
        runCurrent()
        assertEquals(listOf<TmuxPrefixCommand>(TmuxPrefixCommand.NewWindow), commands)
        assertEquals(1, sent.size)
        assertFalse(session.prefix.pending.value)
    }

    @Test
    fun aReplyWrittenWhileAKeyBarKeyIsDispatchedIsNoKey() = runTest(io) {
        attachTwoWindows()
        session.prefix.use(TmuxPrefixKey.parse("C-j"))
        val bridge = window(0).bridge
        val emulator = bridge.terminalEmulator
        val keyboard = keyboardOf(emulator)
        val reply = "\u001b[5;10R".encodeToByteArray()
        // The program asked for the cursor position just before the user pressed Enter on the key bar:
        // termlib writes the answer while the app still dispatches the key.
        doAnswer {
            keyboard(reply)
            keyboard(libvtermKey(it.arguments[1] as Int))
            null
        }.`when`(emulator).dispatchKey(anyInt(), anyInt())
        sent.clear()

        keyboard(CTRL_J)
        runCurrent()
        bridge.sendConfiguredKey("enter")
        settle()

        // The answer reaches the pane alone; the prefix waits for the key, which follows it.
        assertEquals(listOf("send-keys -H -t %0 1b 5b 35 3b 31 30 52", "send-keys -H -t %0 0a 0d"), sent)
        assertFalse(session.prefix.pending.value)
    }

    @Test
    fun outputWaitingForTheEngineIsBoundedLikeTheWindowQueue() = runTest(io) {
        attachTwoWindows()
        sent.clear()
        // tmux announces a window: the engine waits for its listing and handles no output meanwhile.
        feed("%window-add @3")
        assertEquals(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState(TmuxWindowId(3))), sent)
        val chunk = "x".repeat(64 * 1024)
        repeat(24) { feed("%output %2 $chunk") }

        // The connection is read on, but no more than the window's own bound waits for the engine.
        val limit = TmuxWindowTransport.MAX_QUEUED_OUTPUT_BYTES
        val waiting = session.unhandledOutputBytes(TmuxPaneId(2))
        assertTrue("$waiting", waiting in (limit - chunk.length + 1)..limit)

        // The window was closed again before tmux listed it.
        reply(
            "@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh",
            "@1\t1\t0\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\tlogs",
        )
        reply()
        // Output was dropped, so the pane is paused until its terminal caught up and then captured again.
        assertTrue(sent.toString(), pause(2) in sent)
        assertEquals(0L, session.unhandledOutputBytes(TmuxPaneId(2)))
        settle()
        assertTrue(sent.toString(), resume(2) in sent)
        assertTrue(sent.toString(), TmuxCommands.capturePane(TmuxPaneId(2), TmuxControlSession.HISTORY_LINES) in sent)
    }

    @Test
    fun keysTheAppDispatchesAreTypedOnlyFromTheKeyBar() = runTest(io) {
        attachTwoWindows()
        session.prefix.use(TmuxPrefixKey.parse("C-j"))
        runCurrent()
        val bridge = window(0).bridge
        val keyboard = keyboardOf(bridge.terminalEmulator)
        sent.clear()

        // A macro that types C-j, as a key and as bytes: it reaches the pane, the prefix stays idle.
        bridge.sendKeyboardMacro("""{"version":1,"actions":[{"type":"key","character":"j","modifiers":["ctrl"]},{"type":"bytes","hex":"0a"}]}""")
        settle()
        assertEquals(listOf("send-keys -H -t %0 1b 5b 31 30 36 3b 35 75", "send-keys -H -t %0 0a"), sent)
        assertFalse(session.prefix.pending.value)

        // The key bar's Escape goes through the same dispatch, but the user pressed it: it cancels.
        sent.clear()
        keyboard(CTRL_J)
        runCurrent()
        assertTrue(session.prefix.pending.value)
        bridge.sendConfiguredKey("escape")
        settle()
        assertEquals(emptyList<String>(), sent)
        assertFalse(session.prefix.pending.value)
    }

    @Test
    fun liveWindowsNotShownAreMarkedForOutputAndBells() = runTest(io) {
        attachTwoWindows()
        session.showWindow(TmuxWindowId(0))
        runCurrent()

        feed("%extended-output %0 0 : shown")
        assertEquals(emptyMap<TmuxWindowId, TmuxWindowActivity>(), session.activity.value)
        // Output of a pane the window does not show marks nothing either.
        feed("%extended-output %1 0 : hidden")
        assertEquals(emptyMap<TmuxWindowId, TmuxWindowActivity>(), session.activity.value)

        feed("%extended-output %2 0 : background")
        assertEquals(mapOf(TmuxWindowId(1) to TmuxWindowActivity.OUTPUT), session.activity.value)
        ringBell(window(1).bridge)
        assertEquals(mapOf(TmuxWindowId(1) to TmuxWindowActivity.BELL), session.activity.value)
        // Later output keeps the bell.
        feed("%extended-output %2 0 : more")
        assertEquals(mapOf(TmuxWindowId(1) to TmuxWindowActivity.BELL), session.activity.value)
        // A bell in the shown window marks nothing.
        ringBell(window(0).bridge)
        assertEquals(mapOf(TmuxWindowId(1) to TmuxWindowActivity.BELL), session.activity.value)

        session.showWindow(TmuxWindowId(1))
        runCurrent()
        assertEquals(emptyMap<TmuxWindowId, TmuxWindowActivity>(), session.activity.value)
        session.showWindow(TmuxWindowId(0))
        runCurrent()
        assertEquals(emptyMap<TmuxWindowId, TmuxWindowActivity>(), session.activity.value)

        feed("%extended-output %2 0 : again")
        feed("%unlinked-window-close @1")
        assertEquals(emptyMap<TmuxWindowId, TmuxWindowActivity>(), session.activity.value)
        // Live windows always get output.
        assertTrue(sent.toString(), sent.none { it.startsWith("refresh-client -A") })
    }

    @Test
    fun onlyTheShownWindowGetsOutputAndIsCapturedWhenShown() = runTest(io) {
        session = TmuxControlSession("main", client, engineScope, hostBridge::createTmuxWindowBridge, TmuxBackgroundWindows.SHOWN_ONLY) { finished = it }
        feed("\u001bP1000p%begin 1 1 0", "%end 1 1 0")
        startSession()
        reply(
            "@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh",
            "@1\t1\t0\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\tlogs",
        )
        sent.clear()
        reply(pane(0, 0, active = true), pane(1, 1, active = false, width = 40), pane(2, 1, active = true, width = 39))
        // No window is shown yet: every pane is paused, so tmux drops its output, and nothing is captured.
        assertEquals(listOf(pause(0), pause(1), pause(2)), sent)
        assertEquals(2, session.windows.value.size)
        feed("%extended-output %2 0 : stale")
        // tmux reporting a pane this client paused itself changes nothing.
        sent.clear()
        repeat(3) { reply() }
        feed("%pause %1")
        assertEquals(emptyList<String>(), sent)

        sent.clear()
        session.showWindow(TmuxWindowId(1))
        runCurrent()
        assertEquals(listOf(resume(1), resume(2)) + captureCommands(2, 1), sent)
        // tmux answers the continue commands first.
        repeat(2) { reply() }
        noAlternateScreen()
        reply("current screen")
        reply(pane(1, 1, active = false, width = 40), pane(2, 1, active = true, width = 39))
        feed("%extended-output %2 0 : live")
        val shown = emulatorText(window(1).bridge)
        assertTrue(shown, shown.startsWith(RESET_SCREEN + "current screen"))
        assertFalse(shown, "stale" in shown)
        assertTrue(shown, shown.endsWith("live"))

        sent.clear()
        session.showWindow(TmuxWindowId(0))
        runCurrent()
        assertEquals(listOf(TmuxCommands.clearWindowSize(TmuxWindowId(1)), pause(1), pause(2), resume(0)) + captureCommands(0, 0), sent)
        repeat(4) { reply() }
        noAlternateScreen()
        reply("screen zero")
        reply(pane(0, 0, active = true))

        // A new window is paused from the start and not captured until it is shown.
        sent.clear()
        feed("%window-add @2")
        reply(
            "@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh",
            "@1\t1\t0\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\tlogs",
            "@2\t2\t0\tb25d,80x24,0,0,3\tb25d,80x24,0,0,3\tbuild",
        )
        reply(pane(3, 2, active = true))
        assertEquals(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState(TmuxWindowId(2)), pause(3)), sent)

        // A pane split off later is paused as well while its window is not shown, and not in the shown one.
        sent.clear()
        feed("%layout-change @2 ${layout("80x24,0,0{40x24,0,0,3,39x24,41,0,4}")} ${layout("80x24,0,0{40x24,0,0,3,39x24,41,0,4}")} *")
        assertEquals(listOf(pause(4)), sent)
        sent.clear()
        feed("%layout-change @0 ${layout("80x24,0,0{40x24,0,0,0,39x24,41,0,5}")} ${layout("80x24,0,0{40x24,0,0,0,39x24,41,0,5}")} *")
        assertTrue(sent.toString(), sent.none { it.startsWith("refresh-client -A") })
        // The shown pane got narrower, so it is captured again; its rows are unknown, so with history.
        assertEquals(captureCommands(0, 0), sent)
        repeat(2) { reply() }
        noAlternateScreen()
        reply("narrow screen zero")
        reply(pane(0, 0, active = true, width = 40), pane(5, 0, active = false, width = 39))

        // Leaving the console pauses the shown window too; nothing is marked in this mode.
        sent.clear()
        session.showWindow(null)
        runCurrent()
        assertEquals(listOf(TmuxCommands.clearWindowSize(TmuxWindowId(0)), pause(0), pause(5)), sent)
        ringBell(window(1).bridge)
        runCurrent()
        assertEquals(emptyMap<TmuxWindowId, TmuxWindowActivity>(), session.activity.value)
        // Never `off`: tmux 3.6 keeps an off pane's output and crashes turning a busy pane off.
        assertTrue(writes.flatten().none { it.endsWith(":off'") || it.endsWith(":on'") })
    }

    @Test
    fun attachNamesTheSessionWithoutListingItsWindowsTwice() = runTest(io) {
        session.start()
        feed(transcriptLines().takeWhile { !it.decodeToString().startsWith("%extended-output") })

        assertEquals(TmuxSessionRef(TmuxSessionId(0), "main"), session.currentSession.value)
        // The attach's own %session-changed came before the window list, which already includes it.
        assertEquals(1, sent.count { it == TmuxCommands.listWindows() })
    }

    @Test
    fun switchedSessionReplacesTheWindowsAndClosesTheBridgesLeftBehind() = runTest(io) {
        attachTwoWindows()
        session.onWindowResized(TmuxWindowId(0), 100, 30)
        session.showWindow(TmuxWindowId(0))
        runCurrent()
        reply()
        feed("%output %2 news")
        assertEquals(mapOf(TmuxWindowId(1) to TmuxWindowActivity.OUTPUT), session.activity.value)
        val leftBehind = session.windows.value.map { it.bridge }
        val version = session.sessionsVersion.value
        sent.clear()

        // switch-client, by this client or another one, or tmux moving it on from a killed session.
        feed("%session-changed \$1 work")
        assertEquals(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState()), sent)
        reply("@5\t0\t1\tb25d,80x24,0,0,7\tb25d,80x24,0,0,7\tbuild")
        reply(pane(7, 5, active = true))
        // The window shown before keeps running in the other session; it gets back the other clients' size.
        assertEquals(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState(), TmuxCommands.clearWindowSize(TmuxWindowId(0))) + captureCommands(7, 5), sent)
        reply()
        noAlternateScreen()
        reply("build screen")
        reply(pane(7, 5, active = true))

        assertEquals(listOf(TmuxWindowId(5)), session.windows.value.map { it.id })
        assertEquals(TmuxSessionRef(TmuxSessionId(1), "work"), session.currentSession.value)
        // A notification of the new window names the session it is in.
        assertEquals(TmuxSessionId(1), session.sessionOf(TmuxWindowId(5)))
        assertTrue(session.sessionsVersion.value > version)
        assertNull(session.shownWindow.value)
        // No mark, emulator or bridge of the session left stays behind.
        assertEquals(emptyMap<TmuxWindowId, TmuxWindowActivity>(), session.activity.value)
        assertTrue(leftBehind.all { it.isDisconnected && it.isAwaitingClose() })
        assertFalse(hostBridge.isDisconnected)
        assertNull(finished)
        val bridge = window(5).bridge
        assertTrue(emulatorText(bridge).startsWith(RESET_SCREEN + "build screen"))

        // Typed right after the switch: the new session's pane gets it.
        sent.clear()
        keyboardOf(bridge.terminalEmulator)("ls".encodeToByteArray())
        runCurrent()
        assertEquals(listOf("send-keys -H -t %7 6c 73"), sent)
    }

    @Test
    fun switchToWindowMovesOnlyToASessionThatStillHasTheWindow() = runTest(io) {
        attachTwoWindows()
        sent.clear()
        val work = TmuxSessionId(1)
        val windowOfWork = "@5\t0\t1\tb25d,80x24,0,0,7\tb25d,80x24,0,0,7\tbuild"

        // The session is gone: tmux answers the listing with an error, and the client stays.
        var moved = async { session.switchToWindow(work, TmuxWindowId(5)) }
        runCurrent()
        assertEquals(listOf(TmuxCommands.listWindows(work)), sent)
        val gone = replyNumber++
        feed("%begin 1 $gone 1", "can't find session: \$1", "%error 1 $gone 1")
        assertFalse(moved.await())

        // The session is there, the window is not.
        sent.clear()
        moved = async { session.switchToWindow(work, TmuxWindowId(6)) }
        runCurrent()
        reply(windowOfWork)
        assertFalse(moved.await())
        assertEquals(listOf(TmuxCommands.listWindows(work)), sent)

        // Both are there: the client moves.
        sent.clear()
        moved = async { session.switchToWindow(work, TmuxWindowId(5)) }
        runCurrent()
        reply(windowOfWork)
        assertEquals(listOf(TmuxCommands.listWindows(work), TmuxCommands.switchSession(work)), sent)
        reply()
        assertTrue(moved.await())
    }

    @Test
    fun paneLeftPausedInAnotherSessionIsContinuedWhenItsSessionIsShownAgain() = runTest(io) {
        attachTwoWindows()
        sent.clear()
        val chunk = "y".repeat(64 * 1024)

        // The terminal falls behind on %0, and the client moves to another session before it caught up.
        feedAtOnce(List(20) { "%extended-output %0 0 : $chunk" } + "%session-changed \$1 work")
        assertEquals(listOf(pause(0), TmuxCommands.listWindows(), TmuxCommands.paneState()), sent)
        reply()
        reply("@5\t0\t1\tb25d,80x24,0,0,7\tb25d,80x24,0,0,7\tbuild")
        reply(pane(7, 5, active = true))
        noAlternateScreen()
        reply("build screen")
        reply(pane(7, 5, active = true))
        // tmux keeps %0 paused for this client while it shows the other session.
        assertTrue(sent.none { it == resume(0) })

        sent.clear()
        feed("%session-changed \$0 main")
        reply(
            "@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh",
            "@1\t1\t0\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\tlogs",
        )
        reply(pane(0, 0, active = true), pane(1, 1, active = false, width = 40), pane(2, 1, active = true, width = 39))
        // Back in its session, %0 is continued before it is captured; the panes nobody paused need nothing.
        assertEquals(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState(), resume(0)) + captureCommands(0, 0), sent)
    }

    @Test
    fun currentSessionFollowsRenamesOfItselfOnly() = runTest(io) {
        attachTwoWindows()
        val version = session.sessionsVersion.value

        feed("%session-renamed \$4 other")
        assertEquals(TmuxSessionRef(TmuxSessionId(0), "main"), session.currentSession.value)
        feed("%session-renamed \$0 work")
        assertEquals(TmuxSessionRef(TmuxSessionId(0), "work"), session.currentSession.value)
        // Each may change what the session list shows, as do new and killed sessions and moved clients.
        feed("%sessions-changed", "%client-session-changed /dev/pts/3 \$4 other", "%unlinked-window-add @9")
        assertEquals(version + 5, session.sessionsVersion.value)
        assertTrue(sent.none { it == TmuxCommands.listSessions() })
    }

    @Test
    fun sessionListCountsOnlyOtherClientsAndMarksThisClientsSession() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val listed = async { session.listSessions() }
        runCurrent()
        assertEquals(listOf(TmuxCommands.listSessions()), sent)
        // This client is one of the two attached to $0.
        reply("\$0\t2\t2\t1700000000\tmain", "\$3\t0\t1\t1700000100\twork\tlog", "\$4\t1\t3\t1700000200\tpc")

        assertEquals(
            listOf(
                TmuxSessionInfo(TmuxSessionId(0), "main", 2, otherClients = 1, lastActivitySeconds = 1700000000, current = true),
                TmuxSessionInfo(TmuxSessionId(3), "work\tlog", 1, otherClients = 0, lastActivitySeconds = 1700000100, current = false),
                TmuxSessionInfo(TmuxSessionId(4), "pc", 3, otherClients = 1, lastActivitySeconds = 1700000200, current = false),
            ),
            listed.await(),
        )
    }

    @Test
    fun killingTheShownSessionMovesToTheHostSessionFirst() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val killed = async { session.killSession(TmuxSessionId(3), allowLast = false) }
        runCurrent()
        // tmux says which session the client shows, which may have changed since the app last heard.
        assertEquals(listOf(TmuxCommands.attachedSession()), sent)
        reply("\$3")
        reply("\$2\t0\t1\t1\tother", "\$3\t1\t1\t1\twork", "\$0\t0\t2\t1\tmain")
        reply()
        reply()

        assertTrue(killed.await())
        // To the host's session ("main"), not to the first other one; killed only once the client moved.
        assertEquals(
            listOf(TmuxCommands.attachedSession(), TmuxCommands.listSessions(), TmuxCommands.switchSession(TmuxSessionId(0)), TmuxCommands.killSession(TmuxSessionId(3))),
            sent,
        )
    }

    @Test
    fun killingTheShownSessionMovesToAnyOtherWithoutTheHostSession() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val killed = async { session.killSession(TmuxSessionId(0), allowLast = false) }
        runCurrent()
        reply("\$0")
        reply("\$0\t1\t2\t1\tmain", "\$5\t1\t1\t1\tpc")
        reply()
        reply()

        assertTrue(killed.await())
        assertEquals(listOf(TmuxCommands.switchSession(TmuxSessionId(5)), TmuxCommands.killSession(TmuxSessionId(0))), sent.drop(2))
    }

    @Test
    fun theLastSessionIsKilledOnlyWhenThatWasConfirmed() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val refused = async { session.killSession(TmuxSessionId(0), allowLast = false) }
        runCurrent()
        reply("\$0")
        reply("\$0\t1\t2\t1\tmain")
        assertFalse(refused.await())
        assertTrue(sent.none { it.startsWith("kill-session") })

        sent.clear()
        val killed = async { session.killSession(TmuxSessionId(0), allowLast = true) }
        runCurrent()
        reply("\$0")
        reply("\$0\t1\t2\t1\tmain")
        reply()
        assertTrue(killed.await())
        assertEquals(listOf(TmuxCommands.attachedSession(), TmuxCommands.listSessions(), TmuxCommands.killSession(TmuxSessionId(0))), sent)
        // tmux detaches the client and, without sessions, exits: control mode ends as for any exit.
        feed("%sessions-changed", "%exit")
        assertEquals(true, finished)
        assertNull(session.currentSession.value)
    }

    @Test
    fun killingTheShownSessionKillsNothingWhenTheSwitchFails() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val killed = async { runCatching { session.killSession(TmuxSessionId(0), allowLast = true) } }
        runCurrent()
        reply("\$0")
        reply("\$0\t1\t2\t1\tmain", "\$5\t0\t1\t1\tpc")
        // The other session went away meanwhile.
        val number = replyNumber++
        feed("%begin 1 $number 1", "can't find session: \$5", "%error 1 $number 1")

        assertTrue(killed.await().exceptionOrNull() is TmuxCommandException)
        assertTrue(sent.none { it.startsWith("kill-session") })
    }

    @Test
    fun killingKillsNothingWhenTmuxDoesNotSayWhichSessionThisClientShows() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val killed = async { runCatching { session.killSession(TmuxSessionId(0), allowLast = true) } }
        runCurrent()
        reply("")

        assertTrue(killed.await().exceptionOrNull() is java.io.IOException)
        assertEquals(listOf(TmuxCommands.attachedSession()), sent)
    }

    @Test
    fun killingAnotherSessionLeavesThisClientWhereItIs() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val killed = async { session.killSession(TmuxSessionId(4), allowLast = false) }
        runCurrent()
        reply("\$0")
        reply()
        assertTrue(killed.await())
        assertEquals(listOf(TmuxCommands.attachedSession(), TmuxCommands.killSession(TmuxSessionId(4))), sent)
    }

    @Test
    fun newSessionReturnsTheIdTmuxPrinted() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        val created = async { session.newSession("build") }
        runCurrent()
        reply("\$7")
        assertEquals(TmuxSessionId(7), created.await())
        assertEquals(listOf(TmuxCommands.newSession("build")), sent)
    }

    @Test
    fun pasteIsLeftToTmuxSoThatItIsBracketedWhenThePaneAskedForIt() = runTest(io) {
        attachTwoWindows()
        session.prefix.use(TmuxPrefixKey.parse("C-j"))
        val bridge = window(0).bridge
        sent.clear()

        bridge.pasteString("echo a\necho b")
        runCurrent()

        // One write: set the text, then let tmux paste it with brackets if the pane enabled them.
        assertEquals(3, sent.size)
        assertEquals(sent, writes.last())
        val buffer = Regex("set-buffer -b '(connectbot-paste-[0-9a-f]{8})' -- \"echo a\\\\012echo b\"").matchEntire(sent[0])
        assertTrue(sent[0], buffer != null)
        assertEquals("paste-buffer -p -r -b '${buffer!!.groupValues[1]}' -t %0", sent[1])
        // Deleted even when the paste fails, so the text does not stay on the server.
        assertEquals("delete-buffer -b '${buffer.groupValues[1]}'", sent[2])
        assertEquals("echo a\necho b", paneInput())
        // Never typed keys: neither raw send-keys nor the prefix.
        assertTrue(sent.none { it.startsWith("send-keys") })
        assertFalse(session.prefix.pending.value)

        // tmux 3.6 pastes the buffer as it is: an end marker in it would end the bracket early.
        sent.clear()
        bridge.pasteString("x\u001b[201~y")
        runCurrent()
        assertEquals("xy", paneInput())
    }

    @Test
    fun aPasteEndsAPendingPrefix() = runTest(io) {
        attachTwoWindows()
        session.prefix.use(TmuxPrefixKey.parse("C-j"))
        val bridge = window(0).bridge
        val keyboard = keyboardOf(bridge.terminalEmulator)
        keyboard(CTRL_J)
        runCurrent()
        assertTrue(session.prefix.pending.value)
        sent.clear()

        bridge.pasteString("text")
        runCurrent()
        assertFalse(session.prefix.pending.value)
        // The key typed after the paste is a key again, not a command after the prefix.
        keyboard("c".encodeToByteArray())
        runCurrent()
        assertEquals("textc", paneInput())
    }

    @Test
    fun marksWrappedForThePassthroughReachTheWindowsShellIntegrationUnwrapped() = runTest(io) {
        attachTwoWindows()
        val bridge = window(0).bridge

        // As the snippet sends them inside tmux, and tmux forwards them in %output with ESC as \033.
        fun wrapped(mark: String) = "\\033Ptmux;\\033\\033]$mark\\007\\033\\134"
        feed("%output %0 " + wrapped("633;E;false") + wrapped("133;C"))
        runCurrent()

        assertEquals(ShellCommand("false", startedAt = 0L), bridge.shellIntegration.command.value?.copy(startedAt = 0L))
        feed("%output %0 " + wrapped("133;D;1"))
        runCurrent()
        assertEquals(listOf("false"), bridge.shellIntegration.failedCommands.value.map { it.text })
        // The terminal got the marks themselves, not the wrapper.
        assertTrue("\u001b]133;C\u0007" in emulatorText(bridge))
        assertFalse("Ptmux;" in emulatorText(bridge))
    }

    @Test
    fun keysPastesAndTmuxWorkKeepTheirOrderWhileWritesTakeTime() = runTest(io) {
        attachTwoWindows()
        session.prefix.use(TmuxPrefixKey.parse("C-j"))
        val bridge = window(0).bridge
        val keyboard = keyboardOf(bridge.terminalEmulator)
        sent.clear()
        // Writes finish in a different order than they start if anything sends them side by side.
        writeDelay = { n -> (n * 7L) % 5 }
        val expected = StringBuilder()

        for (i in 0 until 200) {
            val key = ('a' + i % 26).toString()
            keyboard(key.encodeToByteArray())
            expected.append(key)
            if (i % 17 == 0) {
                bridge.pasteString("<$i>")
                expected.append("<$i>")
            }
            // Work of the session's own on the same connection: a resize of the shown window.
            if (i % 23 == 0) session.onWindowResized(TmuxWindowId(0), 60 + i % 7, 20)
        }
        advanceUntilIdle()

        assertEquals(expected.toString(), paneInput())
    }

    /** What reached the panes through send-keys and pastes, in the order tmux got it. */
    private fun paneInput(): String {
        val out = java.io.ByteArrayOutputStream()
        for (command in sent) {
            when {
                command.startsWith("send-keys -H ") -> command.split(' ').drop(4).forEach { out.write(it.toInt(16)) }

                command.startsWith("set-buffer ") -> {
                    val body = command.substringAfter(" -- \"").removeSuffix("\"")
                    var i = 0
                    while (i < body.length) {
                        if (body[i] == '\\') {
                            out.write(body.substring(i + 1, i + 4).toInt(8))
                            i += 4
                        } else {
                            out.write(body[i].code)
                            i++
                        }
                    }
                }
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** Runs the app's key dispatch to its end: its coroutines and the main looper it waits on. */
    private fun TestScope.settle() {
        repeat(SETTLE_ROUNDS) {
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
        }
        runCurrent()
    }

    /** What libvterm writes for [key] without modifiers; only the keys these tests press. */
    private fun libvtermKey(key: Int): ByteArray = when (key) {
        VTermKey.ENTER -> byteArrayOf(0x0d)
        VTermKey.TAB -> byteArrayOf(0x09)
        VTermKey.ESCAPE -> byteArrayOf(0x1b)
        else -> error("key $key")
    }

    /** What libvterm writes for [codepoint] with [modifiers]: CSI u for Ctrl with i, j and m. */
    private fun libvtermCharacter(modifiers: Int, codepoint: Int): ByteArray = when {
        modifiers == 0 -> String(Character.toChars(codepoint)).encodeToByteArray()
        modifiers == TerminalKeyModifiers.CTRL && codepoint.toChar() in "ijm" -> "\u001b[$codepoint;5u".encodeToByteArray()
        modifiers == TerminalKeyModifiers.CTRL && codepoint.toChar() in 'a'..'z' -> byteArrayOf((codepoint and 0x1f).toByte())
        else -> error("modifiers $modifiers with $codepoint")
    }

    /** The emulator's keyboard callback, the first function its constructor receives: what the user types. */
    private fun keyboardOf(emulator: Any): (ByteArray) -> Unit {
        @Suppress("UNCHECKED_CAST")
        return emulatorCallbacks.getValue(emulator).first { it is Function1<*, *> } as (ByteArray) -> Unit
    }

    /**
     * The emulator's OSC 52 callback: of the one-argument functions its constructor receives,
     * the keyboard comes first, then the resize callback, then this one.
     */
    private fun clipboardOf(emulator: Any): (String) -> Unit {
        @Suppress("UNCHECKED_CAST")
        return emulatorCallbacks.getValue(emulator).filter { it is Function1<*, *> }[2] as (String) -> Unit
    }

    private fun pause(pane: Int) = TmuxCommands.paneOutput(TmuxPaneId(pane), TmuxCommands.PaneOutput.PAUSE)

    private fun resume(pane: Int) = TmuxCommands.paneOutput(TmuxPaneId(pane), TmuxCommands.PaneOutput.CONTINUE)

    /** Feeds [lines] at once, so the engine handles all of them before any terminal takes output. */
    private fun TestScope.feedAtOnce(lines: List<String>) {
        for (line in lines) client.feed("$line\r\n".encodeToByteArray())
        runCurrent()
    }

    /** A layout string with the checksum tmux puts in front of [body]. */
    private fun layout(body: String) = "%04x,%s".format(TmuxLayout.checksum(body), body)

    /** Rings the bell in the terminal of [bridge], as its emulator reports it. */
    private fun TestScope.ringBell(bridge: TerminalBridge) {
        // The bell callback is the only parameterless function the emulator receives.
        @Suppress("UNCHECKED_CAST")
        val bell = emulatorCallbacks.getValue(bridge.terminalEmulator).single { it is Function0<*> } as () -> Unit
        bell()
        runCurrent()
    }

    /** Starts the engine and answers the flow control setting it sends first. */
    private fun TestScope.startSession() {
        session.start()
        runCurrent()
        assertEquals(TmuxCommands.clientFlags(TmuxControlSession.PAUSE_AFTER_SECONDS), sent.first())
        reply()
    }

    private fun TestScope.attachTwoWindows(screenZero: List<String> = listOf("screen zero"), beforeCapture: TestScope.() -> Unit = {}) {
        // tmux names the session it attached right after the attach command's reply.
        feed("\u001bP1000p%begin 1 1 0", "%end 1 1 0", "%session-changed \$0 main")
        startSession()
        reply(
            "@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh",
            "@1\t1\t0\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\tlogs",
        )
        reply(pane(0, 0, active = true), pane(1, 1, active = false, width = 40), pane(2, 1, active = true, width = 39))
        beforeCapture()
        noAlternateScreen()
        reply(*screenZero.toTypedArray())
        reply(pane(0, 0, active = true))
        noAlternateScreen()
        reply("screen two")
        reply(pane(1, 1, active = false, width = 40), pane(2, 1, active = true, width = 39))
        assertEquals(2, session.windows.value.size)
    }

    private fun newHostBridge() = TerminalBridge(manager, Host(nickname = "test", isTemporary = true, profileId = null), dispatchers)

    /** Gives [ssh] an open shell session whose output never ends, so the relay keeps running. */
    private fun openSession(ssh: SSH) {
        val shell = mock(SshSession::class.java)
        `when`(shell.stdout).thenReturn(Channel())
        `when`(shell.stderr).thenReturn(Channel())
        SSH::class.java.getDeclaredField("session").apply {
            isAccessible = true
            set(ssh, shell)
        }
        SSH::class.java.getDeclaredField("sessionOpen").apply {
            isAccessible = true
            setBoolean(ssh, true)
        }
    }

    private fun hostRepositoryCalls() = mockingDetails(manager.hostRepository).invocations.map { it.method.name }

    private fun window(id: Int) = session.windows.value.single { it.id == TmuxWindowId(id) }

    /** A `list-panes` row as tmux 3.6 prints it; [modes] replaces fields by their index. */
    private fun pane(
        id: Int,
        window: Int,
        active: Boolean,
        width: Int = 80,
        height: Int = 24,
        x: Int = 0,
        y: Int = 0,
        modes: Map<Int, String> = emptyMap(),
    ): String {
        val fields = mutableListOf("%$id", "@$window", if (active) "1" else "0", "$width", "$height", "$x", "$y", "1")
        // alternate_on, saved x/y (unset), scroll region, insert, keypad cursor, keypad, wrap, ...
        fields += listOf("0", "4294967295", "4294967295", "0", "${height - 1}", "0", "0", "0", "1")
        fields += List(TmuxCommands.PANE_STATE_FORMAT.split('\t').size - fields.size) { "0" }
        modes.forEach { (index, value) -> fields[index] = value }
        return fields.joinToString("\t")
    }

    private fun captureCommands(pane: Int, window: Int, history: Int = TmuxControlSession.HISTORY_LINES) = listOf(
        TmuxCommands.capturePane(TmuxPaneId(pane), 0, alternate = true),
        TmuxCommands.capturePane(TmuxPaneId(pane), history),
        TmuxCommands.paneState(TmuxWindowId(window)),
    )

    private fun TestScope.reply(vararg lines: String) {
        val number = replyNumber++
        feed("%begin 1 $number 1", *lines, "%end 1 $number 1")
    }

    /** What tmux answers to `capture-pane -a` for a pane on its main screen. */
    private fun TestScope.noAlternateScreen() {
        val number = replyNumber++
        feed("%begin 1 $number 1", "no alternate screen", "%error 1 $number 1")
    }

    private fun TestScope.feed(vararg lines: String) = feed(lines.map { "$it\r\n".encodeToByteArray() })

    private fun TestScope.feed(lines: List<ByteArray>) {
        for (line in lines) {
            client.feed(line)
            runCurrent()
        }
    }

    private fun transcriptLines(name: String = "engine_attach"): List<ByteArray> {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/tmux/$name.txt")).readBytes()
        val lines = mutableListOf<ByteArray>()
        var start = 0
        for (i in bytes.indices) {
            if (bytes[i] == '\n'.code.toByte()) {
                lines += bytes.copyOfRange(start, i + 1)
                start = i + 1
            }
        }
        if (start < bytes.size) lines += bytes.copyOfRange(start, bytes.size)
        return lines
    }

    private companion object {
        /** What every capture starts with: main screen, soft reset, cleared screen and scrollback. */
        const val RESET_SCREEN = "\u001b[?1049l\u001b[!p\u001b[H\u001b[2J\u001b[3J"

        /** What ends each captured row: the next row starts with the default background, in the pen of the row before. */
        const val ROW = "\r\n\u001b7\u001b[m\u001b[2K\u001b8"

        /** C-j as libvterm writes it for a keyboard, apart from Enter's line feed. */
        val CTRL_J = "\u001b[106;5u".encodeToByteArray()

        /** Rounds of coroutines and main looper a dispatched key needs; more do no harm. */
        const val SETTLE_ROUNDS = 5
    }

    private fun emulatorText(bridge: TerminalBridge): String {
        val out = StringBuilder()
        for (invocation in mockingDetails(bridge.terminalEmulator).invocations) {
            if (invocation.method.name != "writeInput") continue
            val data = invocation.arguments[0] as ByteArray
            val offset = invocation.arguments.getOrNull(1) as? Int ?: 0
            val length = invocation.arguments.getOrNull(2) as? Int ?: data.size
            out.append(String(data, offset, length, Charsets.UTF_8))
        }
        return out.toString()
    }
}
