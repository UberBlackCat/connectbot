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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.Profile
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.sshlib.SshSession
import org.connectbot.terminal.TerminalDimensions
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.transport.SSH
import org.connectbot.transport.TmuxControlSsh
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedConstruction
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TmuxControlSessionTest {
    private val scheduler = TestCoroutineScheduler()
    private val io = StandardTestDispatcher(scheduler)
    private val dispatchers = CoroutineDispatchers(io, io, io)
    private val engineScope = CoroutineScope(SupervisorJob() + io)

    private val sent = mutableListOf<String>()
    private val client = TmuxControlClient { sent += it.decodeToString().removeSuffix("\n") }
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
        feed(lines.takeWhile { !it.decodeToString().startsWith("%output") })

        assertEquals(
            listOf(
                TmuxCommands.listWindows(),
                TmuxCommands.paneState(),
                TmuxCommands.capturePane(TmuxPaneId(0), 0),
                TmuxCommands.paneState(TmuxWindowId(0)),
                TmuxCommands.capturePane(TmuxPaneId(2), 0),
                TmuxCommands.paneState(TmuxWindowId(1)),
            ),
            sent,
        )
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
        // The visible screen comes first, with the cursor where tmux reported it (x 21, y 3).
        assertTrue(first, first.startsWith("\u001b[!p\u001b[H\u001b[2Jecho first"))
        assertTrue(first, "\u001b[0m\u001b[4;22H" in first)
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

        // The emulator's keyboard callback is the first function its constructor receives.
        @Suppress("UNCHECKED_CAST")
        val keyboard = emulatorCallbacks.getValue(window(0).bridge.terminalEmulator).first { it is Function1<*, *> } as (ByteArray) -> Unit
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
    fun addedWindowGetsBridgeWithItsScreen() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        feed("%window-add @2")
        assertEquals(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState(TmuxWindowId(2))), sent)
        reply("@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh", "@1\t1\t0\tx\tx\tlogs", "@2\t2\t0\tx\tx\tnew")
        reply(pane(3, 2, active = true))
        assertEquals(TmuxCommands.capturePane(TmuxPaneId(3), 0), sent[2])
        reply("new screen")
        reply(pane(3, 2, active = true, x = 4, y = 0))

        val added = session.windows.value.single { it.id == TmuxWindowId(2) }
        assertEquals("new", added.name)
        assertEquals(TmuxPaneId(3), added.activePane)
        assertTrue(emulatorText(added.bridge).endsWith("new screen\u001b[0m\u001b[1;5H"))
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
        reply("pane one")
        reply(pane(1, 1, active = true, width = 60, height = 20))

        assertEquals(TmuxPaneId(1), window(1).activePane)
        feed("%output %1 shown", "%output %2 gone")
        val text = emulatorText(window(1).bridge)
        assertTrue(text, text.endsWith("pane one\u001b[0m\u001b[1;1Hshown"))
    }

    @Test
    fun resizedPaneIsCapturedAgain() = runTest(io) {
        attachTwoWindows()
        sent.clear()

        feed("%layout-change @0 b25d,80x24,0,0,0 b25d,80x24,0,0,0 *")
        assertEquals(emptyList<String>(), sent)

        feed("%layout-change @0 a1dd,60x20,0,0,0 a1dd,60x20,0,0,0 *")
        assertEquals(listOf(TmuxCommands.capturePane(TmuxPaneId(0), 0), TmuxCommands.paneState(TmuxWindowId(0))), sent)
    }

    @Test
    fun windowBridgeReportsToItsHostBridge() = runTest(io) {
        attachTwoWindows()
        val windowBridge = window(0).bridge

        // The bell callback is the only parameterless function the emulator receives.
        @Suppress("UNCHECKED_CAST")
        val bell = emulatorCallbacks.getValue(windowBridge.terminalEmulator).single { it is Function0<*> } as () -> Unit
        bell()
        verify(manager).onBell(hostBridge)
        verify(manager, never()).onBell(windowBridge)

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

    private fun TestScope.attachTwoWindows(beforeCapture: TestScope.() -> Unit = {}) {
        feed("\u001bP1000p%begin 1 1 0", "%end 1 1 0")
        session.start()
        runCurrent()
        reply(
            "@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh",
            "@1\t1\t0\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\t020a,80x24,0,0{40x24,0,0,1,39x24,41,0,2}\tlogs",
        )
        reply(pane(0, 0, active = true), pane(1, 1, active = false, width = 40), pane(2, 1, active = true, width = 39))
        beforeCapture()
        reply("screen zero")
        reply(pane(0, 0, active = true))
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

    private fun pane(id: Int, window: Int, active: Boolean, width: Int = 80, height: Int = 24, x: Int = 0, y: Int = 0) = listOf(
        "%$id",
        "@$window",
        if (active) "1" else "0",
        "$width",
        "$height",
        "$x",
        "$y",
        "1",
    ).plus(List(12) { "0" }).joinToString("\t")

    private fun TestScope.reply(vararg lines: String) {
        val number = replyNumber++
        feed("%begin 1 $number 1", *lines, "%end 1 $number 1")
    }

    private fun TestScope.feed(vararg lines: String) = feed(lines.map { "$it\r\n".encodeToByteArray() })

    private fun TestScope.feed(lines: List<ByteArray>) {
        for (line in lines) {
            client.feed(line)
            runCurrent()
        }
    }

    private fun transcriptLines(): List<ByteArray> {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/tmux/engine_attach.txt")).readBytes()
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
