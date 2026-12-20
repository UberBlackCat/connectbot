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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxCommandsTest {
    @Test
    fun quotingSurvivesSingleQuotesAndNewlines() {
        assertEquals("'it'\\''s; \$HOME ~ \"x\"'", TmuxCommands.quote("it's; \$HOME ~ \"x\""))
        assertEquals("'a b'", TmuxCommands.quote("a\nb"))
    }

    @Test
    fun windowNamesEscapeFormats() {
        assertEquals("rename-window -t @3 -- 'x ##{pane_id}'", TmuxCommands.renameWindow(TmuxWindowId(3), "x #{pane_id}"))
        assertEquals("new-window -n 'a'\\''b'", TmuxCommands.newWindow("a'b"))
        assertEquals("new-window", TmuxCommands.newWindow())
    }

    @Test
    fun renameQuotesHashesQuotesAndSpaces() {
        assertEquals("rename-window -t @1 -- 'my build ##2'", TmuxCommands.renameWindow(TmuxWindowId(1), "my build #2"))
        assertEquals("rename-window -t @1 -- 'it'\\''s'", TmuxCommands.renameWindow(TmuxWindowId(1), "it's"))
        assertEquals("rename-window -t @1 -- '  '", TmuxCommands.renameWindow(TmuxWindowId(1), "  "))
    }

    @Test
    fun renameEndsFlagsBeforeANameThatStartsWithADash() {
        // tmux parses flags regardless of quoting: without `--`, "-dev" is read as -d -e -v.
        assertEquals("rename-window -t @0 -- '-dev'", TmuxCommands.renameWindow(TmuxWindowId(0), "-dev"))
        assertEquals("rename-window -t @0 -- '-t@0'", TmuxCommands.renameWindow(TmuxWindowId(0), "-t@0"))
    }

    @Test
    fun automaticRenameNamesTheWindowAfterItsProgramAgain() {
        // Unset rather than on: the window inherits the user's setting again.
        assertEquals("set-window-option -u -t @4 automatic-rename", TmuxCommands.automaticRename(TmuxWindowId(4)))
    }

    @Test
    fun sendKeysUsesHexAndSplitsLongInput() {
        assertEquals(listOf("send-keys -H -t %2 1b 5b 41 0d"), TmuxCommands.sendKeys(TmuxPaneId(2), byteArrayOf(0x1b, 0x5b, 0x41, 0x0d)))
        assertEquals(listOf("send-keys -H -t %0 ff c3 a4"), TmuxCommands.sendKeys(TmuxPaneId(0), byteArrayOf(0xff.toByte()) + "ä".encodeToByteArray()))

        val commands = TmuxCommands.sendKeys(TmuxPaneId(10), ByteArray(2000) { 'a'.code.toByte() })
        assertTrue(commands.size > 1)
        assertTrue(commands.all { it.length <= TmuxCommands.MAX_COMMAND_LENGTH })
        assertEquals(2000, commands.sumOf { it.removePrefix("send-keys -H -t %10").trim().split(' ').size })
        assertTrue(TmuxCommands.sendKeys(TmuxPaneId(1), ByteArray(0)).isEmpty())
    }

    @Test
    fun pasteLetsTmuxBracketItAndKeepsEveryByteButNul() {
        val text = "echo a\necho \"\$HOME\" ~ #{x} 'q' \\ ;\r\tä€".encodeToByteArray() + byteArrayOf(0xff.toByte(), 0, 'z'.code.toByte())
        val commands = TmuxCommands.paste(TmuxPaneId(3), "cb-1", text)

        // tmux adds the brackets when the pane asked for them (-p) and keeps line feeds (-r).
        assertEquals("paste-buffer -p -r -b 'cb-1' -t %3", commands[commands.size - 2])
        // Deleted by a command of its own: `paste-buffer -d` keeps the buffer when the paste fails.
        assertEquals("delete-buffer -b 'cb-1'", commands.last())
        // tmux reads arguments as C strings: a NUL would cut off the rest of its part ("a\000b" sets "a").
        assertEquals(text.filter { it != 0.toByte() }, decodeSetBuffer(commands.dropLast(2), "cb-1").toList())
        assertTrue(commands.none { "\\000" in it })
    }

    @Test
    fun longPastesAreSetInPartsThatTmuxAppends() {
        val text = ByteArray(5000) { (it % 256).toByte() }
        val commands = TmuxCommands.paste(TmuxPaneId(0), "cb-1", text)

        assertTrue(commands.size > 4)
        assertTrue(commands.all { it.length <= TmuxCommands.MAX_COMMAND_LENGTH })
        assertTrue(commands.first().startsWith("set-buffer -b 'cb-1' -- \""))
        assertTrue(commands.drop(1).dropLast(2).all { it.startsWith("set-buffer -a -b 'cb-1' -- \"") })
        assertEquals(text.filter { it != 0.toByte() }, decodeSetBuffer(commands.dropLast(2), "cb-1").toList())
        assertTrue(TmuxCommands.paste(TmuxPaneId(0), "cb-1", ByteArray(0)).isEmpty())
        // Nothing is left of a paste of NULs only.
        assertTrue(TmuxCommands.paste(TmuxPaneId(0), "cb-1", ByteArray(3)).isEmpty())
    }

    /**
     * The bytes tmux puts into the buffer for these `set-buffer` commands. Only octal
     * escapes and characters without a meaning inside double quotes may occur.
     */
    private fun decodeSetBuffer(commands: List<String>, buffer: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        commands.forEachIndexed { i, command ->
            val prefix = if (i == 0) "set-buffer -b '$buffer' -- \"" else "set-buffer -a -b '$buffer' -- \""
            assertTrue(command, command.startsWith(prefix) && command.endsWith("\""))
            val body = command.substring(prefix.length, command.length - 1)
            var j = 0
            while (j < body.length) {
                val c = body[j]
                if (c == '\\') {
                    out.write(body.substring(j + 1, j + 4).toInt(8))
                    j += 4
                } else {
                    assertTrue("'$c' is special in tmux double quotes", (c.isLetterOrDigit() && c.code < 0x80) || c in " ,.-_/:=+@")
                    out.write(c.code)
                    j++
                }
            }
        }
        return out.toByteArray()
    }

    @Test
    fun sizesAndOutputControl() {
        // One command: the client is moved on from a killed session whatever detach-on-destroy says.
        assertEquals("refresh-client -f pause-after=10,no-detach-on-destroy", TmuxCommands.clientFlags(10))
        assertEquals("refresh-client -C 60x20", TmuxCommands.clientSize(60, 20))
        assertEquals("refresh-client -C @4:100x30", TmuxCommands.windowSize(TmuxWindowId(4), 100, 30))
        assertEquals("refresh-client -C @4:", TmuxCommands.clearWindowSize(TmuxWindowId(4)))
        assertEquals("refresh-client -A '%7:off'", TmuxCommands.paneOutput(TmuxPaneId(7), TmuxCommands.PaneOutput.OFF))
        assertEquals("capture-pane -p -e -q -N -t %1 -S -1000", TmuxCommands.capturePane(TmuxPaneId(1), 1000))
        // Without -q, tmux tells whether the pane is on its alternate screen.
        assertEquals("capture-pane -p -e -N -a -t %1", TmuxCommands.capturePane(TmuxPaneId(1), 0, alternate = true))
    }

    @Test
    fun attachCommandQuotesSessionForTheShell() {
        // -u: replies keep their tab separators even when the server has no UTF-8 locale.
        assertEquals("tmux -u -CC new-session -A -s 'main'", TmuxCommands.attachCommand("main"))
        assertEquals("tmux -u -CC new-session -A -s 'it'\\''s'", TmuxCommands.attachCommand("it's"))
    }

    @Test
    fun sessionNamesAreLimitedToSafeTargetCharacters() {
        for (name in listOf("main", "a", "work-2", "my_session", "A".repeat(64))) {
            assertTrue(name, TmuxCommands.isValidSessionName(name))
        }
        // `:` and `.` separate tmux targets; quotes, spaces and `$` would need shell care.
        for (name in listOf("", "a:b", "a.b", "a b", "it's", "\$HOME", "ü", "A".repeat(65), "a\nb")) {
            assertFalse(name, TmuxCommands.isValidSessionName(name))
        }
        assertTrue(TmuxCommands.isValidSessionName(TmuxCommands.DEFAULT_SESSION_NAME))
    }

    @Test
    fun sessionCommandsQuoteTheirTargetsAndNames() {
        // Quoted, `$` never reaches tmux's parser as a variable.
        assertEquals("switch-client -t '\$3'", TmuxCommands.switchSession(TmuxSessionId(3)))
        assertEquals("kill-session -t '\$3'", TmuxCommands.killSession(TmuxSessionId(3)))
        // tmux expands session names as formats; `--` ends the flags before a leading `-`.
        assertEquals("rename-session -t '\$1' -- '-my ##1 it'\\''s'", TmuxCommands.renameSession(TmuxSessionId(1), "-my #1 it's"))
        assertEquals("new-session -d -P -F '#{session_id}' -s 'build ##2'", TmuxCommands.newSession("build #2"))
        assertEquals("display-message -p '#{session_id}'", TmuxCommands.attachedSession())
        assertEquals("list-windows -t '\$2' -F '${TmuxCommands.WINDOW_FORMAT}'", TmuxCommands.listWindows(TmuxSessionId(2)))
        assertEquals("list-windows -F '${TmuxCommands.WINDOW_FORMAT}'", TmuxCommands.listWindows())
    }

    @Test
    fun newWindowStaysInTheBackgroundAndPrintsItsId() {
        assertEquals("new-window -d -P -F '#{window_id}'", TmuxCommands.newBackgroundWindow())
    }

    @Test
    fun paneStateAsksOnlyForFormatsTmux36Knows() {
        assertFalse(TmuxCommands.PANE_STATE_FORMAT.contains("bracket"))
        assertFalse(TmuxCommands.PANE_STATE_FORMAT.contains("focus"))
        assertEquals(25, TmuxCommands.PANE_STATE_FORMAT.split('\t').size)
    }
}
