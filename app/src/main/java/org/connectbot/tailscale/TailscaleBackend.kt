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

import org.connectbot.tsbridge.Platform
import org.connectbot.tsbridge.Tsbridge
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.NetworkInterface
import java.util.Collections

/** A TCP stream through the tailnet. Calls block. */
interface TailscaleConnection {
    /** Returns up to [max] bytes; an empty array means end of stream. */
    fun read(max: Int): ByteArray
    fun write(data: ByteArray)
    fun close()
    val remoteAddress: String
    val localAddress: String
}

/** Blocking calls into the embedded Tailscale node. */
interface TailscaleBackend {
    fun start(stateDir: String, hostname: String, authKey: String)
    fun stop()
    fun logout()
    fun statusJson(): String
    fun shouldRoute(host: String): Boolean
    fun dial(host: String, port: Int, timeoutMillis: Int): TailscaleConnection
    fun networkChanged(interfaceName: String)
}

/** Backend over the gomobile library built from tailscale/go. */
class GoTailscaleBackend private constructor() : TailscaleBackend {
    private val platform = object : Platform {
        override fun interfacesJSON(): String = interfacesAsJson()
        override fun log(line: String) {
            Timber.tag("Tailscale").d(line)
        }
    }

    override fun start(stateDir: String, hostname: String, authKey: String) = Tsbridge.start(stateDir, hostname, authKey, platform)

    override fun stop() = Tsbridge.stop()

    override fun logout() = Tsbridge.logout()

    override fun statusJson(): String = Tsbridge.statusJSON()

    override fun shouldRoute(host: String): Boolean = Tsbridge.shouldRoute(host)

    override fun dial(host: String, port: Int, timeoutMillis: Int): TailscaleConnection {
        val conn = Tsbridge.dial(host, port.toLong(), timeoutMillis.toLong())
        return object : TailscaleConnection {
            override fun read(max: Int): ByteArray = conn.read(max.toLong()) ?: ByteArray(0)
            override fun write(data: ByteArray) = conn.write(data)
            override fun close() {
                conn.close()
            }
            override val remoteAddress: String get() = conn.remoteAddr()
            override val localAddress: String get() = conn.localAddr()
        }
    }

    override fun networkChanged(interfaceName: String) = Tsbridge.networkChanged(interfaceName)

    companion object {
        /** Loads the native library; null on devices whose ABI is not bundled. */
        fun loadOrNull(): TailscaleBackend? = try {
            Tsbridge.touch()
            GoTailscaleBackend()
        } catch (e: Throwable) {
            Timber.w(e, "Tailscale library not available")
            null
        }

        /** Network interfaces in the shape tsbridge.parseInterfaces expects. */
        fun interfacesAsJson(): String {
            val out = JSONArray()
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out.toString()
            for (nif in Collections.list(interfaces)) {
                try {
                    val addrs = JSONArray()
                    for (ia in nif.interfaceAddresses) {
                        val host = ia.address?.hostAddress ?: continue
                        addrs.put(JSONObject().put("ip", host).put("prefixLen", ia.networkPrefixLength.toInt()))
                    }
                    out.put(
                        JSONObject()
                            .put("name", nif.name)
                            .put("index", nif.index)
                            .put("mtu", nif.mtu)
                            .put("up", nif.isUp)
                            .put("broadcast", nif.supportsMulticast())
                            .put("loopback", nif.isLoopback)
                            .put("pointToPoint", nif.isPointToPoint)
                            .put("multicast", nif.supportsMulticast())
                            .put("addrs", addrs),
                    )
                } catch (e: Exception) {
                    Timber.d(e, "Skipping interface %s", nif.name)
                }
            }
            return out.toString()
        }
    }
}
