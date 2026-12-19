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

/** tmux session ID, written as `$1`. */
@JvmInline
value class TmuxSessionId(val value: Int) {
    override fun toString() = "$$value"

    companion object {
        fun parse(token: String): TmuxSessionId? = parseId(token, '$')?.let(::TmuxSessionId)
    }
}

/** tmux window ID, written as `@1`. */
@JvmInline
value class TmuxWindowId(val value: Int) {
    override fun toString() = "@$value"

    companion object {
        fun parse(token: String): TmuxWindowId? = parseId(token, '@')?.let(::TmuxWindowId)
    }
}

/** tmux pane ID, written as `%1`. */
@JvmInline
value class TmuxPaneId(val value: Int) {
    override fun toString() = "%$value"

    companion object {
        fun parse(token: String): TmuxPaneId? = parseId(token, '%')?.let(::TmuxPaneId)
    }
}

private fun parseId(token: String, prefix: Char): Int? {
    if (token.length < 2 || token[0] != prefix) return null
    if (!token.substring(1).all { it in '0'..'9' }) return null
    return token.substring(1).toIntOrNull()
}
