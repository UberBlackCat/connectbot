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

/** Asynchronous `%` lines a tmux control mode client receives, as documented in tmux(1). */
sealed interface TmuxNotification {
    /** Pane output; [data] is decoded and may contain any bytes, including invalid UTF-8. */
    class Output(val pane: TmuxPaneId, val data: ByteArray, val ageMillis: Long? = null) : TmuxNotification

    data class LayoutChange(
        val window: TmuxWindowId,
        val layout: String,
        val visibleLayout: String?,
        val zoomed: Boolean,
    ) : TmuxNotification

    data class WindowAdd(val window: TmuxWindowId, val linked: Boolean = true) : TmuxNotification

    data class WindowClose(val window: TmuxWindowId, val linked: Boolean = true) : TmuxNotification

    data class WindowRenamed(val window: TmuxWindowId, val name: String, val linked: Boolean = true) : TmuxNotification

    data class WindowPaneChanged(val window: TmuxWindowId, val pane: TmuxPaneId) : TmuxNotification

    data class SessionChanged(val session: TmuxSessionId, val name: String) : TmuxNotification

    data class SessionRenamed(val session: TmuxSessionId, val name: String) : TmuxNotification

    data object SessionsChanged : TmuxNotification

    data class SessionWindowChanged(val session: TmuxSessionId, val window: TmuxWindowId) : TmuxNotification

    data class ClientSessionChanged(val client: String, val session: TmuxSessionId, val name: String) : TmuxNotification

    data class ClientDetached(val client: String) : TmuxNotification

    data class PaneModeChanged(val pane: TmuxPaneId) : TmuxNotification

    data class Pause(val pane: TmuxPaneId) : TmuxNotification

    data class Continue(val pane: TmuxPaneId) : TmuxNotification

    data class PasteBufferChanged(val name: String) : TmuxNotification

    data class PasteBufferDeleted(val name: String) : TmuxNotification

    data class SubscriptionChanged(
        val name: String,
        val session: TmuxSessionId?,
        val window: TmuxWindowId?,
        val pane: TmuxPaneId?,
        val value: String,
    ) : TmuxNotification

    data class Message(val text: String) : TmuxNotification

    data class ConfigError(val text: String) : TmuxNotification

    /** The client is leaving control mode; [reason] is null for a plain detach. */
    data class Exit(val reason: String?) : TmuxNotification

    /** A `%` line this client does not know, kept for logging and forward compatibility. */
    data class Unknown(val line: String) : TmuxNotification
}
