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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.connectbot.R
import org.connectbot.tailscale.TailscalePeer
import org.connectbot.tailscale.TailscaleState

@Composable
fun TailscaleScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TailscaleViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    TailscaleScreenContent(
        uiState = uiState,
        onNavigateBack = onNavigateBack,
        onEnabledChange = viewModel::setEnabled,
        onHostnameChange = viewModel::updateHostname,
        onAuthKeyChange = viewModel::updateAuthKey,
        onLogout = viewModel::logout,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TailscaleScreenContent(
    uiState: TailscaleUiState,
    onNavigateBack: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onHostnameChange: (String) -> Unit,
    onAuthKeyChange: (String) -> Unit,
    onLogout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmLogout by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    val status = uiState.status

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            text = { Text(stringResource(R.string.tailscale_logout_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    onLogout()
                }) { Text(stringResource(R.string.button_remove)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLogout = false }) { Text(stringResource(R.string.button_cancel)) }
            },
        )
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.pref_tailscale_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.button_navigate_up))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.tailscale_enable)) },
                    supportingContent = { Text(stringResource(R.string.tailscale_enable_summary)) },
                    trailingContent = {
                        Switch(
                            checked = uiState.enabled,
                            enabled = uiState.available && !uiState.busy,
                            onCheckedChange = onEnabledChange,
                        )
                    },
                )
                HorizontalDivider()
            }

            if (uiState.available && uiState.canEditIdentity) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = uiState.hostname,
                            onValueChange = onHostnameChange,
                            label = { Text(stringResource(R.string.tailscale_hostname)) },
                            singleLine = true,
                            enabled = !uiState.enabled,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = uiState.authKey,
                            onValueChange = onAuthKeyChange,
                            label = { Text(stringResource(R.string.tailscale_auth_key)) },
                            supportingText = { Text(stringResource(R.string.tailscale_auth_key_hint)) },
                            singleLine = true,
                            enabled = !uiState.enabled,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.tailscale_status)) },
                    supportingContent = {
                        Column {
                            Text(stringResource(stateLabel(status.state)))
                            status.error?.let {
                                Text(
                                    stringResource(R.string.tailscale_error, it),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    },
                )
                val authUrl = status.authUrl
                if (status.state == TailscaleState.NEEDS_LOGIN && authUrl != null) {
                    Button(
                        onClick = { uriHandler.openUri(authUrl) },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) { Text(stringResource(R.string.tailscale_login)) }
                }
            }

            status.self?.takeIf { status.state == TailscaleState.RUNNING }?.let { self ->
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.tailscale_self)) },
                        supportingContent = {
                            Column {
                                Text(self.dnsName.ifEmpty { self.name })
                                Text(self.ips.joinToString())
                                status.tailnet?.let { Text("${stringResource(R.string.tailscale_tailnet)}: $it") }
                            }
                        },
                    )
                }
            }

            if (status.state == TailscaleState.RUNNING) {
                item {
                    Text(
                        stringResource(R.string.tailscale_hint_hosts),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    HorizontalDivider()
                    Text(
                        stringResource(R.string.tailscale_peers),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp),
                    )
                }
                items(status.peers, key = { it.dnsName.ifEmpty { it.name } }) { peer ->
                    PeerItem(peer)
                }
            }

            if (uiState.enabled && status.state == TailscaleState.RUNNING) {
                item {
                    OutlinedButton(
                        onClick = { confirmLogout = true },
                        enabled = !uiState.busy,
                        modifier = Modifier.padding(16.dp),
                    ) { Text(stringResource(R.string.tailscale_logout)) }
                }
            }
        }
    }
}

@Composable
private fun PeerItem(peer: TailscalePeer) {
    val offline = stringResource(R.string.tailscale_peer_offline)
    ListItem(
        headlineContent = { Text(if (peer.online) peer.name else "${peer.name} · $offline") },
        supportingContent = { Text(peer.ips.firstOrNull { '.' in it } ?: peer.ips.firstOrNull().orEmpty()) },
        trailingContent = { Text(peer.os, style = MaterialTheme.typography.bodySmall) },
    )
}

private fun stateLabel(state: TailscaleState): Int = when (state) {
    TailscaleState.UNAVAILABLE -> R.string.tailscale_state_unavailable
    TailscaleState.STOPPED -> R.string.tailscale_state_stopped
    TailscaleState.STARTING -> R.string.tailscale_state_starting
    TailscaleState.NEEDS_LOGIN -> R.string.tailscale_state_needs_login
    TailscaleState.NEEDS_MACHINE_AUTH -> R.string.tailscale_state_needs_machine_auth
    TailscaleState.RUNNING -> R.string.tailscale_state_running
}
