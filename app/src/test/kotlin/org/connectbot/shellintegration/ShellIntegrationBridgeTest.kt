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

package org.connectbot.shellintegration

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.Profile
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.Relay
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.terminal.TerminalDimensions
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.tmux.TmuxControlClient
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxWindowId
import org.connectbot.transport.AbsTransport
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.io.ByteArrayOutputStream

/** Shell integration state of real bridges, fed through the same path as terminal output. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ShellIntegrationBridgeTest {
    private val scheduler = TestCoroutineScheduler()
    private val io = StandardTestDispatcher(scheduler)
    private val dispatchers = CoroutineDispatchers(io, io, io)
    private val engineScope = CoroutineScope(SupervisorJob() + io)
    private val now = 7_000L

    private lateinit var emulators: MockedConstruction<*>
    private lateinit var manager: TerminalManager
    private lateinit var hostBridge: TerminalBridge

    @Before
    fun setUp() {
        // Avoid loading the native terminal renderer on the JVM.
        emulators = mockConstruction(Class.forName("org.connectbot.terminal.TerminalEmulatorImpl")) { emulator, _ ->
            `when`((emulator as TerminalEmulator).dimensions).thenReturn(TerminalDimensions(24, 80))
        }
        manager = mock(TerminalManager::class.java, RETURNS_DEEP_STUBS)
        val profile = Profile(name = "test")
        `when`(manager.profileRepository.getByIdOrDefaultBlocking(null)).thenReturn(profile)
        `when`(manager.colorRepository.getColorsForSchemeBlocking(profile.colorSchemeId)).thenReturn(IntArray(256))
        `when`(manager.colorRepository.getDefaultColorsForSchemeBlocking(profile.colorSchemeId)).thenReturn(intArrayOf(7, 0))
        hostBridge = TerminalBridge(manager, Host(nickname = "test", isTemporary = true, profileId = null), dispatchers, clock = { now }, monotonicClock = { 0L })
    }

    @After
    fun tearDown() {
        engineScope.cancel()
        emulators.close()
    }

    @Test
    fun recordedZshSessionUpdatesTheBridgeAndReachesTheEmulatorUnchanged() = runTest(io) {
        val transcript = resource("/shellintegration/zsh_session.txt")
        val output = Channel<ByteArray>(Channel.UNLIMITED)
        val transport = mock(AbsTransport::class.java)
        `when`(transport.getOutputStreams()).thenReturn(listOf(output))
        hostBridge.transport = transport
        val relay = launch { Relay(hostBridge, transport, dispatchers, "UTF-8").start() }
        // Packet boundaries inside escape sequences, as the network may cut them.
        transcript.toList().chunked(7).forEach { output.send(it.toByteArray()) }
        output.close()
        relay.join()

        assertArrayEquals(transcript, emulatorInput(hostBridge))
        val state = hostBridge.shellIntegration
        assertEquals("/home/test", state.cwd.value)
        assertEquals(ShellCommand("exit", startedAt = now), state.command.value)
        assertEquals(
            listOf(ShellCommand("sleep 1; (exit 3)", now, now, 3, 0L), ShellCommand("false", now, now, 1, 0L)),
            state.failedCommands.value,
        )
        verify(manager).onCommandFinished(hostBridge, ShellCommand("echo hello", now, now, 0, 0L))
        verify(manager).onCommandFinished(hostBridge, ShellCommand("sleep 1; (exit 3)", now, now, 3, 0L))
        assertEquals(6, finishedCommands().size)
    }

    @Test
    fun recordedControlModeOutputUpdatesOnlyTheWindowBridge() = runTest(io) {
        val window = attachedWindow()

        // Recorded with the snippet inside tmux: every mark is wrapped for passthrough.
        resource("/shellintegration/zsh_control_mode_output.txt").lines().forEach {
            client.feed(it)
            runCurrent()
        }

        val state = window.shellIntegration
        assertEquals("/home/test", state.cwd.value)
        assertEquals(listOf(ShellCommand("false", now, now, 1, 0L)), state.failedCommands.value)
        verify(manager).onCommandFinished(window, ShellCommand("echo hi", now, now, 0, 0L))
        verify(manager).onCommandFinished(window, ShellCommand("false", now, now, 1, 0L))
        verify(manager, never()).onCommandFinished(hostBridge, ShellCommand("false", now, now, 1, 0L))
        assertNull(hostBridge.shellIntegration.command.value)
        assertNull(hostBridge.shellIntegration.cwd.value)
    }

    @Test
    fun captureAtThePromptMarksThePromptAgainForTheNextCommand() = runTest(io) {
        val window = attachedWindow()
        val capture = emulatorInput(window).decodeToString()
        resource("/shellintegration/zsh_control_mode_output.txt").lines().forEach {
            client.feed(it)
            runCurrent()
        }
        assertTrue(window.shellIntegration.lastOutputInTerminal.value)

        captureAgain()

        val input = emulatorInput(window).decodeToString()
        assertTrue("The capture, then the prompt marks at its cursor", input.endsWith(capture + PROMPT_MARKS))
        assertEquals("Once", 1, input.split(PROMPT_MARKS).size - 1)
        assertFalse("The rows of the last output have no marks now", window.shellIntegration.lastOutputInTerminal.value)
        assertEquals("No command started or ended by them", ShellCommand("false", now, now, 1, 0L), window.shellIntegration.command.value)
    }

    @Test
    fun captureWhileACommandRunsMarksNoPrompt() = runTest(io) {
        val window = attachedWindow()
        val capture = emulatorInput(window).decodeToString()
        resource("/shellintegration/zsh_control_mode_output.txt").lines().forEach {
            client.feed(it)
            runCurrent()
        }
        client.feedLines("%output %0 \\033Ptmux;\\033\\033]133;C\\007\\033\\134")
        assertTrue(window.shellIntegration.command.value!!.isRunning)

        captureAgain()

        val input = emulatorInput(window).decodeToString()
        assertTrue("The capture is the last input", input.endsWith(capture))
        assertFalse(input.contains(PROMPT_MARKS))

        // The command ends after the redraw, which took the mark where its output starts.
        client.feedLines("%output %0 \\033Ptmux;\\033\\033]133;D;0\\007\\033\\134")
        assertFalse(window.shellIntegration.command.value!!.isRunning)
        assertFalse("Its output is not offered", window.shellIntegration.lastOutputInTerminal.value)
    }

    private val client = TmuxControlClient { }

    /** Attaches a session with one window, as tmux answers on attach, and returns its bridge. */
    private fun attachedWindow(): TerminalBridge {
        val session = TmuxControlSession("main", client, engineScope, hostBridge::createTmuxWindowBridge) { }
        client.feedLines("\u001bP1000p%begin 1 1 0", "%end 1 1 0")
        session.start()
        scheduler.runCurrent()
        // Flow control, which the engine sets first.
        client.reply()
        client.reply("@0\t0\t1\tb25d,80x24,0,0,0\tb25d,80x24,0,0,0\tzsh")
        client.reply(PANE)
        // Per window: saved main screen (none), history and screen, pane state.
        client.noAlternateScreen()
        client.reply("screen")
        client.reply(PANE)
        return session.windows.value.single { it.id == TmuxWindowId(0) }.bridge
    }

    /** tmux paused the pane on its own: the client continues it and captures its screen again. */
    private fun captureAgain() {
        client.feedLines("%pause %0")
        client.reply()
        client.noAlternateScreen()
        client.reply("screen")
        client.reply(PANE)
    }

    private fun finishedCommands() = mockingDetails(manager).invocations.filter { it.method.name == "onCommandFinished" }

    private fun emulatorInput(bridge: TerminalBridge): ByteArray {
        val out = ByteArrayOutputStream()
        for (invocation in mockingDetails(bridge.terminalEmulator).invocations) {
            if (invocation.method.name != "writeInput") continue
            val data = invocation.arguments[0] as ByteArray
            val offset = invocation.arguments.getOrNull(1) as? Int ?: 0
            val length = invocation.arguments.getOrNull(2) as? Int ?: data.size
            out.write(data, offset, length)
        }
        return out.toByteArray()
    }

    private fun resource(name: String): ByteArray = checkNotNull(javaClass.getResourceAsStream(name)).readBytes()

    private fun ByteArray.lines(): List<ByteArray> {
        val lines = mutableListOf<ByteArray>()
        var start = 0
        for (i in indices) {
            if (this[i] == '\n'.code.toByte()) {
                lines += copyOfRange(start, i + 1)
                start = i + 1
            }
        }
        return lines
    }

    private var replyNumber = 1000L

    private fun TmuxControlClient.feedLines(vararg lines: String) {
        for (line in lines) feed("$line\r\n".encodeToByteArray())
        scheduler.runCurrent()
    }

    private fun TmuxControlClient.reply(vararg lines: String) {
        val number = replyNumber++
        for (line in listOf("%begin 1 $number 1", *lines, "%end 1 $number 1")) {
            feed("$line\r\n".encodeToByteArray())
            scheduler.runCurrent()
        }
    }

    /** What tmux answers to `capture-pane -a` for a pane on its main screen. */
    private fun TmuxControlClient.noAlternateScreen() {
        val number = replyNumber++
        for (line in listOf("%begin 1 $number 1", "no alternate screen", "%error 1 $number 1")) {
            feed("$line\r\n".encodeToByteArray())
            scheduler.runCurrent()
        }
    }

    private companion object {
        const val PROMPT_MARKS = "\u001b]133;A\u0007\u001b]133;B\u0007"
        val PANE = (listOf("%0", "@0", "1", "80", "24", "0", "0", "1") + List(12) { "0" }).joinToString("\t")
    }
}
