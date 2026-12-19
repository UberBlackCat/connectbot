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

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A key as tmux names it in its `prefix` option, such as `C-b`, `C-j`, `M-a` or `` ` ``,
 * and the bytes a terminal sends when it is typed.
 */
class TmuxPrefixKey private constructor(
    /** The name as given, without surrounding blanks. */
    val name: String,
    private val keyBytes: ByteArray,
    /** Other bytes a terminal sends for the same key. */
    private val alternatives: List<ByteArray> = emptyList(),
    /** Whether [keyBytes] are also another key: C-i is Tab, C-j and C-m are what Enter sends. */
    private val sharesBytes: Boolean = false,
) {
    /** What a terminal traditionally sends for this key: a control byte, `ESC` and a key for `M-`, or the key's UTF-8. */
    val bytes: ByteArray get() = keyBytes.copyOf()

    /**
     * Whether [input] is this key typed, in any of the forms a terminal sends it. Bytes that
     * are also another key, such as the line feed of C-j, only count when [ctrlKey] says
     * that a Ctrl key made them: Enter, or a newline the keyboard commits, is never the prefix.
     */
    internal fun matches(input: ByteArray, ctrlKey: Boolean) = alternatives.any(input::contentEquals) ||
        (input.contentEquals(keyBytes) && (ctrlKey || !sharesBytes))

    override fun equals(other: Any?) = other is TmuxPrefixKey && other.keyBytes.contentEquals(keyBytes)

    override fun hashCode() = keyBytes.contentHashCode()

    override fun toString() = name

    companion object {
        private const val ESC: Byte = 0x1b

        /** Longest name [parse] reads; tmux key names with modifiers stay well below it. */
        const val MAX_NAME_LENGTH = 16

        /**
         * Reads a key name the way tmux writes it: `C-` (or `^`) for Ctrl and `M-` for Meta
         * in front of a single character or `Space`. Ctrl works with the keys a terminal
         * has a control byte for: letters, `Space`, `@`, `\`, `]`, `^` and `_`. Returns null
         * for `None`, for names a terminal cannot send without extended keys, and for
         * `C-[`: that is Escape, which cancels a pending prefix and starts every escape
         * sequence the terminal sends.
         */
        fun parse(name: String): TmuxPrefixKey? {
            val trimmed = name.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_NAME_LENGTH) return null
            var rest = trimmed
            var ctrl = false
            var meta = false
            if (rest.length > 1 && rest[0] == '^') {
                ctrl = true
                rest = rest.substring(1)
            }
            while (rest.length > 2 && rest[1] == '-') {
                when (rest[0]) {
                    'C', 'c' -> ctrl = true
                    'M', 'm' -> meta = true
                    else -> return null
                }
                rest = rest.substring(2)
            }
            val base = when {
                rest.equals("Space", ignoreCase = true) -> " "
                rest.codePointCount(0, rest.length) == 1 && rest.codePointAt(0).let { !Character.isISOControl(it) && !Character.isWhitespace(it) } -> rest
                else -> return null
            }
            val key = if (ctrl) byteArrayOf(controlByte(base) ?: return null) else base.encodeToByteArray()
            val prefix = if (meta) byteArrayOf(ESC) else ByteArray(0)
            val sharesBytes = ctrl && base.lowercase() in SHARED_CONTROL_KEYS
            return TmuxPrefixKey(trimmed, prefix + key, if (ctrl) listOf(csiU(base, meta)) else emptyList(), sharesBytes)
        }

        /** Letters whose control byte is also a key of its own: Tab, and the line feed and return of Enter. */
        private val SHARED_CONTROL_KEYS = setOf("i", "j", "m")

        /**
         * The `CSI code ; modifiers u` form of Ctrl (and Meta) with [base]: termlib's libvterm
         * sends it for keys whose control byte is also another key, such as C-j (line feed)
         * or C-i (Tab), and for keys without a control byte of their own.
         */
        private fun csiU(base: String, meta: Boolean): ByteArray {
            val code = base[0].lowercaseChar().code
            val modifiers = 1 + CTRL_MODIFIER + if (meta) META_MODIFIER else 0
            return "\u001b[$code;${modifiers}u".encodeToByteArray()
        }

        private const val CTRL_MODIFIER = 4
        private const val META_MODIFIER = 2

        private fun controlByte(base: String): Byte? {
            if (base.length != 1) return null
            return when (val c = base[0]) {
                in 'a'..'z' -> (c - 'a' + 1).toByte()
                in 'A'..'Z' -> (c - 'A' + 1).toByte()
                ' ', '@' -> 0
                '\\' -> 0x1c
                ']' -> 0x1d
                '^' -> 0x1e
                '_' -> 0x1f
                else -> null
            }
        }
    }
}

/** What a key typed after the tmux prefix asks for, as tmux's default key bindings have it. */
sealed interface TmuxPrefixCommand {
    /** `c`: a new window, shown. */
    data object NewWindow : TmuxPrefixCommand

    /** `n`: the next tab. */
    data object NextWindow : TmuxPrefixCommand

    /** `p`: the previous tab. */
    data object PreviousWindow : TmuxPrefixCommand

    /** `Tab`: the tab shown before the current one. */
    data object LastWindow : TmuxPrefixCommand

    /** `d`: detach, as the console's disconnect does. */
    data object Detach : TmuxPrefixCommand

    /** `0` to `9`: the tab of the window with this tmux index. */
    data class SelectWindow(val index: Int) : TmuxPrefixCommand
}

/**
 * The tmux prefix, emulated for keys the user types. In control mode tmux runs no key
 * bindings, so the app takes the prefix and the key after it itself: a [TmuxPrefixCommand]
 * goes to [commands] for the console, the prefix typed twice sends the prefix itself,
 * Escape cancels, and any other key reaches the pane after the prefix, as tmux would
 * have sent it on for a key it has no binding for. A pending prefix waits for the next
 * key however long it takes; a paste ends it, see [cancel].
 */
class TmuxPrefix {
    @Volatile
    private var key: TmuxPrefixKey? = null

    private val _pending = MutableStateFlow(false)

    /** Whether the prefix was typed and waits for the key after it. */
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    private val _commands = MutableSharedFlow<TmuxPrefixCommand>(extraBufferCapacity = COMMAND_BUFFER)

    /** Commands typed after the prefix, for the console that shows the session. */
    val commands: SharedFlow<TmuxPrefixCommand> = _commands.asSharedFlow()

    /** The prefix key in use, or null while there is none and typed keys pass unchanged. */
    val prefixKey: TmuxPrefixKey? get() = key

    /** Uses [prefix] from now on; null turns the emulation off. */
    @Synchronized
    fun use(prefix: TmuxPrefixKey?) {
        key = prefix
        if (prefix == null) _pending.value = false
    }

    /** Drops a pending prefix without sending it, as when the user pastes text instead of typing a key. */
    @Synchronized
    fun cancel() {
        _pending.value = false
    }

    /**
     * Takes the bytes of one typed key and returns what reaches the pane: nothing for the
     * prefix and the key after it that the app handles, else the key, after the prefix
     * when one was pending. [ctrlKey] when the bytes are the control byte of a key typed
     * with Ctrl, rather than what the terminal sent for a key or for committed text.
     */
    @Synchronized
    fun onTyped(input: ByteArray, ctrlKey: Boolean = false): ByteArray {
        val prefix = key ?: return input
        if (!_pending.value) {
            if (!prefix.matches(input, ctrlKey)) return input
            _pending.value = true
            return EMPTY
        }
        _pending.value = false
        if (prefix.matches(input, ctrlKey)) return prefix.bytes
        if (input.size == 1 && input[0] == ESCAPE) return EMPTY
        val command = command(input) ?: return prefix.bytes + input
        _commands.tryEmit(command)
        return EMPTY
    }

    private fun command(input: ByteArray): TmuxPrefixCommand? {
        if (input.size != 1) return null
        return when (val c = input[0].toInt().toChar()) {
            'c' -> TmuxPrefixCommand.NewWindow
            'n' -> TmuxPrefixCommand.NextWindow
            'p' -> TmuxPrefixCommand.PreviousWindow
            'd' -> TmuxPrefixCommand.Detach
            '\t' -> TmuxPrefixCommand.LastWindow
            in '0'..'9' -> TmuxPrefixCommand.SelectWindow(c - '0')
            else -> null
        }
    }

    private companion object {
        val EMPTY = ByteArray(0)
        const val ESCAPE: Byte = 0x1b
        const val COMMAND_BUFFER = 16
    }
}
