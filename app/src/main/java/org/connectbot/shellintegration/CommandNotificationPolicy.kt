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

import android.content.SharedPreferences
import org.connectbot.util.PreferenceConstants

/** Decides whether a finished command is worth a "command finished" notification. */
object CommandNotificationPolicy {
    /** Smallest threshold the settings accept, in seconds. */
    const val MIN_THRESHOLD_SECONDS = 1

    fun isEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(PreferenceConstants.COMMAND_NOTIFICATIONS, true)

    /** The configured threshold in seconds; a missing or invalid value means the default. */
    fun thresholdSeconds(prefs: SharedPreferences): Int = parseThreshold(prefs.getString(PreferenceConstants.COMMAND_NOTIFICATION_SECONDS, null))
        ?: PreferenceConstants.COMMAND_NOTIFICATION_SECONDS_DEFAULT

    /** Parses a threshold entered by the user; null unless it is a whole number of at least [MIN_THRESHOLD_SECONDS]. */
    fun parseThreshold(value: String?): Int? = value?.trim()?.toIntOrNull()?.takeIf { it >= MIN_THRESHOLD_SECONDS }

    /**
     * A finished [command] is notified when notifications are [enabled], it ran at
     * least [thresholdSeconds] and the user does not see its terminal ([inView]).
     */
    fun shouldNotify(command: ShellCommand, enabled: Boolean, thresholdSeconds: Int, inView: Boolean): Boolean {
        val duration = command.durationMillis ?: return false
        return enabled && !inView && duration >= thresholdSeconds * 1000L
    }

    fun shouldNotify(command: ShellCommand, prefs: SharedPreferences, inView: Boolean): Boolean = shouldNotify(command, isEnabled(prefs), thresholdSeconds(prefs), inView)
}
