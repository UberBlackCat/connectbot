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

package org.connectbot.ui.screens.tailscale

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.connectbot.tailscale.TailscaleManager
import org.connectbot.tailscale.TailscaleState
import org.connectbot.tailscale.TailscaleStatus
import javax.inject.Inject

data class TailscaleUiState(
    val available: Boolean,
    val enabled: Boolean,
    val hostname: String,
    val authKey: String = "",
    val busy: Boolean = false,
    val status: TailscaleStatus = TailscaleStatus.STOPPED,
) {
    /** The name only applies to a new node, so it is locked once signed in. */
    val canEditIdentity: Boolean
        get() = !enabled || status.state == TailscaleState.NEEDS_LOGIN || status.state == TailscaleState.STOPPED
}

@HiltViewModel
class TailscaleViewModel @Inject constructor(
    private val manager: TailscaleManager,
) : ViewModel() {
    private val form = MutableStateFlow(
        TailscaleUiState(
            available = manager.isAvailable,
            enabled = manager.isEnabled,
            hostname = manager.hostname,
        ),
    )

    val uiState: StateFlow<TailscaleUiState> = combine(form, manager.status) { f, status ->
        f.copy(status = if (f.available) status else TailscaleStatus.UNAVAILABLE)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), form.value)

    fun updateHostname(value: String) = form.update { it.copy(hostname = value) }

    fun updateAuthKey(value: String) = form.update { it.copy(authKey = value) }

    fun setEnabled(enabled: Boolean) {
        val current = form.value
        form.update { it.copy(enabled = enabled, busy = true) }
        viewModelScope.launch {
            if (enabled) {
                manager.enable(current.hostname, current.authKey)
            } else {
                manager.disable()
            }
            form.update { it.copy(busy = false, authKey = "", hostname = manager.hostname) }
        }
    }

    fun logout() {
        form.update { it.copy(busy = true) }
        viewModelScope.launch {
            manager.logout()
            manager.disable()
            form.update { it.copy(busy = false, enabled = false) }
        }
    }
}
