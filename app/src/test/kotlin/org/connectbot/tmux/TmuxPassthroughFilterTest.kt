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
import org.junit.Test

class TmuxPassthroughFilterTest {
    private fun filter(vararg chunks: String): String {
        val f = TmuxPassthroughFilter()
        return chunks.joinToString("") { f.filter(it.encodeToByteArray()).decodeToString() }
    }

    @Test
    fun unwrapsAndUndoublesEscapes() {
        assertEquals(
            "a\u001b]4;4;rgb:50/80/ff\u001b\\b",
            filter("a\u001bPtmux;\u001b\u001b]4;4;rgb:50/80/ff\u001b\u001b\\\u001b\\b"),
        )
    }

    @Test
    fun unwrapsAcrossChunks() {
        val whole = "x\u001bPtmux;\u001b\u001b]9;wrapped\u0007\u001b\\y"
        assertEquals("x\u001b]9;wrapped\u0007y", filter(*whole.map { it.toString() }.toTypedArray()))
    }

    @Test
    fun leavesOtherSequencesAlone() {
        val text = "\u001b[1mbold\u001b[0m \u001bPq#0;2;0;0;0\u001b\\ \u001bPtmu x \u001b\u001b[A"
        assertEquals(text, filter(text))
    }

    @Test
    fun trailingEscapeWaitsForTheNextChunk() {
        val f = TmuxPassthroughFilter()
        assertEquals("a", f.filter("a\u001b".encodeToByteArray()).decodeToString())
        assertEquals("\u001b[1m", f.filter("[1m".encodeToByteArray()).decodeToString())
    }
}
