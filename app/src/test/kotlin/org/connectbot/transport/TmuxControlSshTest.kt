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

package org.connectbot.transport

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.connectbot.R
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshSession
import org.connectbot.tmux.TmuxCommands
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxPrefixKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TmuxControlSshTest {
    private val res = ApplicationProvider.getApplicationContext<Context>().resources
    private val bridge = mock(TerminalBridge::class.java)
    private val client = mock(SshClient::class.java)
    private val tmuxChannel = FakeSession()
    private val shellChannel = FakeSession()

    private fun TestScope.transport(host: Host = Host(hostname = "example.com", tmuxControlMode = true, tmuxSessionName = "work")): TmuxControlSsh {
        val manager = mock(TerminalManager::class.java)
        `when`(manager.res).thenReturn(res)
        return TmuxControlSsh(host, bridge, manager).also { ssh ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            ssh.dispatchers = CoroutineDispatchers(dispatcher, dispatcher, dispatcher)
            SSH::class.java.getDeclaredField("client").apply {
                isAccessible = true
                set(ssh, client)
            }
        }
    }

    private suspend fun openSessions() {
        `when`(client.openSession()).thenReturn(tmuxChannel, shellChannel)
    }

    @Test
    fun onlySshHostsWithControlModeAttachToTmux() {
        assertTrue(TransportFactory.getTransport(Host(protocol = "ssh", tmuxControlMode = true)) is TmuxControlSsh)
        assertFalse(TransportFactory.getTransport(Host(protocol = "ssh")) is TmuxControlSsh)
        assertTrue(TransportFactory.getTransport(Host(protocol = "mosh", tmuxControlMode = true)) is Mosh)
        assertTrue(TransportFactory.getTransport(Host(protocol = "telnet", tmuxControlMode = true)) is Telnet)
        assertTrue(TransportFactory.getTransport(Host(protocol = "local", tmuxControlMode = true)) is Local)
    }

    @Test
    fun attachRunsTmuxOnExecChannelWithPty() = runTest {
        openSessions()
        val ssh = transport()
        val start = async { ssh.startControlMode() }
        runCurrent()
        tmuxChannel.server("\u001bP1000p%begin 1 1 0\r\n%end 1 1 0\r\n")

        assertNull(start.await())
        assertEquals(listOf("pty", "exec:${TmuxCommands.attachCommand("work")}"), tmuxChannel.requests)
        assertTrue(ssh.isSessionOpen())
        assertEquals(1, bridgeCalls("setTmuxSession").size)
        verify(bridge).onConnected()
        verify(bridge).outputLine(res.getString(R.string.terminal_tmux_attached, "work"))
        assertFalse(tmuxChannel.closed)
        ssh.stopForTest()
    }

    @Test
    fun prefixIsReadFromTmuxUnlessTheHostSetsOne() = runTest {
        openSessions()
        val ssh = transport()
        attach(ssh)
        val showPrefix = TmuxCommands.showOption("prefix")
        // The question goes out before the session's own first command.
        assertEquals(showPrefix + "\n", tmuxChannel.written.first())
        val session = attachedSession()
        assertNull(session.prefix.prefixKey)

        tmuxChannel.server("%begin 1 2 1\r\nC-j\r\n%end 1 2 1\r\n")
        runCurrent()
        assertEquals(TmuxPrefixKey.parse("C-j"), session.prefix.prefixKey)
        ssh.stopForTest()
    }

    @Test
    fun hostPrefixIsUsedWithoutAskingTmux() = runTest {
        openSessions()
        val ssh = transport(Host(hostname = "example.com", tmuxControlMode = true, tmuxSessionName = "work", tmuxPrefix = "C-b"))
        attach(ssh)

        assertTrue(tmuxChannel.written.none { it.startsWith("show-options") })
        assertEquals(TmuxPrefixKey.parse("C-b"), attachedSession().prefix.prefixKey)
        ssh.stopForTest()
    }

    @Test
    fun invalidHostPrefixFallsBackToThePrefixOfTmux() = runTest {
        openSessions()
        // Such as from an imported host file: the editor would not have saved it.
        val ssh = transport(Host(hostname = "example.com", tmuxControlMode = true, tmuxSessionName = "work", tmuxPrefix = "F12"))
        attach(ssh)

        assertEquals(TmuxCommands.showOption("prefix") + "\n", tmuxChannel.written.first())
        val session = attachedSession()
        tmuxChannel.server("%begin 1 2 1\r\nC-j\r\n%end 1 2 1\r\n")
        runCurrent()
        assertEquals(TmuxPrefixKey.parse("C-j"), session.prefix.prefixKey)
        ssh.stopForTest()
    }

    @Test
    fun rejectedExecFallsBackToShellOnSameConnection() = runTest {
        openSessions()
        tmuxChannel.execResult = false
        val ssh = transport()

        ssh.attachOrOpenShell()

        assertTrue(tmuxChannel.closed)
        assertEquals(listOf("pty", "shell"), shellChannel.requests)
        verify(bridge).outputLine(fallback(R.string.terminal_tmux_reason_exec_rejected))
        verify(bridge).onConnected()
        assertTrue(bridgeCalls("setTmuxSession").isEmpty())
        // The fallback shell is a plain SSH session: its output reaches the host bridge.
        assertEquals(listOf(shellChannel.stdout, shellChannel.stderr), ssh.getOutputStreams())
    }

    @Test
    fun channelEndingBeforeControlModeFallsBackWithServerMessage() = runTest {
        openSessions()
        val ssh = transport()
        val fallback = async { ssh.attachOrOpenShell() }
        runCurrent()
        tmuxChannel.server("zsh:1: command not found: tmux\r\n")
        tmuxChannel.stdout.close()
        fallback.await()

        verify(bridge).outputLine(fallback(R.string.terminal_tmux_reason_ended_output, "zsh:1: command not found: tmux"))
        assertTrue(tmuxChannel.closed)
        assertEquals(listOf("pty", "shell"), shellChannel.requests)
    }

    @Test
    fun noControlModeWithinTimeoutFallsBack() = runTest {
        openSessions()
        val ssh = transport()
        val fallback = async { ssh.attachOrOpenShell() }
        runCurrent()
        tmuxChannel.server("Last login: today\r\n")
        advanceTimeBy(TmuxControlSsh.ENTER_TIMEOUT_MILLIS - 1)
        runCurrent()
        assertTrue(shellChannel.requests.isEmpty())

        advanceTimeBy(2)
        fallback.await()
        verify(bridge).outputLine(fallback(R.string.terminal_tmux_reason_timeout, 15))
        assertTrue(tmuxChannel.closed)
        assertEquals(listOf("pty", "shell"), shellChannel.requests)
    }

    @Test
    fun invalidSessionNameFallsBackWithoutRunningTmux() = runTest {
        openSessions()
        val ssh = transport(Host(hostname = "example.com", tmuxControlMode = true, tmuxSessionName = "a:b"))

        ssh.attachOrOpenShell()

        verify(bridge).outputLine(fallback(R.string.terminal_tmux_reason_invalid_name, "a:b"))
        // The first channel the connection opens is already the shell.
        assertEquals(listOf("pty", "shell"), tmuxChannel.requests)
    }

    @Test
    fun closeDetachesAndWaitsForTmux() = runTest {
        openSessions()
        val ssh = transport()
        attach(ssh)

        val closing = async { ssh.close() }
        runCurrent()
        assertEquals("detach-client\n", tmuxChannel.written.last())
        assertFalse(closing.isCompleted)

        tmuxChannel.server("%exit\r\n\u001b\\")
        closing.await()
        assertEquals(0L, testScheduler.currentTime)
        assertTrue(tmuxChannel.closed)
        // tmux confirmed the detach with %exit; the host stream ends with control mode.
        assertTrue((ssh.getOutputStreams()!!.single() as Channel<ByteArray>).isClosedForReceive)
    }

    @Test
    fun closeIsBoundedEvenWhenTheDetachWriteHangs() = runTest {
        openSessions()
        val ssh = transport()
        attach(ssh)
        tmuxChannel.stuckWrites = true

        val closing = async { ssh.close() }
        runCurrent()
        assertFalse(closing.isCompleted)
        advanceTimeBy(2 * TmuxControlSsh.DETACH_TIMEOUT_MILLIS + 1)
        closing.await()

        assertTrue(tmuxChannel.closed)
        assertTrue(ssh.getOutputStreams()!!.single().isClosedForReceive)
        assertTrue(bridgeCalls("clearTmuxSession").isNotEmpty())
    }

    @Test
    fun closeGivesUpWaitingForAnUnresponsiveServer() = runTest {
        openSessions()
        val ssh = transport()
        attach(ssh)

        val closing = async { ssh.close() }
        runCurrent()
        advanceTimeBy(TmuxControlSsh.DETACH_TIMEOUT_MILLIS + 1)
        closing.await()
        assertTrue(tmuxChannel.closed)
    }

    @Test
    fun serverExitEndsHostBridgeLikeShellExit() = runTest {
        openSessions()
        val ssh = transport()
        attach(ssh)

        tmuxChannel.server("%exit\r\n\u001b\\")
        runCurrent()
        val hostStream = ssh.getOutputStreams()!!.single()
        assertTrue(hostStream.isClosedForReceive)
        ssh.onOutputComplete()

        verify(bridge).dispatchDisconnect(DisconnectReason.SESSION_EXIT)
        ssh.stopForTest()
    }

    @Test
    fun lostChannelEndsHostBridgeAsRemoteEof() = runTest {
        openSessions()
        val ssh = transport()
        attach(ssh)

        tmuxChannel.stdout.close()
        runCurrent()
        ssh.onOutputComplete()

        verify(bridge).dispatchDisconnect(DisconnectReason.REMOTE_EOF)
        ssh.stopForTest()
    }

    @Test
    fun hostBridgeInputNeverReachesTheControlChannel() = runTest {
        openSessions()
        val ssh = transport()
        attach(ssh)
        val before = tmuxChannel.written.size

        ssh.write("kill-server\n".encodeToByteArray())

        assertEquals(before, tmuxChannel.written.size)
        ssh.stopForTest()
    }

    private suspend fun TestScope.attach(ssh: TmuxControlSsh) {
        val start = async { ssh.startControlMode() }
        runCurrent()
        tmuxChannel.server("\u001bP1000p%begin 1 1 0\r\n%end 1 1 0\r\n")
        assertNull(start.await())
        runCurrent()
    }

    /** Ends control mode without a detach round trip, so no coroutine outlives the test. */
    private suspend fun TmuxControlSsh.stopForTest() {
        tmuxChannel.stdout.close()
        close()
    }

    private fun attachedSession() = bridgeCalls("setTmuxSession").single().arguments[0] as TmuxControlSession

    private fun fallback(reason: Int, vararg args: Any) = res.getString(R.string.terminal_tmux_fallback, res.getString(reason, *args))

    private fun bridgeCalls(name: String) = mockingDetails(bridge).invocations.filter { it.method.name.substringBefore('$') == name }

    private class FakeSession : SshSession {
        val requests = mutableListOf<String>()
        val written = mutableListOf<String>()
        var execResult = true
        var closed = false
        var stuckWrites = false
        override val stdout = Channel<ByteArray>(Channel.UNLIMITED)
        override val stderr = Channel<ByteArray>(Channel.UNLIMITED)
        override val exitInfo: Deferred<SessionExit?> = CompletableDeferred()
        override val localChannelNumber = 0
        override val remoteChannelNumber = 0
        override val isOpen get() = !closed

        fun server(text: String) {
            stdout.trySend(text.encodeToByteArray())
        }

        override suspend fun requestPty(term: String, columns: Int, rows: Int, width: Int, height: Int, modes: ByteArray): Boolean {
            requests += "pty"
            return true
        }

        override suspend fun resizeTerminal(columns: Int, rows: Int, width: Int, height: Int) = true

        override suspend fun requestEnv(name: String, value: String) = true

        override suspend fun requestShell(): Boolean {
            requests += "shell"
            return true
        }

        override suspend fun requestExec(command: String): Boolean {
            requests += "exec:$command"
            return execResult
        }

        override suspend fun requestSubsystem(name: String) = false

        override suspend fun write(data: ByteArray) {
            // A hung server: the write never returns, not even when cancelled.
            if (stuckWrites) withContext(NonCancellable) { awaitCancellation() }
            written += data.decodeToString()
        }

        override suspend fun read(): ByteArray? = stdout.receiveCatching().getOrNull()

        override suspend fun readExtended(): Pair<Int, ByteArray>? = null

        override suspend fun sendEof() = Unit

        override fun close() {
            closed = true
        }
    }
}
