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

/** Output of one command, framed by `%begin` and `%end` or `%error`. */
class TmuxCommandResult(
    val time: Long,
    val number: Long,
    val flags: Int,
    val success: Boolean,
    val lines: List<ByteArray>,
) {
    /** Whether this client sent the command; the command that attached the client has flags 0. */
    val fromClient: Boolean get() = flags and 1 != 0

    val textLines: List<String> get() = lines.map { it.decodeToString() }

    val text: String get() = textLines.joinToString("\n")
}

/**
 * Incremental parser for the output of `tmux -CC`.
 *
 * Bytes before the `ESC P 1000 p` that announces control mode (login messages,
 * shell noise) are ignored. After `%exit`, the parser waits for the closing
 * `ESC \` and then reports [Listener.onLeaveControlMode]; later bytes are ignored.
 *
 * The parser works on bytes, never on decoded strings, because pane output may
 * be invalid UTF-8.
 *
 * Everything between `%begin` and its matching `%end` or `%error` (same time,
 * command number and flags) is command output that tmux relays verbatim, such as
 * the rows of `capture-pane`, even when a line looks like a notification: released
 * tmux, including 3.6, holds notifications back until the running command has
 * finished, so they come after `%end`.
 *
 * @param notificationsInsideBlocks off by default. Development builds of tmux 3.8
 * between commit d29aa12 ("Replace the notification system with events") and the fix
 * for issue 5458 sent notifications inside blocks; with this set, a line inside a block
 * that parses as a well-formed notification other than `%exit` is treated as one. Pane
 * content that looks like a notification (for example `%window-close @1` in a captured
 * history) is then misread, so only turn it on for such a build.
 */
class TmuxControlParser(
    private val listener: Listener,
    var notificationsInsideBlocks: Boolean = false,
    private val maxLineBytes: Int = DEFAULT_MAX_LINE_BYTES,
) {
    interface Listener {
        fun onEnterControlMode() = Unit

        fun onCommandResult(result: TmuxCommandResult)

        fun onNotification(notification: TmuxNotification)

        fun onLeaveControlMode() = Unit
    }

    private enum class State { PREAMBLE, LINES, AFTER_EXIT, DONE }

    private var state = State.PREAMBLE
    private var preambleMatched = 0
    private val line = ByteArrayOutputStream()
    private var lineTooLong = false
    private var afterExitEscape = false

    private var blockTime = 0L
    private var blockNumber = 0L
    private var blockFlags = 0
    private var blockLines: MutableList<ByteArray>? = null

    val inControlMode: Boolean get() = state == State.LINES

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        var i = offset
        val end = offset + length
        while (i < end) {
            val b = bytes[i]
            when (state) {
                State.PREAMBLE -> matchPreamble(b)

                State.LINES -> {
                    if (b == LF) {
                        finishLine()
                    } else if (line.size() < maxLineBytes) {
                        line.write(b.toInt())
                    } else {
                        lineTooLong = true
                    }
                }

                State.AFTER_EXIT -> {
                    if (afterExitEscape && b == BACKSLASH) {
                        state = State.DONE
                        listener.onLeaveControlMode()
                    }
                    afterExitEscape = b == ESC
                }

                State.DONE -> return
            }
            i++
        }
    }

    private fun matchPreamble(b: Byte) {
        preambleMatched = when {
            b == ENTER_SEQUENCE[preambleMatched] -> preambleMatched + 1
            b == ENTER_SEQUENCE[0] -> 1
            else -> 0
        }
        if (preambleMatched == ENTER_SEQUENCE.size) {
            state = State.LINES
            listener.onEnterControlMode()
        }
    }

    private fun finishLine() {
        var bytes = line.toByteArray()
        line.reset()
        if (bytes.isNotEmpty() && bytes.last() == CR) bytes = bytes.copyOf(bytes.size - 1)
        if (lineTooLong) {
            lineTooLong = false
            listener.onNotification(TmuxNotification.Unknown("line longer than $maxLineBytes bytes dropped"))
            return
        }
        handleLine(bytes)
    }

    private fun handleLine(bytes: ByteArray) {
        val lines = blockLines
        if (lines != null) {
            val guard = guardLine(bytes)
            when {
                guard != null && guard.kind != "begin" && guard.time == blockTime &&
                    guard.number == blockNumber && guard.flags == blockFlags -> {
                    blockLines = null
                    listener.onCommandResult(
                        TmuxCommandResult(blockTime, blockNumber, blockFlags, guard.kind == "end", lines),
                    )
                }

                else -> {
                    val notification = if (notificationsInsideBlocks) notificationInsideBlock(bytes) else null
                    if (notification != null) listener.onNotification(notification) else lines += bytes
                }
            }
            return
        }

        val guard = guardLine(bytes)
        when {
            guard != null && guard.kind == "begin" -> {
                blockTime = guard.time
                blockNumber = guard.number
                blockFlags = guard.flags
                blockLines = mutableListOf()
            }

            bytes.isNotEmpty() && bytes[0] == PERCENT -> dispatchNotification(bytes)

            // Outside a block tmux only sends notifications; anything else is noise.
            else -> Unit
        }
    }

    private class Guard(val kind: String, val time: Long, val number: Long, val flags: Int)

    /** Parses `%begin`, `%end` or `%error` followed by time, command number and flags. */
    private fun guardLine(bytes: ByteArray): Guard? {
        if (bytes.size < 6 || bytes[0] != PERCENT) return null
        val text = bytes.decodeToString()
        val parts = text.substring(1).split(' ')
        if (parts.size < 3 || parts[0] !in GUARDS) return null
        val time = parts[1].toLongOrNull() ?: return null
        val number = parts[2].toLongOrNull() ?: return null
        val flags = parts.getOrNull(3)?.toIntOrNull() ?: 0
        return Guard(parts[0], time, number, flags)
    }

    /**
     * The notification [bytes] stands for when tmux could have sent it inside a block,
     * else null. `%exit` always ends a block first, so inside one it is pane content.
     */
    private fun notificationInsideBlock(bytes: ByteArray): TmuxNotification? {
        if (bytes.isEmpty() || bytes[0] != PERCENT) return null
        val nameEnd = bytes.indexOf(SPACE).let { if (it < 0) bytes.size else it }
        if (bytes.copyOfRange(1, nameEnd).decodeToString() !in NOTIFICATIONS) return null
        return when (val notification = parseNotification(bytes)) {
            is TmuxNotification.Unknown, is TmuxNotification.Exit -> null
            is TmuxNotification.Message -> notification.takeIf { it.text.isNotEmpty() }
            is TmuxNotification.ConfigError -> notification.takeIf { it.text.isNotEmpty() }
            is TmuxNotification.ClientDetached -> notification.takeIf { it.client.isNotEmpty() }
            is TmuxNotification.PasteBufferChanged -> notification.takeIf { it.name.isNotEmpty() }
            is TmuxNotification.PasteBufferDeleted -> notification.takeIf { it.name.isNotEmpty() }
            else -> notification
        }
    }

    private fun dispatchNotification(bytes: ByteArray) {
        val notification = parseNotification(bytes)
        if (notification is TmuxNotification.Exit) {
            state = State.AFTER_EXIT
            blockLines = null
        }
        listener.onNotification(notification)
    }

    companion object {
        const val DEFAULT_MAX_LINE_BYTES = 4 * 1024 * 1024

        private const val ESC: Byte = 0x1b
        private const val LF: Byte = 0x0a
        private const val CR: Byte = 0x0d
        private const val SPACE: Byte = 0x20
        private const val PERCENT: Byte = 0x25
        private const val BACKSLASH: Byte = 0x5c

        /** `ESC P 1000 p`, sent by `tmux -CC` before the first line. */
        private val ENTER_SEQUENCE = byteArrayOf(ESC, 'P'.code.toByte(), '1'.code.toByte(), '0'.code.toByte(), '0'.code.toByte(), '0'.code.toByte(), 'p'.code.toByte())

        private val GUARDS = setOf("begin", "end", "error")

        private val NOTIFICATIONS = setOf(
            "output", "extended-output", "layout-change",
            "window-add", "window-close", "window-renamed", "window-pane-changed",
            "unlinked-window-add", "unlinked-window-close", "unlinked-window-renamed",
            "session-changed", "session-renamed", "sessions-changed", "session-window-changed",
            "client-session-changed", "client-detached", "pane-mode-changed",
            "pause", "continue", "paste-buffer-changed", "paste-buffer-deleted",
            "subscription-changed", "message", "config-error", "exit", "noop",
        )

        /** Parses one notification line, including the leading `%`. */
        fun parseNotification(bytes: ByteArray): TmuxNotification {
            val nameEnd = bytes.indexOf(SPACE).let { if (it < 0) bytes.size else it }
            val name = bytes.copyOfRange(1, nameEnd).decodeToString()
            if (name == "output" || name == "extended-output") {
                parseOutput(name, bytes, nameEnd)?.let { return it }
                return TmuxNotification.Unknown(bytes.decodeToString())
            }
            val line = bytes.decodeToString()
            val rest = if (nameEnd < bytes.size) line.substring(line.indexOf(' ') + 1) else ""
            val args = rest.split(' ')
            fun tail(from: Int) = args.drop(from).joinToString(" ")
            return when (name) {
                "layout-change" -> TmuxWindowId.parse(args[0])?.takeIf { args.size >= 2 }?.let {
                    TmuxNotification.LayoutChange(it, args[1], args.getOrNull(2), args.getOrNull(3)?.contains('Z') == true)
                }

                "window-add", "unlinked-window-add" -> TmuxWindowId.parse(args[0])?.let {
                    TmuxNotification.WindowAdd(it, linked = name == "window-add")
                }

                "window-close", "unlinked-window-close" -> TmuxWindowId.parse(args[0])?.let {
                    TmuxNotification.WindowClose(it, linked = name == "window-close")
                }

                "window-renamed", "unlinked-window-renamed" -> TmuxWindowId.parse(args[0])?.let {
                    TmuxNotification.WindowRenamed(it, tail(1), linked = name == "window-renamed")
                }

                "window-pane-changed" -> {
                    val window = TmuxWindowId.parse(args[0])
                    val pane = args.getOrNull(1)?.let(TmuxPaneId::parse)
                    if (window != null && pane != null) TmuxNotification.WindowPaneChanged(window, pane) else null
                }

                "session-changed" -> TmuxSessionId.parse(args[0])?.let { TmuxNotification.SessionChanged(it, tail(1)) }

                "session-renamed" -> TmuxSessionId.parse(args[0])?.let { TmuxNotification.SessionRenamed(it, tail(1)) }

                "sessions-changed" -> TmuxNotification.SessionsChanged

                "session-window-changed" -> {
                    val session = TmuxSessionId.parse(args[0])
                    val window = args.getOrNull(1)?.let(TmuxWindowId::parse)
                    if (session != null && window != null) TmuxNotification.SessionWindowChanged(session, window) else null
                }

                "client-session-changed" -> args.getOrNull(1)?.let(TmuxSessionId::parse)?.let {
                    TmuxNotification.ClientSessionChanged(args[0], it, tail(2))
                }

                "client-detached" -> TmuxNotification.ClientDetached(rest)

                "pane-mode-changed" -> TmuxPaneId.parse(args[0])?.let(TmuxNotification::PaneModeChanged)

                "pause" -> TmuxPaneId.parse(args[0])?.let(TmuxNotification::Pause)

                "continue" -> TmuxPaneId.parse(args[0])?.let(TmuxNotification::Continue)

                "paste-buffer-changed" -> TmuxNotification.PasteBufferChanged(rest)

                "paste-buffer-deleted" -> TmuxNotification.PasteBufferDeleted(rest)

                "subscription-changed" -> parseSubscription(rest)

                "message" -> TmuxNotification.Message(rest)

                "config-error" -> TmuxNotification.ConfigError(rest)

                "exit" -> TmuxNotification.Exit(rest.ifEmpty { null })

                else -> null
            } ?: TmuxNotification.Unknown(line)
        }

        /** `%output %pane data` or `%extended-output %pane age ... : data`. */
        private fun parseOutput(name: String, bytes: ByteArray, nameEnd: Int): TmuxNotification.Output? {
            val paneStart = nameEnd + 1
            if (paneStart >= bytes.size) return null
            val paneEnd = bytes.indexOf(SPACE, paneStart).let { if (it < 0) bytes.size else it }
            val pane = TmuxPaneId.parse(bytes.copyOfRange(paneStart, paneEnd).decodeToString()) ?: return null
            if (name == "output") {
                return TmuxNotification.Output(pane, decodeOctal(bytes, (paneEnd + 1).coerceAtMost(bytes.size)))
            }
            // Extra arguments end with a lone ":" argument; unknown ones are skipped.
            var pos = paneEnd + 1
            var age: Long? = null
            var index = 0
            while (pos < bytes.size) {
                val argEnd = bytes.indexOf(SPACE, pos).let { if (it < 0) bytes.size else it }
                val arg = bytes.copyOfRange(pos, argEnd).decodeToString()
                pos = argEnd + 1
                if (arg == ":") break
                if (index++ == 0) age = arg.toLongOrNull()
            }
            return TmuxNotification.Output(pane, decodeOctal(bytes, pos.coerceAtMost(bytes.size)), age)
        }

        /** `%subscription-changed name $session @window index %pane ... : value`. */
        private fun parseSubscription(rest: String): TmuxNotification? {
            val separator = rest.indexOf(" : ")
            if (separator < 0) return null
            val args = rest.substring(0, separator).split(' ')
            return TmuxNotification.SubscriptionChanged(
                name = args[0],
                session = args.getOrNull(1)?.let(TmuxSessionId::parse),
                window = args.getOrNull(2)?.let(TmuxWindowId::parse),
                pane = args.getOrNull(4)?.let(TmuxPaneId::parse),
                value = rest.substring(separator + 3),
            )
        }

        /**
         * Reverses tmux's escaping of pane output: bytes below 0x20 and `\` arrive as
         * `\ooo`. Raw control bytes are dropped; tmux never sends them, so they can only
         * come from the terminal line discipline.
         */
        fun decodeOctal(bytes: ByteArray, start: Int, end: Int = bytes.size): ByteArray {
            val out = ByteArray(end - start)
            var n = 0
            var i = start
            while (i < end) {
                val b = bytes[i]
                if (b == BACKSLASH && isOctal(bytes, i + 1, end)) {
                    out[n++] = (
                        (bytes[i + 1] - '0'.code.toByte()) * 64 +
                            (bytes[i + 2] - '0'.code.toByte()) * 8 +
                            (bytes[i + 3] - '0'.code.toByte())
                        ).toByte()
                    i += 4
                    continue
                }
                if (b.toInt() and 0xff >= 0x20) out[n++] = b
                i++
            }
            return out.copyOf(n)
        }

        private fun isOctal(bytes: ByteArray, from: Int, end: Int): Boolean {
            if (from + 3 > end) return false
            for (j in from until from + 3) {
                if (bytes[j] < '0'.code.toByte() || bytes[j] > '7'.code.toByte()) return false
            }
            return true
        }

        private fun ByteArray.indexOf(value: Byte, from: Int = 0): Int {
            for (i in from until size) if (this[i] == value) return i
            return -1
        }
    }
}
