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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.connectbot.R
import org.connectbot.service.ConnectionNotifier
import org.connectbot.shellintegration.ShellCommand

internal object FailedCommandsDialogTestTags {
    fun row(index: Int) = "failed_command_$index"
}

/**
 * The recent failed commands of the shown terminal, newest first. Tapping a command
 * hands its text to [onCopyCommand]; it is never typed into the terminal.
 *
 * @param now wall-clock time the "ended ... ago" texts count from
 */
@Composable
internal fun FailedCommandsDialog(
    commands: List<ShellCommand>,
    now: Long,
    onDismiss: () -> Unit,
    onCopyCommand: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.console_menu_failed_commands)) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                itemsIndexed(commands) { index, command ->
                    FailedCommandRow(
                        command = command,
                        now = now,
                        onCopyCommand = onCopyCommand,
                        modifier = Modifier.testTag(FailedCommandsDialogTestTags.row(index)),
                    )
                    HorizontalDivider()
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
private fun FailedCommandRow(
    command: ShellCommand,
    now: Long,
    onCopyCommand: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val text = command.text?.takeIf { it.isNotBlank() }
    val copyLabel = stringResource(R.string.console_failed_command_copy)
    val ended = command.finishedAt ?: now
    val details = stringResource(
        R.string.console_failed_command_details,
        command.exitCode ?: 0,
        ConnectionNotifier.formatDuration(command.durationMillis ?: 0L),
        DateUtils.getRelativeTimeSpanString(ended, now.coerceAtLeast(ended), DateUtils.SECOND_IN_MILLIS).toString(),
    )
    ListItem(
        supportingContent = { Text(details) },
        modifier = modifier
            .fillMaxWidth()
            .then(if (text != null) Modifier.clickable(onClickLabel = copyLabel) { onCopyCommand(text) } else Modifier),
    ) {
        Text(
            text = text ?: stringResource(R.string.console_failed_command_unnamed),
            fontFamily = if (text != null) FontFamily.Monospace else null,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
