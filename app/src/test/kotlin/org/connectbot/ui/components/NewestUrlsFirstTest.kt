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

package org.connectbot.ui.components

import org.connectbot.terminal.TerminalUrl
import org.connectbot.terminal.TerminalUrlSource
import org.junit.Assert.assertEquals
import org.junit.Test

class NewestUrlsFirstTest {
    private fun detected(url: String) = TerminalUrl(url, TerminalUrlSource.AutoDetected)

    private fun link(url: String) = TerminalUrl(url, TerminalUrlSource.Osc8)

    @Test
    fun theLowestUrlOnScreenComesFirst() {
        val scanned = listOf(detected("https://a.example.com/"), link("https://b.example.com/"), detected("https://c.example.com/"))

        assertEquals(
            listOf(detected("https://c.example.com/"), link("https://b.example.com/"), detected("https://a.example.com/")),
            newestUrlsFirst(scanned),
        )
    }

    @Test
    fun aRepeatedUrlIsListedOnceAtItsMostRecentPosition() {
        val scanned = listOf(
            detected("https://a.example.com/"),
            detected("https://b.example.com/"),
            link("https://a.example.com/"),
            detected("https://c.example.com/"),
            detected("https://b.example.com/"),
        )

        assertEquals(
            listOf(detected("https://b.example.com/"), detected("https://c.example.com/"), link("https://a.example.com/")),
            newestUrlsFirst(scanned),
        )
    }

    @Test
    fun urlsDifferingOnlyInTheirPathAreKeptApart() {
        val scanned = listOf(detected("https://a.example.com/x"), detected("https://a.example.com/y"))

        assertEquals(listOf(detected("https://a.example.com/y"), detected("https://a.example.com/x")), newestUrlsFirst(scanned))
    }

    @Test
    fun noUrlsGiveAnEmptyList() {
        assertEquals(emptyList<TerminalUrl>(), newestUrlsFirst(emptyList()))
    }
}
