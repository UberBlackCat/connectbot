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

import java.io.ByteArrayOutputStream

/** A shell integration mark found in terminal output. */
sealed interface ShellIntegrationEvent {
    /** `OSC 133 ; A`: the shell starts drawing its prompt. */
    data object PromptStarted : ShellIntegrationEvent

    /** `OSC 133 ; B`: the prompt ends and the user types the command. */
    data object PromptEnded : ShellIntegrationEvent

    /** `OSC 133 ; C`: the command starts running. */
    data object CommandStarted : ShellIntegrationEvent

    /** `OSC 133 ; D [; exit]`: the command finished; [exitCode] is null when the shell did not report one. */
    data class CommandFinished(val exitCode: Int?) : ShellIntegrationEvent

    /** `OSC 633 ; E ; command`: the command line the shell is about to run. */
    data class CommandLine(val text: String) : ShellIntegrationEvent

    /** `OSC 7 ; file://host/path`: the shell's current directory. */
    data class WorkingDirectory(val path: String) : ShellIntegrationEvent
}

/**
 * Finds shell integration marks in terminal output without changing it.
 *
 * Recognises the FinalTerm marks `OSC 133 ; A|B|C|D`, the current directory
 * `OSC 7 ; file://host/path` and the VS Code command line `OSC 633 ; E`. Every
 * other byte, including every other escape sequence, is ignored. Sequences end
 * with BEL or ST (`ESC \`) and may be split across calls; one instance per
 * output stream. Sequences longer than [MAX_SEQUENCE_LENGTH] bytes are dropped.
 *
 * Input is the UTF-8 the terminal emulator receives, so C1 controls only occur
 * as two-byte characters and are not treated as sequence introducers.
 */
class ShellIntegrationScanner(private val onEvent: (ShellIntegrationEvent) -> Unit) {
    private enum class State { GROUND, ESCAPE, OSC, OSC_ESCAPE }

    private var state = State.GROUND
    private val payload = ByteArrayOutputStream()
    private var overflow = false

    /** Scans [length] bytes of [bytes] from [offset]; [bytes] are only read. */
    fun scan(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        var i = offset
        val end = offset + length
        while (i < end) {
            val b = bytes[i]
            when (state) {
                State.GROUND -> if (b == ESC) state = State.ESCAPE

                State.ESCAPE -> state = when (b) {
                    OSC_START -> {
                        payload.reset()
                        overflow = false
                        State.OSC
                    }

                    ESC -> State.ESCAPE

                    else -> State.GROUND
                }

                State.OSC -> when (b) {
                    BEL -> finishSequence()

                    ESC -> state = State.OSC_ESCAPE

                    // CAN and SUB cancel a control string.
                    CAN, SUB -> state = State.GROUND

                    else -> append(b)
                }

                State.OSC_ESCAPE -> if (b == BACKSLASH) {
                    finishSequence()
                } else {
                    // Any other escape sequence ends the unterminated string and starts anew.
                    state = State.ESCAPE
                    continue
                }
            }
            i++
        }
    }

    /** Forgets a partly received sequence, for example when the connection changes. */
    fun reset() {
        state = State.GROUND
        payload.reset()
        overflow = false
    }

    private fun append(b: Byte) {
        if (overflow) return
        if (payload.size() >= MAX_SEQUENCE_LENGTH) {
            overflow = true
            payload.reset()
        } else {
            payload.write(b.toInt())
        }
    }

    private fun finishSequence() {
        state = State.GROUND
        if (overflow) {
            overflow = false
            return
        }
        val data = payload.toByteArray()
        payload.reset()
        parse(data)?.let(onEvent)
    }

    internal companion object {
        /** Longest sequence payload, in bytes, that is still parsed. */
        const val MAX_SEQUENCE_LENGTH = 4096

        private const val ESC: Byte = 0x1b
        private const val BEL: Byte = 0x07
        private const val CAN: Byte = 0x18
        private const val SUB: Byte = 0x1a
        private const val OSC_START = ']'.code.toByte()
        private const val BACKSLASH = '\\'.code.toByte()

        private const val FILE_URL = "file://"

        fun parse(data: ByteArray): ShellIntegrationEvent? {
            val separator = data.indexOfByte(';'.code.toByte())
            if (separator < 0) return null
            return when (String(data, 0, separator, Charsets.US_ASCII)) {
                "133" -> parseFinalTerm(String(data, separator + 1, data.size - separator - 1, Charsets.UTF_8))
                "7" -> parseWorkingDirectory(String(data, separator + 1, data.size - separator - 1, Charsets.UTF_8))
                "633" -> parseVsCode(data.copyOfRange(separator + 1, data.size))
                else -> null
            }
        }

        private fun parseFinalTerm(body: String): ShellIntegrationEvent? {
            val fields = body.split(';')
            return when (fields[0]) {
                "A" -> ShellIntegrationEvent.PromptStarted
                "B" -> ShellIntegrationEvent.PromptEnded
                "C" -> ShellIntegrationEvent.CommandStarted
                "D" -> ShellIntegrationEvent.CommandFinished(fields.getOrNull(1)?.toIntOrNull())
                else -> null
            }
        }

        private fun parseWorkingDirectory(body: String): ShellIntegrationEvent? {
            if (!body.startsWith(FILE_URL, ignoreCase = true)) return null
            val pathStart = body.indexOf('/', FILE_URL.length)
            if (pathStart < 0) return null
            val path = percentDecode(body.substring(pathStart)) ?: return null
            return ShellIntegrationEvent.WorkingDirectory(path)
        }

        private fun parseVsCode(body: ByteArray): ShellIntegrationEvent? {
            if (body.size < 2 || body[0] != 'E'.code.toByte() || body[1] != ';'.code.toByte()) return null
            // Semicolons inside the command are escaped, so the next one starts the optional nonce.
            val end = body.indexOfByte(';'.code.toByte(), 2).let { if (it < 0) body.size else it }
            val text = unescapeVsCode(body, 2, end) ?: return null
            return ShellIntegrationEvent.CommandLine(text)
        }

        /** Undoes the `\\` and `\xAB` escapes of `OSC 633`; null for a malformed escape. */
        private fun unescapeVsCode(body: ByteArray, start: Int, end: Int): String? {
            val out = ByteArrayOutputStream(end - start)
            var i = start
            while (i < end) {
                val b = body[i]
                if (b != BACKSLASH) {
                    out.write(b.toInt())
                    i++
                    continue
                }
                when {
                    i + 1 < end && body[i + 1] == BACKSLASH -> {
                        out.write(b.toInt())
                        i += 2
                    }

                    i + 3 < end && (body[i + 1] == 'x'.code.toByte() || body[i + 1] == 'X'.code.toByte()) -> {
                        val value = hexValue(body[i + 2], body[i + 3]) ?: return null
                        out.write(value)
                        i += 4
                    }

                    else -> return null
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }

        /** Decodes `%XX` escapes as UTF-8 bytes; `+` stays a plus sign as in any URL path. */
        private fun percentDecode(path: String): String? {
            val bytes = path.toByteArray(Charsets.UTF_8)
            val out = ByteArrayOutputStream(bytes.size)
            var i = 0
            while (i < bytes.size) {
                val b = bytes[i]
                if (b == '%'.code.toByte()) {
                    if (i + 2 >= bytes.size) return null
                    out.write(hexValue(bytes[i + 1], bytes[i + 2]) ?: return null)
                    i += 3
                } else {
                    out.write(b.toInt())
                    i++
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }

        private fun hexValue(high: Byte, low: Byte): Int? {
            val h = Character.digit(high.toInt(), 16)
            val l = Character.digit(low.toInt(), 16)
            return if (h < 0 || l < 0) null else h * 16 + l
        }

        private fun ByteArray.indexOfByte(value: Byte, from: Int = 0): Int {
            for (i in from until size) if (this[i] == value) return i
            return -1
        }
    }
}
