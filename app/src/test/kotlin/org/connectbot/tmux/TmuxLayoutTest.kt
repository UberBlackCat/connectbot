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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxLayoutTest {
    @Test
    fun singlePane() {
        assertEquals(TmuxLayout.Pane(60, 20, 0, 0, TmuxPaneId(0)), TmuxLayout.parse("a1dd,60x20,0,0,0"))
    }

    @Test
    fun sideBySidePanes() {
        val layout = TmuxLayout.parse("38e9,60x20,0,0{30x20,0,0,1,29x20,31,0,2}") as TmuxLayout.Split
        assertTrue(layout.horizontal)
        assertEquals(
            listOf(TmuxLayout.Pane(30, 20, 0, 0, TmuxPaneId(1)), TmuxLayout.Pane(29, 20, 31, 0, TmuxPaneId(2))),
            layout.children,
        )
    }

    @Test
    fun nestedSplits() {
        val body = "80x24,0,0[80x12,0,0,4,80x11,0,13{40x11,0,13,5,39x11,41,13,6}]"
        val layout = TmuxLayout.parse("%04x,%s".format(TmuxLayout.checksum(body), body)) as TmuxLayout.Split
        assertEquals(false, layout.horizontal)
        assertEquals(listOf(4, 5, 6), layout.panes().map { it.pane.value })
        assertTrue((layout.children[1] as TmuxLayout.Split).horizontal)
    }

    @Test
    fun checksumMatchesTmux() {
        assertEquals(0xa1dd, TmuxLayout.checksum("60x20,0,0,0"))
        assertEquals(0xb25d, TmuxLayout.checksum("80x24,0,0,0"))
    }

    @Test
    fun rejectsWrongChecksumAndMalformedInput() {
        assertNull(TmuxLayout.parse("0000,60x20,0,0,0"))
        assertNull(TmuxLayout.parse("60x20,0,0,0"))
        for (body in listOf("60x20,0,0", "60x20,0,0{30x20,0,0,1", "60x20,0,0,0x", "60x20,0,0{}")) {
            assertNull(body, TmuxLayout.parse("%04x,%s".format(TmuxLayout.checksum(body), body)))
        }
    }
}
