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

/**
 * Tells the reports a terminal sends on its own from the keys a user types. termlib hands
 * both to the same keyboard callback: answers to queries of the remote program (device
 * attributes, status and cursor position reports, mode reports, DCS, OSC and APC replies,
 * window size reports) and focus reports.
 */
internal object TerminalReplies {
    private const val ESC = 0x1b
    private const val BEL = 0x07

    /**
     * Whether [bytes] are one or more complete terminal reports and nothing else. A report
     * that is byte for byte a key libvterm sends does not count: `CSI 1 ; m R` is the cursor
     * position report for row 1 and also F3 with modifiers.
     */
    fun isReply(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        var i = 0
        while (i < bytes.size) {
            i = reportEnd(bytes, i) ?: return false
        }
        return true
    }

    /** The index after the report that starts at [start], or null when none does. */
    private fun reportEnd(bytes: ByteArray, start: Int): Int? {
        if (byte(bytes, start) != ESC) return null
        return when (byte(bytes, start + 1)) {
            '['.code -> csiReportEnd(bytes, start + 2)

            // DCS, OSC and APC: no key sends a string with its terminator.
            'P'.code, ']'.code, '_'.code -> stringEnd(bytes, start + 2, bellEnds = byte(bytes, start + 1) == ']'.code)

            else -> null
        }
    }

    private fun csiReportEnd(bytes: ByteArray, start: Int): Int? {
        var i = start
        while (byte(bytes, i) in 0x30..0x3f) i++
        val parameters = String(bytes, start, i - start, Charsets.US_ASCII)
        val intermediatesStart = i
        while (byte(bytes, i) in 0x20..0x2f) i++
        val intermediates = String(bytes, intermediatesStart, i - intermediatesStart, Charsets.US_ASCII)
        val final = byte(bytes, i)
        if (final !in 0x40..0x7e) return null
        val report = when {
            // Keys never carry a private marker: DA1 `?1;2c`, DA2 `>0;100;0c`, DECXCPR, DECRQM.
            parameters.startsWith('?') || parameters.startsWith('>') || parameters.startsWith('=') -> true

            intermediates.isNotEmpty() -> intermediates == "$" && final == 'y'.code

            // Device status `0n`, window reports `8;24;80t`.
            final == 'c'.code || final == 'n'.code || final == 't'.code -> true

            // Focus in and out.
            final == 'I'.code || final == 'O'.code -> parameters.isEmpty()

            final == 'R'.code -> CURSOR_POSITION.matches(parameters) && !MODIFIED_F3.matches(parameters)

            else -> false
        }
        return if (report) i + 1 else null
    }

    private fun stringEnd(bytes: ByteArray, start: Int, bellEnds: Boolean): Int? {
        var i = start
        while (i < bytes.size) {
            val b = byte(bytes, i)
            if (bellEnds && b == BEL) return i + 1
            if (b == ESC) return if (byte(bytes, i + 1) == '\\'.code) i + 2 else null
            i++
        }
        return null
    }

    private fun byte(bytes: ByteArray, index: Int): Int = if (index < bytes.size) bytes[index].toInt() and 0xff else -1

    private val CURSOR_POSITION = Regex("[0-9]+;[0-9]+")

    /** F3 with Shift, Alt or Ctrl, which libvterm sends as `CSI 1 ; modifiers+1 R`. */
    private val MODIFIED_F3 = Regex("1;[2-8]")
}
