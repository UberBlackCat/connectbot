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

/**
 * A window layout as tmux prints it in `#{window_layout}` and `%layout-change`,
 * for example `38e9,60x20,0,0{30x20,0,0,1,29x20,31,0,2}`.
 */
sealed interface TmuxLayout {
    val width: Int
    val height: Int
    val x: Int
    val y: Int

    data class Pane(
        override val width: Int,
        override val height: Int,
        override val x: Int,
        override val y: Int,
        val pane: TmuxPaneId,
    ) : TmuxLayout

    /** [horizontal] means the children sit side by side (`{}`), otherwise stacked (`[]`). */
    data class Split(
        override val width: Int,
        override val height: Int,
        override val x: Int,
        override val y: Int,
        val horizontal: Boolean,
        val children: List<TmuxLayout>,
    ) : TmuxLayout

    /** All panes in layout order, left to right and top to bottom. */
    fun panes(): List<Pane> = when (this) {
        is Pane -> listOf(this)
        is Split -> children.flatMap { it.panes() }
    }

    companion object {
        /** Parses a layout string; returns null if it is malformed or its checksum is wrong. */
        fun parse(layout: String): TmuxLayout? {
            val comma = layout.indexOf(',')
            if (comma != 4) return null
            val checksum = layout.substring(0, 4).toIntOrNull(16) ?: return null
            val body = layout.substring(5)
            if (checksum(body) != checksum) return null
            val parser = Parser(body)
            val cell = parser.cell() ?: return null
            return cell.takeIf { parser.atEnd() }
        }

        /** The 16-bit rotate-and-add checksum from tmux's layout-custom.c. */
        fun checksum(body: String): Int {
            var sum = 0
            for (b in body.encodeToByteArray()) {
                sum = ((sum ushr 1) + ((sum and 1) shl 15)) and 0xffff
                sum = (sum + (b.toInt() and 0xff)) and 0xffff
            }
            return sum
        }
    }

    private class Parser(private val s: String) {
        private var pos = 0

        fun atEnd() = pos == s.length

        fun cell(): TmuxLayout? {
            val width = number() ?: return null
            if (!expect('x')) return null
            val height = number() ?: return null
            if (!expect(',')) return null
            val x = number() ?: return null
            if (!expect(',')) return null
            val y = number() ?: return null
            return when (s.getOrNull(pos)) {
                ',' -> {
                    pos++
                    val id = number() ?: return null
                    Pane(width, height, x, y, TmuxPaneId(id))
                }

                '{', '[' -> {
                    val horizontal = s[pos] == '{'
                    val close = if (horizontal) '}' else ']'
                    pos++
                    val children = mutableListOf<TmuxLayout>()
                    while (true) {
                        children += cell() ?: return null
                        when (s.getOrNull(pos)) {
                            ',' -> pos++

                            close -> {
                                pos++
                                break
                            }

                            else -> return null
                        }
                    }
                    Split(width, height, x, y, horizontal, children)
                }

                else -> null
            }
        }

        private fun expect(c: Char): Boolean {
            if (s.getOrNull(pos) != c) return false
            pos++
            return true
        }

        private fun number(): Int? {
            val start = pos
            while (pos < s.length && s[pos] in '0'..'9') pos++
            return if (pos > start) s.substring(start, pos).toIntOrNull() else null
        }
    }
}
