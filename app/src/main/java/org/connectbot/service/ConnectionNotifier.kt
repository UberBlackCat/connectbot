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

package org.connectbot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import androidx.annotation.WorkerThread
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.connectbot.R
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.shellintegration.ShellCommand
import org.connectbot.tmux.TmuxSessionId
import org.connectbot.tmux.TmuxWindowId
import org.connectbot.ui.MainActivity
import timber.log.Timber
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Immutable connection data; notification work never accesses a live transport. */
data class NotificationSession(
    val id: String,
    val host: Host,
    val connected: Boolean,
    val connecting: Boolean = false,
    val uri: Uri = host.getUri(),
)

/** What [ConnectionNotifier] needs to know of a posted notification. */
internal data class PostedNotification(val id: Int, val tag: String?, val group: String?)

/** Serializes notification state and Android IPC on the injected I/O dispatcher. */
@Singleton
class ConnectionNotifier @Inject constructor(dispatchers: CoroutineDispatchers) {
    /** A bell ([reason] null) or a lost connection; a bell in a tmux window names [tmuxWindow] of [tmuxSession]. */
    private data class Notice(
        val session: NotificationSession,
        val reason: DisconnectReason?,
        val time: Long,
        val tmuxWindow: TmuxWindowId? = null,
        val tmuxSession: TmuxSessionId? = null,
    )

    private val work = Channel<() -> Unit>(Channel.UNLIMITED)
    private var sessions = emptyList<NotificationSession>()
    private val notices = linkedMapOf<String, Notice>()
    private val muted = mutableSetOf<String>()
    private var foreground = false
    private var commandNotifications = 0L
    private var restored = false

    init {
        CoroutineScope(SupervisorJob() + dispatchers.io).launch {
            for (operation in work) {
                try {
                    operation()
                } catch (e: SecurityException) {
                    // Notification permission may be revoked while sessions are active.
                    Timber.w(e, "Notification permission unavailable")
                } catch (e: IllegalArgumentException) {
                    Timber.w(e, "Unable to update notification")
                }
            }
        }
    }

    private fun enqueue(context: Context, onComplete: () -> Unit = {}, operation: () -> Unit) {
        work.trySend {
            try {
                restoreNotices(context)
                operation()
            } finally {
                onComplete()
            }
        }
    }

    private fun restoreNotices(context: Context) {
        if (restored) return
        // Posted alerts outlive the service and may also outlive this process.
        manager(context).activeNotifications.filter { it.id == ACTIVITY_NOTIFICATION && it.tag != null }.forEach { posted ->
            val extras = posted.notification.extras
            val uri = extras.getString(EXTRA_HOST_URI) ?: return@forEach
            val session = NotificationSession(
                id = posted.tag,
                host = Host(id = UUID.fromString(extras.getString(EXTRA_HOST_ID)), nickname = extras.getString(EXTRA_HOST_NAME).orEmpty()),
                connected = false,
                uri = uri.toUri(),
            )
            val reason = extras.getString(EXTRA_REASON)?.let { name -> DisconnectReason.entries.find { it.name == name } }
            notices[session.id] = Notice(session, reason, posted.notification.`when`)
        }
        // Retire the previous implementation's single, untagged bell notification.
        manager(context).cancel(ACTIVITY_NOTIFICATION)
        restored = true
    }

    private fun manager(context: Context) = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun builder(context: Context, channel: String): NotificationCompat.Builder {
        val priority = when (channel) {
            SESSION_CHANNEL -> NotificationCompat.PRIORITY_LOW
            ATTENTION_CHANNEL, COMMAND_CHANNEL -> NotificationCompat.PRIORITY_DEFAULT
            else -> NotificationCompat.PRIORITY_HIGH
        }
        createNotificationChannel(context, channel)
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.notification_icon)
            .setPriority(priority)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setGroup(GROUP)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
    }

    private fun actionIntent(context: Context, action: String, id: String = ""): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, NotificationActionReceiver::class.java).apply {
            this.action = action
            data = Uri.Builder().scheme("connectbot-notification").authority(action).appendPath(id).build()
            putExtra(EXTRA_SESSION_ID, id)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openIntent(
        context: Context,
        session: NotificationSession,
        reconnect: Boolean = false,
        tmuxWindow: TmuxWindowId? = null,
        tmuxSession: TmuxSessionId? = null,
    ): PendingIntent = PendingIntent.getActivity(
        context,
        if (reconnect) 1 else 0,
        Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = session.uri
            // Categories distinguish sessions even when their connection URIs are identical.
            addCategory("org.connectbot.session.${session.id}")
            putExtra(EXTRA_SESSION_ID, session.id)
            putExtra(EXTRA_RECONNECT, reconnect)
            if (tmuxWindow != null) {
                // Extras do not tell pending intents apart; the windows of one session need their own.
                addCategory("org.connectbot.tmux.window.$tmuxWindow")
                putExtra(EXTRA_TMUX_WINDOW, tmuxWindow.value)
                if (tmuxSession != null) {
                    addCategory("org.connectbot.tmux.session.$tmuxSession")
                    putExtra(EXTRA_TMUX_SESSION, tmuxSession.value)
                }
            }
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun summaryText(context: Context): String {
        val count = sessions.count { it.connected }
        val connected = context.resources.getQuantityString(R.plurals.notification_connected_sessions, count, count)
        if (notices.isEmpty()) return connected
        val attention = context.resources.getQuantityString(R.plurals.notification_attention_sessions, notices.size, notices.size)
        return context.getString(R.string.notification_summary, connected, attention)
    }

    private fun publicVersion(context: Context): Notification = NotificationCompat.Builder(context, SESSION_CHANNEL)
        .setSmallIcon(R.drawable.notification_icon)
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText(summaryText(context))
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .build()

    private fun eventText(context: Context, notice: Notice): String = notice.reason?.let {
        context.getString(it.descriptionResource())
    } ?: context.getString(R.string.notification_bell)

    private fun summary(context: Context): Notification {
        val title = summaryText(context)
        val connected = sessions.filter { it.connected }.sortedBy { it.host.nickname }
        val serverNames = connected.take(3).joinToString(", ") { it.host.nickname }
        val text = if (connected.size > 3) {
            val remaining = connected.size - 3
            context.getString(
                R.string.notification_summary,
                serverNames,
                context.resources.getQuantityString(R.plurals.notification_more_sessions, remaining, remaining),
            )
        } else {
            serverNames.takeIf { it.isNotEmpty() }
        }
        val style = NotificationCompat.InboxStyle().setBigContentTitle(title)
        val rows = sessions.associateBy { it.id }.toMutableMap()
        notices.values.forEach { rows.putIfAbsent(it.session.id, it.session) }
        rows.values.sortedWith(
            compareByDescending<NotificationSession> { notices.containsKey(it.id) }
                .thenByDescending { notices[it.id]?.time ?: 0L }
                .thenBy { it.host.nickname },
        ).take(6).forEach { session ->
            val notice = notices[session.id]
            val status = context.getString(
                when {
                    session.connected -> R.string.notification_connected
                    session.connecting -> R.string.notification_connecting
                    else -> R.string.notification_disconnected
                },
            )
            val detail = if (notice != null) {
                context.getString(
                    R.string.notification_event_time,
                    context.getString(R.string.notification_summary, status, eventText(context, notice)),
                    DateFormat.getTimeFormat(context).format(Date(notice.time)),
                )
            } else {
                status
            }
            style.addLine(context.getString(R.string.notification_session_detail, session.host.nickname, detail))
        }
        if (rows.size > 6) {
            val remaining = rows.size - 6
            style.setSummaryText(context.resources.getQuantityString(R.plurals.notification_more_sessions, remaining, remaining))
        }
        val result = builder(context, if (notices.isEmpty()) SESSION_CHANNEL else ATTENTION_CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(style)
            .setOngoing(foreground)
            .setWhen(0)
            .setSilent(notices.isEmpty())
            .setGroupSummary(true)
            .setPublicVersion(publicVersion(context))
            .setDeleteIntent(actionIntent(context, ACTION_SEEN_ALL))
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    ONLINE_NOTIFICATION,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        if (foreground) {
            result.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                context.getString(R.string.list_host_disconnect),
                PendingIntent.getActivity(
                    context,
                    3,
                    Intent(context, MainActivity::class.java).setAction(MainActivity.DISCONNECT_ACTION),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        }
        return result.build()
    }

    private fun postNotice(context: Context, notice: Notice) {
        val session = notice.session
        val result = builder(context, if (notice.reason == null) BELL_CHANNEL else LOSS_CHANNEL)
            .setContentTitle(session.host.nickname)
            .setContentText(eventText(context, notice))
            .setStyle(NotificationCompat.BigTextStyle().bigText(eventText(context, notice)))
            .setWhen(notice.time)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setPublicVersion(publicVersion(context))
            .setContentIntent(openIntent(context, session, tmuxWindow = notice.tmuxWindow, tmuxSession = notice.tmuxSession))
            .setDeleteIntent(actionIntent(context, ACTION_SEEN, session.id))
            .addExtras(
                Bundle().apply {
                    putString(EXTRA_HOST_ID, session.host.id.toString())
                    putString(EXTRA_HOST_NAME, session.host.nickname)
                    putString(EXTRA_HOST_URI, session.uri.toString())
                    putString(EXTRA_REASON, notice.reason?.name)
                },
            )
            .addAction(0, context.getString(R.string.notification_mark_seen), actionIntent(context, ACTION_SEEN, session.id))
        if (notice.reason == null) {
            result.addAction(0, context.getString(R.string.notification_mute_bells), actionIntent(context, ACTION_MUTE, session.id))
        } else {
            result.addAction(0, context.getString(R.string.console_menu_reconnect), openIntent(context, session, reconnect = true))
        }
        manager(context).notify(session.id, ACTIVITY_NOTIFICATION, result.build())
    }

    private fun refresh(context: Context) {
        notices.values.forEach { postNotice(context, it) }
        if (foreground || notices.isNotEmpty()) {
            manager(context).notify(ONLINE_NOTIFICATION, summary(context))
        } else {
            manager(context).cancel(ONLINE_NOTIFICATION)
        }
    }

    private fun clearNotice(context: Context, id: String) {
        notices.remove(id)
        manager(context).cancel(id, ACTIVITY_NOTIFICATION)
    }

    private fun replaceSessions(context: Context, current: List<NotificationSession>) {
        // A new connection attempt to the same host gets a new identity and fresh mute/attention state.
        val replaced = notices.values.filter { notice ->
            current.any { it.host.id == notice.session.host.id && it.id != notice.session.id }
        }.map { it.session.id }
        replaced.forEach { clearNotice(context, it) }
        sessions = current
        muted.retainAll(current.map { it.id }.toSet())
    }

    fun updateSessions(context: Context, current: List<NotificationSession>) = enqueue(context) {
        replaceSessions(context, current)
        refresh(context)
    }

    /**
     * Posts the bell notice of [session], or brings it up to date; tapping it opens the host's
     * console and, for a bell in [tmuxWindow] of [tmuxSession], the window that rang last.
     */
    fun showActivityNotification(
        context: Context,
        session: NotificationSession,
        tmuxWindow: TmuxWindowId? = null,
        tmuxSession: TmuxSessionId? = null,
    ) = enqueue(context) {
        if (session.id !in muted && sessions.any { it.id == session.id && it.connected } && notices[session.id]?.reason == null) {
            val notice = Notice(session, null, System.currentTimeMillis(), tmuxWindow, tmuxSession)
            notices[session.id] = notice
            refresh(context)
        }
    }

    fun sessionEnded(context: Context, session: NotificationSession, reason: DisconnectReason, alert: Boolean) = enqueue(context) {
        clearNotice(context, session.id)
        muted.remove(session.id)
        sessions = sessions.map { if (it.id == session.id) session else it }
        if (alert && reason !in setOf(DisconnectReason.USER_REQUESTED, DisconnectReason.SESSION_EXIT)) {
            val notice = Notice(session, reason, System.currentTimeMillis())
            notices[session.id] = notice
        }
        refresh(context)
    }

    fun handleAction(context: Context, action: String?, id: String, onComplete: () -> Unit = {}) = enqueue(context, onComplete) {
        when (action) {
            ACTION_SEEN -> clearNotice(context, id)

            ACTION_MUTE -> {
                if (sessions.any { it.id == id }) muted.add(id)
                clearNotice(context, id)
            }

            ACTION_SEEN_ALL -> notices.keys.toList().forEach { clearNotice(context, it) }
        }
        refresh(context)
    }

    /**
     * Posts one notification for a [command] that finished in [session], grouped with
     * the other finished commands of the same host. Tapping it opens the host's console
     * and, for a command in [tmuxWindow] of [tmuxSession], that window's tab.
     */
    fun showCommandFinished(
        context: Context,
        session: NotificationSession,
        command: ShellCommand,
        tmuxWindow: TmuxWindowId? = null,
        tmuxSession: TmuxSessionId? = null,
    ) = enqueue(context) {
        val text = commandText(context, command)
        val group = "$COMMAND_GROUP_PREFIX${session.host.id}"
        val notification = builder(context, COMMAND_CHANNEL)
            .setGroup(group)
            .setContentTitle(session.host.nickname)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setWhen(command.finishedAt ?: System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setPublicVersion(publicVersion(context))
            .setContentIntent(openIntent(context, session, tmuxWindow = tmuxWindow, tmuxSession = tmuxSession))
            .build()
        val tag = "${session.id}/${++commandNotifications}"
        manager(context).notify(tag, COMMAND_NOTIFICATION, notification)

        // Android lists a posted notification only later, so count the new one apart.
        val posted = manager(context).activeNotifications.map { PostedNotification(it.id, it.tag, it.notification.group) }
        val count = commandCount(posted, group, tag)
        val summary = builder(context, COMMAND_CHANNEL)
            .setGroup(group)
            .setGroupSummary(true)
            .setContentTitle(session.host.nickname)
            .setContentText(context.resources.getQuantityString(R.plurals.notification_commands_finished, count, count))
            .setAutoCancel(true)
            .setPublicVersion(publicVersion(context))
            .setContentIntent(openIntent(context, session))
            .build()
        manager(context).notify(session.host.id.toString(), COMMAND_SUMMARY_NOTIFICATION, summary)
    }

    fun showRunningNotification(context: Service, current: List<NotificationSession>) = enqueue(context) {
        replaceSessions(context, current)
        foreground = true
        val notification = summary(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            context.startForeground(ONLINE_NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        } else {
            context.startForeground(ONLINE_NOTIFICATION, notification)
        }
    }

    fun hideRunningNotification(context: Service) = enqueue(context) {
        foreground = false
        context.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        refresh(context)
    }

    companion object {
        /** Register channels before opening their settings, even if no session has connected yet. */
        @WorkerThread
        fun createNotificationChannels(context: Context) {
            listOf(SESSION_CHANNEL, ATTENTION_CHANNEL, BELL_CHANNEL, LOSS_CHANNEL, COMMAND_CHANNEL).forEach {
                createNotificationChannel(context, it)
            }
        }

        private fun createNotificationChannel(context: Context, channel: String) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val importance = when (channel) {
                SESSION_CHANNEL -> NotificationManager.IMPORTANCE_LOW
                ATTENTION_CHANNEL, COMMAND_CHANNEL -> NotificationManager.IMPORTANCE_DEFAULT
                else -> NotificationManager.IMPORTANCE_HIGH
            }
            val name = when (channel) {
                COMMAND_CHANNEL -> R.string.notification_channel_finished_commands
                BELL_CHANNEL -> R.string.notification_channel_bells
                LOSS_CHANNEL -> R.string.notification_channel_connections
                ATTENTION_CHANNEL -> R.string.notification_channel_attention
                else -> R.string.notification_channel_sessions
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, context.getString(name), importance).apply {
                    setShowBadge(channel != SESSION_CHANNEL)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }

        /** Number of finished-command notifications in [group] once [newTag] is posted, whether or not [active] lists it yet. */
        internal fun commandCount(active: List<PostedNotification>, group: String, newTag: String): Int = 1 + active.count { it.id == COMMAND_NOTIFICATION && it.group == group && it.tag != newTag }

        /** Text of a finished-command notification, for example "✓ make finished after 4:12". */
        internal fun commandText(context: Context, command: ShellCommand): String {
            val duration = formatDuration(command.durationMillis ?: 0L)
            val text = command.text?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (it.length > MAX_COMMAND_TEXT) it.take(MAX_COMMAND_TEXT - 1) + "…" else it
            }
            val exitCode = command.exitCode
            return when {
                command.failed && exitCode != null && text != null -> context.getString(R.string.notification_command_failed, text, exitCode, duration)
                command.failed && exitCode != null -> context.getString(R.string.notification_command_failed_unnamed, exitCode, duration)
                text != null -> context.getString(R.string.notification_command_finished, text, duration)
                else -> context.getString(R.string.notification_command_finished_unnamed, duration)
            }
        }

        /** Formats [millis] as `m:ss`, or `h:mm:ss` from one hour on. */
        internal fun formatDuration(millis: Long): String {
            val seconds = millis.coerceAtLeast(0L) / 1000
            val h = seconds / 3600
            val m = seconds % 3600 / 60
            val s = seconds % 60
            return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(Locale.ROOT, "%d:%02d", m, s)
        }

        const val EXTRA_SESSION_ID = "notificationSessionId"
        const val EXTRA_RECONNECT = "notificationReconnect"

        /** The tmux window ID number whose tab a tapped notification opens. */
        const val EXTRA_TMUX_WINDOW = "notificationTmuxWindow"

        /** The ID number of the tmux session that the window of [EXTRA_TMUX_WINDOW] belonged to. */
        const val EXTRA_TMUX_SESSION = "notificationTmuxSession"
        const val ACTION_SEEN = "org.connectbot.notification.SEEN"
        const val ACTION_MUTE = "org.connectbot.notification.MUTE"
        const val ACTION_SEEN_ALL = "org.connectbot.notification.SEEN_ALL"
        internal const val ONLINE_NOTIFICATION = 1
        internal const val ACTIVITY_NOTIFICATION = 2

        // Separate IDs keep finished commands out of the bell and connection notices.
        internal const val COMMAND_NOTIFICATION = 3
        internal const val COMMAND_SUMMARY_NOTIFICATION = 4
        internal const val COMMAND_CHANNEL = "connectbot_finished_commands"
        private const val COMMAND_GROUP_PREFIX = "org.connectbot.commands."
        private const val MAX_COMMAND_TEXT = 200
        internal const val SESSION_CHANNEL = "connectbot_sessions"
        internal const val ATTENTION_CHANNEL = "connectbot_session_attention"

        // Channel importance cannot be raised after creation; use a new ID for visual pop-ups.
        internal const val BELL_CHANNEL = "connectbot_bell_alerts"
        internal const val LOSS_CHANNEL = "connectbot_connection_alerts"
        private const val EXTRA_HOST_ID = "notificationHostId"
        private const val EXTRA_HOST_NAME = "notificationHostName"
        private const val EXTRA_HOST_URI = "notificationHostUri"
        private const val EXTRA_REASON = "notificationReason"
        private const val GROUP = "org.connectbot.sessions"
    }
}
