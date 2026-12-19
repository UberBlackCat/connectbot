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

package org.connectbot.shellintegration

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import org.connectbot.util.PreferenceConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class CommandNotificationPolicyTest {
    private fun finished(seconds: Long, exit: Int? = 0) = ShellCommand("make", startedAt = 5_000L, finishedAt = 5_000L + seconds * 1000, exitCode = exit, durationMillis = seconds * 1000)

    @Test
    fun onlyCommandsAtLeastAsLongAsTheThresholdAreNotified() {
        assertFalse(CommandNotificationPolicy.shouldNotify(ShellCommand("make", 0L, 9_999L, 0, durationMillis = 9_999L), enabled = true, thresholdSeconds = 10, inView = false))
        assertTrue(CommandNotificationPolicy.shouldNotify(finished(10), enabled = true, thresholdSeconds = 10, inView = false))
        assertTrue(CommandNotificationPolicy.shouldNotify(finished(2, exit = 1), enabled = true, thresholdSeconds = 1, inView = false))
    }

    @Test
    fun disabledOrVisibleCommandsAreNotNotified() {
        assertFalse(CommandNotificationPolicy.shouldNotify(finished(60), enabled = false, thresholdSeconds = 10, inView = false))
        assertFalse(CommandNotificationPolicy.shouldNotify(finished(60), enabled = true, thresholdSeconds = 10, inView = true))
    }

    @Test
    fun runningCommandIsNotNotified() {
        assertFalse(CommandNotificationPolicy.shouldNotify(ShellCommand("make", startedAt = 0L), enabled = true, thresholdSeconds = 1, inView = false))
    }

    @Test
    fun preferencesDefaultToEnabledWithTenSeconds() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
        assertTrue(CommandNotificationPolicy.isEnabled(prefs))
        assertEquals(10, CommandNotificationPolicy.thresholdSeconds(prefs))
        assertFalse(CommandNotificationPolicy.shouldNotify(finished(9), prefs, inView = false))
        assertTrue(CommandNotificationPolicy.shouldNotify(finished(10), prefs, inView = false))

        prefs.edit { putString(PreferenceConstants.COMMAND_NOTIFICATION_SECONDS, "0") }
        assertEquals(10, CommandNotificationPolicy.thresholdSeconds(prefs))
        prefs.edit {
            putString(PreferenceConstants.COMMAND_NOTIFICATION_SECONDS, "3")
            putBoolean(PreferenceConstants.COMMAND_NOTIFICATIONS, false)
        }
        assertEquals(3, CommandNotificationPolicy.thresholdSeconds(prefs))
        assertFalse(CommandNotificationPolicy.shouldNotify(finished(60), prefs, inView = false))
    }

    @Test
    fun thresholdInputMustBeAWholeNumberOfAtLeastOneSecond() {
        assertEquals(1, CommandNotificationPolicy.parseThreshold("1"))
        assertEquals(30, CommandNotificationPolicy.parseThreshold(" 30 "))
        assertNull(CommandNotificationPolicy.parseThreshold("0"))
        assertNull(CommandNotificationPolicy.parseThreshold("-5"))
        assertNull(CommandNotificationPolicy.parseThreshold("1.5"))
        assertNull(CommandNotificationPolicy.parseThreshold("ten"))
        assertNull(CommandNotificationPolicy.parseThreshold(null))
    }
}
