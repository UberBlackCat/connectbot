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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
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
    private val output = Channel<ByteArray>(Channel.UNLIMITED)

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

    override suspend fun flush() = Unit

    override suspend fun close() {
        open = false
    }

    override suspend fun resize(columns: Int, rows: Int, width: Int, height: Int) {
        session.onWindowResized(window, columns, rows)
    }

    override fun isConnected(): Boolean = open

    override fun isSessionOpen(): Boolean = open

    internal fun deliver(bytes: ByteArray) {
        output.trySend(bytes)
    }

    internal fun end() {
        open = false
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
}
