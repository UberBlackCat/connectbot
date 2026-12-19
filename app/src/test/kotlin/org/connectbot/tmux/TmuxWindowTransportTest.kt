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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.tmux.TmuxWindowTransport.Companion.MAX_QUEUED_OUTPUT_BYTES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify

@OptIn(ExperimentalCoroutinesApi::class)
class TmuxWindowTransportTest {
    private val window = TmuxWindowId(3)
    private val session = mock(TmuxControlSession::class.java)
    private val transport = TmuxWindowTransport(window, session)

    @Test
    fun paneOutputNeverQueuesMoreThanTheBound() = runTest {
        transport.start(backgroundScope)
        val piece = ByteArray((MAX_QUEUED_OUTPUT_BYTES / 4).toInt())
        repeat(4) { assertTrue(transport.deliverOutput(piece)) }
        runCurrent()
        // Nobody reads: one more byte would pass the bound and is refused.
        assertFalse(transport.deliverOutput(ByteArray(1)))
        assertEquals(MAX_QUEUED_OUTPUT_BYTES, transport.queuedOutputBytes)
        // A capture is never refused.
        transport.deliver(ByteArray(10))
        assertEquals(MAX_QUEUED_OUTPUT_BYTES + 10, transport.queuedOutputBytes)
    }

    @Test
    fun droppedQueueReportsOnceWhenTheTerminalTookThePieceInHand() = runTest {
        transport.start(backgroundScope)
        transport.deliverOutput("first".encodeToByteArray())
        transport.deliverOutput("second".encodeToByteArray())
        runCurrent()

        // The relay is still busy: "first" is being handed over, "second" is dropped.
        transport.dropQueued()
        runCurrent()
        assertEquals(5L, transport.queuedOutputBytes)
        verify(session, never()).onWindowDrained(window)

        val output = transport.getOutputStreams().single()
        assertEquals("first", output.receive().decodeToString())
        runCurrent()
        assertEquals(0L, transport.queuedOutputBytes)
        verify(session, times(1)).onWindowDrained(window)

        // Later output is handed over as usual and reports nothing.
        transport.deliverOutput("third".encodeToByteArray())
        assertEquals("third", output.receive().decodeToString())
        runCurrent()
        verify(session, times(1)).onWindowDrained(window)
    }

    @Test
    fun droppingAnEmptyQueueReportsAtOnce() = runTest {
        transport.start(backgroundScope)
        transport.dropQueued()
        verify(session, times(1)).onWindowDrained(window)
    }
}
