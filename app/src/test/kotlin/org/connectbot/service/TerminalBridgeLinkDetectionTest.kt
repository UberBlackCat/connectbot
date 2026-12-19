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

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.Profile
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.terminal.TerminalDimensions
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.tmux.TmuxWindowTransport
import org.connectbot.util.PreferenceConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedConstruction
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** The "Tap links in terminal output" setting reaches every terminal emulator a bridge creates. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TerminalBridgeLinkDetectionTest {
    private val dispatcher = StandardTestDispatcher()
    private val dispatchers = CoroutineDispatchers(dispatcher, dispatcher, dispatcher)
    private val prefs: SharedPreferences = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)

    /** autoDetectUrls and boldAsBright of each emulator, in creation order. */
    private val created = mutableListOf<Pair<Boolean, Boolean>>()
    private lateinit var emulators: MockedConstruction<*>
    private lateinit var manager: TerminalManager

    @Before
    fun setUp() {
        // Avoid loading the native terminal renderer on the JVM; keep the constructor arguments instead.
        emulators = mockConstruction(Class.forName("org.connectbot.terminal.TerminalEmulatorImpl")) { emulator, context ->
            `when`((emulator as TerminalEmulator).dimensions).thenReturn(TerminalDimensions(24, 80))
            val types = context.constructor().parameterTypes
            // TerminalEmulatorImpl(looper, rows, cols, fg, bg, onKeyboardInput, onBell, onResize,
            // onClipboardCopy, onProgressChange, autoDetectUrls, boldAsBright, inlineImages)
            assertEquals(Boolean::class.javaPrimitiveType, types[AUTO_DETECT_URLS])
            assertEquals(Boolean::class.javaPrimitiveType, types[BOLD_AS_BRIGHT])
            created += context.arguments()[AUTO_DETECT_URLS] as Boolean to context.arguments()[BOLD_AS_BRIGHT] as Boolean
        }
        manager = mock(TerminalManager::class.java, RETURNS_DEEP_STUBS)
        `when`(manager.prefs).thenReturn(prefs)
    }

    @After
    fun tearDown() {
        emulators.close()
    }

    private fun bridge(boldAsBright: Boolean): TerminalBridge {
        // boldAsBright differs from the expected link setting, so the two arguments cannot be confused.
        val profile = Profile(name = "test", boldAsBright = boldAsBright)
        `when`(manager.profileRepository.getByIdOrDefaultBlocking(null)).thenReturn(profile)
        `when`(manager.colorRepository.getColorsForSchemeBlocking(profile.colorSchemeId)).thenReturn(IntArray(256))
        `when`(manager.colorRepository.getDefaultColorsForSchemeBlocking(profile.colorSchemeId)).thenReturn(intArrayOf(7, 0))
        return TerminalBridge(manager, Host(nickname = "test", isTemporary = true, profileId = null), dispatchers)
    }

    @Test
    fun plainUrlsAreTappableByDefault() {
        bridge(boldAsBright = false)

        assertEquals(listOf(true to false), created)
    }

    @Test
    fun turnedOffSettingReachesTheHostAndItsTmuxWindows() {
        prefs.edit().putBoolean(PreferenceConstants.TAP_TERMINAL_LINKS, false).commit()

        val host = bridge(boldAsBright = true)
        host.createTmuxWindowBridge(mock(TmuxWindowTransport::class.java))

        assertEquals(listOf(false to true, false to true), created)
    }

    @Test
    fun aChangedSettingAppliesToTerminalsCreatedAfterIt() {
        val host = bridge(boldAsBright = false)
        prefs.edit().putBoolean(PreferenceConstants.TAP_TERMINAL_LINKS, false).commit()
        host.createTmuxWindowBridge(mock(TmuxWindowTransport::class.java))

        assertEquals(listOf(true to false, false to false), created)
    }

    private companion object {
        const val AUTO_DETECT_URLS = 10
        const val BOLD_AS_BRIGHT = 11
    }
}
