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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

class TmuxCommandException(val command: String, val result: TmuxCommandResult) : IOException("tmux: $command: ${result.text}")

class TmuxControlClosedException(message: String) : IOException(message)

/**
 * A command reply and its place among notifications: tmux sent [notificationsBefore]
 * notifications on [TmuxControlClient.notifications] before this reply. A consumer
 * that counts the notifications it receives can tell which ones the command already saw.
 */
class TmuxReply(val result: TmuxCommandResult, val notificationsBefore: Long)

/**
 * Talks to one `tmux -CC` client over a byte stream.
 *
 * Feed everything the server sends to [feed]; commands go out through [write].
 * tmux answers commands strictly in order, so replies are matched to the oldest
 * pending command. Notifications arrive on [notifications] in the order tmux sent
 * them, interleaved correctly with command replies.
 */
class TmuxControlClient(private val write: suspend (ByteArray) -> Unit) {
    private val pending = ArrayDeque<Pending>()
    private val lock = Any()
    private val sendMutex = Mutex()
    private val _notifications = Channel<TmuxNotification>(Channel.UNLIMITED)

    private class Pending(val command: String, val reply: CompletableDeferred<TmuxReply>)

    // Only touched while feeding, which happens on one reader at a time.
    private var notificationCount = 0L

    /** Completes when tmux announced control mode. */
    val entered = CompletableDeferred<Unit>()

    /** Completes with the `%exit` reason (null for a plain detach) once control mode ended. */
    val exited = CompletableDeferred<String?>()

    /** Whether tmux itself ended control mode with `%exit`, rather than the stream closing. */
    @Volatile
    var exitReceived = false
        private set

    val notifications: ReceiveChannel<TmuxNotification> get() = _notifications

    private val parser = TmuxControlParser(
        object : TmuxControlParser.Listener {
            override fun onEnterControlMode() {
                entered.complete(Unit)
            }

            override fun onCommandResult(result: TmuxCommandResult) {
                if (!result.fromClient) return
                val next = synchronized(lock) { pending.removeFirstOrNull() } ?: return
                next.reply.complete(TmuxReply(result, notificationCount))
            }

            override fun onNotification(notification: TmuxNotification) {
                if (notification is TmuxNotification.Exit) {
                    exitReceived = true
                    finish(notification.reason, "tmux left control mode")
                }
                notificationCount++
                _notifications.trySend(notification)
            }
        },
    )

    /** See [TmuxControlParser.notificationsInsideBlocks]; off unless a tmux 3.8 development build needs it. */
    var notificationsInsideBlocks: Boolean
        get() = parser.notificationsInsideBlocks
        set(value) {
            parser.notificationsInsideBlocks = value
        }

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        parser.feed(bytes, offset, length)
    }

    /** Sends [command] and waits for its reply, which may be an error. */
    suspend fun command(command: String): TmuxCommandResult = send(listOf(command)).single().await().result

    /** Like [command], but throws [TmuxCommandException] if tmux reported an error. */
    suspend fun commandOrThrow(command: String): TmuxCommandResult {
        val result = command(command)
        if (!result.success) throw TmuxCommandException(command, result)
        return result
    }

    /** Sends several commands without waiting in between and returns their replies in order. */
    suspend fun commands(commands: List<String>): List<TmuxCommandResult> = send(commands).map { it.await().result }

    /**
     * Writes [commands] in order, in one write, and returns once they are written,
     * without waiting for tmux. tmux reads such lines together and runs them in one
     * pass of its command queue, so pane output does not come between their replies.
     * Commands sent by later calls
     * follow them on the wire.
     */
    suspend fun send(commands: List<String>): List<Deferred<TmuxReply>> {
        commands.forEach { command ->
            require('\n' !in command && '\r' !in command) { "tmux commands must be a single line" }
        }
        if (commands.isEmpty()) return emptyList()
        val bytes = commands.joinToString(separator = "\n", postfix = "\n").encodeToByteArray()
        return sendMutex.withLock {
            val replies = synchronized(lock) {
                if (exited.isCompleted) throw TmuxControlClosedException("tmux control mode has ended")
                commands.map { command -> CompletableDeferred<TmuxReply>().also { pending.addLast(Pending(command, it)) } }
            }
            write(bytes)
            replies
        }
    }

    /** Detaches this client; tmux answers with `%exit`. */
    suspend fun detach() {
        sendMutex.withLock { write("detach-client\n".encodeToByteArray()) }
    }

    /** Fails all pending commands, for example when the SSH channel closed. */
    fun close(reason: String = "connection closed") {
        finish(null, reason)
    }

    private fun finish(exitReason: String?, message: String) {
        val failed = synchronized(lock) {
            exited.complete(exitReason)
            pending.toList().also { pending.clear() }
        }
        failed.forEach { it.reply.completeExceptionally(TmuxControlClosedException(message)) }
        if (!entered.isCompleted) entered.completeExceptionally(TmuxControlClosedException(message))
    }

    fun closeNotifications() {
        _notifications.close()
    }
}
