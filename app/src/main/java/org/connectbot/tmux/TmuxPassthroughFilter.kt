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

import java.io.ByteArrayOutputStream

/**
 * Unwraps `ESC P tmux; ... ESC \` passthrough sequences in pane output.
 *
 * Programs inside tmux wrap sequences meant for the outer terminal this way and
 * double every ESC inside. A normal tmux client unwraps them; in control mode
 * tmux forwards pane output untouched, so the client has to. Other DCS
 * sequences pass through unchanged. One instance per pane, because a sequence
 * can be split across `%output` lines.
 */
class TmuxPassthroughFilter {
    private enum class State { NORMAL, ESCAPE, PREFIX, PASSTHROUGH, PASSTHROUGH_ESCAPE }

    private var state = State.NORMAL
    private var matched = 0

    fun filter(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(input.size)
        for (b in input) process(b, out)
        return out.toByteArray()
    }

    private fun process(b: Byte, out: ByteArrayOutputStream) {
        when (state) {
            State.NORMAL -> if (b == ESC) state = State.ESCAPE else out.write(b.toInt())

            State.ESCAPE -> if (b == PREFIX[0]) {
                state = State.PREFIX
                matched = 1
            } else {
                out.write(ESC.toInt())
                state = State.NORMAL
                process(b, out)
            }

            State.PREFIX -> if (b == PREFIX[matched]) {
                matched++
                if (matched == PREFIX.size) state = State.PASSTHROUGH
            } else {
                out.write(ESC.toInt())
                out.write(PREFIX, 0, matched)
                state = State.NORMAL
                process(b, out)
            }

            State.PASSTHROUGH -> if (b == ESC) state = State.PASSTHROUGH_ESCAPE else out.write(b.toInt())

            State.PASSTHROUGH_ESCAPE -> when (b) {
                ESC -> {
                    out.write(ESC.toInt())
                    state = State.PASSTHROUGH
                }

                BACKSLASH -> state = State.NORMAL

                else -> {
                    // A single ESC inside is not valid; keep it rather than lose bytes.
                    out.write(ESC.toInt())
                    out.write(b.toInt())
                    state = State.PASSTHROUGH
                }
            }
        }
    }

    private companion object {
        const val ESC: Byte = 0x1b
        const val BACKSLASH: Byte = 0x5c
        val PREFIX = "Ptmux;".encodeToByteArray()
    }
}
