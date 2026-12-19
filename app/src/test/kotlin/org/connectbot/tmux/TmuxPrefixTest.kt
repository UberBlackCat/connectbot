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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The tmux prefix the console emulates, and what it does with the keys typed after it. */
@OptIn(ExperimentalCoroutinesApi::class)
class TmuxPrefixTest {
    @Test
    fun prefixNamesReadAsTmuxWritesThem() {
        assertBytes(byteArrayOf(0x0a), "C-j")
        assertBytes(byteArrayOf(0x02), "C-b")
        assertBytes(byteArrayOf(0x02), "c-B")
        assertBytes(byteArrayOf(0x01), "^A")
        assertBytes(byteArrayOf(0x1b, 'a'.code.toByte()), "M-a")
        assertBytes(byteArrayOf(0x1b, 'A'.code.toByte()), "M-A")
        assertBytes(byteArrayOf(0x1b, 0x01), "M-C-a")
        assertBytes(byteArrayOf(0x1b, 0x01), "C-M-a")
        assertBytes(byteArrayOf(0x00), "C-Space")
        assertBytes(byteArrayOf(0x00), "C-@")
        assertBytes(byteArrayOf(0x1c), "C-\\")
        assertBytes(byteArrayOf(0x1d), "C-]")
        assertBytes(byteArrayOf(0x1e), "C-^")
        assertBytes(byteArrayOf(0x1f), "C-_")
        assertBytes("`".encodeToByteArray(), "`")
        assertBytes("§".encodeToByteArray(), "§")
        assertBytes(" ".encodeToByteArray(), "Space")
        assertBytes(byteArrayOf(0x0a), "  C-j\n")
        assertEquals("C-j", TmuxPrefixKey.parse(" C-j ")?.name)
    }

    @Test
    fun ctrlKeysAlsoMatchTheFormTermlibSendsForThem() {
        // libvterm sends C-j as CSI 106;5u, so that it differs from Enter's line feed.
        val prefix = TmuxPrefix().apply { use(TmuxPrefixKey.parse("C-j")) }
        assertEquals(0, prefix.onTyped("\u001b[106;5u".encodeToByteArray()).size)
        assertTrue(prefix.pending.value)
        // Twice: the pane gets the line feed C-j stands for, not the escape sequence.
        assertArrayEquals(byteArrayOf(0x0a), prefix.onTyped("\u001b[106;5u".encodeToByteArray()))

        val meta = TmuxPrefix().apply { use(TmuxPrefixKey.parse("M-C-i")) }
        meta.onTyped("\u001b[105;7u".encodeToByteArray())
        assertTrue(meta.pending.value)
        // Another modifier is another key.
        prefix.onTyped("\u001b[106;7u".encodeToByteArray())
        assertFalse(prefix.pending.value)
    }

    @Test
    fun keysATerminalCannotTypeAreNoPrefix() {
        for (name in listOf("", " ", "None", "C-[", "M-C-[", "^[", "Escape", "C-1", "C-?", "S-a", "F12", "C-", "ab", "X-a", "C-${"a".repeat(20)}")) {
            assertNull(name, TmuxPrefixKey.parse(name))
        }
    }

    @Test
    fun keysAfterThePrefixAreTheAppsCommands() = runTest {
        val prefix = TmuxPrefix().apply { use(TmuxPrefixKey.parse("C-j")) }
        val commands = mutableListOf<TmuxPrefixCommand>()
        val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { prefix.commands.toList(commands) }

        val keys = listOf("c", "n", "p", "\t", "d") + ('0'..'9').map { "$it" }
        for (key in keys) {
            assertEquals(0, prefix.onTyped(byteArrayOf(0x0a), ctrlKey = true).size)
            assertTrue(prefix.pending.value)
            assertEquals("Nothing reaches the pane for $key", 0, prefix.onTyped(key.encodeToByteArray()).size)
            assertFalse(prefix.pending.value)
        }

        assertEquals(
            listOf(
                TmuxPrefixCommand.NewWindow,
                TmuxPrefixCommand.NextWindow,
                TmuxPrefixCommand.PreviousWindow,
                TmuxPrefixCommand.LastWindow,
                TmuxPrefixCommand.Detach,
            ) + (0..9).map { TmuxPrefixCommand.SelectWindow(it) },
            commands,
        )
        collecting.cancel()
    }

    @Test
    fun prefixTwiceSendsThePrefixAndOtherKeysFollowIt() = runTest {
        val prefix = TmuxPrefix().apply { use(TmuxPrefixKey.parse("C-b")) }
        val commands = mutableListOf<TmuxPrefixCommand>()
        val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { prefix.commands.toList(commands) }

        prefix.onTyped(byteArrayOf(0x02))
        assertArrayEquals(byteArrayOf(0x02), prefix.onTyped(byteArrayOf(0x02)))
        assertFalse(prefix.pending.value)

        // A key without an app command reaches the pane after the prefix, as tmux passes on an unbound key.
        prefix.onTyped(byteArrayOf(0x02))
        assertArrayEquals(byteArrayOf(0x02, 'x'.code.toByte()), prefix.onTyped("x".encodeToByteArray()))
        prefix.onTyped(byteArrayOf(0x02))
        assertArrayEquals(byteArrayOf(0x02, 0x1b, '['.code.toByte(), 'A'.code.toByte()), prefix.onTyped("\u001b[A".encodeToByteArray()))
        prefix.onTyped(byteArrayOf(0x02))
        assertArrayEquals(byteArrayOf(0x02, 'C'.code.toByte()), prefix.onTyped("C".encodeToByteArray()))

        // Escape cancels: nothing reaches the pane.
        prefix.onTyped(byteArrayOf(0x02))
        assertEquals(0, prefix.onTyped(byteArrayOf(0x1b)).size)
        assertFalse(prefix.pending.value)
        assertTrue(commands.isEmpty())
        collecting.cancel()
    }

    @Test
    fun onlyAKeyOfItsOwnIsThePrefix() {
        val prefix = TmuxPrefix().apply { use(TmuxPrefixKey.parse("C-j")) }

        // Several bytes at once, such as text the keyboard committed, are never the prefix.
        assertArrayEquals("\n\nc".encodeToByteArray(), prefix.onTyped("\n\nc".encodeToByteArray()))
        assertFalse(prefix.pending.value)
        assertArrayEquals("c".encodeToByteArray(), prefix.onTyped("c".encodeToByteArray()))
        // Enter sends CR, not the C-j line feed.
        assertArrayEquals(byteArrayOf(0x0d), prefix.onTyped(byteArrayOf(0x0d)))
        assertFalse(prefix.pending.value)
    }

    @Test
    fun enterIsNeverAPrefixThatSharesItsBytes() {
        val enters = listOf(byteArrayOf(0x0a), byteArrayOf(0x0d), byteArrayOf(0x0d, 0x0a))
        for (name in listOf("C-j", "C-m", "^J", "M-C-j")) {
            val prefix = TmuxPrefix().apply { use(TmuxPrefixKey.parse(name)) }
            val meta = if (name.startsWith("M-")) byteArrayOf(0x1b) else ByteArray(0)
            // Enter, or a newline the keyboard committed: the pane gets it, the prefix stays idle.
            for (enter in enters) {
                assertArrayEquals(name, meta + enter, prefix.onTyped(meta + enter))
                assertFalse(name, prefix.pending.value)
            }
            // While the prefix waits, Enter is a key without a command: it follows the prefix.
            prefix.onTyped(prefix.prefixKey!!.bytes, ctrlKey = true)
            assertTrue(name, prefix.pending.value)
            assertArrayEquals(name, prefix.prefixKey!!.bytes + meta + byteArrayOf(0x0d), prefix.onTyped(meta + byteArrayOf(0x0d)))
            assertFalse(name, prefix.pending.value)
            prefix.onTyped(prefix.prefixKey!!.bytes, ctrlKey = true)
            assertArrayEquals(name, prefix.prefixKey!!.bytes + meta + byteArrayOf(0x0a), prefix.onTyped(meta + byteArrayOf(0x0a)))
            assertFalse(name, prefix.pending.value)
        }
        // Tab is not C-i either; a control byte of its own, such as C-b, needs no Ctrl key.
        val tab = TmuxPrefix().apply { use(TmuxPrefixKey.parse("C-i")) }
        assertArrayEquals(byteArrayOf(0x09), tab.onTyped(byteArrayOf(0x09)))
        assertFalse(tab.pending.value)
        val ctrlB = TmuxPrefix().apply { use(TmuxPrefixKey.parse("C-b")) }
        ctrlB.onTyped(byteArrayOf(0x02))
        assertTrue(ctrlB.pending.value)
    }

    @Test
    fun withoutAPrefixEveryKeyPasses() {
        val prefix = TmuxPrefix()
        assertArrayEquals(byteArrayOf(0x02), prefix.onTyped(byteArrayOf(0x02)))
        assertFalse(prefix.pending.value)

        prefix.use(TmuxPrefixKey.parse("C-b"))
        prefix.onTyped(byteArrayOf(0x02))
        assertTrue(prefix.pending.value)
        prefix.use(null)
        assertFalse(prefix.pending.value)
        assertArrayEquals("c".encodeToByteArray(), prefix.onTyped("c".encodeToByteArray()))
    }

    private fun assertBytes(expected: ByteArray, name: String) {
        val key = TmuxPrefixKey.parse(name)
        assertTrue("$name is a prefix", key != null)
        assertArrayEquals(name, expected, key!!.bytes)
    }
}
