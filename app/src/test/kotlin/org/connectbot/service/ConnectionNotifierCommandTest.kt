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

package org.connectbot.service

import android.app.Notification
import android.app.NotificationManager
import android.service.notification.StatusBarNotification
import androidx.test.filters.SdkSuppress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.shellintegration.ShellCommand
import org.connectbot.tmux.TmuxSessionId
import org.connectbot.tmux.TmuxWindowId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
// Robolectric runs these on API 34 (robolectric.properties); channels exist from API 26.
@SdkSuppress(minSdkVersion = 26)
@RunWith(RobolectricTestRunner::class)
class ConnectionNotifierCommandTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var notifier: ConnectionNotifier
    private lateinit var service: NotificationTestService
    private lateinit var manager: NotificationManager
    private val first = NotificationSession("session-1", Host(id = UUID(0, 1), nickname = "production"), connected = true)
    private val second = NotificationSession("session-2", Host(id = UUID(0, 2), nickname = "staging"), connected = true)

    @Before
    fun setUp() {
        service = Robolectric.buildService(NotificationTestService::class.java).create().get()
        manager = service.getSystemService(NotificationManager::class.java)
        notifier = ConnectionNotifier(CoroutineDispatchers(dispatcher, dispatcher, dispatcher))
    }

    private fun command(text: String?, seconds: Long, exit: Int?) = ShellCommand(text, startedAt = 1_000L, finishedAt = 1_000L + seconds * 1000, exitCode = exit, durationMillis = seconds * 1000)

    private fun commands(): List<StatusBarNotification> = manager.activeNotifications.filter { it.id == ConnectionNotifier.COMMAND_NOTIFICATION }

    private fun summaries(): List<StatusBarNotification> = manager.activeNotifications.filter { it.id == ConnectionNotifier.COMMAND_SUMMARY_NOTIFICATION }

    private fun text(notification: Notification): String = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    private fun title(notification: Notification): String = notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    @Test
    fun finishedCommandShowsHostCommandAndDuration() = runTest(dispatcher) {
        notifier.showCommandFinished(service, first, command("make all", seconds = 252, exit = 0))
        advanceUntilIdle()

        val posted = commands().single().notification
        assertEquals("production", title(posted))
        assertEquals("✓ make all finished after 4:12", text(posted))
        assertEquals(ConnectionNotifier.COMMAND_CHANNEL, posted.channelId)
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        assertTrue(posted.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val target = shadowOf(posted.contentIntent).savedIntent
        assertEquals(first.host.getUri(), target.data)
        assertEquals(first.id, target.getStringExtra(ConnectionNotifier.EXTRA_SESSION_ID))
    }

    @Test
    fun tappingTheNotificationOfATmuxWindowOpensItsTab() = runTest(dispatcher) {
        notifier.showCommandFinished(service, first, command("make", seconds = 20, exit = 0), TmuxWindowId(1), TmuxSessionId(4))
        notifier.showCommandFinished(service, first, command("test", seconds = 20, exit = 0), TmuxWindowId(2))
        notifier.showCommandFinished(service, first, command("ls", seconds = 20, exit = 0))
        advanceUntilIdle()

        val targets = commands().associate { text(it.notification) to shadowOf(it.notification.contentIntent).savedIntent }
        // Windows of one connection share its session, yet each notification keeps its own window.
        assertEquals(1, targets.getValue("✓ make finished after 0:20").getIntExtra(ConnectionNotifier.EXTRA_TMUX_WINDOW, -1))
        assertEquals(2, targets.getValue("✓ test finished after 0:20").getIntExtra(ConnectionNotifier.EXTRA_TMUX_WINDOW, -1))
        assertFalse(targets.getValue("✓ ls finished after 0:20").hasExtra(ConnectionNotifier.EXTRA_TMUX_WINDOW))
        // The window's tmux session goes with it, when known.
        assertEquals(4, targets.getValue("✓ make finished after 0:20").getIntExtra(ConnectionNotifier.EXTRA_TMUX_SESSION, -1))
        assertFalse(targets.getValue("✓ test finished after 0:20").hasExtra(ConnectionNotifier.EXTRA_TMUX_SESSION))
        targets.values.forEach {
            assertEquals(first.host.getUri(), it.data)
            assertEquals(first.id, it.getStringExtra(ConnectionNotifier.EXTRA_SESSION_ID))
        }
    }

    @Test
    fun failedCommandShowsItsExitStatus() = runTest(dispatcher) {
        notifier.showCommandFinished(service, first, command("make", seconds = 42, exit = 1))
        advanceUntilIdle()
        assertEquals("✗ make failed (exit 1) after 0:42", text(commands().single().notification))
    }

    @Test
    fun commandWithoutTextIsDescribedGenerically() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals("✓ Command finished after 0:10", ConnectionNotifier.commandText(context, command(null, seconds = 10, exit = 0)))
        assertEquals("✗ Command failed (exit 130) after 1:00:05", ConnectionNotifier.commandText(context, command(null, seconds = 3605, exit = 130)))
        // A command without exit status is not reported as failed.
        assertEquals("✓ ls finished after 0:10", ConnectionNotifier.commandText(context, command("ls", seconds = 10, exit = null)))
        // Multi-line command lines fit on one line.
        assertEquals("✓ a b finished after 0:10", ConnectionNotifier.commandText(context, command("a\n  b", seconds = 10, exit = 0)))
    }

    @Test
    fun everyCommandGetsItsOwnNotificationGroupedPerHost() = runTest(dispatcher) {
        notifier.showCommandFinished(service, first, command("one", seconds = 20, exit = 0))
        notifier.showCommandFinished(service, first, command("two", seconds = 20, exit = 2))
        notifier.showCommandFinished(service, second, command("three", seconds = 20, exit = 0))
        advanceUntilIdle()

        val posted = commands().map { it.notification }
        assertEquals(3, posted.size)
        val firstGroup = posted.filter { title(it) == "production" }.map { it.group }.distinct().single()
        val secondGroup = posted.single { title(it) == "staging" }.group
        assertNotEquals(firstGroup, secondGroup)

        val summary = summaries().map { it.notification }.single { it.group == firstGroup }
        assertTrue(summary.flags and Notification.FLAG_GROUP_SUMMARY != 0)
        assertEquals("production", title(summary))
        assertEquals("2 commands finished", text(summary))
        assertEquals(2, summaries().size)
    }

    @Test
    fun finishedCommandsAreNotTakenForSessionAlerts() = runTest(dispatcher) {
        notifier.showCommandFinished(service, first, command("make", seconds = 20, exit = 1))
        advanceUntilIdle()

        // A new notifier, as after a process restart, restores posted alerts.
        val restarted = ConnectionNotifier(CoroutineDispatchers(dispatcher, dispatcher, dispatcher))
        restarted.showRunningNotification(service, listOf(first))
        advanceUntilIdle()

        val summary = manager.activeNotifications.single { it.id == ConnectionNotifier.ONLINE_NOTIFICATION }.notification
        assertEquals("1 session connected", title(summary))
        assertEquals(1, commands().size)
    }

    @Test
    fun groupCountIncludesTheNewCommandBeforeAndroidListsIt() {
        val group = "org.connectbot.commands.host"
        val older = PostedNotification(ConnectionNotifier.COMMAND_NOTIFICATION, "session/1", group)
        val other = PostedNotification(ConnectionNotifier.COMMAND_NOTIFICATION, "other/1", "org.connectbot.commands.other")
        val bell = PostedNotification(ConnectionNotifier.ACTIVITY_NOTIFICATION, "session", null)
        // Not yet listed, as on a device right after notify().
        assertEquals(1, ConnectionNotifier.commandCount(emptyList(), group, "session/2"))
        assertEquals(2, ConnectionNotifier.commandCount(listOf(older, other, bell), group, "session/2"))
        // Already listed, as under Robolectric: not counted twice.
        val newest = PostedNotification(ConnectionNotifier.COMMAND_NOTIFICATION, "session/2", group)
        assertEquals(2, ConnectionNotifier.commandCount(listOf(older, newest, other), group, "session/2"))
    }

    @Test
    fun finishedCommandsHaveAChannelOfDefaultImportance() = runTest(dispatcher) {
        ConnectionNotifier.createNotificationChannels(service)
        val channel = manager.getNotificationChannel(ConnectionNotifier.COMMAND_CHANNEL)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertEquals("Finished commands", channel.name.toString())
    }
}
