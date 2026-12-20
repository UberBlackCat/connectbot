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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellIntegrationStateTest {
    private var now = 1_000L
    private var ticks = 0L
    private val finished = mutableListOf<ShellCommand>()
    private val state = ShellIntegrationState(clock = { now }, monotonicClock = { ticks }) { finished += it }

    /** Lets [millis] pass on both clocks. */
    private fun advance(millis: Long) {
        now += millis
        ticks += millis
    }

    private fun feed(text: String) = state.scan(text.encodeToByteArray())

    private fun run(command: String?, exit: Int, seconds: Long) {
        if (command != null) feed("\u001b]633;E;$command\u0007")
        feed("\u001b]133;C\u0007")
        advance(seconds * 1000)
        feed("\u001b]133;D;$exit\u0007\u001b]133;A\u0007")
    }

    @Test
    fun commandRunsFromStartToFinishMark() {
        feed("\u001b]133;A\u0007\u001b]133;B\u0007\u001b]633;E;make\u0007\u001b]133;C\u0007")
        assertEquals(ShellCommand("make", startedAt = 1_000L), state.command.value)
        assertTrue(state.command.value!!.isRunning)

        advance(252_000L)
        feed("\u001b]133;D;0\u0007")

        val expected = ShellCommand("make", startedAt = 1_000L, finishedAt = 253_000L, exitCode = 0, durationMillis = 252_000L)
        assertEquals(expected, state.command.value)
        assertEquals(252_000L, state.command.value!!.durationMillis)
        assertEquals(listOf(expected), finished)
        assertTrue(state.failedCommands.value.isEmpty())
    }

    @Test
    fun redrawnScreenLosesTheLastOutputAndTellsWhetherTheShellWaitsAtItsPrompt() {
        assertFalse("Nothing finished yet", state.lastOutputInTerminal.value)
        run(command = "ls", exit = 0, seconds = 1)
        assertTrue(state.lastOutputInTerminal.value)
        assertFalse("A new prompt, not yet drawn to its end", state.onScreenRedrawn())
        assertFalse(state.lastOutputInTerminal.value)

        feed("\u001b]133;B\u0007")
        assertTrue("At the prompt", state.onScreenRedrawn())

        feed("\u001b]133;C\u0007")
        assertFalse("A command runs", state.onScreenRedrawn())
        feed("\u001b]133;D;0\u0007")
        assertFalse("Its start mark went with the redraw", state.lastOutputInTerminal.value)

        feed("\u001b]133;A\u0007\u001b]133;B\u0007\u001b]133;C\u0007\u001b]133;D;0\u0007")
        assertTrue("The next command's output is in the terminal again", state.lastOutputInTerminal.value)

        feed("\u001b]133;A\u0007\u001b]133;B\u0007")
        state.onNewConnection()
        assertFalse("The new connection's shell drew no prompt yet", state.onScreenRedrawn())
    }

    @Test
    fun commandWithoutCommandLineHasNoText() {
        run(command = null, exit = 0, seconds = 1)
        assertNull(finished.single().text)
    }

    @Test
    fun commandLineAfterTheStartMarkStillNamesTheCommand() {
        feed("\u001b]133;C\u0007\u001b]633;E;late\u0007\u001b]133;D;0\u0007")
        assertEquals("late", finished.single().text)
    }

    @Test
    fun commandLineOfAnAbandonedPromptDoesNotNameTheNextCommand() {
        feed("\u001b]633;E;abandoned\u0007\u001b]133;A\u0007\u001b]133;C\u0007\u001b]133;D;0\u0007")
        assertNull(finished.single().text)
    }

    @Test
    fun repeatedMarksDoNotStartOrFinishACommandTwice() {
        feed("\u001b]633;E;make\u0007\u001b]633;E;make\u0007\u001b]133;C\u0007")
        advance(5_000)
        feed("\u001b]133;C\u0007")
        advance(5_000)
        feed("\u001b]133;D;2\u0007\u001b]133;D;2\u0007\u001b]133;A\u0007\u001b]133;A\u0007")

        assertEquals(listOf(ShellCommand("make", 1_000L, 11_000L, 2, 10_000L)), finished)
        assertEquals(1, state.failedCommands.value.size)
    }

    @Test
    fun finishWithoutRunningCommandIsIgnored() {
        feed("\u001b]133;D;1\u0007")
        assertNull(state.command.value)
        assertTrue(finished.isEmpty())
        assertTrue(state.failedCommands.value.isEmpty())
    }

    @Test
    fun newPromptClosesAnUnfinishedCommandQuietly() {
        feed("\u001b]133;C\u0007")
        advance(3_000)
        feed("\u001b]133;A\u0007")
        assertEquals(ShellCommand(null, 1_000L, 4_000L, null, 3_000L), state.command.value)
        assertTrue(finished.isEmpty())
    }

    @Test
    fun failedCommandsAreNewestFirstAndBounded() {
        run("ok", exit = 0, seconds = 1)
        repeat(ShellIntegrationState.MAX_FAILED_COMMANDS + 2) { run("fail $it", exit = it + 1, seconds = 1) }

        val failed = state.failedCommands.value
        assertEquals(ShellIntegrationState.MAX_FAILED_COMMANDS, failed.size)
        assertEquals("fail ${ShellIntegrationState.MAX_FAILED_COMMANDS + 1}", failed.first().text)
        assertEquals("fail 2", failed.last().text)
        assertTrue(failed.none { it.text == "ok" })
    }

    @Test
    fun workingDirectoryFollowsTheLatestReport() {
        assertNull(state.cwd.value)
        feed("\u001b]7;file://example.com/home/test\u0007")
        feed("\u001b]7;file://example.com/tmp/a%20b\u001b\\")
        assertEquals("/tmp/a b", state.cwd.value)
    }

    @Test
    fun durationIgnoresWallClockChanges() {
        feed("\u001b]133;C\u0007")
        ticks += 30_000
        // The user's clock moved back an hour while the command ran.
        now -= 3_600_000
        feed("\u001b]133;D;0\u0007")
        assertEquals(30_000L, finished.single().durationMillis)
    }

    @Test
    fun commandOfALostConnectionEndsQuietlyAndTheNewShellsCommandsCount() {
        feed("\u001b]633;E;old\u0007\u001b]133;C\u0007")
        advance(60_000)
        state.onNewConnection()

        assertEquals(ShellCommand("old", 1_000L, 61_000L, null, 60_000L), state.command.value)
        assertTrue(finished.isEmpty())

        // The new shell's first command starts and finishes on its own.
        feed("\u001b]633;E;new\u0007\u001b]133;C\u0007")
        advance(2_000)
        feed("\u001b]133;D;1\u0007")
        assertEquals(listOf(ShellCommand("new", 61_000L, 63_000L, 1, 2_000L)), finished)
        assertEquals(listOf("new"), state.failedCommands.value.map { it.text })
    }

    @Test
    fun finishMarkOfANewShellDoesNotFinishTheLostCommand() {
        feed("\u001b]133;C\u0007")
        state.onNewConnection()
        // Some integrations send D before the first prompt.
        feed("\u001b]133;D;0\u0007")
        assertTrue(finished.isEmpty())
    }

    @Test
    fun newConnectionDropsAPartialSequence() {
        feed("\u001b]133;")
        state.onNewConnection()
        feed("C\u0007")
        assertNull(state.command.value)
    }
}
