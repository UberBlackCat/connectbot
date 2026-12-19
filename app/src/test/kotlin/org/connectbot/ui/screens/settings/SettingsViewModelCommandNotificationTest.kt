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

package org.connectbot.ui.screens.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.connectbot.data.ProfileRepository
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.di.FakeLanguagePackManager
import org.connectbot.util.PreferenceConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelCommandNotificationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs: SharedPreferences = context.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)

    private suspend fun TestScope.create(): SettingsViewModel {
        val repository = mock(ProfileRepository::class.java)
        `when`(repository.getAll()).thenReturn(emptyList())
        val dispatcher = StandardTestDispatcher(testScheduler)
        return SettingsViewModel(prefs, repository, context, CoroutineDispatchers(dispatcher, dispatcher, dispatcher), FakeLanguagePackManager())
            .also { advanceUntilIdle() }
    }

    @Test
    fun switchDefaultsOnAndPersistsAcrossViewModels() = runTest {
        val viewModel = create()
        assertTrue(viewModel.uiState.value.commandNotifications)

        viewModel.updateCommandNotifications(false)
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.commandNotifications)
        assertFalse(prefs.getBoolean(PreferenceConstants.COMMAND_NOTIFICATIONS, true))
        assertFalse(create().uiState.value.commandNotifications)
    }

    @Test
    fun thresholdDefaultsToTenSecondsAndPersistsAcrossViewModels() = runTest {
        val viewModel = create()
        assertEquals(10, viewModel.uiState.value.commandNotificationSeconds)

        viewModel.updateCommandNotificationSeconds(" 45 ")
        advanceUntilIdle()

        assertEquals(45, viewModel.uiState.value.commandNotificationSeconds)
        assertEquals("45", prefs.getString(PreferenceConstants.COMMAND_NOTIFICATION_SECONDS, null))
        assertEquals(45, create().uiState.value.commandNotificationSeconds)
    }

    @Test
    fun thresholdBelowOneSecondOrNotANumberIsIgnored() = runTest {
        val viewModel = create()
        viewModel.updateCommandNotificationSeconds("1")
        advanceUntilIdle()
        for (input in listOf("0", "-3", "abc", "")) {
            viewModel.updateCommandNotificationSeconds(input)
            advanceUntilIdle()
        }
        assertEquals(1, viewModel.uiState.value.commandNotificationSeconds)
        assertEquals("1", prefs.getString(PreferenceConstants.COMMAND_NOTIFICATION_SECONDS, null))
    }

    @Test
    fun invalidStoredThresholdFallsBackToTheDefault() = runTest {
        prefs.edit().putString(PreferenceConstants.COMMAND_NOTIFICATION_SECONDS, "soon").commit()
        assertEquals(10, create().uiState.value.commandNotificationSeconds)
    }
}
