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

package org.connectbot.tmux

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.service.TerminalBridge
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** One window of the attached tmux session; [bridge] shows the window's active pane. */
data class TmuxWindow(
    val id: TmuxWindowId,
    val index: Int,
    val name: String,
    val activePane: TmuxPaneId,
    val bridge: TerminalBridge,
)

/**
 * The windows of one tmux session attached in control mode.
 *
 * Every window gets its own [TerminalBridge] fed with the output of the window's
 * active pane; keyboard input to that bridge reaches the pane. Which window the
 * app shows is local to the app: tmux is never asked to select a window, so other
 * clients of the session stay where they are. Only the shown window takes this
 * client's terminal size.
 *
 * All tmux state is handled by one coroutine in [scope], in the order tmux sent it.
 */
class TmuxControlSession internal constructor(
    /** Name of the attached tmux session. */
    val sessionName: String,
    private val client: TmuxControlClient,
    private val scope: CoroutineScope,
    private val createWindowBridge: (TmuxWindowTransport) -> TerminalBridge,
    private val onFinished: (serverExit: Boolean) -> Unit,
) {
    private val _windows = MutableStateFlow<List<TmuxWindow>>(emptyList())

    /** Windows of the session in index order; empty once control mode ended. */
    val windows: StateFlow<List<TmuxWindow>> = _windows.asStateFlow()

    private val _shownWindow = MutableStateFlow<TmuxWindowId?>(null)

    /** The window the app shows, as set by [showWindow]. */
    val shownWindow: StateFlow<TmuxWindowId?> = _shownWindow.asStateFlow()

    private sealed interface Event {
        class Notification(val notification: TmuxNotification, val sequence: Long) : Event

        class Show(val window: TmuxWindowId?) : Event

        class Resize(val window: TmuxWindowId, val columns: Int, val rows: Int) : Event
    }

    private class Size(val columns: Int, val rows: Int)

    private class Entry(
        val id: TmuxWindowId,
        var index: Int,
        var name: String,
        @Volatile var activePane: TmuxPaneId,
        val transport: TmuxWindowTransport,
        val bridge: TerminalBridge,
    ) {
        var filter = TmuxPassthroughFilter()

        /** Output with a sequence up to this one is already part of the last capture. */
        var outputFloor = Long.MAX_VALUE

        /** Pane size of the last capture; a different size means tmux reflowed the screen. */
        var capturedSize: Pair<Int, Int>? = null
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    // Written by the event coroutine only; read by input from other threads.
    private val entries = ConcurrentHashMap<TmuxWindowId, Entry>()
    private val sizes = HashMap<TmuxWindowId, Size>()
    private var shown: TmuxWindowId? = null

    /** Structural notifications up to this sequence are reflected in the last window list. */
    private var structureFloor = 0L

    private val finished = AtomicBoolean()

    private var eventJob: Job? = null

    internal fun start() {
        scope.launch {
            var sequence = 0L
            for (notification in client.notifications) {
                events.trySend(Event.Notification(notification, ++sequence))
            }
            events.close()
        }
        eventJob = scope.launch {
            try {
                synchronize()
                for (event in events) handle(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Timber.d(e, "tmux control mode ended")
            } catch (e: Exception) {
                Timber.e(e, "tmux control mode failed")
            } finally {
                finish()
            }
        }
    }

    /** Shows [window] in the app, or no window. Only the shown window takes this client's size. */
    fun showWindow(window: TmuxWindowId?) {
        events.trySend(Event.Show(window))
    }

    /**
     * Opens a new window without making it the session's current window and returns
     * its ID. The window appears in [windows] once tmux announced it. Call off the main thread.
     */
    suspend fun newWindow(): TmuxWindowId {
        val reply = client.commandOrThrow(TmuxCommands.newBackgroundWindow())
        return TmuxWindowId.parse(reply.text.trim()) ?: throw IOException("tmux: unexpected new-window reply")
    }

    /** Kills [window] on the server, ending the programs in it. Call off the main thread. */
    suspend fun killWindow(window: TmuxWindowId) {
        client.commandOrThrow(TmuxCommands.killWindow(window))
    }

    internal fun onWindowResized(window: TmuxWindowId, columns: Int, rows: Int) {
        events.trySend(Event.Resize(window, columns, rows))
    }

    internal suspend fun sendKeys(window: TmuxWindowId, bytes: ByteArray) {
        val pane = entries[window]?.activePane ?: throw IOException("tmux window $window is closed")
        logFailures(client.send(TmuxCommands.sendKeys(pane, bytes)))
    }

    /** Detaches this client from tmux and waits up to [timeoutMillis] for tmux to confirm. */
    internal suspend fun detach(timeoutMillis: Long) {
        // The write may wait behind a stuck send-keys or a full channel, so it runs
        // apart from the caller and the bound covers it as well as tmux's answer.
        val detaching = scope.async {
            if (!client.exited.isCompleted) client.detach()
            client.exited.await()
        }
        try {
            withTimeoutOrNull(timeoutMillis) { detaching.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d(e, "Could not detach from tmux")
        }
    }

    /**
     * Stops handling tmux output and closes every window bridge. Waits at most
     * [timeoutMillis] for the event coroutine, which may be stuck in a write.
     */
    internal suspend fun stop(timeoutMillis: Long) {
        eventJob?.let { job ->
            job.cancel()
            withTimeoutOrNull(timeoutMillis) { job.join() }
        }
        finish()
    }

    private suspend fun handle(event: Event) {
        when (event) {
            is Event.Notification -> handle(event.notification, event.sequence)

            is Event.Show -> show(event.window)

            is Event.Resize -> {
                sizes[event.window] = Size(event.columns, event.rows)
                if (shown == event.window && entries.containsKey(event.window)) {
                    fireAndForget(listOf(TmuxCommands.windowSize(event.window, event.columns, event.rows)))
                }
            }
        }
    }

    private suspend fun handle(notification: TmuxNotification, sequence: Long) {
        val structural = sequence > structureFloor
        when (notification) {
            is TmuxNotification.Output -> {
                val entry = entries.values.firstOrNull { it.activePane == notification.pane } ?: return
                if (sequence <= entry.outputFloor) return
                val data = entry.filter.filter(notification.data)
                if (data.isNotEmpty()) entry.transport.deliver(data)
            }

            is TmuxNotification.WindowAdd -> {
                if (structural && notification.linked && !entries.containsKey(notification.window)) {
                    addWindow(notification.window)
                }
            }

            // A window killed in this session can be announced as unlinked already.
            is TmuxNotification.WindowClose -> removeWindow(notification.window)

            is TmuxNotification.WindowRenamed -> {
                val entry = entries[notification.window] ?: return
                if (structural && entry.name != notification.name) {
                    entry.name = notification.name
                    publish()
                }
            }

            is TmuxNotification.WindowPaneChanged -> {
                val entry = entries[notification.window] ?: return
                if (structural && entry.activePane != notification.pane) {
                    entry.activePane = notification.pane
                    publish()
                    capture(listOf(entry))
                }
            }

            is TmuxNotification.LayoutChange -> {
                val entry = entries[notification.window] ?: return
                if (!structural) return
                val pane = TmuxLayout.parse(notification.layout)?.panes()?.firstOrNull { it.pane == entry.activePane }
                when {
                    pane == null -> refreshActivePane(entry)
                    entry.capturedSize != null && entry.capturedSize != (pane.width to pane.height) -> capture(listOf(entry))
                }
            }

            is TmuxNotification.SessionChanged -> if (structural) synchronize()

            is TmuxNotification.Exit -> finish()

            else -> Unit
        }
    }

    private suspend fun show(window: TmuxWindowId?) {
        if (shown == window) return
        val previous = shown
        shown = window
        _shownWindow.value = window
        val commands = mutableListOf<String>()
        if (previous != null && entries.containsKey(previous)) commands += TmuxCommands.clearWindowSize(previous)
        if (window != null && entries.containsKey(window)) {
            sizes[window]?.let { commands += TmuxCommands.windowSize(window, it.columns, it.rows) }
        }
        fireAndForget(commands)
    }

    /** Reconciles the window list with tmux, for attaching and after the client changed sessions. */
    private suspend fun synchronize() {
        val (windowsReply, panesReply) = client.send(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState())).map { it.await() }
        if (!windowsReply.result.success) throw TmuxCommandException(TmuxCommands.listWindows(), windowsReply.result)
        if (!panesReply.result.success) throw TmuxCommandException(TmuxCommands.paneState(), panesReply.result)
        structureFloor = windowsReply.notificationsBefore
        val listed = parseWindows(windowsReply.result)
        val active = parsePanes(panesReply.result).filter { it.active }.associate { it.window to it.pane }
        for (id in entries.keys.toList()) {
            if (listed.none { it.id == id }) removeWindow(id)
        }
        val toCapture = mutableListOf<Entry>()
        for (window in listed) {
            val pane = active[window.id] ?: continue
            val entry = entries[window.id]
            if (entry == null) {
                toCapture += createEntry(window, pane)
            } else {
                entry.index = window.index
                entry.name = window.name
                if (entry.activePane != pane) {
                    entry.activePane = pane
                    toCapture += entry
                }
            }
        }
        publish()
        capture(toCapture)
    }

    private suspend fun addWindow(window: TmuxWindowId) {
        val (windowsReply, panesReply) = client.send(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState(window))).map { it.await() }
        val info = parseWindows(windowsReply.result).firstOrNull { it.id == window } ?: return
        val pane = parsePanes(panesReply.result).firstOrNull { it.window == window && it.active }?.pane ?: return
        val entry = createEntry(info, pane)
        publish()
        capture(listOf(entry))
    }

    private suspend fun refreshActivePane(entry: Entry) {
        val reply = client.send(listOf(TmuxCommands.paneState(entry.id))).single().await()
        val pane = parsePanes(reply.result).firstOrNull { it.window == entry.id && it.active }?.pane ?: return
        if (entries[entry.id] !== entry) return
        if (pane != entry.activePane) {
            entry.activePane = pane
            publish()
        }
        capture(listOf(entry))
    }

    private fun createEntry(window: WindowInfo, pane: TmuxPaneId): Entry {
        val transport = TmuxWindowTransport(window.id, this)
        val bridge = createWindowBridge(transport)
        return Entry(window.id, window.index, window.name, pane, transport, bridge).also { entries[window.id] = it }
    }

    private fun removeWindow(window: TmuxWindowId) {
        val entry = entries.remove(window) ?: return
        sizes.remove(window)
        if (shown == window) {
            shown = null
            _shownWindow.value = null
        }
        publish()
        dispose(entry)
    }

    /**
     * Replaces what the window bridges of [targets] show with the visible screen of
     * their active panes. Output tmux sent before a capture is part of it and dropped.
     */
    private suspend fun capture(targets: List<Entry>) {
        if (targets.isEmpty()) return
        val panes = targets.map { it.activePane }
        val commands = targets.zip(panes).flatMap { (entry, pane) ->
            listOf(TmuxCommands.capturePane(pane, historyLines = 0), TmuxCommands.paneState(entry.id))
        }
        val replies = client.send(commands).map { it.await() }
        targets.forEachIndexed { i, entry ->
            val content = replies[2 * i]
            if (entries[entry.id] !== entry || entry.activePane != panes[i] || !content.result.success) return@forEachIndexed
            val state = parsePanes(replies[2 * i + 1].result).firstOrNull { it.pane == panes[i] }
            entry.outputFloor = content.notificationsBefore
            entry.filter = TmuxPassthroughFilter()
            entry.capturedSize = state?.let { it.width to it.height }
            entry.transport.deliver(screen(content.result.lines, state))
        }
    }

    private fun publish() {
        _windows.value = entries.values.sortedBy { it.index }.map {
            TmuxWindow(it.id, it.index, it.name, it.activePane, it.bridge)
        }
    }

    private fun finish() {
        if (!finished.compareAndSet(false, true)) return
        events.close()
        val ending = entries.values.toList()
        entries.clear()
        _windows.value = emptyList()
        _shownWindow.value = null
        ending.forEach(::dispose)
        onFinished(client.exitReceived)
    }

    private fun dispose(entry: Entry) {
        entry.transport.end()
        entry.bridge.closeTmuxWindow()
    }

    private suspend fun fireAndForget(commands: List<String>) {
        if (commands.isEmpty()) return
        logFailures(client.send(commands))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun logFailures(replies: List<Deferred<TmuxReply>>) {
        replies.forEach { reply ->
            reply.invokeOnCompletion { failure ->
                if (failure == null) {
                    val result = reply.getCompleted().result
                    if (!result.success) Timber.w("tmux command failed: %s", result.text)
                }
            }
        }
    }

    internal class WindowInfo(val id: TmuxWindowId, val index: Int, val name: String)

    internal class PaneInfo(
        val pane: TmuxPaneId,
        val window: TmuxWindowId,
        val active: Boolean,
        val width: Int,
        val height: Int,
        val cursorX: Int,
        val cursorY: Int,
        val cursorVisible: Boolean,
    )

    internal companion object {
        private const val ESC = "\u001b"

        /** Rows of [TmuxCommands.listWindows]. */
        fun parseWindows(result: TmuxCommandResult): List<WindowInfo> = result.textLines.mapNotNull { line ->
            val fields = line.split('\t', limit = 6)
            if (fields.size < 6) return@mapNotNull null
            val id = TmuxWindowId.parse(fields[0]) ?: return@mapNotNull null
            WindowInfo(id, fields[1].toIntOrNull() ?: return@mapNotNull null, fields[5])
        }

        /** Rows of [TmuxCommands.paneState]. */
        fun parsePanes(result: TmuxCommandResult): List<PaneInfo> = result.textLines.mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size < 8) return@mapNotNull null
            PaneInfo(
                pane = TmuxPaneId.parse(fields[0]) ?: return@mapNotNull null,
                window = TmuxWindowId.parse(fields[1]) ?: return@mapNotNull null,
                active = fields[2] == "1",
                width = fields[3].toIntOrNull() ?: return@mapNotNull null,
                height = fields[4].toIntOrNull() ?: return@mapNotNull null,
                cursorX = fields[5].toIntOrNull() ?: 0,
                cursorY = fields[6].toIntOrNull() ?: 0,
                cursorVisible = fields[7] != "0",
            )
        }

        /**
         * Terminal input that replaces the screen with the captured [lines] and puts the
         * cursor where tmux has it. A soft reset first drops modes left by an earlier pane.
         */
        fun screen(lines: List<ByteArray>, state: PaneInfo?): ByteArray {
            val out = ByteArrayOutputStream()
            out.write("$ESC[!p$ESC[H$ESC[2J".encodeToByteArray())
            lines.forEachIndexed { i, line ->
                if (i > 0) out.write("\r\n".encodeToByteArray())
                out.write(line)
            }
            if (state != null) {
                out.write("$ESC[0m$ESC[${state.cursorY + 1};${state.cursorX + 1}H".encodeToByteArray())
                if (!state.cursorVisible) out.write("$ESC[?25l".encodeToByteArray())
            }
            return out.toByteArray()
        }
    }
}
