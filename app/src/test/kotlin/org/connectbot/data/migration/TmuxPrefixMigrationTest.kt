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

package org.connectbot.data.migration

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.entity.TmuxBackgroundWindows
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class TmuxPrefixMigrationTest {
    @Test
    fun existingHostsKeepSettingsAndReadThePrefixFromTmux() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "tmux-prefix-migration"
        context.deleteDatabase(name)
        val schema = JSONObject(File("schemas/org.connectbot.data.ConnectBotDatabase/24.json").readText()).getJSONObject("database")
        val id = UUID.randomUUID()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: JSONArray()
                for (j in 0 until indices.length()) {
                    db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            db.execSQL(
                "INSERT INTO hosts (id, nickname, protocol, hostname, username, port, last_connect, use_keys, " +
                    "pubkey_id, want_session, compression, stay_connected, quick_disconnect, scrollback_lines, " +
                    "use_ctrl_alt_as_meta_key, tmux_control_mode, tmux_session_name, tmux_background_windows) " +
                    "VALUES (?, 'Existing', 'ssh', 'example.com', 'test', 2222, 0, 1, ?, 1, 0, 0, 0, 140, 0, 1, 'work', 'SHOWN_ONLY')",
                arrayOf(id.toString(), UUID.randomUUID().toString()),
            )
            db.version = 24
        }
        val database = Room.databaseBuilder(context, ConnectBotDatabase::class.java, name).build()
        try {
            val host = database.hostDao().getAll().single()
            assertEquals(25, database.openHelper.writableDatabase.version)
            assertEquals(id, host.id)
            assertEquals(true, host.tmuxControlMode)
            assertEquals("work", host.tmuxSessionName)
            assertEquals(TmuxBackgroundWindows.SHOWN_ONLY, host.tmuxBackgroundWindows)
            // No prefix of the host's own: the one set in tmux is used.
            assertEquals("", host.tmuxPrefix)

            database.hostDao().update(host.copy(tmuxPrefix = "C-b"))
            assertEquals("C-b", database.hostDao().getAll().single().tmuxPrefix)
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}
