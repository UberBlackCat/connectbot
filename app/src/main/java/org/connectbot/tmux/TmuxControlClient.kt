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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

class TmuxCommandException(val command: String, val result: TmuxCommandResult) : IOException("tmux: $command: ${result.text}")

class TmuxControlClosedException(message: String) : IOException(message)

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

    private class Pending(val command: String, val reply: CompletableDeferred<TmuxCommandResult>)

    /** Completes when tmux announced control mode. */
    val entered = CompletableDeferred<Unit>()

    /** Completes with the `%exit` reason (null for a plain detach) once control mode ended. */
    val exited = CompletableDeferred<String?>()

    val notifications: ReceiveChannel<TmuxNotification> get() = _notifications

    private val parser = TmuxControlParser(
        object : TmuxControlParser.Listener {
            override fun onEnterControlMode() {
                entered.complete(Unit)
            }

            override fun onCommandResult(result: TmuxCommandResult) {
                if (!result.fromClient) return
                val next = synchronized(lock) { pending.removeFirstOrNull() } ?: return
                next.reply.complete(result)
            }

            override fun onNotification(notification: TmuxNotification) {
                if (notification is TmuxNotification.Exit) {
                    finish(notification.reason, "tmux left control mode")
                }
                _notifications.trySend(notification)
            }
        },
    )

    /** See [TmuxControlParser.notificationsInsideBlocks]; turn off for tmux 3.8 or later. */
    var notificationsInsideBlocks: Boolean
        get() = parser.notificationsInsideBlocks
        set(value) {
            parser.notificationsInsideBlocks = value
        }

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        parser.feed(bytes, offset, length)
    }

    /** Sends [command] and waits for its reply, which may be an error. */
    suspend fun command(command: String): TmuxCommandResult {
        require('\n' !in command && '\r' !in command) { "tmux commands must be a single line" }
        val reply = CompletableDeferred<TmuxCommandResult>()
        sendMutex.withLock {
            synchronized(lock) {
                if (exited.isCompleted) throw TmuxControlClosedException("tmux control mode has ended")
                pending.addLast(Pending(command, reply))
            }
            write((command + "\n").encodeToByteArray())
        }
        return reply.await()
    }

    /** Like [command], but throws [TmuxCommandException] if tmux reported an error. */
    suspend fun commandOrThrow(command: String): TmuxCommandResult {
        val result = command(command)
        if (!result.success) throw TmuxCommandException(command, result)
        return result
    }

    /** Sends several commands without waiting in between and returns their replies in order. */
    suspend fun commands(commands: List<String>): List<TmuxCommandResult> {
        val replies = sendMutex.withLock {
            commands.map { command ->
                require('\n' !in command && '\r' !in command) { "tmux commands must be a single line" }
                val reply = CompletableDeferred<TmuxCommandResult>()
                synchronized(lock) {
                    if (exited.isCompleted) throw TmuxControlClosedException("tmux control mode has ended")
                    pending.addLast(Pending(command, reply))
                }
                write((command + "\n").encodeToByteArray())
                reply
            }
        }
        return replies.map { it.await() }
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
