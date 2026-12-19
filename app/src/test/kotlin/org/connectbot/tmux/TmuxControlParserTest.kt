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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Transcripts in resources/tmux were recorded from tmux 3.6 over an SSH exec channel with a PTY. */
class TmuxControlParserTest {
    private class Recorder : TmuxControlParser.Listener {
        val events = mutableListOf<Any>()
        var entered = 0
        var left = 0

        val results get() = events.filterIsInstance<TmuxCommandResult>()
        val notifications get() = events.filterIsInstance<TmuxNotification>()
        val output get() = notifications.filterIsInstance<TmuxNotification.Output>()

        override fun onEnterControlMode() {
            entered++
        }

        override fun onCommandResult(result: TmuxCommandResult) {
            events += result
        }

        override fun onNotification(notification: TmuxNotification) {
            events += notification
        }

        override fun onLeaveControlMode() {
            left++
        }
    }

    private fun transcript(name: String): ByteArray = javaClass.getResourceAsStream("/tmux/$name.txt")!!.use { it.readBytes() }

    private fun parse(bytes: ByteArray, chunk: Int = bytes.size): Recorder {
        val recorder = Recorder()
        val parser = TmuxControlParser(recorder)
        var i = 0
        while (i < bytes.size) {
            val n = minOf(chunk, bytes.size - i)
            parser.feed(bytes, i, n)
            i += n
        }
        return recorder
    }

    private fun parse(text: String) = parse(text.encodeToByteArray())

    @Test
    fun attachTranscriptProducesStateAndReplies() {
        val r = parse(transcript("attach_basic"))

        assertEquals(1, r.entered)
        assertEquals(TmuxNotification.WindowAdd(TmuxWindowId(0)), r.notifications[0])
        assertEquals(TmuxNotification.SessionsChanged, r.notifications[1])
        assertEquals(TmuxNotification.SessionChanged(TmuxSessionId(0), "main"), r.notifications[2])
        assertEquals(TmuxNotification.WindowRenamed(TmuxWindowId(0), "tmux"), r.notifications[3])

        val first = r.results.first()
        assertFalse("the attach command itself is not ours", first.fromClient)
        val ours = r.results.filter { it.fromClient }
        assertEquals("@0 a1dd,60x20,0,0,0 zsh", ours[1].text)
        assertEquals("C-j", ours[3].text)
        assertEquals("3.6", ours[4].text)

        val layout = r.notifications.filterIsInstance<TmuxNotification.LayoutChange>().single()
        assertEquals(TmuxWindowId(0), layout.window)
        assertEquals("a1dd,60x20,0,0,0", layout.layout)
    }

    @Test
    fun paneListingInsideBlockStaysCommandOutput() {
        val r = parse(transcript("attach_basic"))
        val panes = r.results.filter { it.fromClient }[2]
        assertEquals(listOf("%0 @0 60x20 21,0 0"), panes.textLines)
    }

    @Test
    fun byteByByteFeedingMatchesWholeFeeding() {
        for (name in listOf("attach_basic", "encoding", "windows_and_panes", "osc_sequences")) {
            val bytes = transcript(name)
            val whole = parse(bytes)
            val split = parse(bytes, chunk = 1)
            assertEquals(name, whole.events.size, split.events.size)
            assertArrayEquals(
                name,
                whole.output.flatMap { it.data.asList() }.toByteArray(),
                split.output.flatMap { it.data.asList() }.toByteArray(),
            )
        }
    }

    @Test
    fun outputIsDecodedToRawBytes() {
        val r = parse(transcript("encoding"))
        val data = r.output.flatMap { it.data.asList() }.toByteArray()
        val expected = "back\\slash tab\tbell\u0007 ümlaut 日本 🎉 bad".encodeToByteArray() +
            byteArrayOf(0xff.toByte(), 0xfe.toByte()) + " end\r\n".encodeToByteArray()
        assertTrue("decoded output contains the printf bytes", data.containsSequence(expected))
        assertTrue("send-keys -H typed the command", data.decodeToString(throwOnInvalidSequence = false).contains("hex\r\n"))
    }

    @Test
    fun passthroughWrapperArrivesUntouched() {
        val r = parse(transcript("attach_basic"))
        val firstOutput = r.output.first()
        assertEquals(TmuxPaneId(0), firstOutput.pane)
        assertArrayEquals("\u001bPtmux;\u001b\u001b]4;4;rgb:50/80/ff\u001b\u001b\\\u001b\\".encodeToByteArray(), firstOutput.data)
    }

    @Test
    fun errorsAreReportedAsFailedResults() {
        val r = parse(transcript("errors"))
        val ours = r.results.filter { it.fromClient }
        assertFalse(ours[0].success)
        assertEquals("parse error: unknown command: no-such-command", ours[0].text)
        assertFalse(ours[1].success)
        assertEquals("can't find window: @99", ours[1].text)
        assertTrue(ours[2].success)
        assertEquals("\$0 main", ours[2].text)
    }

    @Test
    fun exitEndsControlModeAfterStringTerminator() {
        val r = parse(transcript("exit_kill_server"))
        assertEquals(TmuxNotification.Exit(null), r.notifications.last())
        assertEquals(1, r.left)
    }

    @Test
    fun bytesAfterExitAreIgnored() {
        val r = parse("\u001bP1000p%exit server exited\r\n\u001b\\%output %1 late\r\n")
        assertEquals(listOf<Any>(TmuxNotification.Exit("server exited")), r.events)
        assertEquals(1, r.left)
    }

    @Test
    fun windowAndSessionNotifications() {
        val n = parse(transcript("windows_and_panes")).notifications.filterNot { it is TmuxNotification.Output }
        assertTrue(TmuxNotification.SessionWindowChanged(TmuxSessionId(0), TmuxWindowId(1)) in n)
        assertTrue(TmuxNotification.WindowRenamed(TmuxWindowId(1), "renamed") in n)
        assertTrue(TmuxNotification.WindowPaneChanged(TmuxWindowId(1), TmuxPaneId(2)) in n)
        assertTrue(TmuxNotification.WindowAdd(TmuxWindowId(2), linked = false) in n)
        assertTrue(TmuxNotification.SessionRenamed(TmuxSessionId(1), "other2") in n)
        assertTrue(TmuxNotification.WindowClose(TmuxWindowId(2), linked = false) in n)
        val split = n.filterIsInstance<TmuxNotification.LayoutChange>().first { it.window == TmuxWindowId(1) }
        assertEquals(
            listOf(TmuxPaneId(1), TmuxPaneId(2)),
            TmuxLayout.parse(split.layout)!!.panes().map { it.pane },
        )
    }

    @Test
    fun subscriptionChanges() {
        val sub = parse(transcript("subscriptions")).notifications.filterIsInstance<TmuxNotification.SubscriptionChanged>().single()
        assertEquals("names", sub.name)
        assertEquals(TmuxSessionId(0), sub.session)
        assertEquals(TmuxWindowId(0), sub.window)
        assertNull(sub.pane)
        assertEquals("subscribed", sub.value)
    }

    @Test
    fun extendedOutputSkipsUnknownArguments() {
        val r = parse("\u001bP1000p%extended-output %3 1234 future : a\\134b\n")
        val out = r.output.single()
        assertEquals(TmuxPaneId(3), out.pane)
        assertEquals(1234L, out.ageMillis)
        assertEquals("a\\b", out.data.decodeToString())
    }

    @Test
    fun extendedOutputDataKeepsColonsSpacesAndEscapes() {
        val r = parse("\u001bP1000p%extended-output %7 0 :  a : b:c\\033[0m\\015\\012\n%extended-output %7 3 :\n")
        val (first, empty) = r.output
        assertEquals(TmuxPaneId(7), first.pane)
        assertEquals(0L, first.ageMillis)
        assertArrayEquals(" a : b:c\u001b[0m\r\n".encodeToByteArray(), first.data)
        assertEquals(3L, empty.ageMillis)
        assertEquals(0, empty.data.size)
    }

    @Test
    fun pauseAndContinueNamePanes() {
        val r = parse("\u001bP1000p%pause %4\n%continue %4\n%pause\n")
        assertEquals(
            listOf(TmuxNotification.Pause(TmuxPaneId(4)), TmuxNotification.Continue(TmuxPaneId(4)), TmuxNotification.Unknown("%pause")),
            r.notifications,
        )
    }

    @Test
    fun flowControlTranscriptUsesExtendedOutput() {
        val r = parse(transcript("flow_control"))
        // Output switches to %extended-output once pause-after is set.
        assertTrue(r.output.first().ageMillis == null)
        assertTrue(r.output.takeLast(50).all { it.ageMillis != null })
        assertTrue(r.output.takeLast(50).all { it.pane == TmuxPaneId(0) })
    }

    @Test
    fun wellFormedNotificationsInsideBlockStayRows() {
        // tmux 3.6 sends notifications only after %end, so these are pane content, e.g. a captured history.
        val rows = listOf("row", "%window-add @5", "%layout-change @0 x", "%window-close @1", "%message hello", "%output %1 data")
        val r = parse("\u001bP1000p%begin 1 5 1\n" + rows.joinToString("\n") + "\n%end 1 5 1\n")
        assertEquals(listOf<Any>(r.results.single()), r.events)
        assertEquals(rows, r.results.single().textLines)
    }

    @Test
    fun capturedRowsThatLookLikeProtocolStayInTheirBlock() {
        val rows = listOf("%exit", "%end 2 5 1", "%end 1 5 0", "%error 1 5 0", "%output garbage", "%message", "%layout-change", "%begin 1 6 1")
        val r = parse("\u001bP1000p%begin 1 5 1\n" + rows.joinToString("\n") + "\n%end 1 5 1\n%window-add @2\n")

        assertEquals(rows, r.results.single().textLines)
        assertTrue(r.results.single().success)
        // The parser is still in control mode: %exit inside the block did not end it.
        assertEquals(listOf<Any>(r.results.single(), TmuxNotification.WindowAdd(TmuxWindowId(2))), r.events)
        assertEquals(0, r.left)
    }

    @Test
    fun notificationsInsideBlocksCanBeTurnedOnForTmux38DevelopmentBuilds() {
        val recorder = Recorder()
        TmuxControlParser(recorder, notificationsInsideBlocks = true)
            .feed("\u001bP1000p%begin 1 5 1\nrow\n%window-add @5\n%exit\n%end 1 5 1\n".encodeToByteArray())
        assertEquals(TmuxNotification.WindowAdd(TmuxWindowId(5)), recorder.events[0])
        assertEquals(listOf("row", "%exit"), recorder.results.single().textLines)
    }

    @Test
    fun noiseBeforeControlModeIsIgnored() {
        val r = parse("Last login: today\r\n%output %1 fake\r\n\u001bP\u001bP1000p%window-add @1\r\n")
        assertEquals(1, r.entered)
        assertEquals(listOf<Any>(TmuxNotification.WindowAdd(TmuxWindowId(1))), r.events)
    }

    @Test
    fun overlongLinesAreDropped() {
        val recorder = Recorder()
        val parser = TmuxControlParser(recorder, maxLineBytes = 16)
        parser.feed("\u001bP1000p%output %1 0123456789abcdef\n%window-add @1\n".encodeToByteArray())
        assertTrue(recorder.events[0] is TmuxNotification.Unknown)
        assertEquals(TmuxNotification.WindowAdd(TmuxWindowId(1)), recorder.events[1])
    }

    @Test
    fun octalDecodingKeepsIncompleteEscapes() {
        val bytes = "a\\033b\\13\\".encodeToByteArray()
        assertEquals("a\u001bb\\13\\", TmuxControlParser.decodeOctal(bytes, 0).decodeToString())
    }

    @Test
    fun unknownNotificationsAreKept() {
        val r = parse("\u001bP1000p%brand-new thing\n%layout-change\n")
        assertEquals(TmuxNotification.Unknown("%brand-new thing"), r.events[0])
        assertEquals(TmuxNotification.Unknown("%layout-change"), r.events[1])
    }

    private fun ByteArray.containsSequence(needle: ByteArray): Boolean {
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}
