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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalRepliesTest {
    private fun reply(text: String) = TerminalReplies.isReply(text.encodeToByteArray())

    @Test
    fun answersLibvtermAndTermlibSendAreReplies() {
        listOf(
            // Device attributes, primary and secondary.
            "\u001b[?1;2c",
            "\u001b[>0;100;0c",
            // Device status and cursor position, also with DECXCPR's marker.
            "\u001b[0n",
            "\u001b[?0n",
            "\u001b[12;40R",
            "\u001b[?1;5R",
            // Mode reports, private and ANSI.
            "\u001b[?2004;1\$y",
            "\u001b[4;2\$y",
            // XTVERSION and DECRQSS.
            "\u001bP>|libvterm(0.3)\u001b\\",
            "\u001bP1\$r0m\u001b\\",
            // termlib's window and cell size reports and an inline image reply.
            "\u001b[8;24;80t",
            "\u001b[6;16;8t",
            "\u001b_Gi=1;OK\u001b\\",
            // OSC, ended by BEL or ST.
            "\u001b]11;rgb:0000/0000/0000\u0007",
            "\u001b]11;rgb:0000/0000/0000\u001b\\",
            // Focus reports.
            "\u001b[I",
            "\u001b[O",
            // Several at once.
            "\u001b[?1;2c\u001b[24;80R",
        ).forEach { assertTrue(it, reply(it)) }
    }

    @Test
    fun keysAUserTypesAreNoReplies() {
        listOf(
            "c",
            "\n",
            "\r",
            "\u001b",
            "\u001b[A",
            "\u001bOA",
            "\u001b[1;5A",
            "\u001b[15~",
            "\u001b[15;5~",
            "\u001b[106;5u",
            "\u001b[Z",
            // F3 with Shift and Ctrl is a cursor position report for row 1, byte for byte; it stays a key.
            "\u001b[1;2R",
            "\u001b[1;5R",
            "\u001bOR",
            // Alt with P, ] and _: the start of a DCS, OSC and APC, but without their end.
            "\u001bP",
            "\u001b]",
            "\u001b_",
            // An SGR mouse report.
            "\u001b[<0;10;5M",
            // A reply with a key after it.
            "\u001b[?1;2cx",
            "x\u001b[?1;2c",
            "",
        ).forEach { assertFalse(it, reply(it)) }
    }
}
