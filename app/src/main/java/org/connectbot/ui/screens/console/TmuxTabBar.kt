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

package org.connectbot.ui.screens.console

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.connectbot.R
import org.connectbot.tmux.TmuxWindow
import org.connectbot.tmux.TmuxWindowId

internal object TmuxTabBarTestTags {
    const val TAB_BAR = "tmux_tab_bar"

    fun tab(window: TmuxWindowId) = "tmux_tab_$window"
}

/**
 * One tab per window of the tmux session on the current host, in tmux index order,
 * and a button for a new window. A tab names the window's directory from
 * [directories] when its shell reported one. A long press on a tab offers to close
 * its window.
 */
@Composable
internal fun TmuxTabBar(
    windows: List<TmuxWindow>,
    selectedWindow: TmuxWindowId?,
    menuWindow: TmuxWindowId?,
    onSelectWindow: (TmuxWindowId) -> Unit,
    onMenuWindowChange: (TmuxWindowId?) -> Unit,
    onCloseWindowRequest: (TmuxWindow) -> Unit,
    onNewWindow: () -> Unit,
    modifier: Modifier = Modifier,
    directories: Map<TmuxWindowId, String> = emptyMap(),
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(TmuxTabBarTestTags.TAB_BAR),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val selectedIndex = windows.indexOfFirst { it.id == selectedWindow }
            if (windows.isEmpty()) {
                Spacer(Modifier.weight(1f))
            } else {
                PrimaryScrollableTabRow(
                    selectedTabIndex = selectedIndex.coerceAtLeast(0),
                    edgePadding = 0.dp,
                    divider = {},
                    modifier = Modifier.weight(1f),
                ) {
                    windows.forEach { window ->
                        Box {
                            TmuxTab(
                                window = window,
                                directory = directories[window.id],
                                selected = window.id == selectedWindow,
                                onClick = { onSelectWindow(window.id) },
                                onLongClick = { onMenuWindowChange(window.id) },
                            )
                            DropdownMenu(
                                expanded = menuWindow == window.id,
                                onDismissRequest = { onMenuWindowChange(null) },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.console_tmux_close_window)) },
                                    onClick = {
                                        onMenuWindowChange(null)
                                        onCloseWindowRequest(window)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            IconButton(onClick = onNewWindow) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.console_tmux_new_window))
            }
        }
    }
}

@Composable
private fun TmuxTab(
    window: TmuxWindow,
    directory: String?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .heightIn(min = 40.dp)
            .combinedClickable(
                role = Role.Tab,
                onLongClickLabel = stringResource(R.string.console_tmux_close_window),
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp)
            .testTag(TmuxTabBarTestTags.tab(window.id)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (directory == null) {
                stringResource(R.string.console_tmux_tab_label, window.index, window.name)
            } else {
                stringResource(R.string.console_tmux_tab_label_with_directory, window.index, window.name, directory)
            },
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 160.dp),
        )
    }
}

/** Asks before [window] is killed on the server, which ends the programs running in it. */
@Composable
internal fun TmuxCloseWindowDialog(
    window: TmuxWindow,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(R.string.console_tmux_close_window_confirm, window.name)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.button_close))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.button_cancel))
            }
        },
    )
}
