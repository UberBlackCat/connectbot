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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One command the shell ran, as reported by its shell integration marks.
 * [startedAt] and [finishedAt] are wall-clock times in milliseconds, for display;
 * [durationMillis] is measured on a monotonic clock, so a clock change does not distort it.
 */
data class ShellCommand(
    /** The command line from `OSC 633 ; E`, or null if the shell did not send it. */
    val text: String?,
    val startedAt: Long,
    /** Null while the command runs. */
    val finishedAt: Long? = null,
    /** Null while the command runs or when the shell did not report the exit status. */
    val exitCode: Int? = null,
    /** How long the command ran, or null while it runs. */
    val durationMillis: Long? = null,
) {
    val isRunning: Boolean get() = finishedAt == null

    /** The shell reported a non-zero exit status. */
    val failed: Boolean get() = exitCode != null && exitCode != 0
}

/**
 * Shell integration state of one terminal: current directory, the running or
 * last command and the commands that failed recently.
 *
 * Fed with the terminal's output by [scan]; the output itself is not changed.
 * Marks that arrive twice, for example once directly and once through a tmux
 * passthrough, do not start or finish a command twice.
 *
 * @param clock wall-clock time for [ShellCommand.startedAt] and [ShellCommand.finishedAt]
 * @param monotonicClock time source for [ShellCommand.durationMillis] that never jumps
 * @param onCommandFinished called for every command that finished with an `OSC 133 ; D`
 */
class ShellIntegrationState(
    private val clock: () -> Long,
    private val monotonicClock: () -> Long,
    private val onCommandFinished: (ShellCommand) -> Unit = {},
) {
    private val scanner = ShellIntegrationScanner(::onEvent)

    private val _cwd = MutableStateFlow<String?>(null)

    /** The shell's current directory from `OSC 7`, or null if it never reported one. */
    val cwd: StateFlow<String?> = _cwd.asStateFlow()

    private val _command = MutableStateFlow<ShellCommand?>(null)

    /** The running command, or else the last one; null before the first command. */
    val command: StateFlow<ShellCommand?> = _command.asStateFlow()

    private val _failedCommands = MutableStateFlow<List<ShellCommand>>(emptyList())

    /** Commands with a non-zero exit status, newest first, at most [MAX_FAILED_COMMANDS]. */
    val failedCommands: StateFlow<List<ShellCommand>> = _failedCommands.asStateFlow()

    private val _lastOutputInTerminal = MutableStateFlow(false)

    /**
     * Whether the terminal still holds the last finished command's output between the
     * marks the shell sent around it. False before the first command finished and after
     * [onScreenRedrawn]: a redrawn screen has the text, but not the marks.
     */
    val lastOutputInTerminal: StateFlow<Boolean> = _lastOutputInTerminal.asStateFlow()

    /** The shell drew its prompt (`OSC 133 ; B`) and started no command since. */
    private var atPrompt = false

    /**
     * The screen was redrawn while the running command ran: the mark where its output
     * starts is gone, so its output cannot be told apart once it finished either.
     */
    private var redrawnWhileRunning = false

    /** Command line announced for the next command. */
    private var pendingText: String? = null

    /** [monotonicClock] at the start of the running command. */
    private var runningSince = 0L

    /** Reads [length] bytes of terminal output from [offset] without changing them. */
    @Synchronized
    fun scan(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        scanner.scan(bytes, offset, length)
    }

    /** Drops a partly received sequence; the output of a new connection starts afresh. */
    @Synchronized
    fun onNewConnection() {
        scanner.reset()
        pendingText = null
        atPrompt = false
        // The old shell is gone; its command can never report how it ended.
        closeQuietly()
    }

    /**
     * The terminal's content was replaced by a redraw of the same screen without the
     * shell's marks, such as a tmux window's screen capture, once all output before it was
     * scanned. The last command's output can no longer be told apart in the terminal, nor
     * can that of a command still running when it finishes.
     *
     * @return whether the shell waits at its prompt, so that the caller can mark the
     *   prompt at the cursor again and the next command's output can be found
     */
    @Synchronized
    fun onScreenRedrawn(): Boolean {
        _lastOutputInTerminal.value = false
        if (_command.value?.isRunning == true) redrawnWhileRunning = true
        return atPrompt
    }

    /** Ends a running command without exit status and without reporting it as finished. */
    private fun closeQuietly() {
        _command.value?.takeIf { it.isRunning }?.let { _command.value = finish(it, exitCode = null) }
    }

    private fun finish(running: ShellCommand, exitCode: Int?) = running.copy(
        finishedAt = clock(),
        exitCode = exitCode,
        durationMillis = monotonicClock() - runningSince,
    )

    private fun onEvent(event: ShellIntegrationEvent) {
        when (event) {
            is ShellIntegrationEvent.WorkingDirectory -> _cwd.value = event.path

            is ShellIntegrationEvent.CommandLine -> {
                val running = _command.value
                if (running != null && running.isRunning && running.text == null) {
                    // The command line came after the start mark.
                    _command.value = running.copy(text = event.text)
                } else {
                    pendingText = event.text
                }
            }

            ShellIntegrationEvent.CommandStarted -> {
                atPrompt = false
                if (_command.value?.isRunning == true) return
                runningSince = monotonicClock()
                redrawnWhileRunning = false
                _command.value = ShellCommand(text = pendingText, startedAt = clock())
                pendingText = null
            }

            is ShellIntegrationEvent.CommandFinished -> {
                val running = _command.value?.takeIf { it.isRunning } ?: return
                val finished = finish(running, event.exitCode)
                _command.value = finished
                _lastOutputInTerminal.value = !redrawnWhileRunning
                if (finished.failed) {
                    _failedCommands.update { (listOf(finished) + it).take(MAX_FAILED_COMMANDS) }
                }
                onCommandFinished(finished)
            }

            ShellIntegrationEvent.PromptStarted -> {
                // A new prompt without a finish mark: the command ended in a way the
                // shell did not report. Close it quietly, without an exit status.
                closeQuietly()
                pendingText = null
                atPrompt = false
            }

            ShellIntegrationEvent.PromptEnded -> atPrompt = true
        }
    }

    companion object {
        /** Number of failed commands kept per terminal. */
        const val MAX_FAILED_COMMANDS = 50
    }
}
