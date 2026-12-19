/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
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

package org.connectbot.ui.components

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.connectbot.R
import org.connectbot.terminal.TerminalUrl
import org.connectbot.terminal.TerminalUrlSource

/**
 * Orders scanned URLs for the list: the terminal reports them from the top of the
 * scrollback down, the list shows the most recent (lowest on screen) first. A URL
 * found more than once is listed once, at its most recent position.
 */
internal fun newestUrlsFirst(urls: List<TerminalUrl>): List<TerminalUrl> = urls.asReversed().distinctBy { it.url }

/**
 * The URLs of the shown terminal, most recent first. A tap opens a URL through
 * [onUrlClick]; a long press offers [onCopyUrl] and [onShareUrl]. Each of them
 * closes the dialog.
 *
 * @param urls the URLs in the order the terminal reports them, see [newestUrlsFirst]
 */
@Composable
fun UrlScanDialog(
    urls: List<TerminalUrl>,
    onDismiss: () -> Unit,
    onUrlClick: (String) -> Unit,
    onCopyUrl: (String) -> Unit = {},
    onShareUrl: (String) -> Unit = {},
) {
    val rows = remember(urls) { newestUrlsFirst(urls) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.console_menu_urlscan)) },
        text = {
            if (rows.isEmpty()) {
                Text(
                    text = stringResource(R.string.empty_urls_message),
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                LazyColumn {
                    items(rows, key = { it.url }) { url ->
                        UrlRow(
                            url = url,
                            onClick = {
                                onUrlClick(url.url)
                                onDismiss()
                            },
                            onCopy = {
                                onCopyUrl(url.url)
                                onDismiss()
                            },
                            onShare = {
                                onShareUrl(url.url)
                                onDismiss()
                            },
                        )
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.button_close))
            }
        },
    )
}

@Composable
private fun UrlRow(
    url: TerminalUrl,
    onClick: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }
    Box {
        ListItem(
            supportingContent = {
                Text(
                    stringResource(
                        when (url.source) {
                            TerminalUrlSource.Osc8 -> R.string.url_scan_source_osc8
                            TerminalUrlSource.AutoDetected -> R.string.url_scan_source_detected
                        },
                    ),
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onLongClickLabel = stringResource(R.string.url_scan_link_options),
                    onLongClick = { showMenu = true },
                    onClick = onClick,
                ),
        ) { Text(url.url) }
        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.url_scan_copy_link)) },
                onClick = {
                    showMenu = false
                    onCopy()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.url_scan_share_link)) },
                onClick = {
                    showMenu = false
                    onShare()
                },
            )
        }
    }
}
