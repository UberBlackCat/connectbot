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

package org.connectbot

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_BEHIND
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavType
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import androidx.navigation.testing.TestNavHostController
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.connectbot.data.EntityIds
import org.connectbot.data.entity.Host
import org.connectbot.data.keyboard.KeyboardItem
import org.connectbot.data.keyboard.KeyboardLayout
import org.connectbot.data.keyboard.KeyboardRepository
import org.connectbot.data.keyboard.VolumeButton
import org.connectbot.data.keyboard.VolumeKeyAction
import org.connectbot.fido2.Fido2Manager
import org.connectbot.service.DisconnectReason
import org.connectbot.service.ModifierLevel
import org.connectbot.service.ModifierState
import org.connectbot.service.PromptManager
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalEmulatorKeyDispatcher
import org.connectbot.service.TerminalKeyListener
import org.connectbot.service.TerminalManager
import org.connectbot.shellintegration.ShellCommand
import org.connectbot.terminal.DelKeyMode
import org.connectbot.terminal.ProgressState
import org.connectbot.terminal.TerminalDimensions
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.connectbot.terminal.TerminalUrl
import org.connectbot.terminal.TerminalUrlSource
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxPaneId
import org.connectbot.tmux.TmuxSessionId
import org.connectbot.tmux.TmuxSessionInfo
import org.connectbot.tmux.TmuxSessionRef
import org.connectbot.tmux.TmuxWindow
import org.connectbot.tmux.TmuxWindowActivity
import org.connectbot.tmux.TmuxWindowId
import org.connectbot.ui.LocalTerminalManager
import org.connectbot.ui.navigation.navigateToConsole
import org.connectbot.ui.navigation.safePopBackStack
import org.connectbot.ui.screens.console.ConsoleScreen
import org.connectbot.ui.screens.console.ConsoleShellState
import org.connectbot.ui.screens.console.ConsoleTmuxState
import org.connectbot.ui.screens.console.ConsoleUiState
import org.connectbot.ui.screens.console.ConsoleViewModel
import org.connectbot.ui.screens.console.FontSizeNotice
import org.connectbot.ui.screens.console.SessionPickerDialog
import org.connectbot.ui.screens.console.TmuxAction
import org.connectbot.ui.screens.console.TmuxActionFailure
import org.connectbot.ui.theme.ConnectBotTheme
import org.connectbot.util.HostConstants
import org.connectbot.util.PreferenceConstants
import org.connectbot.util.TerminalFontWeight
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.Shadows.shadowOf
import java.util.UUID
import javax.inject.Inject

@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class ConsoleScreenTest {
    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<HiltComponentActivity>()

    @Inject lateinit var keyboardRepository: KeyboardRepository

    private lateinit var navController: TestNavHostController

    @Before
    fun setUp() {
        hiltRule.inject()
    }

    @After
    fun tearDown() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    private fun mockTerminalBridge(): TerminalBridge {
        val bridge = mock(TerminalBridge::class.java)
        val fido2Manager = mock(Fido2Manager::class.java)
        `when`(fido2Manager.waitingForNfcSigning).thenReturn(MutableStateFlow(false))
        `when`(fido2Manager.signingRequest).thenReturn(MutableStateFlow(null))
        `when`(fido2Manager.nfcSigningTagLost).thenReturn(MutableStateFlow(false))
        `when`(bridge.fido2Manager).thenReturn(fido2Manager)
        return bridge
    }

    private fun setContent(
        mockTerminalManager: TerminalManager? = null,
        mockConsoleViewModel: ConsoleViewModel? = null,
        lifecycleOwner: LifecycleOwner = composeTestRule.activity,
        onAutomaticBack: () -> Unit = {},
        keyboardController: SoftwareKeyboardController? = null,
    ) {
        composeTestRule.setContent {
            val context = LocalContext.current
            navController = remember {
                TestNavHostController(context).apply {
                    navigatorProvider.addNavigator(ComposeNavigator())
                }
            }
            ConnectBotTheme {
                CompositionLocalProvider(
                    LocalTerminalManager provides mockTerminalManager,
                    LocalLifecycleOwner provides lifecycleOwner,
                    LocalSoftwareKeyboardController provides (keyboardController ?: LocalSoftwareKeyboardController.current),
                ) {
                    NavHost(navController = navController, startDestination = "start") {
                        composable("start") { Text("Host list") }
                        composable(
                            route = "console/{hostId}",
                            arguments = listOf(navArgument("hostId") { type = NavType.StringType }),
                        ) {
                            if (mockConsoleViewModel != null) {
                                ConsoleScreen(
                                    onNavigateBack = {
                                        onAutomaticBack()
                                        navController.safePopBackStack()
                                    },
                                    onNavigateToPortForwards = {},
                                    viewModel = mockConsoleViewModel,
                                )
                            } else {
                                ConsoleScreen(
                                    onNavigateBack = {
                                        onAutomaticBack()
                                        navController.safePopBackStack()
                                    },
                                    onNavigateToPortForwards = {},
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun navigateToConsoleScreen(hostId: UUID = EntityIds.NONE) {
        composeTestRule.runOnUiThread {
            navController.navigate("console/$hostId")
        }
    }

    @Test
    fun volumeBindingsFollowPreferenceChangesInTheOpenConsole() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ApplicationProvider.getApplicationContext())
        val ctrl = VolumeKeyAction.Preset.CTRL
        val tab = VolumeKeyAction.Key("tab", listOf("shift"))
        prefs.edit().putString(VolumeButton.UP.preferenceKey, ctrl.encode()).putString(VolumeButton.DOWN.preferenceKey, tab.encode()).commit()

        val emulator = TerminalEmulatorFactory.create()
        val keyHandler = TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator))
        val bridge = mockTerminalBridge()
        val host = Host(id = UUID(0, 1), nickname = "Volume bindings")
        `when`(bridge.host).thenReturn(host)
        `when`(bridge.isSessionOpen).thenReturn(true)
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.fontSizeFlow).thenReturn(MutableStateFlow(14f))
        `when`(bridge.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
        `when`(bridge.activeProfile).thenReturn(MutableStateFlow(null))
        `when`(bridge.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Delete))
        `when`(bridge.transportMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.keyboardErrors).thenReturn(MutableSharedFlow())
        `when`(bridge.promptManager).thenReturn(PromptManager())
        `when`(bridge.keyHandler).thenReturn(keyHandler)
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false)))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(host.id)

        composeTestRule.onNodeWithTag("terminal").performKeyInput {
            keyDown(Key.VolumeUp)
            keyUp(Key.VolumeUp)
            keyDown(Key.VolumeDown)
            keyUp(Key.VolumeDown)
        }
        assertTrue(keyHandler.isCtrlActive())
        org.mockito.Mockito.verify(bridge).sendConfiguredKey("tab", tab.encode())

        composeTestRule.runOnIdle {
            prefs.edit()
                .putString(VolumeButton.UP.preferenceKey, VolumeKeyAction.Preset.SYSTEM_VOLUME.encode())
                .putString(VolumeButton.DOWN.preferenceKey, VolumeKeyAction.Preset.DECREASE_FONT_SIZE.encode())
                .apply()
        }
        composeTestRule.onNodeWithTag("terminal").performKeyInput {
            keyDown(Key.VolumeUp)
            keyUp(Key.VolumeUp)
            keyDown(Key.VolumeDown)
            keyUp(Key.VolumeDown)
        }
        org.mockito.Mockito.verify(bridge, org.mockito.Mockito.never()).increaseFontSize()
        org.mockito.Mockito.verify(bridge).decreaseFontSize()
    }

    @Test
    fun fontSizeShortcutRefreshesNoticeAndSavesCapturedProfile() {
        val profile = TerminalBridge.ActiveProfile(EntityIds.DEFAULT_PROFILE, EntityIds.DEFAULT_PROFILE)
        val size = MutableStateFlow(14f)
        val activeProfile = MutableStateFlow<TerminalBridge.ActiveProfile?>(profile)
        val emulator = TerminalEmulatorFactory.create()
        val dimensions = MutableStateFlow<TerminalDimensions?>(emulator.dimensions)
        val bridge = mockTerminalBridge()
        `when`(bridge.host).thenReturn(Host(id = UUID(0, 1), nickname = "first"))
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.fontSizeFlow).thenReturn(size)
        `when`(bridge.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
        `when`(bridge.activeProfile).thenReturn(activeProfile)
        `when`(bridge.terminalDimensions).thenReturn(dimensions)
        `when`(bridge.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Delete))
        `when`(bridge.transportMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.keyboardErrors).thenReturn(MutableSharedFlow())
        `when`(bridge.promptManager).thenReturn(PromptManager())
        `when`(bridge.keyHandler).thenReturn(TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator)))
        org.mockito.Mockito.doAnswer {
            size.value += 2f
            null
        }.`when`(bridge).increaseFontSize()

        val state = MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(state)
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        runBlocking { `when`(viewModel.saveFontSize(bridge, profile, 18)).thenReturn(true) }
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(bridge.host.id)
        composeTestRule.onNodeWithTag("terminal").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).assertDoesNotExist()
        composeTestRule.mainClock.autoAdvance = false
        try {
            composeTestRule.onNodeWithTag("terminal").performKeyInput {
                keyDown(Key.VolumeUp)
                keyUp(Key.VolumeUp)
            }
            composeTestRule.mainClock.advanceTimeBy(100)
            composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).assertIsDisplayed()
            composeTestRule.mainClock.advanceTimeBy(4_000)
            composeTestRule.onNodeWithTag("terminal").performKeyInput {
                keyDown(Key.VolumeUp)
                keyUp(Key.VolumeUp)
            }
            composeTestRule.mainClock.advanceTimeBy(2_000)
            val resized = emulator.dimensions.copy(rows = 30, columns = 100)
            composeTestRule.runOnIdle { dimensions.value = resized }
            composeTestRule.mainClock.advanceTimeBy(100)
            composeTestRule.onNodeWithText(
                composeTestRule.activity.getString(R.string.console_font_size_dimensions, 18, 100, 30),
            ).assertIsDisplayed()
            composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).performClick()
            composeTestRule.waitForIdle()
            runBlocking { org.mockito.Mockito.verify(viewModel).saveFontSize(bridge, profile, 18) }

            composeTestRule.onNodeWithTag("terminal").performKeyInput {
                keyDown(Key.VolumeUp)
                keyUp(Key.VolumeUp)
            }
            composeTestRule.mainClock.advanceTimeBy(5_200)
            composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).assertDoesNotExist()

            composeTestRule.onNodeWithTag("terminal").performKeyInput {
                keyDown(Key.VolumeUp)
                keyUp(Key.VolumeUp)
            }
            composeTestRule.mainClock.advanceTimeBy(100)
            composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).assertIsDisplayed()
            composeTestRule.runOnIdle { activeProfile.value = TerminalBridge.ActiveProfile(UUID(0, 2), UUID(0, 2)) }
            composeTestRule.mainClock.advanceTimeBy(100)
            composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).assertDoesNotExist()

            composeTestRule.onNodeWithTag("terminal").performKeyInput {
                keyDown(Key.VolumeUp)
                keyUp(Key.VolumeUp)
            }
            composeTestRule.mainClock.advanceTimeBy(100)
            composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).assertIsDisplayed()
            val other = mockTerminalBridge()
            `when`(other.host).thenReturn(Host(id = UUID(0, 2), nickname = "second"))
            `when`(other.terminalEmulator).thenReturn(emulator)
            `when`(other.fontSizeFlow).thenReturn(MutableStateFlow(10f))
            `when`(other.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
            `when`(other.activeProfile).thenReturn(MutableStateFlow(profile))
            `when`(other.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Delete))
            `when`(other.transportMessages).thenReturn(MutableSharedFlow())
            `when`(other.keyboardErrors).thenReturn(MutableSharedFlow())
            `when`(other.promptManager).thenReturn(PromptManager())
            `when`(other.keyHandler).thenReturn(TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator)))
            composeTestRule.runOnIdle {
                state.value = ConsoleUiState(bridges = listOf(bridge, other), currentBridgeIndex = 1, isLoading = false)
            }
            composeTestRule.mainClock.advanceTimeBy(100)
            composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).assertDoesNotExist()
        } finally {
            composeTestRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun fontSizeNoticeShowsDimensionsAndSavesOnlyOnAction() {
        val dimensions = TerminalEmulatorFactory.create().dimensions
        val currentDimensions = mutableStateOf(dimensions)
        var saved = false
        composeTestRule.setContent {
            ConnectBotTheme {
                FontSizeNotice(size = 14, dimensions = currentDimensions.value, canSave = true, onSave = { saved = true })
            }
        }

        val message = composeTestRule.activity.getString(
            R.string.console_font_size_dimensions,
            14,
            dimensions.columns,
            dimensions.rows,
        )
        composeTestRule.onNodeWithText(message).assertIsDisplayed()
        val resized = dimensions.copy(rows = 30, columns = 100)
        composeTestRule.runOnIdle { currentDimensions.value = resized }
        composeTestRule.onNodeWithText(
            composeTestRule.activity.getString(R.string.console_font_size_dimensions, 14, 100, 30),
        ).assertIsDisplayed()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_font_size_shared_profile)).assertIsDisplayed()
        assertFalse(saved)
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).performClick()
        assertTrue(saved)
    }

    @Test
    fun fontSizeNoticeCannotSaveWithoutAProfile() {
        composeTestRule.setContent {
            ConnectBotTheme {
                FontSizeNotice(size = 14, dimensions = null, canSave = false, onSave = {})
            }
        }
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_font_size_current, 14)).assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_font_size_save_description)).assertIsNotEnabled()
    }

    @Test
    fun sessionPicker_sameHostInTwoSessions_rendersAndSelectsEachSession() {
        val first = mockTerminalBridge()
        val second = mockTerminalBridge()
        val host = Host(id = UUID(0, 1), nickname = "Original session")
        `when`(first.host).thenReturn(host)
        `when`(second.host).thenReturn(host.copy(nickname = "Updated session"))
        var selectedIndex = -1

        composeTestRule.setContent {
            ConnectBotTheme {
                SessionPickerDialog(
                    bridges = listOf(first, second),
                    currentBridgeIndex = 0,
                    onDismiss = {},
                    onSelectBridge = { selectedIndex = it },
                )
            }
        }

        composeTestRule.onNodeWithText("\u2022 Original session").assertIsDisplayed().performClick()
        composeTestRule.runOnIdle { assertEquals(0, selectedIndex) }
        composeTestRule.onNodeWithText("Updated session").assertIsDisplayed().performClick()
        composeTestRule.runOnIdle { assertEquals(1, selectedIndex) }
    }

    @Test
    fun notificationNavigation_switchesSessionsWithoutReusingTheirViewModelEntry() {
        composeTestRule.setContent {
            val context = LocalContext.current
            navController = remember {
                TestNavHostController(context).apply {
                    navigatorProvider.addNavigator(ComposeNavigator())
                }
            }
            NavHost(navController, startDestination = "start") {
                composable("start") {}
                composable("console/{hostId}", arguments = listOf(navArgument("hostId") { type = NavType.StringType })) {}
            }
        }
        composeTestRule.runOnIdle {
            navController.navigateToConsole(EntityIds.NONE)
            val firstEntry = navController.currentBackStackEntry!!.id
            navController.navigateToConsole(UUID(0, -2))
            val secondEntry = navController.currentBackStackEntry!!.id
            assertFalse(firstEntry == secondEntry)
            assertEquals(UUID(0, -2).toString(), navController.currentBackStackEntry!!.arguments!!.getString("hostId"))
            navController.navigateToConsole(UUID(0, -2))
            assertEquals(secondEntry, navController.currentBackStackEntry!!.id)
            navController.popBackStack()
            assertEquals(firstEntry, navController.currentBackStackEntry!!.id)
        }
    }

    @Test
    fun consoleScreen_remoteDisconnect_showsReconnectAfterBridgeStateChanges() {
        val bridge = mockTerminalBridge()
        `when`(bridge.transportMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.keyboardErrors).thenReturn(MutableSharedFlow())
        val host = Host(id = UUID(0, 1), nickname = "test-host")
        val emulator = TerminalEmulatorFactory.create()
        `when`(bridge.host).thenReturn(host)
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.fontSizeFlow).thenReturn(MutableStateFlow(14f))
        `when`(bridge.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
        `when`(bridge.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Backspace))
        `when`(bridge.promptManager).thenReturn(PromptManager())
        val keyHandler = TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator))
        `when`(bridge.keyHandler).thenReturn(keyHandler)
        `when`(bridge.isDisconnected).thenReturn(false)
        `when`(bridge.isConnecting).thenReturn(false)
        val states = MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(states)
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(UUID(0, 1))

        val reconnect = composeTestRule.activity.getString(R.string.console_menu_reconnect)
        composeTestRule.onNodeWithText(reconnect).assertDoesNotExist()
        composeTestRule.runOnUiThread {
            `when`(bridge.isDisconnected).thenReturn(true)
            `when`(bridge.disconnectReason).thenReturn(DisconnectReason.REMOTE_EOF)
            states.value = states.value.copy(revision = states.value.revision + 1)
        }
        composeTestRule.onNodeWithText(reconnect).assertIsDisplayed()

        composeTestRule.runOnUiThread {
            `when`(bridge.isConnecting).thenReturn(true)
            states.value = states.value.copy(revision = states.value.revision + 1)
        }
        composeTestRule.onNodeWithText(reconnect).assertDoesNotExist()
    }

    @Test
    fun consoleScreen_fido2Failure_keepsDetailsVisibleUntilReconnect() {
        val bridge = mockTerminalBridge()
        `when`(bridge.transportMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.keyboardErrors).thenReturn(MutableSharedFlow())
        val host = Host(id = UUID(0, 1), nickname = "test-host")
        val emulator = TerminalEmulatorFactory.create()
        `when`(bridge.host).thenReturn(host)
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.fontSizeFlow).thenReturn(MutableStateFlow(14f))
        `when`(bridge.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
        `when`(bridge.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Backspace))
        `when`(bridge.promptManager).thenReturn(PromptManager())
        val keyHandler = TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator))
        `when`(bridge.keyHandler).thenReturn(keyHandler)
        `when`(bridge.isDisconnected).thenReturn(false)
        `when`(bridge.isConnecting).thenReturn(false)
        val states = MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(states)
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(UUID(0, 1))

        val reconnect = composeTestRule.activity.getString(R.string.console_menu_reconnect)
        composeTestRule.onNodeWithText(reconnect).assertDoesNotExist()
        composeTestRule.runOnUiThread {
            `when`(bridge.isDisconnected).thenReturn(true)
            `when`(bridge.disconnectReason).thenReturn(DisconnectReason.IO_ERROR)
            `when`(bridge.authenticationFailure).thenReturn("FIDO2 PIN is invalid. 2 attempts remaining.")
            states.value = states.value.copy(revision = states.value.revision + 1)
        }
        composeTestRule.onNodeWithText(reconnect).assertIsDisplayed()
        val title = composeTestRule.activity.getString(R.string.console_authentication_failed_title)
        composeTestRule.onNodeWithText(title).assertIsDisplayed()
        val detail = "FIDO2 PIN is invalid. 2 attempts remaining."
        composeTestRule.onNodeWithText(detail).assertIsDisplayed()
        composeTestRule.mainClock.advanceTimeBy(10_000)
        composeTestRule.onNodeWithText(detail).assertIsDisplayed()

        composeTestRule.runOnUiThread {
            `when`(bridge.isConnecting).thenReturn(true)
            states.value = states.value.copy(revision = states.value.revision + 1)
        }
        composeTestRule.onNodeWithText(reconnect).assertDoesNotExist()
        composeTestRule.onNodeWithText(detail).assertDoesNotExist()
    }

    @Test
    fun consoleScreen_emptyOnEntry_returnsToHostList() {
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState(isLoading = false)))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen()

        composeTestRule.onNodeWithText("Host list").assertIsDisplayed()
        composeTestRule.runOnIdle {
            assertEquals("start", navController.currentDestination?.route)
        }
    }

    @Test
    fun consoleScreen_disconnectInBackground_navigatesAfterResumeDispatch() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val states = MutableStateFlow(ConsoleUiState())
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(states)
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        var dispatchingResume = false
        var backCount = 0
        composeTestRule.runOnUiThread {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        setContent(
            mockConsoleViewModel = viewModel,
            lifecycleOwner = owner,
            onAutomaticBack = {
                assertFalse("Navigation must run after lifecycle dispatch", dispatchingResume)
                backCount++
            },
        )
        navigateToConsoleScreen()
        composeTestRule.waitForIdle()
        composeTestRule.runOnUiThread {
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            states.value = ConsoleUiState(isLoading = false)
        }
        composeTestRule.runOnIdle {
            assertEquals(0, backCount)
            assertEquals("console/{hostId}", navController.currentDestination?.route)
        }
        composeTestRule.runOnUiThread {
            dispatchingResume = true
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            dispatchingResume = false
        }
        composeTestRule.onNodeWithText("Host list").assertIsDisplayed()
        composeTestRule.runOnIdle {
            assertEquals(1, backCount)
            assertEquals("start", navController.currentDestination?.route)
        }
    }

    @Test
    fun consoleScreen_doesNotWarnAboutConnectionsWhenAlertsAreOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(PreferenceConstants.CONNECTION_ALERTS, false)
            .putBoolean(PreferenceConstants.NOTIFICATION_PERMISSION_DENIED, true)
            .commit()
        setContent()
        navigateToConsoleScreen()
        composeTestRule.onNodeWithText("Connection may drop in background").assertDoesNotExist()
    }

    @Test
    fun consoleScreen_hidesTopAppBar_whenPreferenceSet() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(PreferenceConstants.TITLEBARHIDE, true)
            .commit()

        setContent()
        navigateToConsoleScreen()

        composeTestRule.onNodeWithTag("top_app_bar").assertIsNotDisplayed()
    }

    @Test
    fun consoleScreen_displaysTopAppBarByDefault() {
        setContent()
        navigateToConsoleScreen()

        composeTestRule
            .onNodeWithTag("top_app_bar")
            .assertIsDisplayed()
    }

    @Test
    fun consoleScreen_displaysBackButton() {
        setContent()
        navigateToConsoleScreen()

        composeTestRule
            .onNodeWithContentDescription("Back")
            .assertIsDisplayed()
    }

    @Test
    fun consoleScreen_backButtonNavigatesUp() {
        setContent()
        navigateToConsoleScreen()

        composeTestRule
            .onNodeWithContentDescription("Back")
            .performClick()

        composeTestRule.runOnIdle {
            assertTrue(navController.currentBackStackEntry?.destination?.route == "start")
        }
    }

    private class RecordingKeyboardController : SoftwareKeyboardController {
        var visible = false
        override fun show() {
            visible = true
        }
        override fun hide() {
            visible = false
        }
    }

    @Test
    fun consoleScreen_backButtonHidesKeyboardBeforeNavigating() {
        val keyboard = RecordingKeyboardController()
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState()))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        var navigationCount = 0
        setContent(
            mockConsoleViewModel = viewModel,
            keyboardController = keyboard,
            onAutomaticBack = {
                assertFalse("Hide the keyboard before leaving the console", keyboard.visible)
                navigationCount++
            },
        )
        navigateToConsoleScreen()
        composeTestRule.runOnIdle { keyboard.show() }
        composeTestRule.onNodeWithContentDescription("Back").performClick()
        composeTestRule.onNodeWithText("Host list").assertIsDisplayed()
        composeTestRule.runOnIdle { assertEquals(1, navigationCount) }
    }

    @Test
    fun consoleScreen_lastSessionClosedHidesKeyboardBeforeNavigating() {
        val keyboard = RecordingKeyboardController()
        val states = MutableStateFlow(ConsoleUiState())
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(states)
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        var navigationCount = 0
        setContent(
            mockConsoleViewModel = viewModel,
            keyboardController = keyboard,
            onAutomaticBack = {
                assertFalse("Hide the keyboard before leaving the console", keyboard.visible)
                navigationCount++
            },
        )
        navigateToConsoleScreen()
        composeTestRule.runOnIdle {
            keyboard.show()
            states.value = ConsoleUiState(isLoading = false)
        }
        composeTestRule.onNodeWithText("Host list").assertIsDisplayed()
        composeTestRule.runOnIdle { assertEquals(1, navigationCount) }
    }

    @Test
    fun autoHiddenKeyboardStaysHiddenAfterScrollRegionDisposal() {
        PreferenceManager.getDefaultSharedPreferences(composeTestRule.activity)
            .edit().putBoolean(PreferenceConstants.KEY_ALWAYS_VISIBLE, false).commit()
        val layout = KeyboardLayout(name = "Auto-hide test", fitToWidth = true)
        val item = KeyboardItem(layoutId = layout.id, target = "escape")
        val previousDefault = runBlocking {
            val original = keyboardRepository.configuration.first { it.layouts.isNotEmpty() }.settings?.defaultLayoutId
            keyboardRepository.save(layout, listOf(item))
            keyboardRepository.setDefault(layout.id)
            original
        }
        val bridge = mockTerminalBridge()
        val emulator = TerminalEmulatorFactory.create()
        `when`(bridge.host).thenReturn(Host(isTemporary = true, nickname = "Text input"))
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.transportMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.keyboardErrors).thenReturn(MutableSharedFlow())
        `when`(bridge.fontSizeFlow).thenReturn(MutableStateFlow(14f))
        `when`(bridge.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
        `when`(bridge.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Backspace))
        `when`(bridge.promptManager).thenReturn(PromptManager())
        `when`(bridge.keyHandler).thenReturn(TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator)))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false)))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        try {
            setContent(mockConsoleViewModel = viewModel)
            composeTestRule.mainClock.autoAdvance = false
            navigateToConsoleScreen(bridge.host.id)
            composeTestRule.waitUntil(5000) {
                composeTestRule.mainClock.advanceTimeByFrame()
                composeTestRule.onAllNodesWithTag("keyboard_button_${item.id}").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.mainClock.advanceTimeBy(500)
            composeTestRule.onNodeWithTag("keyboard_button_${item.id}").assertIsDisplayed()
            // Include the timeout and exit transition, then check another timeout period.
            repeat(2) {
                composeTestRule.mainClock.advanceTimeBy(6000)
                composeTestRule.waitForIdle()
                composeTestRule.onNodeWithTag("keyboard_button_${item.id}").assertDoesNotExist()
            }
        } finally {
            composeTestRule.mainClock.autoAdvance = true
            runBlocking {
                if (previousDefault != null) keyboardRepository.setDefault(previousDefault)
                keyboardRepository.deleteLayout(layout.id)
            }
        }
    }

    @Test
    fun customKeyboardTextInputButtonOpensExistingDialog() {
        val layout = KeyboardLayout(name = "Optional text input")
        val item = KeyboardItem(layoutId = layout.id, kind = "app", target = "text_input")
        val previousDefault = runBlocking {
            val original = keyboardRepository.configuration.first { it.layouts.isNotEmpty() }.settings?.defaultLayoutId
            keyboardRepository.save(layout, listOf(item))
            keyboardRepository.setDefault(layout.id)
            original
        }
        val bridge = mockTerminalBridge()
        val emulator = TerminalEmulatorFactory.create()
        `when`(bridge.host).thenReturn(Host(isTemporary = true, nickname = "Text input"))
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.transportMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.keyboardErrors).thenReturn(MutableSharedFlow())
        `when`(bridge.fontSizeFlow).thenReturn(MutableStateFlow(14f))
        `when`(bridge.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
        `when`(bridge.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Backspace))
        `when`(bridge.promptManager).thenReturn(PromptManager())
        `when`(bridge.keyHandler).thenReturn(TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator)))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false)))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        try {
            setContent(mockConsoleViewModel = viewModel)
            navigateToConsoleScreen(bridge.host.id)
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithTag("keyboard_button_${item.id}").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("keyboard_button_${item.id}").performClick()
            composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.terminal_text_input_dialog_label)).assertIsDisplayed()
        } finally {
            runBlocking {
                if (previousDefault != null) keyboardRepository.setDefault(previousDefault)
                keyboardRepository.deleteLayout(layout.id)
            }
        }
    }

    @Test
    fun consoleScreen_displaysTitleBarTextInputButton() {
        setContent()
        navigateToConsoleScreen()

        composeTestRule
            .onNodeWithTag("title_bar_text_input")
            .assertIsDisplayed()
    }

    @Test
    fun consoleScreen_displaysPasteButton() {
        setContent()
        navigateToConsoleScreen()

        composeTestRule
            .onNodeWithContentDescription("Paste")
            .assertIsDisplayed()
    }

    @Test
    @Ignore("rotation is disabled until stability is addressed")
    fun consoleScreen_setsLandscapeOrientation_whenPreferenceSet() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(
            PreferenceConstants.ROTATION,
            PreferenceConstants.ROTATION_LANDSCAPE,
        ).commit()

        setContent()
        navigateToConsoleScreen()

        composeTestRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_LANDSCAPE, composeTestRule.activity.requestedOrientation)
        }
    }

    @Test
    @Ignore("rotation is disabled until stability is addressed")
    fun consoleScreen_setsPortraitOrientation_whenPreferenceSet() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(
            PreferenceConstants.ROTATION,
            PreferenceConstants.ROTATION_PORTRAIT,
        ).commit()

        setContent()
        navigateToConsoleScreen()

        composeTestRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_PORTRAIT, composeTestRule.activity.requestedOrientation)
        }
    }

    @Test
    @Ignore("rotation is disabled until stability is addressed")
    fun consoleScreen_setsSensorOrientation_whenAutoPreferenceSet() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(
            PreferenceConstants.ROTATION,
            PreferenceConstants.ROTATION_AUTO,
        ).commit()

        setContent()
        navigateToConsoleScreen()

        composeTestRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_SENSOR, composeTestRule.activity.requestedOrientation)
        }
    }

    @Test
    @Ignore("rotation is disabled until stability is addressed")
    fun consoleScreen_setsPortraitOrientation_whenDefaultPreferenceAndNoHardwareKeyboard() {
        setContent()
        navigateToConsoleScreen()

        composeTestRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_PORTRAIT, composeTestRule.activity.requestedOrientation)
        }
    }

    @Test
    @Ignore("rotation is disabled until stability is addressed")
    fun consoleScreen_restoresOriginalOrientation_onNavigateBack() {
        // Set an initial orientation that's different from what ConsoleScreen might set
        composeTestRule.runOnUiThread {
            composeTestRule.activity.requestedOrientation = SCREEN_ORIENTATION_BEHIND
        }

        setContent()
        navigateToConsoleScreen()

        // Verify orientation changed
        composeTestRule.runOnIdle {
            // Default rotation is portrait (without keyboard in tests)
            assertEquals(SCREEN_ORIENTATION_PORTRAIT, composeTestRule.activity.requestedOrientation)
        }

        // Navigate back
        composeTestRule
            .onNodeWithContentDescription("Back")
            .performClick()

        // Verify orientation restored
        composeTestRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_BEHIND, composeTestRule.activity.requestedOrientation)
        }
    }

    @Test
    fun consoleScreen_keepsScreenAwake_whenPreferenceEnabledAndConnectionActive() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(PreferenceConstants.KEEP_ALIVE, true)
            .commit()

        val mockViewModel = mock(ConsoleViewModel::class.java)
        val mockBridge = mockTerminalBridge()
        `when`(mockBridge.isDisconnected).thenReturn(false)

        val uiStateFlow = MutableStateFlow(
            ConsoleUiState(
                bridges = listOf(mockBridge),
                currentBridgeIndex = 0,
                isLoading = true,
            ),
        )
        val networkStatusMessages = MutableSharedFlow<String>()

        `when`(mockViewModel.uiState).thenReturn(uiStateFlow)
        `when`(mockViewModel.networkStatusMessages).thenReturn(networkStatusMessages)

        setContent(mockConsoleViewModel = mockViewModel)
        navigateToConsoleScreen(hostId = UUID(0, 1))

        composeTestRule.runOnIdle {
            val rootLayout = composeTestRule.activity.findViewById<View>(android.R.id.content)
            assertTrue("Screen should be kept awake", hasKeepScreenOn(rootLayout))
        }
    }

    @Test
    fun consoleScreen_doesNotKeepScreenAwake_whenPreferenceDisabled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(PreferenceConstants.KEEP_ALIVE, false)
            .commit()

        val mockViewModel = mock(ConsoleViewModel::class.java)
        val mockBridge = mockTerminalBridge()
        `when`(mockBridge.isDisconnected).thenReturn(false)

        val uiStateFlow = MutableStateFlow(
            ConsoleUiState(
                bridges = listOf(mockBridge),
                currentBridgeIndex = 0,
                isLoading = true,
            ),
        )
        val networkStatusMessages = MutableSharedFlow<String>()

        `when`(mockViewModel.uiState).thenReturn(uiStateFlow)
        `when`(mockViewModel.networkStatusMessages).thenReturn(networkStatusMessages)

        setContent(mockConsoleViewModel = mockViewModel)
        navigateToConsoleScreen(hostId = UUID(0, 1))

        composeTestRule.runOnIdle {
            val rootLayout = composeTestRule.activity.findViewById<View>(android.R.id.content)
            assertFalse("Screen should not be kept awake when preference is disabled", hasKeepScreenOn(rootLayout))
        }
    }

    @Test
    fun consoleScreen_doesNotKeepScreenAwake_whenDisconnected() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(PreferenceConstants.KEEP_ALIVE, true)
            .commit()

        val mockViewModel = mock(ConsoleViewModel::class.java)
        val mockBridge = mockTerminalBridge()
        `when`(mockBridge.isDisconnected).thenReturn(true)

        val uiStateFlow = MutableStateFlow(
            ConsoleUiState(
                bridges = listOf(mockBridge),
                currentBridgeIndex = 0,
                isLoading = true,
            ),
        )
        val networkStatusMessages = MutableSharedFlow<String>()

        `when`(mockViewModel.uiState).thenReturn(uiStateFlow)
        `when`(mockViewModel.networkStatusMessages).thenReturn(networkStatusMessages)

        setContent(mockConsoleViewModel = mockViewModel)
        navigateToConsoleScreen(hostId = UUID(0, 1))

        composeTestRule.runOnIdle {
            val rootLayout = composeTestRule.activity.findViewById<View>(android.R.id.content)
            assertFalse("Screen should not be kept awake when disconnected", hasKeepScreenOn(rootLayout))
        }
    }

    private fun hasKeepScreenOn(view: View): Boolean {
        if (view.keepScreenOn) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (hasKeepScreenOn(view.getChildAt(i))) return true
            }
        }
        return false
    }

    @Test
    fun consoleScreen_connectionInfoMenu_opensAndDismissesPanel() {
        val bridge = mockTerminalBridge()
        `when`(bridge.transportMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.keyboardErrors).thenReturn(MutableSharedFlow())
        val host = Host(id = UUID(0, 1), nickname = "test-host", hostname = "server.example")
        val emulator = TerminalEmulatorFactory.create()
        `when`(bridge.host).thenReturn(host)
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.fontSizeFlow).thenReturn(MutableStateFlow(14f))
        `when`(bridge.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
        `when`(bridge.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Backspace))
        `when`(bridge.promptManager).thenReturn(PromptManager())
        `when`(bridge.keyHandler).thenReturn(TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator)))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false)))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        `when`(viewModel.connectionDetails()).thenReturn(
            org.connectbot.ui.screens.console.ConnectionDetails(host, org.connectbot.ui.screens.console.ConnectionStatus.CONNECTED, null, null),
        )
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(UUID(0, 1))
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeTestRule.onNodeWithContentDescription(context.getString(R.string.button_more_options)).performClick()
        composeTestRule.onNodeWithText(context.getString(R.string.console_menu_connection_info)).performClick()
        composeTestRule.onNodeWithText("server.example").assertIsDisplayed()
        composeTestRule.onNodeWithText(context.getString(R.string.button_close)).performClick()
        composeTestRule.onNodeWithText("server.example").assertDoesNotExist()
    }
    private fun terminalPageBridge(host: Host, emulator: TerminalEmulator = TerminalEmulatorFactory.create()): TerminalBridge {
        val bridge = mockTerminalBridge()
        `when`(bridge.host).thenReturn(host)
        `when`(bridge.isSessionOpen).thenReturn(true)
        `when`(bridge.terminalEmulator).thenReturn(emulator)
        `when`(bridge.fontSizeFlow).thenReturn(MutableStateFlow(14f))
        `when`(bridge.fontWeightFlow).thenReturn(MutableStateFlow(TerminalFontWeight.NORMAL))
        `when`(bridge.activeProfile).thenReturn(MutableStateFlow(null))
        `when`(bridge.delKeyModeFlow).thenReturn(MutableStateFlow(DelKeyMode.Delete))
        `when`(bridge.transportMessages).thenReturn(MutableSharedFlow())
        `when`(bridge.keyboardErrors).thenReturn(MutableSharedFlow())
        `when`(bridge.promptManager).thenReturn(PromptManager())
        `when`(bridge.keyHandler).thenReturn(TerminalKeyListener(TerminalEmulatorKeyDispatcher(emulator)))
        return bridge
    }

    private class TmuxConsole(
        val host: TerminalBridge,
        val windows: List<TmuxWindow>,
        val state: MutableStateFlow<ConsoleUiState>,
        val viewModel: ConsoleViewModel,
    )

    private fun showTmuxConsole(
        selected: Int,
        otherHosts: List<TerminalBridge> = emptyList(),
        directories: Map<TmuxWindowId, String> = emptyMap(),
        activity: Map<TmuxWindowId, TmuxWindowActivity> = emptyMap(),
        currentSession: TmuxSessionRef? = null,
        sessions: List<TmuxSessionInfo>? = null,
    ): TmuxConsole {
        val host = Host(id = UUID(0, 1), nickname = "tmux host")
        val hostBridge = terminalPageBridge(host)
        val windows = listOf("shell", "vim").mapIndexed { index, name ->
            TmuxWindow(TmuxWindowId(index), index, name, TmuxPaneId(index), terminalPageBridge(host))
        }
        val tmux = ConsoleTmuxState(
            hostBridge,
            mock(TmuxControlSession::class.java),
            windows,
            TmuxWindowId(selected),
            directories = directories,
            activity = activity,
            currentSession = currentSession,
            sessions = sessions,
        )
        val state = MutableStateFlow(ConsoleUiState(bridges = listOf(hostBridge) + otherHosts, isLoading = false, tmux = tmux))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(state)
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(host.id)
        return TmuxConsole(hostBridge, windows, state, viewModel)
    }

    @Test
    fun tmuxHostShowsItsWindowsAsTabsAndTheSelectedWindowsTerminal() {
        val console = showTmuxConsole(selected = 0)
        val (shell, vim) = console.windows

        composeTestRule.onNodeWithTag("tmux_tab_bar").assertIsDisplayed()
        composeTestRule.onNodeWithText("0: shell").assertIsDisplayed()
        composeTestRule.onNodeWithText("1: vim").assertIsDisplayed()
        composeTestRule.onNodeWithTag("terminal").assertIsDisplayed()
        org.mockito.Mockito.verify(shell.bridge, org.mockito.Mockito.atLeastOnce()).terminalEmulator
        org.mockito.Mockito.verify(vim.bridge, org.mockito.Mockito.never()).terminalEmulator
        org.mockito.Mockito.verify(console.host, org.mockito.Mockito.never()).terminalEmulator

        composeTestRule.onNodeWithText("1: vim").performClick()
        org.mockito.Mockito.verify(console.viewModel).selectTmuxWindow(TmuxWindowId(1))

        composeTestRule.runOnIdle {
            console.state.value = console.state.value.copy(tmux = console.state.value.tmux!!.copy(selectedWindow = TmuxWindowId(1)))
        }
        composeTestRule.waitForIdle()
        org.mockito.Mockito.verify(vim.bridge, org.mockito.Mockito.atLeastOnce()).terminalEmulator
        org.mockito.Mockito.verify(console.host, org.mockito.Mockito.never()).terminalEmulator
    }

    @Test
    fun leavingTheConsoleStopsSizingTmuxWindows() {
        val console = showTmuxConsole(selected = 0)
        composeTestRule.onNodeWithTag("tmux_tab_bar").assertIsDisplayed()
        org.mockito.Mockito.verify(console.viewModel).setConsoleVisible(true)
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).setConsoleVisible(false)

        composeTestRule.runOnUiThread { navController.safePopBackStack() }
        composeTestRule.onNodeWithText("Host list").assertIsDisplayed()
        org.mockito.Mockito.verify(console.viewModel).setConsoleVisible(false)
    }

    @Test
    fun tmuxNewWindowButtonOpensAWindow() {
        val console = showTmuxConsole(selected = 0)
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_tmux_new_window)).performClick()
        org.mockito.Mockito.verify(console.viewModel).newTmuxWindow()
    }

    @Test
    fun closingATmuxTabAsksBeforeKillingTheWindow() {
        val console = showTmuxConsole(selected = 0)
        val activity = composeTestRule.activity
        val closeWindow = activity.getString(R.string.console_tmux_close_window)
        val question = activity.getString(R.string.console_tmux_close_window_confirm, "vim")

        composeTestRule.onNodeWithText("1: vim").performTouchInput { longClick() }
        composeTestRule.onNodeWithText(closeWindow).performClick()
        composeTestRule.onNodeWithText(question).assertIsDisplayed()
        composeTestRule.onNodeWithText(activity.getString(R.string.button_cancel)).performClick()
        composeTestRule.onNodeWithText(question).assertDoesNotExist()
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).closeTmuxWindow(TmuxWindowId(1))

        composeTestRule.onNodeWithText("1: vim").performTouchInput { longClick() }
        composeTestRule.onNodeWithText(closeWindow).performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.button_close)).performClick()
        org.mockito.Mockito.verify(console.viewModel).closeTmuxWindow(TmuxWindowId(1))
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).closeTmuxWindow(TmuxWindowId(0))
    }

    @Test
    fun renamingATmuxTabStartsFromItsNameAndRenamesThatWindow() {
        val console = showTmuxConsole(selected = 0)
        val activity = composeTestRule.activity
        val renameWindow = activity.getString(R.string.console_tmux_rename_window)
        val title = activity.getString(R.string.console_tmux_rename_window_title)

        composeTestRule.onNodeWithText("1: vim").performTouchInput { longClick() }
        composeTestRule.onNodeWithText(renameWindow).assertIsDisplayed()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_close_window)).assertIsDisplayed()
        composeTestRule.onNodeWithText(renameWindow).performClick()

        composeTestRule.onNodeWithText(title).assertIsDisplayed()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_rename_window_hint)).assertIsDisplayed()
        val field = composeTestRule.onNodeWithTag("tmux_rename_field")
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("vim")))
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, 3)))
        // Typing replaces the selected name; the field keeps at most 64 characters.
        field.performTextReplacement("build" + "x".repeat(70))
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("build" + "x".repeat(59))))
        field.performTextReplacement("build")
        field.performImeAction()

        composeTestRule.onNodeWithText(title).assertDoesNotExist()
        org.mockito.Mockito.verify(console.viewModel).renameTmuxWindow(TmuxWindowId(1), "build")
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).renameTmuxWindow(TmuxWindowId(0), "build")
    }

    @Test
    fun cancellingTheTmuxRenameDialogRenamesNothing() {
        val console = showTmuxConsole(selected = 0)
        val activity = composeTestRule.activity

        composeTestRule.onNodeWithText("0: shell").performTouchInput { longClick() }
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_rename_window)).performClick()
        composeTestRule.onNodeWithTag("tmux_rename_field").performTextReplacement("")
        composeTestRule.onNodeWithText(activity.getString(R.string.button_cancel)).performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_rename_window_title)).assertDoesNotExist()
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).renameTmuxWindow(TmuxWindowId(0), "")

        composeTestRule.onNodeWithText("0: shell").performTouchInput { longClick() }
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_rename_window)).performClick()
        composeTestRule.onNodeWithTag("tmux_rename_field").performTextReplacement("")
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_rename_window_confirm)).performClick()
        org.mockito.Mockito.verify(console.viewModel).renameTmuxWindow(TmuxWindowId(0), "")
    }

    @Test
    fun titleNamesTheHostAndTheTmuxSessionItShows() {
        val console = showTmuxConsole(selected = 0, currentSession = TmuxSessionRef(TmuxSessionId(0), "main"))
        composeTestRule.onNodeWithText("tmux host · main").assertIsDisplayed()

        // A rename or a switch announced by tmux changes the title.
        console.state.update { it.copy(tmux = it.tmux?.copy(currentSession = TmuxSessionRef(TmuxSessionId(2), "work"))) }
        composeTestRule.onNodeWithText("tmux host · work").assertIsDisplayed()
        composeTestRule.onNodeWithText("tmux host · main").assertDoesNotExist()
    }

    @Test
    fun tmuxSessionsListShowsEachSessionAndSwitchesOnATap() {
        val now = System.currentTimeMillis() / 1000
        val sessions = listOf(
            TmuxSessionInfo(TmuxSessionId(0), "main", 2, otherClients = 0, lastActivitySeconds = now, current = true),
            TmuxSessionInfo(TmuxSessionId(3), "work", 1, otherClients = 1, lastActivitySeconds = now - 300, current = false),
        )
        val console = showTmuxConsole(selected = 0, currentSession = TmuxSessionRef(TmuxSessionId(0), "main"))
        val activity = composeTestRule.activity
        openTmuxSessions()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_sessions_title)).assertIsDisplayed()
        // Listed only while the dialog is open.
        org.mockito.Mockito.verify(console.viewModel).watchTmuxSessions(true)
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).watchTmuxSessions(false)
        console.state.update { it.copy(tmux = it.tmux?.copy(sessions = sessions)) }

        composeTestRule.onNodeWithText("main").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription(activity.getString(R.string.console_tmux_session_current)).assertIsDisplayed()
        composeTestRule.onNodeWithText("2 windows", substring = true).assertIsDisplayed()
        // Attached: another client than this one, for example a computer.
        composeTestRule.onNodeWithText("1 window · attached ·", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("2 windows · attached", substring = true).assertDoesNotExist()

        composeTestRule.onNodeWithText("work").performClick()
        org.mockito.Mockito.verify(console.viewModel).switchTmuxSession(TmuxSessionId(3))
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_sessions_title)).assertDoesNotExist()
        org.mockito.Mockito.verify(console.viewModel).watchTmuxSessions(false)
    }

    @Test
    fun tmuxSessionsMenuIsOnlyOnTmuxHosts() {
        val bridge = terminalPageBridge(Host(id = UUID(0, 1), nickname = "plain host"))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false)))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(UUID(0, 1))

        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.button_more_options)).performClick()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_menu_tmux_sessions)).assertDoesNotExist()
    }

    @Test
    fun newTmuxSessionNeedsANameTmuxKeeps() {
        val console = showTmuxConsole(selected = 0, sessions = listOf(TmuxSessionInfo(TmuxSessionId(0), "main", 1, 0, 0L, current = true)))
        val activity = composeTestRule.activity
        openTmuxSessions()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_new_session)).performClick()
        val create = composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_new_session_confirm))
        create.assertIsNotEnabled()

        val field = composeTestRule.onNodeWithTag("tmux_session_name_field")
        field.performTextReplacement("v1.2")
        create.assertIsNotEnabled()
        field.performImeAction()
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).newTmuxSession(org.mockito.ArgumentMatchers.anyString())

        field.performTextReplacement("build")
        create.performClick()
        org.mockito.Mockito.verify(console.viewModel).newTmuxSession("build")
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_sessions_title)).assertDoesNotExist()
    }

    @Test
    fun renamingATmuxSessionStartsFromItsName() {
        val sessions = listOf(
            TmuxSessionInfo(TmuxSessionId(0), "main", 1, 0, 0L, current = true),
            TmuxSessionInfo(TmuxSessionId(3), "work", 1, 0, 0L, current = false),
        )
        val console = showTmuxConsole(selected = 0, sessions = sessions)
        val activity = composeTestRule.activity
        openTmuxSessions()
        composeTestRule.onNodeWithTag("tmux_session_actions_\$3").performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_rename_session)).performClick()

        val field = composeTestRule.onNodeWithTag("tmux_session_name_field")
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("work")))
        field.performTextReplacement("")
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_rename_session_confirm)).assertIsNotEnabled()
        field.performTextReplacement("play")
        field.performImeAction()

        org.mockito.Mockito.verify(console.viewModel).renameTmuxSession(TmuxSessionId(3), "play")
        // Back to the list, which follows the new name once tmux announced it.
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_sessions_title)).assertIsDisplayed()
    }

    @Test
    fun killingATmuxSessionAsksFirstAndWarnsBeforeTheLastOne() {
        val main = TmuxSessionInfo(TmuxSessionId(0), "main", 1, 0, 0L, current = true)
        val work = TmuxSessionInfo(TmuxSessionId(3), "work", 1, 0, 0L, current = false)
        val console = showTmuxConsole(selected = 0, sessions = listOf(main, work))
        val activity = composeTestRule.activity
        openTmuxSessions()

        composeTestRule.onNodeWithTag("tmux_session_actions_\$3").performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session)).performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session_confirm, "work")).assertIsDisplayed()
        composeTestRule.onNodeWithText(activity.getString(R.string.button_cancel)).performClick()
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).killTmuxSession(TmuxSessionId(3), false)
        composeTestRule.onNodeWithTag("tmux_session_actions_\$3").performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session)).performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session_button)).performClick()
        org.mockito.Mockito.verify(console.viewModel).killTmuxSession(TmuxSessionId(3), false)

        // Only the shown session is left: killing it disconnects, and the user is told so.
        console.state.update { it.copy(tmux = it.tmux?.copy(sessions = listOf(main))) }
        composeTestRule.onNodeWithTag("tmux_session_actions_\$0").performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session)).performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_last_session_confirm, "main")).assertIsDisplayed()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session_button)).performClick()
        org.mockito.Mockito.verify(console.viewModel).killTmuxSession(TmuxSessionId(0), true)
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_sessions_title)).assertDoesNotExist()
    }

    @Test
    fun killDialogNeverCallsASessionTheLastWhileTheListIsUnknown() {
        val main = TmuxSessionInfo(TmuxSessionId(0), "main", 1, 0, 0L, current = true)
        val work = TmuxSessionInfo(TmuxSessionId(3), "work", 1, 0, 0L, current = false)
        val console = showTmuxConsole(selected = 0, sessions = listOf(main, work))
        val activity = composeTestRule.activity
        openTmuxSessions()
        composeTestRule.onNodeWithTag("tmux_session_actions_\$0").performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session)).performClick()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session_confirm, "main")).assertIsDisplayed()

        // The list is gone, for example because the connection attached again: nothing is known about other sessions.
        console.state.update { it.copy(tmux = it.tmux?.copy(sessions = null)) }
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session_confirm, "main")).assertDoesNotExist()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_last_session_confirm, "main")).assertDoesNotExist()
        composeTestRule.onNodeWithText(activity.getString(R.string.console_tmux_kill_session_button)).assertDoesNotExist()
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).killTmuxSession(TmuxSessionId(0), true)
    }

    private fun openTmuxSessions() {
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.button_more_options)).performClick()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_menu_tmux_sessions)).performClick()
    }

    @Test
    fun hostWithoutTmuxHasNoTabBar() {
        val bridge = terminalPageBridge(Host(id = UUID(0, 1), nickname = "plain host"))
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false)))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(UUID(0, 1))

        composeTestRule.onNodeWithTag("terminal").assertIsDisplayed()
        composeTestRule.onNodeWithTag("tmux_tab_bar").assertDoesNotExist()
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_tmux_new_window)).assertDoesNotExist()
        org.mockito.Mockito.verify(bridge, org.mockito.Mockito.atLeastOnce()).terminalEmulator
    }

    @Test
    fun swipeOnATmuxHostStaysWithinItsTabs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean(PreferenceConstants.SWIPE_SESSIONS, true).commit()
        val otherHost = terminalPageBridge(Host(id = UUID(0, 2), nickname = "other host"))
        val console = showTmuxConsole(selected = 1, otherHosts = listOf(otherHost))

        // The last tab: swiping on does not reach the next host.
        composeTestRule.onNodeWithTag("terminal").performTouchInput { swipeLeft() }
        composeTestRule.waitForIdle()
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).selectBridge(org.mockito.ArgumentMatchers.anyInt())
        // The window ID is an Int at runtime, so an Int matcher stands for any window.
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).selectTmuxWindow(TmuxWindowId(org.mockito.ArgumentMatchers.anyInt()))

        composeTestRule.onNodeWithTag("terminal").performTouchInput { swipeRight() }
        composeTestRule.waitForIdle()
        org.mockito.Mockito.verify(console.viewModel).selectTmuxWindow(TmuxWindowId(0))
        org.mockito.Mockito.verify(console.viewModel, org.mockito.Mockito.never()).selectBridge(org.mockito.ArgumentMatchers.anyInt())
    }

    @Test
    fun tmuxTabNamesTheDirectoryOfItsShell() {
        showTmuxConsole(selected = 0, directories = mapOf(TmuxWindowId(0) to "src"))

        composeTestRule.onNodeWithText("0: shell · src").assertIsDisplayed()
        composeTestRule.onNodeWithText("1: vim").assertIsDisplayed()
    }

    @Test
    fun tmuxTabsMarkNewOutputAndBellsOfWindowsNotInView() {
        val console = showTmuxConsole(selected = 0, activity = mapOf(TmuxWindowId(1) to TmuxWindowActivity.OUTPUT))
        val other = composeTestRule.onNodeWithTag("tmux_tab_@1")
        other.assert(hasContentDescription("New output"))
        composeTestRule.onNodeWithTag("tmux_tab_mark_@1", useUnmergedTree = true).assertIsDisplayed()

        // A bell replaces the dot.
        console.state.update { it.copy(tmux = it.tmux?.copy(activity = mapOf(TmuxWindowId(1) to TmuxWindowActivity.BELL))) }
        composeTestRule.waitForIdle()
        other.assert(hasContentDescription("Bell"))
        other.assert(hasContentDescription("New output").not())

        // The window in view never shows a mark, and a cleared mark disappears.
        console.state.update { it.copy(tmux = it.tmux?.copy(activity = mapOf(TmuxWindowId(0) to TmuxWindowActivity.BELL))) }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("tmux_tab_mark_@0", useUnmergedTree = true).assertDoesNotExist()
        composeTestRule.onNodeWithTag("tmux_tab_mark_@1", useUnmergedTree = true).assertDoesNotExist()
        other.assert(hasContentDescription("Bell").not())
    }

    @Test
    fun softKeyboardStaysWhenTheServerClosesTheShownTmuxWindow() {
        val console = showTmuxConsole(selected = 1)
        val keyboard = shadowOf(composeTestRule.activity.getSystemService(InputMethodManager::class.java))
        setImeInsets(visible = true)

        // tmux closed window 1 on the server: the console shows window 0 without a tap.
        console.state.update { it.copy(tmux = it.tmux?.copy(windows = it.tmux.windows.take(1), selectedWindow = TmuxWindowId(0))) }
        composeTestRule.waitForIdle()
        // Android hides the keyboard while the closed window's terminal goes away.
        setImeInsets(visible = false)

        assertTrue("The keyboard stays as the user left it", keyboard.isSoftInputVisible)
    }

    @Test
    fun softKeyboardTheUserHidesStaysHiddenOnATmuxHost() {
        showTmuxConsole(selected = 1)
        val keyboard = shadowOf(composeTestRule.activity.getSystemService(InputMethodManager::class.java))
        setImeInsets(visible = true)
        assertTrue(keyboard.isSoftInputVisible)

        // Back closes the keyboard while the tab stays: that is the user's choice.
        setImeInsets(visible = false)

        assertFalse(keyboard.isSoftInputVisible)
    }

    /** Reports the software keyboard as shown or hidden, as Android does through the window insets. */
    private companion object {
        /** Pixels of a software keyboard; any height above zero is a shown one. */
        const val IME_HEIGHT = 600
    }

    private fun setImeInsets(visible: Boolean) {
        composeTestRule.runOnIdle {
            val ime = WindowInsetsCompat.Type.ime()
            val insets = WindowInsetsCompat.Builder()
                .setInsets(ime, Insets.of(0, 0, 0, if (visible) IME_HEIGHT else 0))
                .setVisible(ime, visible)
                .build()

            // Compose reads the insets the view it draws in receives.
            fun dispatch(view: View) {
                if (view.javaClass.name.endsWith("AndroidComposeView")) ViewCompat.dispatchApplyWindowInsets(view, insets)
                if (view is ViewGroup) for (i in 0 until view.childCount) dispatch(view.getChildAt(i))
            }
            dispatch(composeTestRule.activity.window.decorView)
        }
        composeTestRule.waitForIdle()
    }

    @Test
    fun tmuxPrefixChipShowsWhileThePrefixWaits() {
        val console = showTmuxConsole(selected = 0)
        composeTestRule.onNodeWithTag("tmux_prefix_chip").assertDoesNotExist()

        console.state.update { it.copy(tmux = it.tmux?.copy(prefixPending = true)) }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("tmux_prefix_chip").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.console_tmux_prefix_pending_description)).assertIsDisplayed()

        console.state.update { it.copy(tmux = it.tmux?.copy(prefixPending = false)) }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("tmux_prefix_chip").assertDoesNotExist()
    }

    @Test
    fun tmuxFailureIsShownOnceAndMarkedAsShown() {
        val console = showTmuxConsole(selected = 0)
        val failure = TmuxActionFailure(TmuxAction.NEW_WINDOW, 1)

        console.state.update { it.copy(tmux = it.tmux?.copy(failure = failure)) }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_tmux_new_window_failed)).assertIsDisplayed()
        org.mockito.Mockito.verify(console.viewModel).tmuxFailureShown(failure)
    }

    private fun showPlainConsole(
        shell: (TerminalBridge) -> ConsoleShellState?,
        lastOutput: String?,
        emulator: TerminalEmulator = TerminalEmulatorFactory.create(),
        urls: List<TerminalUrl> = emptyList(),
    ): ConsoleViewModel {
        val bridge = terminalPageBridge(Host(id = UUID(0, 1), nickname = "plain host"), emulator)
        `when`(bridge.scanForURLs()).thenReturn(urls)
        val viewModel = mock(ConsoleViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(ConsoleUiState(bridges = listOf(bridge), isLoading = false, shell = shell(bridge))))
        `when`(viewModel.networkStatusMessages).thenReturn(MutableSharedFlow())
        `when`(viewModel.lastCommandOutput()).thenReturn(lastOutput)
        setContent(mockConsoleViewModel = viewModel)
        navigateToConsoleScreen(UUID(0, 1))
        return viewModel
    }

    private fun clipboardText(): String? {
        val clipboard = composeTestRule.activity.getSystemService(android.content.ClipboardManager::class.java)
        return clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun openOverflowMenu() {
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.button_more_options)).performClick()
    }

    @Test
    fun overflowMenuOpensOnlyOnceTheSoftKeyboardIsGone() {
        showPlainConsole(shell = { null }, lastOutput = null)
        val keyboard = shadowOf(composeTestRule.activity.getSystemService(InputMethodManager::class.java))
        setImeInsets(visible = true)
        assertTrue(keyboard.isSoftInputVisible)
        val disconnect = composeTestRule.activity.getString(R.string.list_host_disconnect)

        openOverflowMenu()
        // Placed now, the menu would move under the finger while the keyboard goes away.
        composeTestRule.onNodeWithText(disconnect).assertDoesNotExist()
        assertFalse("The console hides the keyboard for the menu", keyboard.isSoftInputVisible)

        setImeInsets(visible = false)
        composeTestRule.onNodeWithText(disconnect).assertIsDisplayed()
    }

    @Test
    fun secondTapWhileTheMenuWaitsForTheKeyboardIsIgnored() {
        val viewModel = showPlainConsole(shell = { null }, lastOutput = null)
        setImeInsets(visible = true)

        openOverflowMenu()
        openOverflowMenu()

        org.mockito.Mockito.verify(viewModel, org.mockito.Mockito.times(1)).refreshMenuState()
        setImeInsets(visible = false)
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.list_host_disconnect)).assertIsDisplayed()
    }

    @Test
    fun overflowMenuOpensAfterASecondWhenTheKeyboardNeverReportsHidden() {
        showPlainConsole(shell = { null }, lastOutput = null)
        setImeInsets(visible = true)
        val disconnect = composeTestRule.activity.getString(R.string.list_host_disconnect)
        composeTestRule.mainClock.autoAdvance = false
        try {
            openOverflowMenu()
            composeTestRule.mainClock.advanceTimeBy(900)
            composeTestRule.onNodeWithText(disconnect).assertDoesNotExist()

            // The insets still report the keyboard: the menu opens anyway.
            composeTestRule.mainClock.advanceTimeBy(200)
            composeTestRule.onNodeWithText(disconnect).assertIsDisplayed()
        } finally {
            composeTestRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun overflowMenuOpensAtOnceWithoutASoftKeyboard() {
        showPlainConsole(shell = { null }, lastOutput = null)
        composeTestRule.onNodeWithContentDescription(composeTestRule.activity.getString(R.string.button_more_options)).assertIsDisplayed()
        composeTestRule.mainClock.autoAdvance = false
        try {
            openOverflowMenu()
            composeTestRule.mainClock.advanceTimeByFrame()
            composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.list_host_disconnect)).assertIsDisplayed()
        } finally {
            composeTestRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun copyLastOutputIsDisabledWithoutAFinishedCommand() {
        showPlainConsole(shell = { null }, lastOutput = null)
        openOverflowMenu()

        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_menu_copy_last_output)).assertIsNotEnabled()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_menu_failed_commands)).assertDoesNotExist()
    }

    @Test
    fun copyLastOutputCopiesItAndConfirms() {
        showPlainConsole(shell = { null }, lastOutput = "total 0")
        openOverflowMenu()

        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_menu_copy_last_output)).performClick()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_last_output_copied)).assertIsDisplayed()
        assertEquals("total 0", clipboardText())
    }

    @Test
    fun failedCommandsListsThemAndCopiesTheTappedOne() {
        val failed = listOf(
            ShellCommand("make test", startedAt = 0L, finishedAt = 1_000L, exitCode = 2, durationMillis = 42_000L),
            ShellCommand(null, startedAt = 0L, finishedAt = 1_000L, exitCode = 1, durationMillis = 1_000L),
        )
        var bridge: TerminalBridge? = null
        showPlainConsole(
            shell = { shown ->
                bridge = shown
                ConsoleShellState(shown, failed.first(), failed)
            },
            lastOutput = null,
        )
        openOverflowMenu()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_menu_failed_commands)).performClick()

        composeTestRule.onNodeWithText("make test").assertIsDisplayed()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_failed_command_unnamed)).assertIsDisplayed()
        composeTestRule.onNodeWithText("Exit 2", substring = true).assertIsDisplayed()

        composeTestRule.onNodeWithText("make test").performClick()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_failed_command_copied)).assertIsDisplayed()
        assertEquals("make test", clipboardText())
        // Copied only: nothing is typed into the terminal.
        org.mockito.Mockito.verify(bridge!!, org.mockito.Mockito.never()).injectString(org.mockito.ArgumentMatchers.anyString())
    }

    private fun startedActivity(): Intent? = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity

    private fun openUrlScan(urls: List<TerminalUrl>) {
        showPlainConsole(shell = { null }, lastOutput = null, urls = urls)
        openOverflowMenu()
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.console_menu_urlscan)).performClick()
    }

    @Test
    fun urlScanTapOpensTheUrl() {
        openUrlScan(listOf(TerminalUrl("https://example.com/a", TerminalUrlSource.AutoDetected)))

        composeTestRule.onNodeWithText("https://example.com/a").performClick()
        composeTestRule.waitForIdle()

        val intent = startedActivity()
        assertEquals(Intent.ACTION_VIEW, intent?.action)
        assertEquals("https://example.com/a", intent?.dataString)
    }

    @Test
    fun urlScanLongPressCopiesTheLinkAndConfirms() {
        openUrlScan(listOf(TerminalUrl("https://example.com/copy", TerminalUrlSource.Osc8)))

        composeTestRule.onNodeWithText("https://example.com/copy").performTouchInput { longClick() }
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.url_scan_copy_link)).performClick()

        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.url_scan_link_copied)).assertIsDisplayed()
        assertEquals("https://example.com/copy", clipboardText())
        assertNull("copying opens nothing", startedActivity())
    }

    @Test
    fun urlScanLongPressSharesTheLinkThroughTheChooser() {
        openUrlScan(listOf(TerminalUrl("https://example.com/share", TerminalUrlSource.AutoDetected)))

        composeTestRule.onNodeWithText("https://example.com/share").performTouchInput { longClick() }
        composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.url_scan_share_link)).performClick()
        composeTestRule.waitForIdle()

        val chooser = startedActivity()
        assertEquals(Intent.ACTION_CHOOSER, chooser?.action)
        @Suppress("DEPRECATION")
        val send = chooser?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertEquals(Intent.ACTION_SEND, send?.action)
        assertEquals("text/plain", send?.type)
        assertEquals("https://example.com/share", send?.getStringExtra(Intent.EXTRA_TEXT))
    }
}
