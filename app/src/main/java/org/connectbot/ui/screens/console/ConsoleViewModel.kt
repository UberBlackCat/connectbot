/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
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

package org.connectbot.ui.screens.console

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.connectbot.data.EntityIds
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.shellintegration.ShellCommand
import org.connectbot.sshlib.PortForwarder
import org.connectbot.terminal.ProgressState
import org.connectbot.tmux.TmuxControlSession
import org.connectbot.tmux.TmuxPrefixCommand
import org.connectbot.tmux.TmuxSessionId
import org.connectbot.tmux.TmuxSessionInfo
import org.connectbot.tmux.TmuxSessionRef
import org.connectbot.tmux.TmuxWindow
import org.connectbot.tmux.TmuxWindowActivity
import org.connectbot.tmux.TmuxWindowId
import timber.log.Timber
import java.util.UUID
import java.util.WeakHashMap
import javax.inject.Inject

data class ConsoleUiState(
    val bridges: List<TerminalBridge> = emptyList(),
    val currentBridgeIndex: Int = 0,
    val isLoading: Boolean = true,
    val error: String? = null,
    // Add a revision counter to force recomposition when bridge state changes
    val revision: Int = 0,
    // Progress state from OSC 9;4 escape sequences
    val progressState: ProgressState? = null,
    val progressValue: Int = 0,
    // tmux windows of the current host while its connection is in tmux control mode
    val tmux: ConsoleTmuxState? = null,
    // Shell integration state of the shown terminal
    val shell: ConsoleShellState? = null,
) {
    /** The tmux tabs, only while they belong to the current host's connection. */
    val currentTmux: ConsoleTmuxState?
        get() = tmux?.takeIf { it.hostBridge === bridges.getOrNull(currentBridgeIndex) }

    /** The bridge whose terminal is shown: the selected tmux window, else the host's own bridge. */
    val terminalBridge: TerminalBridge?
        get() = currentTmux?.selectedBridge ?: bridges.getOrNull(currentBridgeIndex)

    /** What shell integration reported, only while it belongs to the shown terminal. */
    val currentShell: ConsoleShellState?
        get() = shell?.takeIf { it.bridge === terminalBridge }
}

/** What the shell of the terminal of [bridge] reported through shell integration. */
data class ConsoleShellState(
    val bridge: TerminalBridge,
    /** The running command, or else the last one. */
    val command: ShellCommand? = null,
    /** Commands with a non-zero exit status, newest first. */
    val failedCommands: List<ShellCommand> = emptyList(),
    /** The terminal still holds the last command's output between its marks. */
    val lastOutputInTerminal: Boolean = true,
) {
    /**
     * The last command ended with an end-of-command mark carrying its exit status, the
     * mark termlib ends a command's output at, and the terminal still has its marks. A
     * command closed without an exit status, such as by a new prompt alone, is not
     * offered: termlib would find an older one. Nor is one whose screen was redrawn
     * without the marks since, such as by a tmux capture: termlib would find wrong rows.
     */
    val hasLastOutput: Boolean
        get() = command != null && !command.isRunning && command.exitCode != null && lastOutputInTerminal
}

/** The windows of the tmux session attached on the connection of [hostBridge]. */
data class ConsoleTmuxState(
    val hostBridge: TerminalBridge,
    val session: TmuxControlSession,
    val windows: List<TmuxWindow> = emptyList(),
    val selectedWindow: TmuxWindowId? = null,
    val failure: TmuxActionFailure? = null,
    /** Current directory of each window's shell, shortened for its tab; absent when unknown. */
    val directories: Map<TmuxWindowId, String> = emptyMap(),
    /** What happened in windows while they were not shown, as the session reports it. */
    val activity: Map<TmuxWindowId, TmuxWindowActivity> = emptyMap(),
    /** The tmux prefix was typed and waits for the key after it. */
    val prefixPending: Boolean = false,
    /** The tmux session the connection shows, once tmux announced it. */
    val currentSession: TmuxSessionRef? = null,
    /** The sessions on the server while the console lists them, see [ConsoleViewModel.watchTmuxSessions]; else null. */
    val sessions: List<TmuxSessionInfo>? = null,
) {
    /** The marks the tabs show: never one on the selected tab, whose window is in view. */
    val tabMarks: Map<TmuxWindowId, TmuxWindowActivity>
        get() = if (selectedWindow == null) activity else activity - selectedWindow

    val selectedIndex: Int
        get() = windows.indexOfFirst { it.id == selectedWindow }

    val selectedBridge: TerminalBridge?
        get() = windows.firstOrNull { it.id == selectedWindow }?.bridge
}

/**
 * A tmux command the user asked for failed; [serial] tells repeated failures apart. The
 * console reports it once and then calls [ConsoleViewModel.tmuxFailureShown].
 */
data class TmuxActionFailure(val action: TmuxAction, val serial: Int)

enum class TmuxAction { NEW_WINDOW, CLOSE_WINDOW, RENAME_WINDOW, SWITCH_SESSION, NEW_SESSION, RENAME_SESSION, KILL_SESSION }

/**
 * The window to show after [closed] disappeared: its nearest remaining neighbour on
 * the left in the [previous] order, else on the right, else the first of [current].
 */
internal fun tmuxNeighbourWindow(
    previous: List<TmuxWindowId>,
    current: List<TmuxWindowId>,
    closed: TmuxWindowId,
): TmuxWindowId? {
    val at = previous.indexOf(closed)
    if (at >= 0) {
        previous.subList(0, at).lastOrNull { it in current }?.let { return it }
        previous.subList(at + 1, previous.size).firstOrNull { it in current }?.let { return it }
    }
    return current.firstOrNull()
}

/** Longest window or session name the console sends to tmux. */
internal const val TMUX_WINDOW_NAME_MAX_LENGTH = 64

/**
 * [text] as a tmux window or session name can hold it: without line breaks and other control
 * characters, and at most [TMUX_WINDOW_NAME_MAX_LENGTH] characters (code points) long.
 */
internal fun tmuxWindowNameInput(text: String): String {
    val clean = text.filterNot { it.isISOControl() }
    val codePoints = clean.codePointCount(0, clean.length)
    if (codePoints <= TMUX_WINDOW_NAME_MAX_LENGTH) return clean
    // Counted in code points, so that a character outside the BMP is never cut in half.
    return clean.substring(0, clean.offsetByCodePoints(0, TMUX_WINDOW_NAME_MAX_LENGTH))
}

/**
 * Whether [name], as [tmuxWindowNameInput] left it, can name a tmux session: it must not
 * be blank, and tmux would replace `:` and `.`, which separate the parts of its targets.
 */
internal fun isValidTmuxSessionName(name: String): Boolean = name.isNotBlank() && name.none { it == ':' || it == '.' }

/**
 * The directory a tmux tab names for the shell's current directory [cwd]: its last
 * path segment, or `/` for the root. Shells report no home directory, so a home
 * directory shows its own name. Null for an empty path.
 */
internal fun tmuxTabDirectory(cwd: String): String? {
    val trimmed = cwd.trimEnd('/')
    if (trimmed.isEmpty()) return "/".takeIf { cwd.isNotEmpty() }
    return trimmed.substringAfterLast('/')
}

/**
 * The output of the last command as termlib returns it, ready to copy. zsh prints a
 * `%` before the next prompt (PROMPT_SP); where that mark did not fit the line it is
 * left on a line of its own before the end-of-command mark, so a last line holding
 * only `%` is dropped. Null when no output is left.
 */
internal fun copyableCommandOutput(output: String?): String? {
    val lines = output?.trimEnd()?.lines() ?: return null
    val kept = if (lines.last().trim() == "%") lines.dropLast(1) else lines
    return kept.joinToString("\n").trimEnd().takeIf { it.isNotEmpty() }
}

/**
 * The console that decides which window of each tmux session is shown, see
 * [ConsoleViewModel.ownsTmuxDisplay], guarded by itself. Weak keys, so a session that
 * ended is dropped.
 */
private val tmuxDisplays = WeakHashMap<TmuxControlSession, ConsoleViewModel>()

@HiltViewModel
class ConsoleViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val dispatchers: CoroutineDispatchers,
) : ViewModel() {
    private val hostId: UUID = EntityIds.parse(savedStateHandle.get<String>("hostId"))
    private var terminalManager: TerminalManager? = null
    private var pendingInitialHostId: UUID? = hostId.takeIf { it != EntityIds.NONE }
    private var selectedHostId: UUID? = null

    private val progressJobs = mutableMapOf<UUID, Job>()
    private val networkStatusJobs = mutableMapOf<UUID, Job>()

    private val _uiState = MutableStateFlow(ConsoleUiState())
    val uiState: StateFlow<ConsoleUiState> = _uiState.asStateFlow()

    private val _networkStatusMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val networkStatusMessages: SharedFlow<String> = _networkStatusMessages.asSharedFlow()

    private val currentHostBridge = MutableStateFlow<TerminalBridge?>(null)

    /** What the console keeps per tmux session, so a host's tab survives showing another host. */
    private class TmuxSelection {
        var selected: TmuxWindowId? = null
            private set

        /** The tab shown before [selected], for the prefix's `Tab`. */
        var previous: TmuxWindowId? = null
            private set

        fun select(window: TmuxWindowId?) {
            if (window == selected) return
            previous = selected
            selected = window
        }

        /** Window order of the last update, for the neighbour of a closed window. */
        var order: List<TmuxWindowId> = emptyList()

        /** Window opened by the user that tmux has not announced yet; shown once it appears. */
        var pending: TmuxWindowId? = null

        /** A notification's window in another tmux session, shown once the client moved there. */
        var awaited: AwaitedWindow? = null

        /** Grows with every notification whose window the console took, see [newTmuxWindow]. */
        var notifications = 0
    }

    /** [window] of [session], awaited while the client moves there from the session [from]. */
    private class AwaitedWindow(val from: TmuxSessionId?, val session: TmuxSessionId, val window: TmuxWindowId)

    private val tmuxSelections = WeakHashMap<TmuxControlSession, TmuxSelection>()

    /**
     * The tab last shown per host, kept while this console lives, so that the session a
     * reconnect attaches shows it again.
     */
    private val lastTmuxWindows = mutableMapOf<UUID, TmuxWindowId>()
    private var tmuxFailureSerial = 0

    /**
     * Whether the console screen is on; only then does the phone size the tab it shows,
     * and only then does it take a window a notification asked for.
     */
    private val consoleVisible = MutableStateFlow(true)

    /** The session this console last asked to show a window, which then has the phone's size. */
    private var sizedTmuxSession: TmuxControlSession? = null

    /** This console came on screen before it knew its host's tmux session; it takes the session's display at the next update. */
    private var takeOverTmuxDisplay = false

    /** Whether the console lists the tmux sessions, see [watchTmuxSessions]. */
    private var tmuxSessionsWatched = false

    /** The engine whose sessions [tmuxSessionsJob] lists. */
    private var tmuxSessionsSource: TmuxControlSession? = null

    /** Keeps [ConsoleTmuxState.sessions] up to date while the console lists the tmux sessions. */
    private var tmuxSessionsJob: Job? = null

    init {
        observeTmuxWindows()
        observeShownShell()
        observeTmuxPrefixCommands()
    }

    /** Save the captured session's font size only while that session and profile remain active. */
    suspend fun saveFontSize(bridge: TerminalBridge, profile: TerminalBridge.ActiveProfile, size: Int): Boolean {
        if (_uiState.value.terminalBridge !== bridge) return false
        return bridge.saveFontSize(profile, size)
    }

    fun connectionDetails(): ConnectionDetails? {
        val state = _uiState.value
        val bridge = state.bridges.getOrNull(state.currentBridgeIndex) ?: return null
        val transport = bridge.transport
        return ConnectionDetails(
            host = bridge.host,
            status = when {
                bridge.isDisconnected -> ConnectionStatus.DISCONNECTED
                bridge.isConnecting -> ConnectionStatus.CONNECTING
                else -> ConnectionStatus.CONNECTED
            },
            localAddress = transport?.getLocalIpAddress(),
            ssh = transport?.getSshConnectionInfo(),
            hostFingerprints = transport?.getSshHostFingerprints(),
            lastRekeyAtEpochMillis = transport?.getSshLastRekeyAtEpochMillis(),
            cryptoPolicies = transport?.getSshPolicyDetails().orEmpty(),
            portForwards = transport?.getPortForwards().orEmpty().map { forward ->
                val forwarder = forward.getIdentifier() as? PortForwarder
                PortForwardDetails(
                    nickname = forward.nickname,
                    type = forward.type,
                    sourceAddress = forward.sourceAddr,
                    configuredPort = forward.sourcePort,
                    destinationAddress = forward.destAddr,
                    destinationPort = forward.destPort,
                    boundPort = forwarder?.boundPort,
                    isActive = !bridge.isDisconnected && forwarder?.isActive == true,
                )
            },
        )
    }

    fun setTerminalManager(manager: TerminalManager) {
        if (terminalManager != manager) {
            terminalManager = manager

            viewModelScope.launch {
                manager.bridgesFlow.collect { bridges ->
                    updateBridges(bridges)
                    syncBridgeProgressSubscriptions(bridges)
                    syncBridgeNetworkStatusSubscriptions(bridges)
                }
            }

            viewModelScope.launch {
                manager.hostStatusChangedFlow.collect {
                    _uiState.update { it.copy(revision = it.revision + 1) }
                }
            }

            viewModelScope.launch {
                combine(manager.tmuxWindowRequest, _uiState, consoleVisible, ::Triple).collect { (request, state, visible) ->
                    if (request != null && visible) applyTmuxWindowRequest(manager, request, state)
                }
            }

            if (hostId != EntityIds.NONE) {
                viewModelScope.launch {
                    ensureBridgeExists()
                }
            }
        }
    }

    private fun syncBridgeProgressSubscriptions(bridges: List<TerminalBridge>) {
        syncBridgeJobs(bridges, progressJobs) { bridge ->
            viewModelScope.launch {
                bridge.progressState.collect { progressInfo ->
                    val currentBridge = _uiState.value.bridges.getOrNull(_uiState.value.currentBridgeIndex)
                    if (currentBridge == bridge) {
                        updateProgressState(progressInfo)
                    }
                }
            }
        }
    }

    private fun syncBridgeNetworkStatusSubscriptions(bridges: List<TerminalBridge>) {
        syncBridgeJobs(bridges, networkStatusJobs) { bridge ->
            viewModelScope.launch {
                bridge.networkStatusMessages.collect { message ->
                    val currentBridge = _uiState.value.bridges.getOrNull(_uiState.value.currentBridgeIndex)
                    if (currentBridge == bridge) {
                        _networkStatusMessages.emit(message)
                    }
                }
            }
        }
    }

    private fun syncBridgeJobs(
        bridges: List<TerminalBridge>,
        jobs: MutableMap<UUID, Job>,
        createJob: (TerminalBridge) -> Job,
    ) {
        val activeHostIds = bridges.map { it.host.id }.toSet()

        val removedIds = jobs.keys.filter { it !in activeHostIds }
        removedIds.forEach { hostId ->
            jobs.remove(hostId)?.cancel()
        }

        bridges.forEach { bridge ->
            jobs.getOrPut(bridge.host.id) {
                createJob(bridge)
            }
        }
    }

    private fun updateProgressState(progressInfo: TerminalBridge.ProgressInfo?) {
        _uiState.update {
            if (progressInfo == null || progressInfo.state == ProgressState.HIDDEN) {
                it.copy(progressState = null, progressValue = 0)
            } else {
                it.copy(
                    progressState = progressInfo.state,
                    progressValue = progressInfo.progress,
                )
            }
        }
    }

    private fun updateCurrentBridgeProgress(
        bridges: List<TerminalBridge> = _uiState.value.bridges,
        currentIndex: Int = _uiState.value.currentBridgeIndex,
    ) {
        val progressInfo = bridges.getOrNull(currentIndex)?.progressState?.value
        updateProgressState(progressInfo)
    }

    private fun findBridgeIndex(bridges: List<TerminalBridge>, bridgeHostId: UUID?): Int {
        if (bridgeHostId == null) {
            return -1
        }

        return bridges.indexOfFirst { bridge ->
            bridge.host.id == bridgeHostId
        }
    }

    private fun stepBridgeSelection(offset: Int) {
        val bridges = _uiState.value.bridges
        if (bridges.isEmpty()) {
            return
        }

        val newIndex = (_uiState.value.currentBridgeIndex + offset).coerceIn(0, bridges.lastIndex)
        if (newIndex != _uiState.value.currentBridgeIndex) {
            selectBridge(newIndex)
        }
    }

    fun selectNextBridge() {
        stepBridgeSelection(1)
    }

    fun selectPreviousBridge() {
        stepBridgeSelection(-1)
    }

    private fun handleInitialSelectionError(message: String) {
        pendingInitialHostId = null
        _uiState.update {
            it.copy(
                isLoading = false,
                error = message,
            )
        }
    }

    private suspend fun ensureBridgeExists() {
        withContext(dispatchers.io) {
            try {
                val allBridges = terminalManager?.bridgesFlow?.value ?: emptyList()
                val existingBridge = allBridges.find { bridge ->
                    bridge.host.id == hostId
                }

                if (existingBridge == null) {
                    if (hostId == EntityIds.NONE) {
                        handleInitialSelectionError("Temporary connection not found")
                    } else {
                        val bridge = terminalManager?.openConnectionForHostId(hostId)
                        if (bridge == null) {
                            handleInitialSelectionError("Failed to open connection: host not found")
                        }
                    }
                }
            } catch (e: Exception) {
                handleInitialSelectionError(e.message ?: "Failed to create connection")
            }
        }
    }

    private fun updateBridges(allBridges: List<TerminalBridge>) {
        val currentState = _uiState.value
        val selectedIndex = findBridgeIndex(allBridges, selectedHostId)
        val requestedIndex = findBridgeIndex(allBridges, pendingInitialHostId)
        val requestedBridgeAvailable = requestedIndex != -1

        val newIndex = when {
            requestedBridgeAvailable -> requestedIndex
            selectedIndex != -1 -> selectedIndex
            currentState.currentBridgeIndex >= allBridges.size -> (allBridges.size - 1).coerceAtLeast(0)
            else -> currentState.currentBridgeIndex
        }

        if (requestedBridgeAvailable) {
            pendingInitialHostId = null
            selectedHostId = allBridges.getOrNull(newIndex)?.host?.id
        } else if (pendingInitialHostId == null) {
            selectedHostId = allBridges.getOrNull(newIndex)?.host?.id
        }

        val waitingForRequestedHost = pendingInitialHostId != null

        _uiState.update {
            it.copy(
                bridges = allBridges,
                currentBridgeIndex = newIndex,
                isLoading = waitingForRequestedHost,
                error = null,
            )
        }

        updateCurrentBridgeProgress(allBridges, newIndex)
        currentHostBridge.value = allBridges.getOrNull(newIndex)
    }

    fun selectBridge(index: Int) {
        if (index in _uiState.value.bridges.indices) {
            selectedHostId = _uiState.value.bridges[index].host.id
            _uiState.update { it.copy(currentBridgeIndex = index) }
            updateCurrentBridgeProgress()
            currentHostBridge.value = _uiState.value.bridges[index]
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeTmuxWindows() {
        viewModelScope.launch {
            currentHostBridge
                .flatMapLatest { bridge ->
                    val sessions = bridge?.tmuxSession ?: flowOf(null)
                    sessions.flatMapLatest { session -> if (bridge == null) flowOf(null) else tmuxUpdates(bridge, session) }
                }
                .collect(::onTmuxUpdate)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun tmuxUpdates(bridge: TerminalBridge, session: TmuxControlSession?) = if (session == null) {
        flowOf(null)
    } else {
        combine(
            session.windows.flatMapLatest(::tmuxDirectories),
            session.shownWindow,
            session.activity,
            session.prefix.pending,
            session.currentSession,
        ) { (windows, directories), shown, activity, prefixPending, current ->
            TmuxUpdate(bridge, session, windows, shown, directories, activity, prefixPending, current)
        }
    }

    /** [windows] with the directory each tab names, updated whenever a window's shell changes directory. */
    private fun tmuxDirectories(windows: List<TmuxWindow>): Flow<Pair<List<TmuxWindow>, Map<TmuxWindowId, String>>> {
        if (windows.isEmpty()) return flowOf(windows to emptyMap())
        return combine(windows.map { it.bridge.shellIntegration.cwd }) { directories ->
            windows to windows.zip(directories).mapNotNull { (window, cwd) -> cwd?.let(::tmuxTabDirectory)?.let { window.id to it } }.toMap()
        }
    }

    private class TmuxUpdate(
        val hostBridge: TerminalBridge,
        val session: TmuxControlSession,
        val windows: List<TmuxWindow>,
        val shown: TmuxWindowId?,
        val directories: Map<TmuxWindowId, String>,
        val activity: Map<TmuxWindowId, TmuxWindowActivity>,
        val prefixPending: Boolean,
        val current: TmuxSessionRef?,
    )

    private fun onTmuxUpdate(update: TmuxUpdate?) {
        // A host the console no longer shows gives its window back to the other clients' size.
        sizedTmuxSession?.takeIf { it !== update?.session }?.let {
            releaseTmuxDisplay(it)
            sizedTmuxSession = null
        }
        if (update == null) {
            _uiState.update { it.copy(tmux = null) }
            syncTmuxSessionsJob()
            return
        }
        if (takeOverTmuxDisplay && consoleVisible.value) {
            takeOverTmuxDisplay = false
            claimTmuxDisplay(update.session)
        }
        val memory = tmuxSelections.getOrPut(update.session) { TmuxSelection() }
        val ids = update.windows.map { it.id }
        // A notification's window, taken here so that no other tab is shown first, such as after a
        // reconnect; only in the tmux session it belonged to.
        val request = terminalManager?.tmuxWindowRequest?.value?.takeIf {
            consoleVisible.value && !_uiState.value.isLoading && it.hostBridge === update.hostBridge && it.window in ids &&
                (it.session == null || it.session == update.current?.id)
        }?.takeIf { terminalManager?.takeTmuxWindowRequest(it) == true }
        if (request != null) memory.notifications++
        val awaited = awaitedWindow(memory, update, ids)
        val selected = memory.selected
        val pending = memory.pending
        val hostId = update.hostBridge.host.id
        // A session this console has not shown a tab of yet, such as after a reconnect.
        val previous = lastTmuxWindows[hostId].takeIf { selected == null }
        val target = when {
            ids.isEmpty() -> null

            // The user tapped the notification after opening the pending window.
            request != null -> request.window.also { memory.pending = null }

            awaited != null -> awaited.also { memory.pending = null }

            pending != null && pending in ids -> pending.also { memory.pending = null }

            selected != null && selected in ids -> selected

            selected != null -> tmuxNeighbourWindow(memory.order, ids, selected)

            previous != null && previous in ids -> previous

            update.shown != null && update.shown in ids -> update.shown

            else -> ids.first()
        }
        memory.select(target)
        if (target != null) lastTmuxWindows[hostId] = target
        memory.order = ids
        _uiState.update { state ->
            val same = state.tmux?.takeIf { it.session === update.session }
            state.copy(
                tmux = ConsoleTmuxState(
                    update.hostBridge,
                    update.session,
                    update.windows,
                    target,
                    same?.failure,
                    update.directories,
                    update.activity,
                    update.prefixPending,
                    update.current,
                    same?.sessions,
                ),
            )
        }
        sizeTmuxWindow(update.session, target, update.shown)
        syncTmuxSessionsJob()
    }

    /**
     * The window a notification moved the client to another session for, once [update] shows
     * that session with the window among [ids]; then, or once it is clear that the window will
     * not come, it is no longer awaited. The engine lists a session's windows before it names
     * the session, so its list tells whether the tabs are only behind.
     */
    private fun awaitedWindow(memory: TmuxSelection, update: TmuxUpdate, ids: List<TmuxWindowId>): TmuxWindowId? {
        val awaited = memory.awaited ?: return null
        val current = update.current?.id
        return when {
            // The client has not moved yet.
            current == awaited.from -> null

            current == awaited.session && awaited.window in ids -> awaited.window.also { memory.awaited = null }

            current == awaited.session && update.session.windows.value.any { it.id == awaited.window } -> null

            // Gone meanwhile, or the client moved elsewhere: the console stays where it is.
            else -> {
                memory.awaited = null
                null
            }
        }
    }

    /**
     * Lets [session] size [window] while the console is on, and no window otherwise, as long
     * as this console has the session's display.
     */
    private fun sizeTmuxWindow(session: TmuxControlSession, window: TmuxWindowId?, shown: TmuxWindowId?) {
        if (!ownsTmuxDisplay(session)) return
        val wanted = window.takeIf { consoleVisible.value }
        if (wanted != shown) session.showWindow(wanted)
        if (wanted != null) claimTmuxDisplay(session) else releaseTmuxDisplay(session, giveBackSize = false)
        sizedTmuxSession = session.takeIf { wanted != null }
    }

    /**
     * Whether this console decides which window of [session] is shown. Two consoles can show
     * the same host at once while the app navigates from one to the other; the one that came
     * on screen last has the display, so they never undo each other's window.
     */
    private fun ownsTmuxDisplay(session: TmuxControlSession): Boolean = synchronized(tmuxDisplays) {
        tmuxDisplays[session].let { it == null || it === this }
    }

    private fun claimTmuxDisplay(session: TmuxControlSession) = synchronized(tmuxDisplays) { tmuxDisplays[session] = this }

    /** Gives up the display of [session], and with [giveBackSize] the size of the window it shows. */
    private fun releaseTmuxDisplay(session: TmuxControlSession, giveBackSize: Boolean = true) {
        val owned = synchronized(tmuxDisplays) {
            (tmuxDisplays[session] === this).also { if (it) tmuxDisplays.remove(session) }
        }
        if (owned && giveBackSize) session.showWindow(null)
    }

    /**
     * Tells whether the console screen is on. While it is off, no tmux window takes the
     * phone's size; when it comes back, the host's selected tab does again. A console that
     * comes on screen takes the display of its host's tmux session from any other console.
     */
    fun setConsoleVisible(visible: Boolean) {
        if (!visible) {
            consoleVisible.value = false
            takeOverTmuxDisplay = false
            sizedTmuxSession?.let(::releaseTmuxDisplay)
            sizedTmuxSession = null
            return
        }
        consoleVisible.value = true
        val tmux = _uiState.value.currentTmux
        if (tmux == null) {
            takeOverTmuxDisplay = true
            return
        }
        claimTmuxDisplay(tmux.session)
        sizeTmuxWindow(tmux.session, tmux.selectedWindow, tmux.session.shownWindow.value)
    }

    override fun onCleared() {
        sizedTmuxSession?.let(::releaseTmuxDisplay)
        sizedTmuxSession = null
        synchronized(tmuxDisplays) { tmuxDisplays.values.removeAll { it === this } }
    }

    /** Shows the tmux window [window] of the current host. Local only: tmux's current window stays. */
    fun selectTmuxWindow(window: TmuxWindowId) {
        val tmux = _uiState.value.currentTmux ?: return
        if (tmux.windows.none { it.id == window }) return
        tmuxSelections.getOrPut(tmux.session) { TmuxSelection() }.apply {
            pending = null
            select(window)
        }
        lastTmuxWindows[tmux.hostBridge.host.id] = window
        _uiState.update { it.copy(tmux = it.tmux?.copy(selectedWindow = window)) }
        // The user chose a tab in this console, so this console sizes it.
        claimTmuxDisplay(tmux.session)
        sizeTmuxWindow(tmux.session, window, tmux.session.shownWindow.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeTmuxPrefixCommands() {
        viewModelScope.launch {
            currentHostBridge
                .flatMapLatest { bridge -> bridge?.tmuxSession ?: flowOf(null) }
                .flatMapLatest { session -> if (session == null) emptyFlow() else session.prefix.commands.map { session to it } }
                .collect { (session, command) -> onTmuxPrefixCommand(session, command) }
        }
    }

    /**
     * Does what the user typed after the tmux prefix, in the console that has the session's
     * display; tab changes are local, like a tap on a tab.
     */
    private fun onTmuxPrefixCommand(session: TmuxControlSession, command: TmuxPrefixCommand) {
        val tmux = _uiState.value.currentTmux?.takeIf { it.session === session } ?: return
        if (!consoleVisible.value || !ownsTmuxDisplay(session)) return
        val selected = tmux.selectedIndex
        when (command) {
            TmuxPrefixCommand.NewWindow -> newTmuxWindow()

            // Like a swipe: no wrapping around at the first or last tab.
            TmuxPrefixCommand.NextWindow -> tmux.windows.getOrNull(selected + 1)?.let { selectTmuxWindow(it.id) }

            TmuxPrefixCommand.PreviousWindow -> if (selected > 0) selectTmuxWindow(tmux.windows[selected - 1].id)

            TmuxPrefixCommand.LastWindow -> tmuxSelections[session]?.previous?.let(::selectTmuxWindow)

            is TmuxPrefixCommand.SelectWindow -> tmux.windows.firstOrNull { it.index == command.index }?.let { selectTmuxWindow(it.id) }

            // As the console's disconnect: tmux detaches, its windows keep running.
            TmuxPrefixCommand.Detach -> tmux.hostBridge.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
        }
    }

    /**
     * Shows the tmux window that [request] asks for once this console shows its host and
     * knows the host's windows, like a tap on its tab. A window of another tmux session is
     * shown after the client moved back to that session, if both still exist; a window is
     * never looked up by its ID in another session than its own. A window or session that
     * no longer exists leaves the tabs as they are; so does a host that does not run in
     * control mode. While the host connects or reconnects, control mode is not attached
     * yet, so the request waits.
     */
    private fun applyTmuxWindowRequest(manager: TerminalManager, request: TerminalManager.TmuxWindowRequest, state: ConsoleUiState) {
        val host = state.bridges.getOrNull(state.currentBridgeIndex)
        if (state.isLoading || host == null || host !== request.hostBridge) return
        val tmux = state.currentTmux
        val current = tmux?.currentSession?.id
        when {
            // An empty list means tmux has not reported the windows yet; without the session's
            // name, which follows the windows, the windows' session is not known yet.
            tmux == null || tmux.windows.isEmpty() || (request.session != null && current == null) -> {
                if (tmux == null && !canAttachTmux(host)) manager.takeTmuxWindowRequest(request)
            }

            // The tabs are behind the engine: the update that brings the window takes the request.
            tmux.windows.none { it.id == request.window } && tmux.session.windows.value.any { it.id == request.window } -> Unit

            !manager.takeTmuxWindowRequest(request) -> Unit

            request.session == null || request.session == current -> {
                tmuxSelections.getOrPut(tmux.session) { TmuxSelection() }.notifications++
                selectTmuxWindow(request.window)
            }

            else -> showTmuxWindowOfSession(tmux.session, current, request.session, request.window)
        }
    }

    /** Moves the client of [engine] from the tmux session [from] to [session] and shows [window], if both still exist. */
    private fun showTmuxWindowOfSession(engine: TmuxControlSession, from: TmuxSessionId?, session: TmuxSessionId, window: TmuxWindowId) {
        val memory = tmuxSelections.getOrPut(engine) { TmuxSelection() }
        memory.notifications++
        // Set before the switch, so that the update that follows it finds the window to show.
        val awaited = AwaitedWindow(from, session, window)
        memory.awaited = awaited
        viewModelScope.launch {
            val moved = try {
                withContext(dispatchers.io) { engine.switchToWindow(session, window) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not show tmux window %s of session %s", window, session)
                false
            }
            // Gone meanwhile: the console stays where it is, as for a closed window.
            if (!moved && memory.awaited === awaited) memory.awaited = null
        }
    }

    /**
     * Whether [host] runs or may still attach a tmux session. The session appears only after
     * authentication and the control mode greeting; a bridge that finished connecting without
     * one fell back to a plain shell. A disconnected bridge stays disconnected until a
     * reconnect succeeded, so it keeps the request for that; the manager drops the request
     * when the bridge is closed.
     */
    private fun canAttachTmux(host: TerminalBridge): Boolean = host.host.tmuxControlMode &&
        (host.tmuxSession.value != null || host.connecting || host.isDisconnected)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeShownShell() {
        viewModelScope.launch {
            _uiState
                .map { it.terminalBridge }
                .distinctUntilChanged()
                .flatMapLatest { bridge ->
                    if (bridge == null) {
                        flowOf(null)
                    } else {
                        val shell = bridge.shellIntegration
                        combine(shell.command, shell.failedCommands, shell.lastOutputInTerminal) { command, failed, inTerminal ->
                            ConsoleShellState(bridge, command, failed, inTerminal)
                        }
                    }
                }
                .collect { shell -> _uiState.update { it.copy(shell = shell) } }
        }
    }

    /**
     * The output of the shown terminal's last command, ready to copy, or null when its
     * shell reported no finished command, its screen was redrawn without the shell's
     * marks since, or the command printed nothing.
     */
    fun lastCommandOutput(): String? {
        val state = _uiState.value
        val bridge = state.terminalBridge ?: return null
        if (state.currentShell?.hasLastOutput != true) return null
        return copyableCommandOutput(bridge.terminalEmulator.getLastCommandOutput())
    }

    /**
     * Opens a new tmux window on the current host and shows it once tmux announced it, unless
     * the console showed the window of a tapped notification meanwhile.
     */
    fun newTmuxWindow() {
        val session = _uiState.value.currentTmux?.session ?: return
        val memory = tmuxSelections.getOrPut(session) { TmuxSelection() }
        val notifications = memory.notifications
        viewModelScope.launch {
            try {
                val window = withContext(dispatchers.io) { session.newWindow() }
                val tmux = _uiState.value.currentTmux
                when {
                    // The user tapped a notification meanwhile: its window stays shown.
                    memory.notifications != notifications -> Unit

                    tmux?.session === session && tmux.windows.any { it.id == window } -> selectTmuxWindow(window)

                    else -> memory.pending = window
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not open a tmux window")
                reportTmuxFailure(session, TmuxAction.NEW_WINDOW)
            }
        }
    }

    /** Kills the tmux window [window] on the server; the user confirmed that its programs end. */
    fun closeTmuxWindow(window: TmuxWindowId) {
        val session = _uiState.value.currentTmux?.session ?: return
        viewModelScope.launch {
            try {
                withContext(dispatchers.io) { session.killWindow(window) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not close tmux window %s", window)
                reportTmuxFailure(session, TmuxAction.CLOSE_WINDOW)
            }
        }
    }

    /**
     * Names the tmux window [window] [name] on the server; its tab follows once tmux
     * announced the new name. A name left empty lets tmux name the window after the
     * program running in it again.
     */
    fun renameTmuxWindow(window: TmuxWindowId, name: String) {
        val session = _uiState.value.currentTmux?.session ?: return
        val newName = tmuxWindowNameInput(name).trim().ifEmpty { null }
        viewModelScope.launch {
            try {
                withContext(dispatchers.io) { session.renameWindow(window, newName) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not rename tmux window %s", window)
                reportTmuxFailure(session, TmuxAction.RENAME_WINDOW)
            }
        }
    }

    /**
     * While [watch], keeps [ConsoleTmuxState.sessions] listing the sessions on the tmux
     * server of the current host, listed again whenever tmux announces a change to them.
     */
    fun watchTmuxSessions(watch: Boolean) {
        tmuxSessionsWatched = watch
        syncTmuxSessionsJob()
    }

    /** Lists the sessions of the engine the console shows while they are watched, and of no other. */
    private fun syncTmuxSessionsJob() {
        val session = _uiState.value.currentTmux?.session?.takeIf { tmuxSessionsWatched }
        if (session === tmuxSessionsSource) return
        tmuxSessionsJob?.cancel()
        tmuxSessionsJob = null
        tmuxSessionsSource = session
        _uiState.update { state -> state.copy(tmux = state.tmux?.copy(sessions = null)) }
        if (session == null) return
        tmuxSessionsJob = viewModelScope.launch {
            session.sessionsVersion.collectLatest {
                try {
                    val sessions = withContext(dispatchers.io) { session.listSessions() }
                    _uiState.update { state -> state.copy(tmux = state.tmux?.takeIf { it.session === session }?.copy(sessions = sessions) ?: state.tmux) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Could not list tmux sessions")
                }
            }
        }
    }

    /** Moves the current host's connection to the tmux session [target]; its windows replace the tabs. */
    fun switchTmuxSession(target: TmuxSessionId) {
        runTmuxSessionAction(TmuxAction.SWITCH_SESSION) { it.switchSession(target) }
    }

    /** Creates a tmux session named [name] on the current host's server and moves the connection to it. */
    fun newTmuxSession(name: String) {
        val newName = tmuxWindowNameInput(name).trim()
        if (!isValidTmuxSessionName(newName)) return
        runTmuxSessionAction(TmuxAction.NEW_SESSION) { it.switchSession(it.newSession(newName)) }
    }

    /** Names the tmux session [target] [name]; the title and the list follow once tmux announced it. */
    fun renameTmuxSession(target: TmuxSessionId, name: String) {
        val newName = tmuxWindowNameInput(name).trim()
        if (!isValidTmuxSessionName(newName)) return
        runTmuxSessionAction(TmuxAction.RENAME_SESSION) { it.renameSession(target, newName) }
    }

    /**
     * Kills the tmux session [target]; the user confirmed that its programs end. The
     * connection first moves on from a session it shows. Only with [allowLast], which the
     * user confirmed as such, may it be the last session, which ends control mode.
     */
    fun killTmuxSession(target: TmuxSessionId, allowLast: Boolean) {
        runTmuxSessionAction(TmuxAction.KILL_SESSION) { session ->
            // Another session the user saw has gone meanwhile: nothing is killed without asking again.
            if (!session.killSession(target, allowLast)) throw IllegalStateException("tmux session $target is the last one")
        }
    }

    private fun runTmuxSessionAction(action: TmuxAction, block: suspend (TmuxControlSession) -> Unit) {
        val session = _uiState.value.currentTmux?.session ?: return
        viewModelScope.launch {
            try {
                withContext(dispatchers.io) { block(session) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "tmux session action %s failed", action)
                reportTmuxFailure(session, action)
            }
        }
    }

    /** The console reported [failure]; it is not reported again, such as when the console comes back. */
    fun tmuxFailureShown(failure: TmuxActionFailure) {
        _uiState.update { state ->
            state.copy(tmux = state.tmux?.takeIf { it.failure == failure }?.copy(failure = null) ?: state.tmux)
        }
    }

    private fun reportTmuxFailure(session: TmuxControlSession, action: TmuxAction) {
        val failure = TmuxActionFailure(action, ++tmuxFailureSerial)
        _uiState.update { state ->
            state.copy(tmux = state.tmux?.takeIf { it.session === session }?.copy(failure = failure) ?: state.tmux)
        }
    }

    /**
     * Refresh the UI state to trigger recomposition.
     * This is needed because bridge state (isSessionOpen, isDisconnected, etc.)
     * changes asynchronously but doesn't trigger Compose recomposition automatically.
     */
    fun refreshMenuState() {
        _uiState.update { it.copy(revision = it.revision + 1) }
    }

    /**
     * Request a reconnection for the given bridge.
     */
    fun reconnect(bridge: TerminalBridge) {
        terminalManager?.requestReconnect(bridge)
        _uiState.update { it.copy(revision = it.revision + 1) }
    }
}
