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

import org.json.JSONArray
import org.json.JSONObject

enum class TailscaleState {
    UNAVAILABLE,
    STOPPED,
    STARTING,
    NEEDS_LOGIN,
    NEEDS_MACHINE_AUTH,
    RUNNING,
    ;

    companion object {
        fun fromBackend(value: String): TailscaleState = when (value) {
            "Stopped" -> STOPPED
            "NeedsLogin" -> NEEDS_LOGIN
            "NeedsMachineAuth" -> NEEDS_MACHINE_AUTH
            "Running" -> RUNNING
            else -> STARTING
        }
    }
}

data class TailscalePeer(
    val name: String,
    val dnsName: String,
    val os: String,
    val ips: List<String>,
    val online: Boolean,
)

data class TailscaleStatus(
    val state: TailscaleState,
    val authUrl: String? = null,
    val error: String? = null,
    val self: TailscalePeer? = null,
    val tailnet: String? = null,
    val peers: List<TailscalePeer> = emptyList(),
) {
    companion object {
        val UNAVAILABLE = TailscaleStatus(TailscaleState.UNAVAILABLE)
        val STOPPED = TailscaleStatus(TailscaleState.STOPPED)

        /** Parses the JSON from tsbridge.StatusJSON. */
        fun parse(json: String): TailscaleStatus {
            val obj = JSONObject(json)
            val peers = obj.optJSONArray("peers")?.let { arr ->
                (0 until arr.length()).map { parsePeer(arr.getJSONObject(it)) }
            }.orEmpty()
            return TailscaleStatus(
                state = TailscaleState.fromBackend(obj.optString("state")),
                authUrl = obj.optString("authUrl").ifEmpty { null },
                error = obj.optString("error").ifEmpty { null },
                self = obj.optJSONObject("self")?.let(::parsePeer),
                tailnet = obj.optString("tailnet").ifEmpty { null },
                peers = peers.sortedWith(compareByDescending<TailscalePeer> { it.online }.thenBy { it.name }),
            )
        }

        private fun parsePeer(obj: JSONObject) = TailscalePeer(
            name = obj.optString("name"),
            dnsName = obj.optString("dnsName"),
            os = obj.optString("os"),
            ips = obj.optJSONArray("ips").strings(),
            online = obj.optBoolean("online"),
        )

        private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }
    }
}
