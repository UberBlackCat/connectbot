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
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.sshlib.transport.Transport
import timber.log.Timber
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs ConnectBot as its own node in a tailnet, without Android's VPN.
 *
 * SSH connections to tailnet addresses and peer names go through the
 * embedded node; everything else keeps using the normal network.
 */
@Singleton
class TailscaleManager internal constructor(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val dispatchers: CoroutineDispatchers,
    backendLoader: () -> TailscaleBackend?,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        prefs: SharedPreferences,
        dispatchers: CoroutineDispatchers,
    ) : this(context, prefs, dispatchers, GoTailscaleBackend::loadOrNull)

    private val backend: TailscaleBackend? by lazy(backendLoader)
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val lifecycle = Mutex()
    private var pollJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val _status = MutableStateFlow(TailscaleStatus.STOPPED)
    val status: StateFlow<TailscaleStatus> = _status.asStateFlow()

    val isAvailable: Boolean get() = backend != null

    val isEnabled: Boolean get() = prefs.getBoolean(PREF_ENABLED, false)

    val hostname: String
        get() = prefs.getString(PREF_HOSTNAME, null)?.takeIf { it.isNotBlank() } ?: defaultHostname()

    /** Starts the node at app launch when the user enabled it before. */
    fun startIfEnabled() {
        if (isEnabled) scope.launch { start(authKey = "") }
    }

    suspend fun enable(hostname: String, authKey: String) {
        prefs.edit {
            putBoolean(PREF_ENABLED, true)
            putString(PREF_HOSTNAME, sanitizeHostname(hostname))
        }
        start(authKey)
    }

    suspend fun disable() {
        prefs.edit { putBoolean(PREF_ENABLED, false) }
        stop()
    }

    /** Removes this node from the tailnet; the next start needs a new login. */
    suspend fun logout() = lifecycle.withLock {
        val b = backend ?: return@withLock
        withContext(dispatchers.io) {
            runCatching { b.logout() }.onFailure { Timber.w(it, "Tailscale logout failed") }
            b.stop()
            stateDir().deleteRecursively()
        }
        stopPollingLocked()
        _status.value = TailscaleStatus.STOPPED
    }

    /**
     * Whether [host] is reached through the tailnet. Waits a short while for
     * a node that is still starting, so peer names resolve after app launch.
     */
    suspend fun shouldRoute(host: String): Boolean {
        val b = backend ?: return false
        if (!isEnabled) return false
        if (_status.value.state == TailscaleState.STOPPED) start(authKey = "")
        if (_status.value.state == TailscaleState.STARTING) {
            withTimeoutOrNull(START_WAIT_MS) {
                status.first { it.state != TailscaleState.STARTING }
            }
        }
        return withContext(dispatchers.io) { b.shouldRoute(host) }
    }

    /** Opens an SSH transport to [host]:[port] through the tailnet. */
    suspend fun openTransport(host: String, port: Int): Transport {
        val b = backend ?: throw IllegalStateException("Tailscale is not available on this device")
        if (_status.value.state == TailscaleState.STOPPED) start(authKey = "")
        val conn = withContext(dispatchers.io) { b.dial(host, port, DIAL_TIMEOUT_MS) }
        return TailscaleTransport(conn, dispatchers.io)
    }

    private suspend fun start(authKey: String) = lifecycle.withLock {
        val b = backend
        if (b == null) {
            _status.value = TailscaleStatus.UNAVAILABLE
            return@withLock
        }
        if (_status.value.state == TailscaleState.STOPPED) {
            _status.value = TailscaleStatus(TailscaleState.STARTING)
        }
        val error = withContext(dispatchers.io) {
            runCatching { b.start(stateDir().absolutePath, hostname, authKey) }.exceptionOrNull()
        }
        if (error != null) {
            Timber.e(error, "Tailscale start failed")
            _status.value = TailscaleStatus(TailscaleState.STOPPED, error = error.message)
            return@withLock
        }
        registerNetworkCallbackLocked(b)
        if (pollJob?.isActive != true) {
            pollJob = scope.launch { poll(b) }
        }
    }

    private suspend fun stop() = lifecycle.withLock {
        val b = backend ?: return@withLock
        withContext(dispatchers.io) { b.stop() }
        stopPollingLocked()
        _status.value = TailscaleStatus.STOPPED
    }

    private fun stopPollingLocked() {
        pollJob?.cancel()
        pollJob = null
        networkCallback?.let { cb ->
            runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    private suspend fun poll(b: TailscaleBackend) {
        while (scope.isActive) {
            val next = runCatching { TailscaleStatus.parse(b.statusJson()) }
                .getOrElse { TailscaleStatus(TailscaleState.STARTING, error = it.message) }
            _status.value = next
            delay(if (next.state == TailscaleState.RUNNING) POLL_RUNNING_MS else POLL_STARTING_MS)
        }
    }

    private fun registerNetworkCallbackLocked(b: TailscaleBackend) {
        if (networkCallback != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                linkProperties.interfaceName?.let { name -> runCatching { b.networkChanged(name) } }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onSuccess { networkCallback = cb }
            .onFailure { Timber.w(it, "Could not watch default network") }
    }

    private fun stateDir(): File = File(context.filesDir, "tailscale")

    companion object {
        const val PREF_ENABLED = "tailscaleEnabled"
        const val PREF_HOSTNAME = "tailscaleHostname"

        private const val START_WAIT_MS = 10_000L
        private const val DIAL_TIMEOUT_MS = 30_000
        private const val POLL_RUNNING_MS = 5_000L
        private const val POLL_STARTING_MS = 1_000L

        fun defaultHostname(): String = sanitizeHostname("connectbot-${Build.MODEL}")

        /** DNS label rules: lowercase letters, digits and dashes, at most 63 characters. */
        fun sanitizeHostname(input: String): String {
            val cleaned = input.lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9-]+"), "-")
                .replace(Regex("-+"), "-")
                .trim('-')
                .take(63)
                .trim('-')
            return cleaned.ifEmpty { "connectbot" }
        }
    }
}
