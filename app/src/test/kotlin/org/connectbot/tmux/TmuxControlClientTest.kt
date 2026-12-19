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

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxControlClientTest {
    private val sent = mutableListOf<String>()
    private val client = TmuxControlClient { sent += it.decodeToString() }

    private fun server(text: String) = client.feed(text.encodeToByteArray())

    @Test
    fun repliesAreMatchedInOrderAndAttachBlockIsSkipped() = runTest {
        server("\u001bP1000p%begin 1 100 0\r\n%end 1 100 0\r\n")
        assertTrue(client.entered.isCompleted)

        val first = async { client.command("display-message -p one") }
        val second = async { client.command("display-message -p two") }
        yield()
        assertEquals(listOf("display-message -p one\n", "display-message -p two\n"), sent)

        server("%begin 2 101 1\r\none\r\n%end 2 101 1\r\n%window-add @1\r\n%begin 2 102 1\r\nbad\r\n%error 2 102 1\r\n")
        assertEquals("one", first.await().text)
        assertFalse(second.await().success)
        assertEquals(TmuxNotification.WindowAdd(TmuxWindowId(1)), client.notifications.tryReceive().getOrNull())
    }

    @Test
    fun batchedCommandsGoOutInOneWriteAndKeepOrder() = runTest {
        server("\u001bP1000p")
        val replies = async { client.commands(listOf("a", "b", "c")) }
        yield()
        // One write, so tmux reads the batch at once and nothing comes between its replies.
        assertEquals(listOf("a\nb\nc\n"), sent)
        server("%begin 1 1 1\n1\n%end 1 1 1\n%begin 1 2 1\n2\n%end 1 2 1\n%begin 1 3 1\n3\n%end 1 3 1\n")
        assertEquals(listOf("1", "2", "3"), replies.await().map { it.text })
    }

    @Test
    fun commandOrThrowRaisesOnError() = runTest {
        server("\u001bP1000p")
        val reply = async { runCatching { client.commandOrThrow("select-window -t @9") } }
        yield()
        server("%begin 1 1 1\ncan't find window: @9\n%error 1 1 1\n")
        val error = reply.await().exceptionOrNull() as TmuxCommandException
        assertEquals("can't find window: @9", error.result.text)
    }

    @Test
    fun exitFailsPendingCommandsAndRejectsNewOnes() = runTest {
        server("\u001bP1000p")
        val pending = async { runCatching { client.command("list-windows") } }
        yield()
        server("%exit\r\n\u001b\\")
        assertTrue(pending.await().exceptionOrNull() is TmuxControlClosedException)
        assertNull(client.exited.await())
        assertThrows(TmuxControlClosedException::class.java) {
            kotlinx.coroutines.runBlocking { client.command("list-windows") }
        }
    }

    @Test
    fun closeBeforeControlModeFailsEntered() = runTest {
        client.close("ssh channel closed")
        assertTrue(runCatching { client.entered.await() }.exceptionOrNull() is TmuxControlClosedException)
    }

    @Test
    fun rejectsMultiLineCommands() = runTest {
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { client.command("a\nb") }
        }
    }

    @Test
    fun replyTellsHowManyNotificationsPrecededIt() = runTest {
        server("\u001bP1000p%begin 1 1 0\r\n%end 1 1 0\r\n%window-add @0\r\n")
        val replies = async { client.send(listOf("a", "b")) }
        yield()
        server("%output %0 x\r\n%begin 1 2 1\r\n%end 1 2 1\r\n%output %0 y\r\n%begin 1 3 1\r\n%end 1 3 1\r\n")
        val (first, second) = replies.await().map { it.await() }
        assertEquals(2L, first.notificationsBefore)
        assertEquals(3L, second.notificationsBefore)
    }

    @Test
    fun sendReturnsBeforeTmuxAnswers() = runTest {
        server("\u001bP1000p")
        val replies = client.send(listOf("send-keys -H -t %0 61"))
        assertEquals(listOf("send-keys -H -t %0 61\n"), sent)
        assertFalse(replies.single().isCompleted)
    }

    @Test
    fun exitFromTmuxIsToldApartFromAClosedStream() = runTest {
        server("\u001bP1000p")
        client.close("ssh channel closed")
        assertFalse(client.exitReceived)

        val other = TmuxControlClient { }
        other.feed("\u001bP1000p%exit\r\n".encodeToByteArray())
        assertTrue(other.exitReceived)
    }
}
