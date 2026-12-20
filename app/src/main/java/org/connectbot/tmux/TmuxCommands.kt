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

/** Builds the tmux command lines a control mode client sends. Every line is one command. */
object TmuxCommands {
    /** tmux reads commands from a line buffer; staying well below its limits keeps every command whole. */
    const val MAX_COMMAND_LENGTH = 1000

    /** Output fields of [listWindows], separated by tabs. */
    const val WINDOW_FORMAT = "#{window_id}\t#{window_index}\t#{window_active}\t#{window_layout}\t#{window_visible_layout}\t#{window_name}"

    /**
     * Output fields of [paneState], separated by tabs. tmux 3.6 has no format for
     * bracketed paste or focus reporting, so those modes cannot be read back.
     */
    const val PANE_STATE_FORMAT = "#{pane_id}\t#{window_id}\t#{pane_active}\t#{pane_width}\t#{pane_height}\t" +
        "#{cursor_x}\t#{cursor_y}\t#{cursor_flag}\t#{alternate_on}\t#{alternate_saved_x}\t#{alternate_saved_y}\t" +
        "#{scroll_region_upper}\t#{scroll_region_lower}\t#{insert_flag}\t#{keypad_cursor_flag}\t#{keypad_flag}\t" +
        "#{wrap_flag}\t#{mouse_any_flag}\t#{mouse_sgr_flag}\t#{pane_in_mode}\t" +
        "#{mouse_standard_flag}\t#{mouse_button_flag}\t#{mouse_all_flag}\t#{mouse_utf8_flag}\t#{origin_flag}"

    /** Session name used when a host does not set one. */
    const val DEFAULT_SESSION_NAME = "main"

    private const val MAX_SESSION_NAME_LENGTH = 64

    /**
     * Whether [name] can be used as a session name. tmux targets treat `:` and `.`
     * as separators, so only letters, digits, `_` and `-` are allowed.
     */
    fun isValidSessionName(name: String): Boolean = name.length in 1..MAX_SESSION_NAME_LENGTH &&
        name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }

    /** Quotes [arg] for the tmux command parser; nothing inside single quotes is special. */
    fun quote(arg: String): String {
        val clean = arg.replace('\n', ' ').replace('\r', ' ')
        return "'" + clean.replace("'", "'\\''") + "'"
    }

    /** Escapes `#` for arguments that tmux expands as formats, such as window names. */
    fun literalFormat(text: String): String = text.replace("#", "##")

    /**
     * Types [bytes] into [pane] as if they came from the keyboard, bypassing tmux key
     * bindings. Hex form keeps control bytes and invalid UTF-8 intact and avoids the
     * `send-keys 0xNN` change in tmux 3.5 for panes with extended keys.
     */
    fun sendKeys(pane: TmuxPaneId, bytes: ByteArray): List<String> {
        if (bytes.isEmpty()) return emptyList()
        val prefix = "send-keys -H -t $pane"
        val perCommand = (MAX_COMMAND_LENGTH - prefix.length) / 3
        return bytes.asList().chunked(perCommand).map { chunk ->
            buildString(prefix.length + chunk.size * 3) {
                append(prefix)
                for (b in chunk) {
                    append(' ')
                    append(HEX[(b.toInt() shr 4) and 0xf])
                    append(HEX[b.toInt() and 0xf])
                }
            }
        }
    }

    /**
     * Pastes [bytes] into [pane] through the tmux paste buffer [buffer], which is deleted
     * afterwards by a command of its own, so the text does not stay on the server when the
     * paste fails (`paste-buffer -d` deletes only after a paste). tmux knows whether the program in the pane asked for bracketed paste and
     * then wraps the text in `ESC [200~` and `ESC [201~`, so a shell takes several lines as
     * one edit instead of running each; tmux 3.6 has no format to read that mode, so the
     * client could not decide it itself. Line feeds are kept as they are, as `send-keys`
     * would send them. NUL bytes are left out: tmux takes command arguments as C strings,
     * so a NUL would cut off the rest of its part. The text is set in parts, each command
     * well below [MAX_COMMAND_LENGTH]; send the commands together, in order.
     */
    fun paste(pane: TmuxPaneId, buffer: String, bytes: ByteArray): List<String> {
        if (bytes.all { it == NUL }) return emptyList()
        val name = quote(buffer)
        val commands = mutableListOf<String>()
        val text = StringBuilder()
        fun flush() {
            val append = if (commands.isEmpty()) "" else " -a"
            commands += "set-buffer$append -b $name -- \"$text\""
            text.setLength(0)
        }
        // Room for the longest prefix, the quotes and one escaped byte.
        val limit = MAX_COMMAND_LENGTH - "set-buffer -a -b $name -- \"\"".length - 4
        for (b in bytes) {
            if (b == NUL) continue
            if (text.length >= limit) flush()
            val c = b.toInt() and 0xff
            if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in PASTE_LITERALS)) {
                text.append(c.toChar())
            } else {
                // Octal escapes keep every byte, including newlines, quotes, `$` and invalid UTF-8.
                text.append('\\').append(OCTAL[c shr 6]).append(OCTAL[(c shr 3) and 7]).append(OCTAL[c and 7])
            }
        }
        flush()
        commands += "paste-buffer -p -r -b $name -t $pane"
        commands += "delete-buffer -b $name"
        return commands
    }

    /** Sets the size of the whole client; only then does it take part in window sizing. */
    fun clientSize(columns: Int, rows: Int) = "refresh-client -C ${columns}x$rows"

    /** Sets the size this client wants for one window (tmux 3.4 and later). */
    fun windowSize(window: TmuxWindowId, columns: Int, rows: Int) = "refresh-client -C $window:${columns}x$rows"

    /** Stops this client from influencing the size of [window]. */
    fun clearWindowSize(window: TmuxWindowId) = "refresh-client -C $window:"

    /**
     * Sets the flags of this control client: panes whose output is more than [pauseAfterSeconds]
     * behind are paused (see [paneOutput]), and when the session it shows is killed, tmux moves
     * it to another session instead of detaching it, whatever `detach-on-destroy` says; it
     * exits only with the last session. tmux before 3.3 ignores flags it does not know.
     */
    fun clientFlags(pauseAfterSeconds: Int) = "refresh-client -f pause-after=$pauseAfterSeconds,no-detach-on-destroy"

    /**
     * What [paneOutput] asks tmux to do with a pane's output. Prefer [PAUSE] to stop a pane:
     * tmux drops the output of a paused pane, but keeps all output of a pane that is [OFF]
     * and sends it once the pane is [ON] again, and tmux 3.6 crashes when a pane with output
     * still queued for this client is turned [OFF].
     */
    enum class PaneOutput(val action: String) { ON("on"), OFF("off"), CONTINUE("continue"), PAUSE("pause") }

    fun paneOutput(pane: TmuxPaneId, state: PaneOutput) = "refresh-client -A ${quote("$pane:${state.action}")}"

    /** Lists the windows of the session this client shows, or of [session]; tmux answers with an error when it is gone. */
    fun listWindows(session: TmuxSessionId? = null) = buildString {
        append("list-windows ")
        if (session != null) append("-t ").append(quote(session.toString())).append(' ')
        append("-F ").append(quote(WINDOW_FORMAT))
    }

    /** Output fields of [listSessions], separated by tabs; the name comes last. */
    const val SESSION_FORMAT = "#{session_id}\t#{session_attached}\t#{session_windows}\t#{session_activity}\t#{session_name}"

    fun listSessions() = "list-sessions -F ${quote(SESSION_FORMAT)}"

    fun paneState(target: TmuxWindowId? = null) = buildString {
        append("list-panes ")
        append(if (target == null) "-s" else "-t $target")
        append(" -F ")
        append(quote(PANE_STATE_FORMAT))
    }

    /**
     * Captures a pane with escape sequences, one line per row, starting [historyLines]
     * above the visible area. With [alternate], the main screen saved while the pane
     * shows its alternate screen is captured; tmux answers with an error when the pane
     * is not on its alternate screen.
     */
    fun capturePane(pane: TmuxPaneId, historyLines: Int, alternate: Boolean = false) = buildString {
        append("capture-pane -p -e")
        append(if (alternate) " -N -a" else " -q -N")
        append(" -t $pane")
        if (historyLines > 0) append(" -S -$historyLines")
    }

    fun showOption(name: String, global: Boolean = true) = buildString {
        append("show-options -v -q")
        if (global) append(" -g")
        append(' ')
        append(quote(name))
    }

    fun version() = "display-message -p ${quote("#{version}")}"

    /** Prints the ID of the session this client is attached to. */
    fun attachedSession() = "display-message -p ${quote("#{session_id}")}"

    fun newWindow(name: String? = null) = buildString {
        append("new-window")
        if (name != null) append(" -n ").append(quote(literalFormat(name)))
    }

    /**
     * Creates a window without making it the session's current window, so other
     * clients of the session stay where they are, and prints its window ID.
     */
    fun newBackgroundWindow() = "new-window -d -P -F ${quote("#{window_id}")}"

    fun killWindow(window: TmuxWindowId) = "kill-window -t $window"

    /** Quoting does not stop tmux from reading a name that starts with `-` as flags, so `--` ends them. */
    fun renameWindow(window: TmuxWindowId, name: String) = "rename-window -t $window -- ${quote(literalFormat(name))}"

    /**
     * Drops the window's own `automatic-rename`, which [renameWindow] turned off, so the
     * window follows the session's or the global setting again: by default, tmux then
     * names it after the program running in it.
     */
    fun automaticRename(window: TmuxWindowId) = "set-window-option -u -t $window automatic-rename"

    fun selectWindow(window: TmuxWindowId) = "select-window -t $window"

    fun selectPane(pane: TmuxPaneId) = "select-pane -t $pane"

    fun splitWindow(pane: TmuxPaneId, horizontal: Boolean) = "split-window ${if (horizontal) "-h" else "-v"} -t $pane"

    fun killPane(pane: TmuxPaneId) = "kill-pane -t $pane"

    /** Moves this client to [session]; tmux answers with `%session-changed`. */
    fun switchSession(session: TmuxSessionId) = "switch-client -t ${quote(session.toString())}"

    /**
     * Creates a session named [name] without attaching any client to it and prints its
     * session ID. tmux expands the name as a format and replaces `:` and `.` with `_`.
     */
    fun newSession(name: String) = "new-session -d -P -F ${quote("#{session_id}")} -s ${quote(literalFormat(name))}"

    /** As [renameWindow], `--` keeps a name that starts with `-` from being read as flags. */
    fun renameSession(session: TmuxSessionId, name: String) = "rename-session -t ${quote(session.toString())} -- ${quote(literalFormat(name))}"

    /** Kills [session]; a client attached to it is detached unless `detach-on-destroy` moves it on. */
    fun killSession(session: TmuxSessionId) = "kill-session -t ${quote(session.toString())}"

    /**
     * The command ConnectBot runs on the server to attach in control mode. `-u` marks
     * the client as UTF-8: without it, and without a UTF-8 locale on the server, tmux
     * replaces the tabs that separate format fields in command replies with `_`.
     */
    fun attachCommand(sessionName: String): String {
        val session = "'" + sessionName.replace("'", "'\\''") + "'"
        return "tmux -u -CC new-session -A -s $session"
    }

    private val HEX = "0123456789abcdef".toCharArray()

    private val OCTAL = "01234567".toCharArray()

    private const val NUL: Byte = 0

    /** Bytes [paste] writes as they are inside double quotes; tmux gives none of them a meaning there. */
    private const val PASTE_LITERALS = " ,.-_/:=+@"
}
