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

import org.connectbot.shellintegration.ShellIntegrationEvent.CommandFinished
import org.connectbot.shellintegration.ShellIntegrationEvent.CommandLine
import org.connectbot.shellintegration.ShellIntegrationEvent.CommandStarted
import org.connectbot.shellintegration.ShellIntegrationEvent.PromptEnded
import org.connectbot.shellintegration.ShellIntegrationEvent.PromptStarted
import org.connectbot.shellintegration.ShellIntegrationEvent.WorkingDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellIntegrationScannerTest {
    private fun events(vararg chunks: ByteArray): List<ShellIntegrationEvent> {
        val events = mutableListOf<ShellIntegrationEvent>()
        val scanner = ShellIntegrationScanner { events += it }
        chunks.forEach { scanner.scan(it) }
        return events
    }

    private fun events(text: String) = events(text.encodeToByteArray())

    @Test
    fun finalTermMarksEndedByBel() {
        assertEquals(
            listOf(PromptStarted, PromptEnded, CommandStarted, CommandFinished(2)),
            events("\u001b]133;A\u0007\u001b]133;B\u0007\u001b]133;C\u0007\u001b]133;D;2\u0007"),
        )
    }

    @Test
    fun finalTermMarksEndedByStringTerminator() {
        assertEquals(
            listOf(PromptStarted, PromptEnded, CommandStarted, CommandFinished(0)),
            events("\u001b]133;A\u001b\\\u001b]133;B\u001b\\\u001b]133;C\u001b\\\u001b]133;D;0\u001b\\"),
        )
    }

    @Test
    fun parametersAfterTheMarkAreTolerated() {
        assertEquals(
            listOf(PromptStarted, PromptEnded, CommandStarted, CommandFinished(130)),
            events("\u001b]133;A;click_events=1\u0007\u001b]133;B;k=i\u0007\u001b]133;C;cmdline=ls\u0007\u001b]133;D;130;aid=7\u0007"),
        )
    }

    @Test
    fun finishWithoutOrWithInvalidExitStatusHasNone() {
        assertEquals(
            listOf(CommandFinished(null), CommandFinished(null)),
            events("\u001b]133;D\u0007\u001b]133;D;abc\u0007"),
        )
    }

    @Test
    fun workingDirectoryIsPercentDecodedAsUtf8() {
        assertEquals(
            listOf(WorkingDirectory("/home/test/my dir/Ä+b;c")),
            events("\u001b]7;file://example.com/home/test/my%20dir/%C3%84+b%3Bc\u001b\\"),
        )
    }

    @Test
    fun workingDirectoryWithoutHost() {
        assertEquals(listOf(WorkingDirectory("/tmp")), events("\u001b]7;file:///tmp\u0007"))
    }

    @Test
    fun malformedWorkingDirectoriesAreIgnored() {
        assertEquals(
            emptyList<ShellIntegrationEvent>(),
            events("\u001b]7;/tmp\u0007\u001b]7;file://example.com\u0007\u001b]7;file:///bad%2\u0007\u001b]7;file:///bad%zz\u0007"),
        )
    }

    @Test
    fun commandLineEscapesAreUndone() {
        assertEquals(
            listOf(CommandLine("echo a;b \\ c\nd ä")),
            events("\u001b]633;E;echo a\\x3bb \\\\ c\\x0Ad ä\u0007"),
        )
    }

    @Test
    fun commandLineNonceIsNotPartOfTheCommand() {
        assertEquals(listOf(CommandLine("make -j8")), events("\u001b]633;E;make -j8;0123abcd\u001b\\"))
    }

    @Test
    fun malformedCommandLineEscapesAreIgnored() {
        assertEquals(emptyList<ShellIntegrationEvent>(), events("\u001b]633;E;bad \\q\u0007\u001b]633;E;bad \\x4\u0007"))
    }

    @Test
    fun otherSequencesAreIgnored() {
        assertEquals(
            listOf(CommandStarted),
            events("\u001b]0;title\u0007\u001b]633;A\u0007\u001b]1337;CurrentDir=/x\u0007\u001b[1;31mred\u001b]133;C\u0007\u001bPdata\u001b\\"),
        )
    }

    @Test
    fun everySplitPointGivesTheSameEvents() {
        val stream = (
            "out\u001b]133;D;1\u0007\u001b]133;A;click_events=1\u001b\\" +
                "\u001b]7;file://example.com/home/test/%C3%A4\u0007prompt\u001b]133;B\u0007" +
                "\u001b]633;E;ls \\x3b true\u001b\\\u001b]133;C\u0007ä"
            ).encodeToByteArray()
        val expected = listOf(PromptStarted, WorkingDirectory("/home/test/ä"), PromptEnded, CommandLine("ls ; true"), CommandStarted)
            .let { listOf(CommandFinished(1)) + it }
        for (split in 0..stream.size) {
            assertEquals("split at $split", expected, events(stream.copyOfRange(0, split), stream.copyOfRange(split, stream.size)))
        }
        // One byte per call as well.
        assertEquals(expected, events(*stream.map { byteArrayOf(it) }.toTypedArray()))
    }

    @Test
    fun overlongSequenceIsDroppedAndTheNextOneIsFound() {
        val tooLong = "\u001b]633;E;" + "x".repeat(ShellIntegrationScanner.MAX_SEQUENCE_LENGTH) + "\u0007"
        val longest = "\u001b]633;E;" + "y".repeat(ShellIntegrationScanner.MAX_SEQUENCE_LENGTH - "633;E;".length) + "\u0007"
        val events = events(tooLong + "\u001b]133;C\u0007" + longest)
        assertEquals(2, events.size)
        assertEquals(CommandStarted, events[0])
        assertEquals("y".repeat(ShellIntegrationScanner.MAX_SEQUENCE_LENGTH - "633;E;".length), (events[1] as CommandLine).text)
    }

    @Test
    fun cancelledOrInterruptedSequencesAreDropped() {
        // CAN aborts the string; ESC ] inside a string ends it too, but as libvterm reads it,
        // that escape starts no new string: "133;C" is then plain text.
        assertEquals(
            emptyList<ShellIntegrationEvent>(),
            events("\u001b]133;A\u0018\u001b]133;B\u001b]133;C\u0007"),
        )
        assertEquals(listOf(CommandStarted), events("\u001b]133;A\u0018\u001b]133;C\u0007"))
        assertEquals(emptyList<ShellIntegrationEvent>(), events("\u001b]7;file:///x\u001b\u001b]133;C\u0007"))
    }

    @Test
    fun marksInsideATmuxPassthroughAreNotCountedOutsideTmux() {
        // The bytes of TerminalCommandPairingTest: the same command once plainly, once with
        // every mark wrapped as the snippet sends it inside tmux. A terminal that is not tmux
        // takes the wrapper for a DCS and acts on none of the wrapped marks.
        fun wrapped(mark: String) = "\u001bPtmux;\u001b\u001b]$mark\u0007\u001b\\"
        val plain = "\u001b]133;A\u0007$ \u001b]133;B\u0007false\r\n\u001b]633;E;false\u0007\u001b]133;C\u0007plain\r\n\u001b]133;D;1\u0007"
        val wrappedCommand = wrapped("133;A") + "$ " + wrapped("133;B") + "false\r\n" + wrapped("633;E;false") + wrapped("133;C") +
            "wrapped\r\n" + wrapped("133;D;2")
        val expected = listOf(PromptStarted, PromptEnded, CommandLine("false"), CommandStarted, CommandFinished(1))

        val stream = (plain + wrappedCommand).encodeToByteArray()
        assertEquals(expected, events(stream))
        // Packet boundaries inside the wrapper change nothing.
        for (split in 0..stream.size) {
            assertEquals("split at $split", expected, events(stream.copyOfRange(0, split), stream.copyOfRange(split, stream.size)))
        }
        // A mark right after a wrapper counts again.
        assertEquals(listOf(PromptEnded), events(wrapped("133;A") + "\u001b]133;B\u0007"))
    }

    @Test
    fun stringsTheTerminalSkipsHideTheirMarks() {
        // DCS with parameters, APC, PM and SOS; BEL ends them like ST.
        assertEquals(emptyList<ShellIntegrationEvent>(), events("\u001bP1000p\u001b]133;A\u0007"))
        assertEquals(listOf(CommandFinished(0)), events("\u001b_x\u001b]133;C\u0007\u001b]133;D;0\u0007"))
        assertEquals(listOf(CommandStarted), events("\u001bX\u0007\u001b]133;C\u0007"))
        assertEquals(listOf(CommandStarted), events("\u001b^pm\u001b\\\u001b]133;C\u0007"))
        // Controls between ESC and ] and inside an OSC are executed and skipped, as libvterm does.
        assertEquals(listOf(CommandStarted, CommandStarted), events("\u001b\r]133;C\u0007\u001b]133;\rC\u0007"))
        // An escape with an intermediate byte, then a new ESC ], is a mark.
        assertEquals(listOf(CommandStarted), events("\u001b(\u001b]133;C\u0007"))
    }

    @Test
    fun resetForgetsAPartialSequence() {
        val events = mutableListOf<ShellIntegrationEvent>()
        val scanner = ShellIntegrationScanner { events += it }
        scanner.scan("\u001b]133;".encodeToByteArray())
        scanner.reset()
        scanner.scan("C\u0007".encodeToByteArray())
        assertTrue(events.isEmpty())
    }

    @Test
    fun inputBytesAreNotChanged() {
        val input = "a\u001b]133;D;0\u0007\u001b]7;file:///tmp\u001b\\b\u001b]633;E;x\\x3by\u0007".encodeToByteArray()
        val copy = input.copyOf()
        ShellIntegrationScanner {}.scan(input, 1, input.size - 2)
        assertArrayEquals(copy, input)
    }

    @Test
    fun offsetAndLengthLimitTheScan() {
        val input = "\u001b]133;C\u0007\u001b]133;D;3\u0007".encodeToByteArray()
        val events = mutableListOf<ShellIntegrationEvent>()
        ShellIntegrationScanner { events += it }.scan(input, 8, input.size - 8)
        assertEquals(listOf(CommandFinished(3)), events)
    }

    @Test
    fun recordedZshSessionReportsItsCommands() {
        val transcript = checkNotNull(javaClass.getResourceAsStream("/shellintegration/zsh_session.txt")).readBytes()
        val events = events(transcript)
        val commands = events.filterIsInstance<CommandLine>().map { it.text }
        val exits = events.filterIsInstance<CommandFinished>().map { it.exitCode }
        val directories = events.filterIsInstance<WorkingDirectory>().map { it.path }
        assertEquals(TRANSCRIPT_COMMANDS, commands)
        assertEquals(TRANSCRIPT_EXITS, exits)
        assertEquals(TRANSCRIPT_DIRECTORIES, directories)
        // Each command line comes before its start; every command but the final `exit` finishes.
        val marks = events.filter { it is CommandLine || it == CommandStarted || it is CommandFinished }.map(::mark)
        assertEquals(List(TRANSCRIPT_EXITS.size) { listOf("E", "C", "D") }.flatten() + listOf("E", "C"), marks)
        // No finish mark before the first prompt.
        assertEquals(PromptStarted, events.first())
    }

    private fun mark(event: ShellIntegrationEvent) = when (event) {
        is CommandLine -> "E"
        CommandStarted -> "C"
        is CommandFinished -> "D"
        else -> "?"
    }

    private companion object {
        // What the recorded session typed (an empty line after `sleep` runs nothing).
        val TRANSCRIPT_COMMANDS = listOf(
            "echo hello",
            "cd /tmp/shell\\ test",
            "false",
            "echo 'a;b' | cat",
            "sleep 1; (exit 3)",
            "cd",
            "exit",
        )
        val TRANSCRIPT_EXITS = listOf(0, 0, 1, 0, 3, 0)
        val TRANSCRIPT_DIRECTORIES = listOf("/home/test", "/home/test") + List(5) { "/tmp/shell test" } + "/home/test"
    }
}
