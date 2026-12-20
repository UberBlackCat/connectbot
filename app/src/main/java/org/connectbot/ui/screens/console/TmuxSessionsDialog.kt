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

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.connectbot.R
import org.connectbot.tmux.TmuxSessionId
import org.connectbot.tmux.TmuxSessionInfo
import org.connectbot.ui.components.FocusableAlertDialog

internal object TmuxSessionsDialogTestTags {
    const val NAME_FIELD = "tmux_session_name_field"

    fun row(session: TmuxSessionId) = "tmux_session_$session"

    fun actions(session: TmuxSessionId) = "tmux_session_actions_$session"
}

/**
 * The sessions on the tmux server of the current host, [sessions] null while they are
 * listed. Each row names the session, its windows, whether another client is attached and
 * when it was last used; the session the connection shows is marked. Tapping a row hands
 * its session to [onSwitch]; its menu offers to rename or kill it.
 *
 * @param now wall-clock time the "... ago" texts count from
 */
@Composable
internal fun TmuxSessionsDialog(
    sessions: List<TmuxSessionInfo>?,
    now: Long,
    onDismiss: () -> Unit,
    onSwitch: (TmuxSessionInfo) -> Unit,
    onNewSession: () -> Unit,
    onRename: (TmuxSessionInfo) -> Unit,
    onKill: (TmuxSessionInfo) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.console_tmux_sessions_title)) },
        text = {
            if (sessions == null) {
                Box(Modifier.fillMaxWidth()) {
                    CircularProgressIndicator()
                }
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                    items(sessions, key = { it.id.value }) { session ->
                        TmuxSessionRow(
                            session = session,
                            now = now,
                            onSwitch = { onSwitch(session) },
                            onRename = { onRename(session) },
                            onKill = { onKill(session) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.button_close))
            }
        },
        dismissButton = {
            TextButton(onClick = onNewSession) {
                Text(stringResource(R.string.console_tmux_new_session))
            }
        },
    )
}

@Composable
private fun TmuxSessionRow(
    session: TmuxSessionInfo,
    now: Long,
    onSwitch: () -> Unit,
    onRename: () -> Unit,
    onKill: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val windows = pluralStringResource(R.plurals.console_tmux_session_windows, session.windows, session.windows)
    val activityMillis = session.lastActivitySeconds * 1000
    // The server's clock may run ahead of the phone's.
    val used = DateUtils.getRelativeTimeSpanString(activityMillis, now.coerceAtLeast(activityMillis), DateUtils.SECOND_IN_MILLIS).toString()
    val details = if (session.otherClients > 0) {
        stringResource(R.string.console_tmux_session_details_attached, windows, used)
    } else {
        stringResource(R.string.console_tmux_session_details, windows, used)
    }
    ListItem(
        leadingContent = {
            if (session.current) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = stringResource(R.string.console_tmux_session_current),
                    tint = MaterialTheme.colorScheme.primary,
                )
            } else {
                Spacer(Modifier.size(24.dp))
            }
        },
        headlineContent = {
            Text(
                session.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (session.current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        },
        supportingContent = { Text(details) },
        trailingContent = {
            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.testTag(TmuxSessionsDialogTestTags.actions(session.id)),
                ) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.console_tmux_session_actions))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.console_tmux_rename_session)) },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.console_tmux_kill_session)) },
                        onClick = {
                            menuOpen = false
                            onKill()
                        },
                    )
                }
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = stringResource(R.string.console_tmux_switch_to_session), onClick = onSwitch)
            .testTag(TmuxSessionsDialogTestTags.row(session.id)),
    )
}

/**
 * Asks for the name of a new tmux session, or with [session] for the new name of that
 * session, starting from its current one, all selected so that typing replaces it. The
 * name is confirmed only as tmux keeps it, see [isValidTmuxSessionName].
 */
@Composable
internal fun TmuxSessionNameDialog(
    session: TmuxSessionInfo?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember(session?.id) {
        val initial = tmuxWindowNameInput(session?.name.orEmpty())
        mutableStateOf(TextFieldValue(initial, selection = TextRange(0, initial.length)))
    }
    val valid = isValidTmuxSessionName(name.text)
    val confirm = { if (valid) onConfirm(name.text) }
    FocusableAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (session == null) R.string.console_tmux_new_session_title else R.string.console_tmux_rename_session_title))
        },
        confirmButton = {
            TextButton(onClick = confirm, enabled = valid) {
                Text(stringResource(if (session == null) R.string.console_tmux_new_session_confirm else R.string.console_tmux_rename_session_confirm))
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
            // An empty field is not an error yet; a separator the user typed is.
            isError = name.text.isNotEmpty() && !valid,
            supportingText = { Text(stringResource(R.string.console_tmux_session_name_hint)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { confirm() }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .testTag(TmuxSessionsDialogTestTags.NAME_FIELD),
        )
    }
}

/**
 * Asks before [session] is killed on the server, which ends the programs running in it;
 * when it is the [last] session, also that the connection ends with it.
 */
@Composable
internal fun TmuxKillSessionDialog(
    session: TmuxSessionInfo,
    last: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Text(
                stringResource(
                    if (last) R.string.console_tmux_kill_last_session_confirm else R.string.console_tmux_kill_session_confirm,
                    session.name,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.console_tmux_kill_session_button))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.button_cancel))
            }
        },
    )
}
