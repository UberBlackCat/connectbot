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

import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.transport.AbsTransport

/**
 * Connects the [org.connectbot.service.TerminalBridge] of one tmux window to the
 * control mode client. It owns no connection: output arrives from
 * [TmuxControlSession], input leaves as `send-keys`, and the terminal size becomes
 * the window size while the window is shown. Closing it does not touch the window.
 */
class TmuxWindowTransport internal constructor(
    val window: TmuxWindowId,
    private val session: TmuxControlSession,
) : AbsTransport() {
    /** Output not yet taken by the bridge's relay. */
    private val inbox = Channel<Piece>(Channel.UNLIMITED)

    /** Output for the terminal; [capture] when it replaces the screen with a capture. */
    private class Piece(val bytes: ByteArray, val capture: Boolean)

    /** The relay takes one piece at a time, so a piece is handed over only when it finished the last one. */
    private val output = Channel<ByteArray>(Channel.RENDEZVOUS)

    private val lock = Any()

    /** Bytes in [inbox] and the piece being handed over; guarded by [lock]. */
    private var queuedBytes = 0L

    /** Whether the session waits to hear that the relay caught up; guarded by [lock]. */
    private var drainWanted = false

    private var pump: Job? = null

    @Volatile
    private var open = true

    override suspend fun connect(scope: CoroutineScope, dispatchers: CoroutineDispatchers, encoding: String) {
        bridge?.onConnected()
    }

    override fun getOutputStreams(): List<ReceiveChannel<ByteArray>> = listOf(output)

    /** The window closed or control mode ended. */
    override suspend fun onOutputComplete() {
        bridge?.dispatchDisconnect(DisconnectReason.SESSION_EXIT)
    }

    override fun onOutputFailure(cause: Exception) {
        bridge?.dispatchDisconnect(DisconnectReason.IO_ERROR)
    }

    override suspend fun write(buffer: ByteArray) {
        session.sendKeys(window, buffer)
    }

    // Typed keys go through the session's tmux prefix first.
    override suspend fun writeTypedInput(buffer: ByteArray, keyboard: Boolean, ctrlKey: Boolean) {
        session.typeKeys(window, buffer, ctrlKey)
    }

    // tmux pastes it, bracketed when the program in the pane asked for bracketed paste: the
    // window's emulator cannot know, because a capture's soft reset clears the mode.
    override fun pastesItself(): Boolean = true

    override suspend fun writePaste(buffer: ByteArray) {
        session.paste(window, buffer)
    }

    override suspend fun flush() = Unit

    override suspend fun close() {
        open = false
    }

    override suspend fun resize(columns: Int, rows: Int, width: Int, height: Int) {
        session.onWindowResized(window, columns, rows)
    }

    override fun isConnected(): Boolean = open

    override fun isSessionOpen(): Boolean = open

    /** The tmux session the window belongs to, see [TmuxControlSession.sessionOf]. */
    val tmuxSession: TmuxSessionId? get() = session.sessionOf(window)

    /** The window's terminal rang the bell. */
    fun onBell() {
        session.onWindowBell(window)
    }

    /**
     * Queues pane output for the terminal. Returns false, and queues nothing, when the
     * output would take more than [MAX_QUEUED_OUTPUT_BYTES] of the queue; then the caller
     * stops the pane and calls [dropQueued].
     */
    internal fun deliverOutput(bytes: ByteArray): Boolean {
        synchronized(lock) {
            if (queuedBytes + bytes.size > MAX_QUEUED_OUTPUT_BYTES) return false
            queuedBytes += bytes.size
        }
        inbox.trySend(Piece(bytes, capture = false))
        return true
    }

    /** Queues a screen capture, which is never dropped, whatever the queue holds. */
    internal fun deliver(bytes: ByteArray) {
        synchronized(lock) { queuedBytes += bytes.size }
        inbox.trySend(Piece(bytes, capture = true))
    }

    /**
     * Drops the output still queued and asks to be told through
     * [TmuxControlSession.onWindowDrained] once the terminal has taken the rest.
     */
    internal fun dropQueued() {
        val drained = synchronized(lock) {
            while (true) {
                val piece = inbox.tryReceive().getOrNull() ?: break
                queuedBytes -= piece.bytes.size
            }
            drainWanted = queuedBytes > 0
            !drainWanted
        }
        if (drained) session.onWindowDrained(window)
    }

    /** Bytes queued for the terminal and not yet taken by it. */
    internal val queuedOutputBytes: Long get() = synchronized(lock) { queuedBytes }

    /** Starts handing queued output to the relay, one piece at a time. */
    internal fun start(scope: CoroutineScope) {
        pump = scope.launch {
            try {
                for (piece in inbox) {
                    output.send(piece.bytes)
                    if (piece.capture) remarkPrompt()
                    val drained = synchronized(lock) {
                        queuedBytes -= piece.bytes.size
                        (drainWanted && queuedBytes == 0L).also { if (it) drainWanted = false }
                    }
                    if (drained) session.onWindowDrained(window)
                }
            } finally {
                output.close()
            }
        }
    }

    /**
     * A capture carries the text of the screen, not the shell integration marks in it.
     * The relay takes a piece only once it finished the one before, so the shell state is
     * that of the captured screen now. When the shell waits at its prompt, the prompt is
     * marked again at the cursor, where the next command's output will start.
     */
    private suspend fun remarkPrompt() {
        if (bridge?.shellIntegration?.onScreenRedrawn() == true) output.send(PROMPT_MARKS)
    }

    internal fun end() {
        open = false
        // Output of a window that is gone is not shown any more.
        inbox.close()
        pump?.cancel()
        output.close()
    }

    override fun getDefaultPort(): Int = 0

    override fun getDefaultNickname(username: String?, hostname: String?, port: Int): String = ""

    override fun getSelectionArgs(uri: Uri, selection: MutableMap<String, String>) = Unit

    override fun createHost(uri: Uri): Host = throw UnsupportedOperationException("tmux windows have no URI")

    // The SSH connection of the host bridge carries the traffic and owns network handling.
    override fun usesNetwork(): Boolean = false

    override fun getLocalIpAddress(): String? = null

    override fun resetOnConnectionChange(): Boolean = false

    companion object {
        /**
         * Most pane output, in bytes, queued for one window's terminal. tmux only pauses a
         * pane that this client falls behind on reading, but the client reads the
         * connection at once and the terminal is what falls behind; without a bound, a
         * flood such as `yes` would fill the app's memory and the window would lag minutes
         * behind. Past the bound the pane is paused, its queue dropped, and once the
         * terminal caught up the pane is continued and captured again: the screen skips
         * ahead instead of replaying everything.
         */
        const val MAX_QUEUED_OUTPUT_BYTES = 1L shl 20

        /**
         * Prompt start and end (`OSC 133 ; A` and `; B`) at the cursor: the terminal starts
         * a new prompt there, and the output of the next command begins below it.
         */
        private val PROMPT_MARKS = "\u001b]133;A\u0007\u001b]133;B\u0007".encodeToByteArray()
    }
}
