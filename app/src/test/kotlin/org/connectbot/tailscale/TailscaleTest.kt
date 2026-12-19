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

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.sshlib.transport.TransportException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.ArrayDeque

@RunWith(RobolectricTestRunner::class)
class TailscaleTest {

    @Test
    fun parsesStatusAndSortsOnlinePeersFirst() {
        val status = TailscaleStatus.parse(
            """
            {"state":"Running","tailnet":"example.ts.net",
             "self":{"name":"connectbot-pixel","dnsName":"connectbot-pixel.example.ts.net","os":"android","ips":["100.64.0.5"],"online":true},
             "peers":[
               {"name":"zeta","dnsName":"zeta.example.ts.net","os":"linux","ips":["100.64.0.9"],"online":true},
               {"name":"alpha","dnsName":"alpha.example.ts.net","os":"windows","ips":["100.64.0.7"],"online":false},
               {"name":"server","dnsName":"server.example.ts.net","os":"linux","ips":["100.64.0.2","fd7a:115c:a1e0::2"],"online":true}
             ]}
            """.trimIndent(),
        )
        assertEquals(TailscaleState.RUNNING, status.state)
        assertEquals("example.ts.net", status.tailnet)
        assertEquals("connectbot-pixel", status.self?.name)
        assertEquals(listOf("server", "zeta", "alpha"), status.peers.map { it.name })
        assertEquals(listOf("100.64.0.2", "fd7a:115c:a1e0::2"), status.peers.first().ips)
        assertNull(status.authUrl)
    }

    @Test
    fun parsesLoginState() {
        val status = TailscaleStatus.parse("""{"state":"NeedsLogin","authUrl":"https://login.tailscale.com/a/abc","peers":[]}""")
        assertEquals(TailscaleState.NEEDS_LOGIN, status.state)
        assertEquals("https://login.tailscale.com/a/abc", status.authUrl)
        assertEquals(TailscaleState.STARTING, TailscaleStatus.parse("""{"state":"NoState"}""").state)
    }

    @Test
    fun sanitizesHostnames() {
        assertEquals("connectbot-pixel-9", TailscaleManager.sanitizeHostname("connectbot-Pixel 9"))
        assertEquals("my-phone", TailscaleManager.sanitizeHostname("  My Phone!! "))
        assertEquals("connectbot", TailscaleManager.sanitizeHostname("äöü"))
        assertEquals(63, TailscaleManager.sanitizeHostname("a".repeat(100)).length)
    }

    @Test
    fun transportReadsExactSizesAcrossChunks() = runTest {
        val conn = FakeConnection(listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5), byteArrayOf(6)))
        val transport = TailscaleTransport(conn, StandardTestDispatcher(testScheduler))
        assertArrayEquals(byteArrayOf(1, 2), transport.read(2))
        assertArrayEquals(byteArrayOf(3, 4, 5, 6), transport.read(4))
        transport.write(byteArrayOf(9, 9))
        assertArrayEquals(byteArrayOf(9, 9), conn.written.single())
        assertEquals(22, transport.remoteAddress?.port)
        assertEquals("100.64.0.2", transport.remoteAddress?.address?.hostAddress)
    }

    @Test
    fun transportReportsEndOfStream() = runTest {
        val transport = TailscaleTransport(FakeConnection(listOf(byteArrayOf(1))), StandardTestDispatcher(testScheduler))
        val error = runCatching { transport.read(2) }.exceptionOrNull()
        assertTrue(error is TransportException)
        assertFalse(transport.isConnected)
    }

    @Test
    fun parsesAddressesWithoutLookups() {
        assertEquals(22, TailscaleTransport.parseAddress("100.64.0.2:22")?.port)
        assertEquals("fd7a:115c:a1e0:0:0:0:0:2", TailscaleTransport.parseAddress("[fd7a:115c:a1e0::2]:22")?.address?.hostAddress)
        assertNull(TailscaleTransport.parseAddress("server.example.ts.net:22"))
        assertNull(TailscaleTransport.parseAddress("garbage"))
    }

    @Test
    fun routesOnlyWhenEnabledAndBackendAgrees() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs: SharedPreferences = context.getSharedPreferences("tailscale-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val backend = FakeBackend()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = TailscaleManager(context, prefs, CoroutineDispatchers(dispatcher, dispatcher, Dispatchers.Unconfined)) { backend }

        assertFalse(manager.shouldRoute("100.64.0.2"))
        manager.enable("Test Phone", authKey = "tskey-abc")
        assertEquals("test-phone", manager.hostname)
        assertEquals(listOf("start test-phone tskey-abc"), backend.calls)
        backend.status = """{"state":"Running","peers":[]}"""
        testScheduler.advanceTimeBy(1_500)
        assertTrue(manager.shouldRoute("100.64.0.2"))
        assertFalse(manager.shouldRoute("example.com"))
        manager.disable()
        assertFalse(manager.shouldRoute("100.64.0.2"))
        assertTrue("stop" in backend.calls)
    }

    @Test
    fun unavailableBackendNeverRoutes() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("tailscale-test-2", Context.MODE_PRIVATE)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = TailscaleManager(context, prefs, CoroutineDispatchers(dispatcher, dispatcher, Dispatchers.Unconfined)) { null }
        manager.enable("x", "")
        assertFalse(manager.isAvailable)
        assertEquals(TailscaleState.UNAVAILABLE, manager.status.value.state)
        assertFalse(manager.shouldRoute("100.64.0.2"))
        manager.disable()
    }

    private class FakeConnection(chunks: List<ByteArray>) : TailscaleConnection {
        private val queue = ArrayDeque(chunks)
        val written = mutableListOf<ByteArray>()
        override fun read(max: Int): ByteArray = queue.pollFirst()?.let { it.copyOf(minOf(it.size, max)) } ?: ByteArray(0)
        override fun write(data: ByteArray) {
            written += data
        }
        override fun close() = Unit
        override val remoteAddress = "100.64.0.2:22"
        override val localAddress = "100.64.0.5:40000"
    }

    private class FakeBackend : TailscaleBackend {
        val calls = mutableListOf<String>()
        var status = """{"state":"Starting","peers":[]}"""
        override fun start(stateDir: String, hostname: String, authKey: String) {
            calls += "start $hostname $authKey"
        }
        override fun stop() {
            calls += "stop"
        }
        override fun logout() {
            calls += "logout"
        }
        override fun statusJson() = status
        override fun shouldRoute(host: String) = host.startsWith("100.")
        override fun dial(host: String, port: Int, timeoutMillis: Int): TailscaleConnection = FakeConnection(emptyList())
        override fun networkChanged(interfaceName: String) = Unit
    }
}
