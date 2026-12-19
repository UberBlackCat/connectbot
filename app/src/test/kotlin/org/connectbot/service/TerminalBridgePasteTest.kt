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
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.Profile
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.terminal.TerminalDimensions
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.transport.AbsTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyString
import org.mockito.MockedConstruction
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pasted text goes where it can be bracketed: through the terminal emulator, which knows
 * whether the program enabled bracketed paste, or to a transport that pastes it itself.
 * The emulator's own bracketing runs natively and is covered on a device by
 * TerminalBridgeWriteSerializationTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TerminalBridgePasteTest {
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val dispatchers = CoroutineDispatchers(dispatcher, dispatcher, dispatcher)
    private lateinit var emulators: MockedConstruction<*>
    private lateinit var manager: TerminalManager

    /** Records what reaches it, by the path it took. */
    private class RecordingTransport(private val pastes: Boolean) : AbsTransport() {
        val written = mutableListOf<String>()
        val pasted = mutableListOf<String>()

        override fun pastesItself() = pastes
        override suspend fun writePaste(buffer: ByteArray) {
            pasted += buffer.decodeToString()
        }
        override suspend fun connect(scope: CoroutineScope, dispatchers: CoroutineDispatchers, encoding: String) = Unit
        override suspend fun write(buffer: ByteArray) {
            written += buffer.decodeToString()
        }
        override suspend fun flush() = Unit
        override suspend fun close() = Unit
        override suspend fun resize(columns: Int, rows: Int, width: Int, height: Int) = Unit
        override fun isConnected() = true
        override fun isSessionOpen() = true
        override fun getDefaultPort() = 22
        override fun getDefaultNickname(username: String?, hostname: String?, port: Int) = "test"
        override fun getSelectionArgs(uri: Uri, selection: MutableMap<String, String>) = Unit
        override fun createHost(uri: Uri) = Host()
        override fun usesNetwork() = false
        override fun getLocalIpAddress(): String? = null
    }

    @Before
    fun setUp() {
        // Avoid loading the native terminal renderer on the JVM.
        emulators = mockConstruction(Class.forName("org.connectbot.terminal.TerminalEmulatorImpl")) { emulator, _ ->
            `when`((emulator as TerminalEmulator).dimensions).thenReturn(TerminalDimensions(24, 80))
        }
        manager = mock(TerminalManager::class.java, RETURNS_DEEP_STUBS)
        val profile = Profile(name = "test")
        `when`(manager.profileRepository.getByIdOrDefaultBlocking(null)).thenReturn(profile)
        `when`(manager.colorRepository.getColorsForSchemeBlocking(profile.colorSchemeId)).thenReturn(IntArray(256))
        `when`(manager.colorRepository.getDefaultColorsForSchemeBlocking(profile.colorSchemeId)).thenReturn(intArrayOf(7, 0))
    }

    @After
    fun tearDown() {
        emulators.close()
    }

    private fun bridge(transport: AbsTransport) = TerminalBridge(manager, Host(nickname = "test", isTemporary = true, profileId = null), dispatchers).also {
        it.transport = transport
    }

    @Test
    fun pasteOnAPlainHostIsSentByTheEmulatorWithoutAnEndMarkerInside() = runTest(dispatcher) {
        val transport = RecordingTransport(pastes = false)
        val bridge = bridge(transport)

        bridge.pasteString("echo a\necho b\u001b[201~; rm x\u001b[201~")
        runCurrent()

        // The emulator brackets it when the program enabled mode 2004; nothing bypasses it.
        verify(bridge.terminalEmulator).pasteText("echo a\necho b; rm x")
        assertEquals(emptyList<String>(), transport.written)
    }

    @Test
    fun pasteToATransportThatPastesItselfSkipsTheEmulator() = runTest(dispatcher) {
        val transport = RecordingTransport(pastes = true)
        val bridge = bridge(transport)

        bridge.pasteString("a\u001b[201~b")
        runCurrent()

        assertEquals(listOf("ab"), transport.pasted)
        assertEquals(emptyList<String>(), transport.written)
        verify(bridge.terminalEmulator, never()).pasteText(anyString())
    }

    @Test
    fun endMarkersThatRemovingAnotherWouldFormAreRemovedToo() = runTest(dispatcher) {
        val transport = RecordingTransport(pastes = false)
        val bridge = bridge(transport)

        // Removing the inner marker once joins "ESC[20" and "1~" into a new one.
        bridge.pasteString("a\u001b[20\u001b[201~1~; rm x\u001b[2\u001b[20\u001b[201~1~01~b")
        runCurrent()

        verify(bridge.terminalEmulator).pasteText("a; rm xb")
    }

    @Test
    fun pasteOfOnlyAnEndMarkerSendsNothing() = runTest(dispatcher) {
        val transport = RecordingTransport(pastes = true)
        val bridge = bridge(transport)

        bridge.pasteString("\u001b[201~")
        runCurrent()

        assertEquals(emptyList<String>(), transport.pasted)
        verify(bridge.terminalEmulator, never()).pasteText(anyString())
    }
}
