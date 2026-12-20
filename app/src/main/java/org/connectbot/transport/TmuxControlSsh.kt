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

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.R
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.sshlib.SshSession
import org.connectbot.tmux.TmuxCommands
import org.connectbot.tmux.TmuxControlClient
import org.connectbot.tmux.TmuxControlClosedException
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxPrefixKey
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SSH transport that attaches to a tmux session in control mode instead of
 * starting a login shell.
 *
 * `tmux -CC` runs on an exec channel with a PTY, so the server never reads the
 * login shell's interactive startup files; a `.zshrc` that execs tmux does not
 * interfere. Each tmux window then gets its own bridge, see [TmuxControlSession].
 * When control mode cannot start, the same connection opens a normal shell
 * after one line that says why.
 */
class TmuxControlSsh : SSH {
    constructor() : super()

    constructor(host: Host?, bridge: TerminalBridge?, manager: TerminalManager?) : super(host, bridge, manager)

    private class Control(
        val channel: SshSession,
        val scope: CoroutineScope,
        val session: TmuxControlSession,
        val hostOutput: Channel<ByteArray>,
    ) {
        @Volatile
        var serverExit = false

        val closing = AtomicBoolean()
    }

    @Volatile
    private var control: Control? = null

    @VisibleForTesting
    internal var dispatchers: CoroutineDispatchers? = null

    override suspend fun connect(scope: CoroutineScope, dispatchers: CoroutineDispatchers, encoding: String) {
        this.dispatchers = dispatchers
        super.connect(scope, dispatchers, encoding)
    }

    override suspend fun openInteractiveSession() = attachOrOpenShell()

    @VisibleForTesting
    internal suspend fun attachOrOpenShell() {
        val failure = try {
            startControlMode()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "tmux control mode failed to start")
            string(R.string.terminal_tmux_reason_error, e.message ?: e.javaClass.simpleName)
        } ?: return
        bridge?.outputLine(string(R.string.terminal_tmux_fallback, failure))
        openShellSession()
    }

    /** Attaches to tmux; returns null on success, otherwise why control mode did not start. */
    @VisibleForTesting
    internal suspend fun startControlMode(): String? {
        val currentHost = host ?: return string(R.string.terminal_tmux_reason_session_failed)
        val name = currentHost.tmuxSessionName
        if (!TmuxCommands.isValidSessionName(name)) return string(R.string.terminal_tmux_reason_invalid_name, name)
        val ioDispatcher = checkNotNull(dispatchers) { "connect() was not called" }.io
        val channel = client?.openSession() ?: return string(R.string.terminal_tmux_reason_session_failed)
        var attached = false
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        try {
            if (!channel.requestPty(getEmulation() ?: "xterm", columns, rows, width, height)) {
                return string(R.string.terminal_tmux_reason_pty_rejected)
            }
            if (!channel.requestExec(TmuxCommands.attachCommand(name))) {
                return string(R.string.terminal_tmux_reason_exec_rejected)
            }

            val tmux = TmuxControlClient { channel.write(it) }
            val preamble = Preamble()
            scope.launch {
                try {
                    for (data in channel.stdout) {
                        if (!tmux.entered.isCompleted) preamble.add(data)
                        tmux.feed(data)
                    }
                } finally {
                    tmux.close("tmux channel closed")
                    tmux.closeNotifications()
                }
            }
            scope.launch {
                for (data in channel.stderr) preamble.add(data)
            }

            val entered = withTimeoutOrNull(ENTER_TIMEOUT_MILLIS) {
                try {
                    tmux.entered.await()
                    true
                } catch (e: TmuxControlClosedException) {
                    false
                }
            }
            if (entered != true) {
                return when {
                    entered == null -> string(R.string.terminal_tmux_reason_timeout, (ENTER_TIMEOUT_MILLIS / 1000).toInt())

                    else -> preamble.lastLine()?.let { string(R.string.terminal_tmux_reason_ended_output, it) }
                        ?: string(R.string.terminal_tmux_reason_ended)
                }
            }

            val hostBridge = bridge
            val hostOutput = Channel<ByteArray>(Channel.UNLIMITED)
            lateinit var started: Control
            val session = TmuxControlSession(
                hostSessionName = name,
                client = tmux,
                scope = scope,
                createWindowBridge = { transport -> checkNotNull(hostBridge).createTmuxWindowBridge(transport) },
                backgroundWindows = currentHost.tmuxBackgroundWindows,
                onFinished = { serverExit ->
                    started.serverExit = serverExit
                    hostBridge?.clearTmuxSession(started.session)
                    // The host bridge's relay ends with this channel and reports the end.
                    hostOutput.close()
                },
            )
            started = Control(channel, scope, session, hostOutput)
            control = started
            attached = true
            bridge?.outputLine(string(R.string.terminal_tmux_attached, name))
            sessionOpen = true
            hostBridge?.setTmuxSession(session)
            usePrefix(tmux, session, currentHost.tmuxPrefix, scope)
            session.start()
            bridge?.onConnected()
            return null
        } finally {
            if (!attached) {
                scope.cancel()
                channel.close()
            }
        }
    }

    // The host bridge shows no pane. Its relay waits on this stream, which ends with control mode.
    override fun getOutputStreams(): List<ReceiveChannel<ByteArray>>? = control?.let { listOf(it.hostOutput) } ?: super.getOutputStreams()

    override suspend fun onOutputComplete() {
        val current = control ?: return super.onOutputComplete()
        // %exit from the server ends the session like a shell exit; a lost channel does not.
        onDisconnect(if (current.serverExit) DisconnectReason.SESSION_EXIT else DisconnectReason.REMOTE_EOF)
    }

    override fun onOutputFailure(cause: Exception) {
        if (control == null) return super.onOutputFailure(cause)
        onDisconnect(DisconnectReason.IO_ERROR)
    }

    // Input to the host bridge itself must never reach the control channel as tmux commands.
    override suspend fun write(buffer: ByteArray) {
        if (control == null) super.write(buffer)
    }

    override suspend fun close() {
        // SSH defers closing during the network grace period; tmux stays attached meanwhile.
        if (bridge?.isInGracePeriod() == true) return super.close()
        try {
            val current = control
            if (current != null && current.closing.compareAndSet(false, true)) {
                withContext(NonCancellable) {
                    try {
                        current.session.detach(DETACH_TIMEOUT_MILLIS)
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to detach from tmux")
                    } finally {
                        release("tmux session") { current.session.stop(DETACH_TIMEOUT_MILLIS) }
                        release("tmux scope") { current.scope.cancel() }
                        release("tmux channel") { current.channel.close() }
                    }
                }
            }
        } finally {
            super.close()
        }
    }

    private suspend fun release(name: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            Timber.w(e, "Failed to release %s", name)
        }
    }

    /**
     * Has [session] emulate the host's own prefix [override], or else the prefix tmux has
     * set (`show-options -gv prefix`), asked for before the session sends its first command.
     */
    private suspend fun usePrefix(tmux: TmuxControlClient, session: TmuxControlSession, override: String, scope: CoroutineScope) {
        // An override the editor would not save, such as one from an imported file, is no
        // override: the prefix set in tmux applies.
        val overridden = TmuxPrefixKey.parse(override)
        if (overridden != null) {
            session.prefix.use(overridden)
            return
        }
        val reply = tmux.send(listOf(TmuxCommands.showOption("prefix"))).single()
        scope.launch {
            try {
                val result = reply.await().result
                if (result.success) session.prefix.use(TmuxPrefixKey.parse(result.text.trim()))
            } catch (e: TmuxControlClosedException) {
                Timber.d(e, "tmux ended before reporting its prefix")
            }
        }
    }

    private fun string(id: Int, vararg args: Any): String = manager?.res?.getString(id, *args) ?: "tmux control mode: $id"

    /** Keeps the start of what the server printed before control mode, to explain a failure. */
    private class Preamble {
        private val bytes = ByteArrayOutputStream()

        @Synchronized
        fun add(data: ByteArray) {
            bytes.write(data, 0, minOf(data.size, MAX_PREAMBLE_BYTES - bytes.size()))
        }

        @Synchronized
        fun lastLine(): String? = bytes.toString(Charsets.UTF_8.name()).lineSequence()
            .map { line -> line.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim() }
            .lastOrNull { it.isNotEmpty() }
            ?.take(MAX_REASON_LENGTH)
    }

    companion object {
        /** How long tmux gets to announce control mode before the connection falls back to a shell. */
        const val ENTER_TIMEOUT_MILLIS = 15_000L

        /** How long a detach waits for tmux to confirm before the connection closes anyway. */
        const val DETACH_TIMEOUT_MILLIS = 2_000L

        private const val MAX_PREAMBLE_BYTES = 4096
        private const val MAX_REASON_LENGTH = 200
    }
}
