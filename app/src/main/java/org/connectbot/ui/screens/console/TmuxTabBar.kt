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

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.connectbot.R
import org.connectbot.tmux.TmuxWindow
import org.connectbot.tmux.TmuxWindowActivity
import org.connectbot.tmux.TmuxWindowId
import org.connectbot.ui.components.FocusableAlertDialog

internal object TmuxTabBarTestTags {
    const val TAB_BAR = "tmux_tab_bar"
    const val RENAME_FIELD = "tmux_rename_field"
    const val PREFIX_CHIP = "tmux_prefix_chip"

    fun tab(window: TmuxWindowId) = "tmux_tab_$window"

    fun mark(window: TmuxWindowId) = "tmux_tab_mark_$window"
}

/**
 * One tab per window of the tmux session on the current host, in tmux index order,
 * and a button for a new window. A tab names the window's directory from
 * [directories] when its shell reported one, and is marked from [marks] when its
 * window had output or rang the bell while it was not shown. A long press on a tab
 * offers to rename or close its window. While [prefixPending], a chip says that the
 * tmux prefix was typed and the next key goes to it.
 */
@Composable
internal fun TmuxTabBar(
    windows: List<TmuxWindow>,
    selectedWindow: TmuxWindowId?,
    menuWindow: TmuxWindowId?,
    onSelectWindow: (TmuxWindowId) -> Unit,
    onMenuWindowChange: (TmuxWindowId?) -> Unit,
    onRenameWindowRequest: (TmuxWindow) -> Unit,
    onCloseWindowRequest: (TmuxWindow) -> Unit,
    onNewWindow: () -> Unit,
    modifier: Modifier = Modifier,
    directories: Map<TmuxWindowId, String> = emptyMap(),
    marks: Map<TmuxWindowId, TmuxWindowActivity> = emptyMap(),
    prefixPending: Boolean = false,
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
                                mark = marks[window.id],
                                selected = window.id == selectedWindow,
                                onClick = { onSelectWindow(window.id) },
                                onLongClick = { onMenuWindowChange(window.id) },
                            )
                            DropdownMenu(
                                expanded = menuWindow == window.id,
                                onDismissRequest = { onMenuWindowChange(null) },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.console_tmux_rename_window)) },
                                    onClick = {
                                        onMenuWindowChange(null)
                                        onRenameWindowRequest(window)
                                    },
                                )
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
            if (prefixPending) TmuxPrefixChip()
            IconButton(onClick = onNewWindow) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.console_tmux_new_window))
            }
        }
    }
}

/** Shown while the tmux prefix waits for the key after it; the next key clears it. */
@Composable
private fun TmuxPrefixChip() {
    val description = stringResource(R.string.console_tmux_prefix_pending_description)
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .padding(start = 8.dp)
            .semantics { contentDescription = description }
            .testTag(TmuxTabBarTestTags.PREFIX_CHIP),
    ) {
        Text(
            text = stringResource(R.string.console_tmux_prefix_pending),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun TmuxTab(
    window: TmuxWindow,
    directory: String?,
    mark: TmuxWindowActivity?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .heightIn(min = 40.dp)
            .combinedClickable(
                role = Role.Tab,
                onLongClickLabel = stringResource(R.string.console_tmux_window_actions),
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp)
            .testTag(TmuxTabBarTestTags.tab(window.id)),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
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
            if (mark != null) TmuxTabMark(mark, Modifier.padding(start = 6.dp).testTag(TmuxTabBarTestTags.mark(window.id)))
        }
    }
}

/** A dot for new output, or a bell when the window rang, beside a tab's label. */
@Composable
private fun TmuxTabMark(mark: TmuxWindowActivity, modifier: Modifier = Modifier) {
    when (mark) {
        TmuxWindowActivity.BELL -> Icon(
            imageVector = Icons.Default.Notifications,
            contentDescription = stringResource(R.string.console_tmux_tab_bell),
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = modifier.size(14.dp),
        )

        TmuxWindowActivity.OUTPUT -> {
            val description = stringResource(R.string.console_tmux_tab_new_output)
            Box(
                modifier = modifier
                    .size(6.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                    .semantics { contentDescription = description },
            )
        }
    }
}

/**
 * Asks for a new name of [window], starting from its current one, all selected so that
 * typing replaces it. [onConfirm] gets the text as entered; an empty name lets tmux
 * name the window after its program again.
 */
@Composable
internal fun TmuxRenameWindowDialog(
    window: TmuxWindow,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember(window.id) {
        val initial = tmuxWindowNameInput(window.name)
        mutableStateOf(TextFieldValue(initial, selection = TextRange(0, initial.length)))
    }
    FocusableAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.console_tmux_rename_window_title)) },
        confirmButton = {
            TextButton(onClick = { onConfirm(name.text) }) {
                Text(stringResource(R.string.console_tmux_rename_window_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.button_cancel))
            }
        },
    ) { focusRequester ->
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.copy(text = tmuxWindowNameInput(it.text)) },
            singleLine = true,
            supportingText = { Text(stringResource(R.string.console_tmux_rename_window_hint)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onConfirm(name.text) }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .testTag(TmuxTabBarTestTags.RENAME_FIELD),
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
