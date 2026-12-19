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

package org.connectbot.tailscale

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.transport.Transport
import org.connectbot.sshlib.transport.TransportException
import java.net.InetAddress
import java.net.InetSocketAddress

/** sshlib transport over a tailnet connection; buffers reads to exact sizes. */
class TailscaleTransport(
    private val connection: TailscaleConnection,
    private val io: CoroutineDispatcher,
) : Transport {
    private val readLock = Mutex()
    private val writeLock = Mutex()
    private var buffer = ByteArray(0)
    private var position = 0

    @Volatile
    private var open = true

    override val isConnected: Boolean get() = open

    override val remoteAddress: InetSocketAddress? = parseAddress(connection.remoteAddress)

    val localAddress: InetSocketAddress? get() = parseAddress(connection.localAddress)

    override suspend fun read(count: Int): ByteArray = readLock.withLock {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            if (position >= buffer.size) {
                buffer = fill(maxOf(count - offset, CHUNK))
                position = 0
            }
            val n = minOf(count - offset, buffer.size - position)
            System.arraycopy(buffer, position, out, offset, n)
            position += n
            offset += n
        }
        out
    }

    override suspend fun write(data: ByteArray) = writeLock.withLock {
        if (!open) throw TransportException("Not connected")
        withContext(io) {
            try {
                connection.write(data)
            } catch (e: Exception) {
                open = false
                throw TransportException("Failed to write ${data.size} bytes", e)
            }
        }
    }

    override suspend fun close() {
        open = false
        withContext(io) { runCatching { connection.close() } }
    }

    private suspend fun fill(max: Int): ByteArray {
        if (!open) throw TransportException("Not connected")
        val chunk = withContext(io) {
            try {
                connection.read(max)
            } catch (e: Exception) {
                open = false
                throw TransportException("Failed to read from tailnet", e)
            }
        }
        if (chunk.isEmpty()) {
            open = false
            throw TransportException("Connection closed by remote host")
        }
        return chunk
    }

    companion object {
        private const val CHUNK = 32 * 1024

        /** Parses "ip:port" or "[ipv6]:port" without DNS lookups. */
        internal fun parseAddress(value: String): InetSocketAddress? {
            val idx = value.lastIndexOf(':')
            if (idx <= 0) return null
            val host = value.substring(0, idx).removePrefix("[").removeSuffix("]")
            val port = value.substring(idx + 1).toIntOrNull() ?: return null
            if (port !in 0..65535) return null
            if (!host.all { it.isDigit() || it == '.' || it == ':' || it.lowercaseChar() in 'a'..'f' }) return null
            return runCatching { InetSocketAddress(InetAddress.getByName(host), port) }.getOrNull()
        }
    }
}
