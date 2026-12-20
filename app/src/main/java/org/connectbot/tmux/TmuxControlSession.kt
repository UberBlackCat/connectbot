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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.data.entity.TmuxBackgroundWindows
import org.connectbot.service.TerminalBridge
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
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

/** The tmux session this client is attached to. */
data class TmuxSessionRef(val id: TmuxSessionId, val name: String)

/** A session on the tmux server, as `list-sessions` reports it. */
data class TmuxSessionInfo(
    val id: TmuxSessionId,
    val name: String,
    val windows: Int,
    /** Clients attached to the session apart from this one. */
    val otherClients: Int,
    /** When the session was last used, in seconds since the epoch by the server's clock. */
    val lastActivitySeconds: Long,
    /** Whether this client is attached to the session. */
    val current: Boolean,
)

/** What happened in a window while the app did not show it. */
enum class TmuxWindowActivity {
    /** The window got output. */
    OUTPUT,

    /** A program in the window rang the bell. */
    BELL,
}

/**
 * The windows of one tmux session attached in control mode.
 *
 * Every window gets its own [TerminalBridge] fed with the output of the window's
 * active pane; keyboard input to that bridge reaches the pane. Which window the
 * app shows is local to the app: tmux is never asked to select a window, so other
 * clients of the session stay where they are. Only the shown window takes this
 * client's terminal size.
 *
 * Output is flow controlled: a pane is paused when tmux finds this client far behind on
 * it, or when its window's terminal falls more than
 * [TmuxWindowTransport.MAX_QUEUED_OUTPUT_BYTES] behind, or as much of its output waits for
 * this session to handle it; once the terminal caught up, the
 * pane is continued and captured again. With [TmuxBackgroundWindows.SHOWN_ONLY], the
 * panes of windows that are not shown stay paused, so tmux drops their output, and a
 * window is captured again when it is shown.
 *
 * The client shows one session at a time. When it moves to another session, by
 * [switchSession] or because another client or the server moved it, the windows are
 * listed and captured again as on attach, and the bridges of the windows left behind
 * are closed.
 *
 * All tmux state is handled by one coroutine in [scope], in the order tmux sent it.
 */
class TmuxControlSession internal constructor(
    /**
     * The session the host attaches on connect. Before the shown session is killed, this
     * client moves to it if it is another one.
     */
    val hostSessionName: String,
    private val client: TmuxControlClient,
    private val scope: CoroutineScope,
    private val createWindowBridge: (TmuxWindowTransport) -> TerminalBridge,
    /** Whether windows that are not shown get output; fixed for the attached session. */
    private val backgroundWindows: TmuxBackgroundWindows = TmuxBackgroundWindows.LIVE,
    private val onFinished: (serverExit: Boolean) -> Unit,
) {
    private val _windows = MutableStateFlow<List<TmuxWindow>>(emptyList())

    /** Windows of the session in index order; empty once control mode ended. */
    val windows: StateFlow<List<TmuxWindow>> = _windows.asStateFlow()

    private val _shownWindow = MutableStateFlow<TmuxWindowId?>(null)

    /** The window the app shows, as set by [showWindow]. */
    val shownWindow: StateFlow<TmuxWindowId?> = _shownWindow.asStateFlow()

    private val _activity = MutableStateFlow<Map<TmuxWindowId, TmuxWindowActivity>>(emptyMap())

    /**
     * Windows that got output or rang the bell since they were last shown. A bell
     * outranks output. Stays empty with [TmuxBackgroundWindows.SHOWN_ONLY].
     */
    val activity: StateFlow<Map<TmuxWindowId, TmuxWindowActivity>> = _activity.asStateFlow()

    private val _currentSession = MutableStateFlow<TmuxSessionRef?>(null)

    /** The session this client is attached to, as tmux announced it; null until it did. */
    val currentSession: StateFlow<TmuxSessionRef?> = _currentSession.asStateFlow()

    private val _sessionsVersion = MutableStateFlow(0L)

    /**
     * Grows whenever tmux announced a change that [listSessions] may report: a session
     * was created, renamed or killed, gained or lost windows, or a client moved.
     */
    val sessionsVersion: StateFlow<Long> = _sessionsVersion.asStateFlow()

    /** The tmux prefix, emulated for the keys typed into the session's windows. */
    val prefix = TmuxPrefix()

    /**
     * The paste buffer [paste] uses. Buffers belong to the tmux server, so the name is this
     * client's own: another client pasting at the same moment keeps its text.
     */
    private val pasteBuffer = "connectbot-paste-" + UUID.randomUUID().toString().take(8)

    private sealed interface Event {
        class Notification(val notification: TmuxNotification, val sequence: Long) : Event

        class Show(val window: TmuxWindowId?) : Event

        class Resize(val window: TmuxWindowId, val columns: Int, val rows: Int) : Event

        class Bell(val window: TmuxWindowId) : Event

        /** The terminal of [window] took all output queued for it. */
        class Drained(val window: TmuxWindowId) : Event

        /** Captures the next window of [pendingCaptures]; at most one is queued at a time. */
        data object CaptureNext : Event

        /** Output of [pane] was dropped before it was handled, see [admitOutput]. */
        class Overflow(val pane: TmuxPaneId) : Event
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

        /** The session tmux listed the window in; null until tmux named the session. */
        @Volatile var session: TmuxSessionId? = null

        /** All panes of the window, as tmux last listed them. */
        var panes: Set<TmuxPaneId> = setOf(activePane)

        /** Pane paused because the terminal fell behind; its output is dropped until it is captured again. */
        var backlogPane: TmuxPaneId? = null

        /** Output with a sequence up to this one is already part of the last capture. */
        var outputFloor = Long.MAX_VALUE

        /** Pane size of the last capture; a different size means tmux reflowed the screen. */
        var capturedSize: Pair<Int, Int>? = null

        /**
         * Whether the terminal had reported as many rows as the pane had at the last
         * capture. Then terminal and tmux move the same rows between screen and history
         * when they are resized, and a resized pane needs only its screen again. Unknown
         * (no size reported yet) counts as different.
         */
        var capturedRowsMatch = false
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    /**
     * Bytes of pane output in [events] not handled yet, by pane. The event coroutine stops
     * taking events while it waits for a reply, but the connection is read on, so the
     * output tmux sends meanwhile waits here, before it reaches the bound of the window's
     * own queue. See [admitOutput].
     */
    private val unhandledOutput = ConcurrentHashMap<TmuxPaneId, Long>()

    /** Panes whose output [admitOutput] dropped, until their [Event.Overflow] is handled. */
    private val overflowing: MutableSet<TmuxPaneId> = ConcurrentHashMap.newKeySet()

    // Written by the event coroutine only; read by input from other threads.
    private val entries = ConcurrentHashMap<TmuxWindowId, Entry>()
    private val sizes = HashMap<TmuxWindowId, Size>()
    private var shown: TmuxWindowId? = null

    /** Windows whose history is still to be captured, handled one per [Event.CaptureNext]. */
    private val pendingCaptures = LinkedHashSet<Entry>()

    /** The window last asked for by [showWindow], set at once so that [capture] can serve it first. */
    @Volatile
    private var wantedShown: TmuxWindowId? = null

    /**
     * Panes this client paused because their window is not shown. `off` would not do:
     * tmux 3.6 keeps the output of a pane that is off and sends all of it once it is on.
     */
    private val hiddenPanes = HashSet<TmuxPaneId>()

    /**
     * Panes this client paused in windows of a session it left. tmux keeps the pause of a
     * pane for the client, also across sessions, so the pane is continued once a session
     * with its window is shown again.
     */
    private val pausedAway = HashSet<TmuxPaneId>()

    /** Pause commands built for [fireAndForget], by command, until they are sent. */
    private val pauseCommands = HashMap<String, TmuxPaneId>()

    /**
     * The reply to the last pause this client sent for each pane. tmux echoes a pause as
     * `%pause`; an echo sent before that reply is this client's own pause, not one of
     * tmux's, and must not continue and capture the pane a second time.
     */
    private val ownPauses = HashMap<TmuxPaneId, Deferred<TmuxReply>>()

    /** Structural notifications up to this sequence are reflected in the last window list. */
    private var structureFloor = 0L

    private val finished = AtomicBoolean()

    private var eventJob: Job? = null

    internal fun start() {
        scope.launch {
            var sequence = 0L
            for (notification in client.notifications) {
                // Numbered whether or not it is dropped: replies count every notification before them.
                val number = ++sequence
                if (notification is TmuxNotification.Output && !admitOutput(notification)) {
                    if (overflowing.add(notification.pane)) events.trySend(Event.Overflow(notification.pane))
                    continue
                }
                events.trySend(Event.Notification(notification, number))
            }
            events.close()
        }
        eventJob = scope.launch {
            try {
                // tmux 3.2 and later: a pane this client falls behind on is paused instead of queued;
                // a killed session moves this client on rather than ending control mode.
                fireAndForget(listOf(TmuxCommands.clientFlags(PAUSE_AFTER_SECONDS)))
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
        wantedShown = window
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

    /**
     * Names [window] [name] on the server, or with a null [name] lets tmux name it after
     * the program running in it. Its entry in [windows] follows once tmux announced the
     * new name. Call off the main thread.
     */
    suspend fun renameWindow(window: TmuxWindowId, name: String?) {
        client.commandOrThrow(if (name == null) TmuxCommands.automaticRename(window) else TmuxCommands.renameWindow(window, name))
    }

    /** The sessions on the server, in tmux's order. Call off the main thread. */
    suspend fun listSessions(): List<TmuxSessionInfo> {
        val result = client.commandOrThrow(TmuxCommands.listSessions())
        return parseSessions(result, _currentSession.value?.id)
    }

    /**
     * Moves this client to [session]. Its windows replace the windows in [windows] once
     * tmux announced the change; the session left keeps running. Call off the main thread.
     */
    suspend fun switchSession(session: TmuxSessionId) {
        client.commandOrThrow(TmuxCommands.switchSession(session))
    }

    /**
     * The session [window] belongs to, as tmux listed it; null for a window this client does
     * not show, or before tmux named the session.
     */
    fun sessionOf(window: TmuxWindowId): TmuxSessionId? = entries[window]?.session

    /**
     * Moves this client to [session] if [window] is still one of its windows, so that the
     * window can be shown once its tab appears. Returns false, and stays, when the session or
     * the window is gone. Call off the main thread.
     */
    suspend fun switchToWindow(session: TmuxSessionId, window: TmuxWindowId): Boolean {
        val listed = client.command(TmuxCommands.listWindows(session))
        if (!listed.success || parseWindows(listed).none { it.id == window }) return false
        switchSession(session)
        return true
    }

    /** Creates a session named [name] that no client is attached to and returns its ID. Call off the main thread. */
    suspend fun newSession(name: String): TmuxSessionId {
        val reply = client.commandOrThrow(TmuxCommands.newSession(name))
        return TmuxSessionId.parse(reply.text.trim()) ?: throw IOException("tmux: unexpected new-session reply")
    }

    /** Names [session] [name] on the server. Call off the main thread. */
    suspend fun renameSession(session: TmuxSessionId, name: String) {
        client.commandOrThrow(TmuxCommands.renameSession(session, name))
    }

    /**
     * Kills [session], ending the programs in it. When it is the session this client is
     * attached to, the client first moves to the host's session [hostSessionName], else
     * to any other, so that it stays attached. Without another session, the session is
     * killed only if [allowLast]; tmux then ends control mode. Returns false when it
     * was not killed for that reason. Call off the main thread.
     */
    suspend fun killSession(session: TmuxSessionId, allowLast: Boolean): Boolean {
        // Asked from tmux: another client or the server may have moved this one meanwhile.
        val reply = client.commandOrThrow(TmuxCommands.attachedSession()).text.trim()
        // Without knowing, killing could detach this client: nothing is killed.
        val attached = TmuxSessionId.parse(reply) ?: throw IOException("tmux: unexpected attached session \"$reply\"")
        if (attached == session) {
            val others = listSessions().filter { it.id != session }
            val next = others.firstOrNull { it.name == hostSessionName } ?: others.firstOrNull()
            if (next != null) {
                switchSession(next.id)
            } else if (!allowLast) {
                return false
            }
        }
        client.commandOrThrow(TmuxCommands.killSession(session))
        return true
    }

    internal fun onWindowResized(window: TmuxWindowId, columns: Int, rows: Int) {
        events.trySend(Event.Resize(window, columns, rows))
    }

    /** The terminal of [window] took all output queued for it, see [TmuxWindowTransport.dropQueued]. */
    internal fun onWindowDrained(window: TmuxWindowId) {
        events.trySend(Event.Drained(window))
    }

    /** The terminal of [window] rang the bell. */
    internal fun onWindowBell(window: TmuxWindowId) {
        events.trySend(Event.Bell(window))
    }

    /**
     * Sends the keys the user typed into [window], after the [prefix] took what it handles;
     * [ctrlKey] as for [TmuxPrefix.onTyped].
     */
    internal suspend fun typeKeys(window: TmuxWindowId, bytes: ByteArray, ctrlKey: Boolean = false) {
        val keys = prefix.onTyped(bytes, ctrlKey)
        if (keys.isNotEmpty()) sendKeys(window, keys)
    }

    internal suspend fun sendKeys(window: TmuxWindowId, bytes: ByteArray) {
        val pane = entries[window]?.activePane ?: throw IOException("tmux window $window is closed")
        logFailures(client.send(TmuxCommands.sendKeys(pane, bytes)))
    }

    /**
     * Pastes [bytes] into [window] as tmux would paste them, bracketed when the program in
     * the pane asked for it, and ends a pending [prefix]. The commands go out in one write,
     * so pastes into other windows cannot come between them and share the buffer.
     */
    internal suspend fun paste(window: TmuxWindowId, bytes: ByteArray) {
        val pane = entries[window]?.activePane ?: throw IOException("tmux window $window is closed")
        // A prefix typed before the paste would otherwise take the next typed key after it.
        prefix.cancel()
        logFailures(client.send(TmuxCommands.paste(pane, pasteBuffer, bytes)))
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

    /**
     * Counts [output] as waiting in [events] for its pane, unless that would take the pane's
     * unhandled output past [TmuxWindowTransport.MAX_QUEUED_OUTPUT_BYTES]: then the output is
     * dropped, and the pane is treated as the window's queue treats a terminal that fell too
     * far behind, paused and captured again once its terminal caught up.
     */
    private fun admitOutput(output: TmuxNotification.Output): Boolean {
        var admitted = false
        unhandledOutput.compute(output.pane) { _, queued ->
            val bytes = queued ?: 0L
            if (bytes + output.data.size > TmuxWindowTransport.MAX_QUEUED_OUTPUT_BYTES) {
                queued
            } else {
                admitted = true
                bytes + output.data.size
            }
        }
        return admitted
    }

    /** Bytes of output of [pane] that wait for the event coroutine. */
    internal fun unhandledOutputBytes(pane: TmuxPaneId): Long = unhandledOutput[pane] ?: 0L

    private suspend fun handle(event: Event) {
        when (event) {
            is Event.Notification -> {
                val notification = event.notification
                if (notification is TmuxNotification.Output) {
                    unhandledOutput.computeIfPresent(notification.pane) { _, bytes -> (bytes - notification.data.size).takeIf { it > 0 } }
                }
                handle(notification, event.sequence)
            }

            is Event.Overflow -> {
                overflowing.remove(event.pane)
                val entry = entries.values.firstOrNull { it.activePane == event.pane }
                if (entry != null && entry.backlogPane != event.pane) pauseForBacklog(entry)
            }

            is Event.Show -> show(event.window)

            is Event.CaptureNext -> captureNext()

            is Event.Bell -> markActivity(event.window, TmuxWindowActivity.BELL)

            is Event.Drained -> entries[event.window]?.let { resumeAfterBacklog(it) }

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
                if (sequence <= entry.outputFloor || entry.backlogPane == notification.pane) return
                val data = entry.filter.filter(notification.data)
                if (data.isEmpty()) return
                if (entry.transport.deliverOutput(data)) {
                    markActivity(entry.id, TmuxWindowActivity.OUTPUT)
                } else {
                    pauseForBacklog(entry)
                }
            }

            is TmuxNotification.Pause -> {
                val pane = notification.pane
                // A pause this client asked for itself is undone where it was asked for.
                if (isOwnPause(pane, sequence) || pane in hiddenPanes || entries.values.any { it.backlogPane == pane }) return
                // tmux dropped output of the pane, so its screen is taken again once it continues.
                fireAndForget(listOf(TmuxCommands.paneOutput(pane, TmuxCommands.PaneOutput.CONTINUE)))
                entries.values.firstOrNull { it.activePane == pane }?.let { capture(listOf(it)) }
            }

            is TmuxNotification.WindowAdd -> {
                sessionsChanged()
                if (structural && notification.linked && !entries.containsKey(notification.window)) {
                    addWindow(notification.window)
                }
            }

            // A window killed in this session can be announced as unlinked already.
            is TmuxNotification.WindowClose -> {
                sessionsChanged()
                removeWindow(notification.window)
            }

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
                val panes = TmuxLayout.parse(notification.layout)?.panes()
                if (panes != null && panes.isNotEmpty()) {
                    entry.panes = panes.map { it.pane }.toSet()
                    fireAndForget(paneOutputCommands())
                }
                val pane = panes?.firstOrNull { it.pane == entry.activePane }
                when {
                    pane == null -> refreshActivePane(entry)

                    entry.capturedSize != null && entry.capturedSize != (pane.width to pane.height) && receivesOutput(entry) ->
                        capture(entry, withHistory = !entry.capturedRowsMatch)
                }
            }

            is TmuxNotification.SessionChanged -> {
                // The windows go first, so that the session never names windows it does not have.
                if (structural) synchronize()
                // Listed after tmux moved this client, or at once when that was the listing.
                entries.values.forEach { it.session = notification.session }
                _currentSession.value = TmuxSessionRef(notification.session, notification.name)
                sessionsChanged()
            }

            is TmuxNotification.SessionRenamed -> {
                _currentSession.update { current -> current?.takeIf { it.id == notification.session }?.copy(name = notification.name) ?: current }
                sessionsChanged()
            }

            is TmuxNotification.SessionsChanged, is TmuxNotification.ClientSessionChanged, is TmuxNotification.ClientDetached -> sessionsChanged()

            is TmuxNotification.Exit -> finish()

            else -> Unit
        }
    }

    private suspend fun show(window: TmuxWindowId?) {
        if (shown == window) return
        val previous = shown
        shown = window
        _shownWindow.value = window
        if (window != null) _activity.value -= window
        val commands = mutableListOf<String>()
        if (previous != null && entries.containsKey(previous)) commands += TmuxCommands.clearWindowSize(previous)
        if (window != null && entries.containsKey(window)) {
            sizes[window]?.let { commands += TmuxCommands.windowSize(window, it.columns, it.rows) }
        }
        commands += paneOutputCommands()
        fireAndForget(commands)
        // Without output while it was not shown, the window's screen is out of date.
        val entry = window?.let(entries::get)
        if (entry != null && backgroundWindows == TmuxBackgroundWindows.SHOWN_ONLY) capture(listOf(entry))
    }

    /**
     * Pauses the active pane of [entry], whose terminal fell too far behind, and drops
     * the output queued for it; [resumeAfterBacklog] follows once the terminal caught up.
     */
    private suspend fun pauseForBacklog(entry: Entry) {
        val pane = entry.activePane
        entry.backlogPane = pane
        fireAndForget(listOf(pause(pane)))
        entry.transport.dropQueued()
    }

    /** Continues the pane [pauseForBacklog] paused and captures it, unless its window must stay paused. */
    private suspend fun resumeAfterBacklog(entry: Entry) {
        val pane = entry.backlogPane ?: return
        entry.backlogPane = null
        if (pane in hiddenPanes) return
        fireAndForget(listOf(TmuxCommands.paneOutput(pane, TmuxCommands.PaneOutput.CONTINUE)))
        capture(listOf(entry))
    }

    /** Whether `%pause` [pane] with [sequence] echoes a pause this client sent, sent before that pause's reply. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun isOwnPause(pane: TmuxPaneId, sequence: Long): Boolean {
        val reply = ownPauses[pane] ?: return false
        if (!reply.isCompleted) return true
        // A pause tmux failed to run sends no echo.
        val before = runCatching { reply.getCompleted().notificationsBefore }.getOrNull()
        if (before != null && sequence <= before) return true
        ownPauses.remove(pane)
        return false
    }

    /** A command that pauses [pane]; once sent, its reply is remembered in [ownPauses]. */
    private fun pause(pane: TmuxPaneId): String = TmuxCommands.paneOutput(pane, TmuxCommands.PaneOutput.PAUSE).also { pauseCommands[it] = pane }

    /** Whether tmux sends output for the panes of [entry]. */
    private fun receivesOutput(entry: Entry) = backgroundWindows == TmuxBackgroundWindows.LIVE || entry.id == shown

    /**
     * Commands that pause exactly the panes of the windows that do not [receivesOutput]
     * and continue the others this client paused for that reason, for every window it knows.
     * A continued window is captured again by the caller.
     */
    private fun paneOutputCommands(): List<String> {
        val wanted = entries.values.filterNot(::receivesOutput).flatMapTo(HashSet()) { it.panes }
        val known = entries.values.flatMapTo(HashSet()) { it.panes }
        // Panes that are gone need no command.
        hiddenPanes.retainAll(known)
        ownPauses.keys.retainAll(known)
        val commands = mutableListOf<String>()
        wanted.filterNot(hiddenPanes::contains).sortedBy { it.value }.forEach { commands += pause(it) }
        hiddenPanes.filterNot(wanted::contains).sortedBy { it.value }.forEach { commands += TmuxCommands.paneOutput(it, TmuxCommands.PaneOutput.CONTINUE) }
        hiddenPanes.clear()
        hiddenPanes += wanted
        return commands
    }

    /** Marks [window] for [kind] while it is not shown; a bell is kept over later output. */
    private fun markActivity(window: TmuxWindowId, kind: TmuxWindowActivity) {
        if (backgroundWindows != TmuxBackgroundWindows.LIVE || window == shown || !entries.containsKey(window)) return
        val current = _activity.value[window]
        if (current == kind || current == TmuxWindowActivity.BELL) return
        _activity.value += window to kind
    }

    private fun sessionsChanged() {
        _sessionsVersion.update { it + 1 }
    }

    /** Reconciles the window list with tmux, for attaching and after the client changed sessions. */
    private suspend fun synchronize() {
        val (windowsReply, panesReply) = client.send(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState())).map { it.await() }
        if (!windowsReply.result.success) throw TmuxCommandException(TmuxCommands.listWindows(), windowsReply.result)
        if (!panesReply.result.success) throw TmuxCommandException(TmuxCommands.paneState(), panesReply.result)
        structureFloor = windowsReply.notificationsBefore
        val listed = parseWindows(windowsReply.result)
        val panes = parsePanes(panesReply.result)
        val active = panes.filter { it.active }.associate { it.window to it.pane }
        val windowPanes = panes.groupBy({ it.window }, { it.pane })
        // Windows of the session left: they keep running on the server.
        for (id in entries.keys.toList()) {
            if (listed.none { it.id == id }) removeWindow(id, leftBehind = true)
        }
        val toCapture = mutableListOf<Entry>()
        for (window in listed) {
            val pane = active[window.id] ?: continue
            val entry = entries[window.id]
            if (entry == null) {
                toCapture += createEntry(window, pane, windowPanes[window.id].orEmpty())
            } else {
                entry.panes = windowPanes[window.id].orEmpty().toSet() + pane
                entry.index = window.index
                entry.name = window.name
                if (entry.activePane != pane) {
                    entry.activePane = pane
                    toCapture += entry
                }
            }
        }
        publish()
        fireAndForget(paneOutputCommands())
        capture(toCapture)
    }

    private suspend fun addWindow(window: TmuxWindowId) {
        val (windowsReply, panesReply) = client.send(listOf(TmuxCommands.listWindows(), TmuxCommands.paneState(window))).map { it.await() }
        val info = parseWindows(windowsReply.result).firstOrNull { it.id == window } ?: return
        val panes = parsePanes(panesReply.result).filter { it.window == window }
        val pane = panes.firstOrNull { it.active }?.pane ?: return
        val entry = createEntry(info, pane, panes.map { it.pane })
        entry.session = _currentSession.value?.id
        publish()
        fireAndForget(paneOutputCommands())
        capture(listOf(entry))
    }

    private suspend fun refreshActivePane(entry: Entry) {
        val reply = client.send(listOf(TmuxCommands.paneState(entry.id))).single().await()
        val panes = parsePanes(reply.result).filter { it.window == entry.id }
        val pane = panes.firstOrNull { it.active }?.pane ?: return
        if (entries[entry.id] !== entry) return
        entry.panes = panes.map { it.pane }.toSet()
        fireAndForget(paneOutputCommands())
        if (pane != entry.activePane) {
            entry.activePane = pane
            publish()
        }
        capture(listOf(entry))
    }

    private fun createEntry(window: WindowInfo, pane: TmuxPaneId, panes: List<TmuxPaneId>): Entry {
        val transport = TmuxWindowTransport(window.id, this)
        transport.start(scope)
        val bridge = createWindowBridge(transport)
        return Entry(window.id, window.index, window.name, pane, transport, bridge).also {
            it.panes = panes.toSet() + pane
            // Still paused from an earlier visit to its session: the next pane output commands continue it.
            hiddenPanes += it.panes.filter(pausedAway::remove)
            entries[window.id] = it
        }
    }

    /**
     * Forgets [window] and closes its bridge. A window [leftBehind] by a change of session
     * still exists: it gives back its size, and its panes this client paused stay paused.
     */
    private suspend fun removeWindow(window: TmuxWindowId, leftBehind: Boolean = false) {
        val entry = entries.remove(window) ?: return
        sizes.remove(window)
        if (leftBehind) {
            pausedAway += entry.panes.filter { it in hiddenPanes || it == entry.backlogPane }
            if (shown == window) fireAndForget(listOf(TmuxCommands.clearWindowSize(window)))
        }
        hiddenPanes.removeAll(entry.panes)
        ownPauses.keys.removeAll(entry.panes)
        _activity.value -= window
        if (shown == window) {
            shown = null
            _shownWindow.value = null
        }
        publish()
        dispose(entry)
    }

    /**
     * Replaces what the window bridges of [targets] show with the history, screens and
     * modes of their active panes. The shown window is captured at once; the others are
     * captured one per event, so the output, window switches and resizes tmux and the
     * console sent meanwhile are handled in between and a long history in another
     * window holds back the shown one for at most one capture.
     */
    private suspend fun capture(allTargets: List<Entry>) {
        // A window without output is captured when it is shown.
        val targets = allTargets.filter(::receivesOutput)
        if (targets.isEmpty()) return
        val first = targets.firstOrNull { it.id == wantedShown } ?: targets.first()
        capture(first, withHistory = true)
        val queueWasEmpty = pendingCaptures.isEmpty()
        pendingCaptures += targets.filter { it !== first }
        if (queueWasEmpty && pendingCaptures.isNotEmpty()) events.trySend(Event.CaptureNext)
    }

    private suspend fun captureNext() {
        pendingCaptures.removeAll { entries[it.id] !== it || !receivesOutput(it) }
        val next = pendingCaptures.firstOrNull { it.id == wantedShown } ?: pendingCaptures.firstOrNull() ?: return
        capture(next, withHistory = true)
        if (pendingCaptures.isNotEmpty()) events.trySend(Event.CaptureNext)
    }

    /**
     * Captures one window, with up to [HISTORY_LINES] rows of history when [withHistory]
     * (replacing the scrollback), else only its screen (keeping the scrollback). Output
     * tmux sent before the screen capture is part of it and dropped. tmux answers each
     * command of the batch on its own, so the batch is taken again when it does not fit
     * together: tmux sent notifications between the capture and the pane state (cursor
     * and modes would already include output that follows the capture), or the saved
     * main screen, which exists exactly while the alternate screen is on, disagrees
     * with the reported state.
     */
    private suspend fun capture(entry: Entry, withHistory: Boolean) {
        if (withHistory) pendingCaptures.remove(entry)
        for (attempt in 1..CAPTURE_ATTEMPTS) {
            val pane = entry.activePane
            val commands = listOf(
                TmuxCommands.capturePane(pane, historyLines = 0, alternate = true),
                TmuxCommands.capturePane(pane, if (withHistory) HISTORY_LINES else 0),
                TmuxCommands.paneState(entry.id),
            )
            val (saved, content, stateReply) = client.send(commands).map { it.await() }
            if (entries[entry.id] !== entry || entry.activePane != pane || !content.result.success) return
            val state = parsePanes(stateReply.result).firstOrNull { it.pane == pane }
            val consistent = stateReply.notificationsBefore == content.notificationsBefore &&
                (state == null || state.modes.alternateOn == saved.result.success)
            if (!consistent && attempt < CAPTURE_ATTEMPTS) continue
            entry.outputFloor = content.notificationsBefore
            entry.filter = TmuxPassthroughFilter()
            entry.capturedSize = state?.let { it.width to it.height }
            entry.capturedRowsMatch = state != null && state.height == sizes[entry.id]?.rows
            val savedMain = if (saved.result.success) saved.result.lines else emptyList()
            entry.transport.deliver(screen(content.result.lines, savedMain, state, withHistory))
            return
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
        _currentSession.value = null
        _shownWindow.value = null
        _activity.value = emptyMap()
        ending.forEach(::dispose)
        onFinished(client.exitReceived)
    }

    private fun dispose(entry: Entry) {
        entry.transport.end()
        entry.bridge.closeTmuxWindow()
    }

    private suspend fun fireAndForget(commands: List<String>) {
        if (commands.isEmpty()) return
        val replies = client.send(commands)
        logFailures(replies)
        commands.zip(replies).forEach { (command, reply) -> pauseCommands.remove(command)?.let { ownPauses[it] = reply } }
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
        val modes: PaneModes = PaneModes(),
    )

    /** Terminal modes of a pane as `list-panes` reports them; rows are counted from 0. */
    internal data class PaneModes(
        val alternateOn: Boolean = false,
        val alternateSavedX: Int = 0,
        val alternateSavedY: Int = 0,
        /** Scroll region, or null for the whole screen. */
        val scrollRegion: IntRange? = null,
        val insert: Boolean = false,
        val applicationCursorKeys: Boolean = false,
        val applicationKeypad: Boolean = false,
        val wrap: Boolean = true,
        val mouseStandard: Boolean = false,
        val mouseButton: Boolean = false,
        val mouseAll: Boolean = false,
        val mouseUtf8: Boolean = false,
        val mouseSgr: Boolean = false,
        val origin: Boolean = false,
    )

    internal companion object {
        private const val ESC = "\u001b"

        /**
         * Ends a captured row. `capture-pane -e` resets no attributes at the end of a row, so
         * the next row goes on in the same colours, as tmux drew it. A terminal fills the row a
         * line feed scrolls in with the current background, though, so after a row that ends on
         * a coloured background the unused cells of the next one would take that colour: the
         * new row is erased with the default attributes, and the saved pen comes back for its text.
         * `ESC 7` uses the one slot that `ESC 8` and leaving the alternate screen restore from,
         * so [screen] sets that slot again after the rows.
         */
        private const val LINE_BREAK = "\r\n${ESC}7$ESC[m$ESC[2K${ESC}8"

        /**
         * Rows of history above the visible screen copied into a window's scrollback.
         * The concept asks for 3000, but termlib 0.4.0 keeps at most 1000 scrollback
         * lines (`ScrollbackHistory(1000)` in `TerminalEmulatorImpl`, not configurable),
         * so more would be dropped on arrival. Raise it once termlib takes a limit.
         */
        const val HISTORY_LINES = 1000

        /** Seconds of output a pane may fall behind before tmux pauses it. */
        const val PAUSE_AFTER_SECONDS = 10

        /** How often a window is captured when it switched screens during the capture. */
        private const val CAPTURE_ATTEMPTS = 3

        /** Rows of [TmuxCommands.listWindows]. */
        fun parseWindows(result: TmuxCommandResult): List<WindowInfo> = result.textLines.mapNotNull { line ->
            val fields = line.split('\t', limit = 6)
            if (fields.size < 6) return@mapNotNull null
            val id = TmuxWindowId.parse(fields[0]) ?: return@mapNotNull null
            WindowInfo(id, fields[1].toIntOrNull() ?: return@mapNotNull null, fields[5])
        }

        /** Rows of [TmuxCommands.listSessions]; [current] is the session this client is attached to. */
        fun parseSessions(result: TmuxCommandResult, current: TmuxSessionId?): List<TmuxSessionInfo> = result.textLines.mapNotNull { line ->
            val fields = line.split('\t', limit = 5)
            if (fields.size < 5) return@mapNotNull null
            val id = TmuxSessionId.parse(fields[0]) ?: return@mapNotNull null
            val attached = fields[1].toIntOrNull() ?: 0
            TmuxSessionInfo(
                id = id,
                name = fields[4],
                windows = fields[2].toIntOrNull() ?: 0,
                otherClients = (if (id == current) attached - 1 else attached).coerceAtLeast(0),
                lastActivitySeconds = fields[3].toLongOrNull() ?: 0L,
                current = id == current,
            )
        }

        /** Rows of [TmuxCommands.paneState]. */
        fun parsePanes(result: TmuxCommandResult): List<PaneInfo> = result.textLines.mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size < 8) return@mapNotNull null
            val height = fields[4].toIntOrNull() ?: return@mapNotNull null
            PaneInfo(
                pane = TmuxPaneId.parse(fields[0]) ?: return@mapNotNull null,
                window = TmuxWindowId.parse(fields[1]) ?: return@mapNotNull null,
                active = fields[2] == "1",
                width = fields[3].toIntOrNull() ?: return@mapNotNull null,
                height = height,
                cursorX = fields[5].toIntOrNull() ?: 0,
                cursorY = fields[6].toIntOrNull() ?: 0,
                cursorVisible = fields[7] != "0",
                modes = parseModes(fields, height),
            )
        }

        private fun parseModes(fields: List<String>, height: Int): PaneModes {
            fun flag(i: Int) = fields.getOrNull(i) == "1"
            fun number(i: Int) = fields.getOrNull(i)?.toIntOrNull() ?: 0
            val upper = number(11)
            val lower = fields.getOrNull(12)?.toIntOrNull() ?: (height - 1)
            return PaneModes(
                alternateOn = flag(8),
                alternateSavedX = number(9),
                alternateSavedY = number(10),
                scrollRegion = if (upper == 0 && lower >= height - 1) null else upper..lower,
                insert = flag(13),
                applicationCursorKeys = flag(14),
                applicationKeypad = flag(15),
                wrap = fields.getOrNull(16) != "0",
                mouseSgr = flag(18),
                mouseStandard = flag(20),
                mouseButton = flag(21),
                mouseAll = flag(22),
                mouseUtf8 = flag(23),
                origin = flag(24),
            )
        }

        /**
         * Terminal input that replaces the screen with a capture and puts the terminal
         * into the pane's modes. [lines] holds the history rows, if any, followed by the
         * rows of the screen the pane shows. With [withHistory] the scrollback is replaced
         * by the history rows; else it is kept. On the alternate screen, [savedMain] is the
         * main screen tmux keeps aside: it is drawn after the history, then the alternate
         * screen is entered and drawn. The pane's rows always start at the top, however
         * many rows the terminal has.
         */
        fun screen(lines: List<ByteArray>, savedMain: List<ByteArray>, state: PaneInfo?, withHistory: Boolean = true): ByteArray {
            val out = ByteArrayOutputStream()
            fun text(value: String) = out.write(value.encodeToByteArray())
            fun rows(rows: List<ByteArray>) = rows.forEachIndexed { i, row ->
                if (i > 0) text(LINE_BREAK)
                out.write(row)
            }
            // Leave an alternate screen of an earlier capture, then a soft reset drops its modes.
            text("$ESC[?1049l$ESC[!p$ESC[H$ESC[2J")
            if (withHistory) text("$ESC[3J")
            val screenRows = minOf(state?.height ?: lines.size, lines.size)
            val history = lines.subList(0, lines.size - screenRows)
            if (history.isNotEmpty()) {
                // A two-row scroll region at the top: every line feed on its second row moves
                // the first row into the scrollback, without knowing the terminal's height.
                text("$ESC[1;2r")
                rows(history)
                text("$ESC[0m\r\n\r\n$ESC[r")
            }
            val screen = lines.subList(lines.size - screenRows, lines.size)
            if (state != null && state.modes.alternateOn) {
                val modes = state.modes
                rows(savedMain)
                // Entering the alternate screen saves the cursor, as the program did on tmux.
                text("$ESC[0m$ESC[${modes.alternateSavedY + 1};${modes.alternateSavedX + 1}H$ESC[?1049h$ESC[H")
                rows(screen)
                // The rows reused the slot that leaving the alternate screen restores from.
                text("$ESC[0m$ESC[${modes.alternateSavedY + 1};${modes.alternateSavedX + 1}H${ESC}7")
            } else {
                rows(screen)
                // tmux does not tell where the program saved the cursor; the slot the rows
                // used is left as a reset terminal has it, at the top with the default pen.
                text("$ESC[0m$ESC[H${ESC}7")
            }
            if (state != null) {
                text("$ESC[0m")
                text(modeSequences(state.modes))
                text(cursorSequences(state))
            }
            return out.toByteArray()
        }

        /** Sets every mode of [modes], on or off, except the alternate screen and the cursor. */
        fun modeSequences(modes: PaneModes): String = buildString {
            fun mode(private: Boolean, number: Int, on: Boolean) {
                append(ESC).append('[')
                if (private) append('?')
                append(number).append(if (on) 'h' else 'l')
            }
            mode(true, 1, modes.applicationCursorKeys)
            append(ESC).append(if (modes.applicationKeypad) '=' else '>')
            mode(false, 4, modes.insert)
            mode(true, 7, modes.wrap)
            // Turning one tracking mode off ends mouse tracking, so all go off before any goes on.
            val tracking = listOf(1000 to modes.mouseStandard, 1002 to modes.mouseButton, 1003 to modes.mouseAll)
            tracking.filterNot { it.second }.forEach { mode(true, it.first, false) }
            tracking.filter { it.second }.forEach { mode(true, it.first, true) }
            mode(true, 1005, modes.mouseUtf8)
            mode(true, 1006, modes.mouseSgr)
            val region = modes.scrollRegion
            append(ESC).append('[')
            if (region != null) append(region.first + 1).append(';').append(region.last + 1)
            append('r')
            mode(true, 6, modes.origin)
        }

        /** Puts the cursor where tmux has it; with origin mode, rows count from the scroll region. */
        private fun cursorSequences(state: PaneInfo): String {
            val top = if (state.modes.origin) state.modes.scrollRegion?.first ?: 0 else 0
            val row = (state.cursorY - top).coerceAtLeast(0) + 1
            val visible = if (state.cursorVisible) "$ESC[?25h" else "$ESC[?25l"
            return "$ESC[$row;${state.cursorX + 1}H$visible"
        }
    }
}
