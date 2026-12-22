package com.cemail.app

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cemail.app.data.db.CemailDatabase
import com.cemail.app.data.db.MIGRATION_3_4
import com.cemail.app.data.db.MIGRATION_4_5
import com.cemail.app.data.db.MIGRATION_5_6
import com.cemail.app.data.db.MIGRATION_6_7
import com.cemail.app.data.db.MIGRATION_7_8
import com.cemail.app.data.db.MIGRATION_8_9
import com.cemail.app.data.db.MIGRATION_9_10
import com.cemail.app.data.db.MIGRATION_10_11
import com.cemail.app.data.db.MIGRATION_11_12
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The database of a phone that already has messages must come through every update intact. */
@RunWith(AndroidJUnit4::class)
class MigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), CemailDatabase::class.java)

    private val migrations = arrayOf(
        MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10,
        MIGRATION_10_11, MIGRATION_11_12,
    )

    private fun insert(db: androidx.sqlite.db.SupportSQLiteDatabase, subject: String, body: String) {
        db.execSQL(
            "INSERT INTO messages (accountId, remoteId, folder, senderName, senderEmail, subject, body, timeMillis, " +
                "read, starred, pinned, hasAttachment) VALUES ('a1', '$subject', 'INBOX', 'Ana', 'ana@x.com', '$subject', '$body', 1, 0, 0, 0, 0)",
        )
    }

    private fun count(db: androidx.sqlite.db.SupportSQLiteDatabase, query: String): Int =
        db.query("SELECT COUNT(*) FROM messages WHERE rowid IN (SELECT rowid FROM messages_fts WHERE messages_fts MATCH '$query')")
            .use { it.moveToFirst(); it.getInt(0) }

    @Test
    fun version7WithMessagesBecomesVersion10WithSearch() {
        helper.createDatabase("migration-test", 7).apply {
            insert(this, "Factura de mayo", "Adjunto la factura de la canción")
            insert(this, "Otra cosa", "nada que ver")
            close()
        }
        val db = helper.runMigrationsAndValidate("migration-test", 10, true, *migrations)
        // The old messages are searchable straight away (the index was rebuilt), ignoring case and accents.
        assertEquals(1, count(db, "factur*"))
        assertEquals(1, count(db, "cancion*"))
        assertEquals(0, count(db, "inexistente*"))
        // New and changed messages keep the index in step (Room's triggers).
        insert(db, "Reunion", "lunes por la manana")
        assertEquals(1, count(db, "manana*"))
        db.execSQL("UPDATE messages SET body = 'solo martes' WHERE subject = 'Reunion'")
        assertEquals(0, count(db, "manana*"))
        assertEquals(1, count(db, "martes*"))
        db.execSQL("DELETE FROM messages WHERE subject = 'Reunion'")
        assertEquals(0, count(db, "martes*"))
        // The new columns exist with their defaults.
        db.query("SELECT cc, bcc, replyRefs, sendAt FROM messages WHERE subject = 'Otra cosa'").use {
            it.moveToFirst()
            assertEquals("", it.getString(0))
            assertEquals("", it.getString(1))
            assertEquals("", it.getString(2))
            assertEquals(true, it.isNull(3))
        }
        db.close()
    }

    /** Nothing the user has is touched but the drafts of the server that had the user's name as the recipient. */
    @Test
    fun version11KeepsEveryMessageInVersion12() {
        helper.createDatabase("migration-test-12", 11).apply {
            execSQL("INSERT INTO accounts (id, email, displayName, addedAtMillis, provider) VALUES ('g', 'me@x.com', 'Me Myself', 1, 'GMAIL')")
            execSQL("INSERT INTO accounts (id, email, displayName, addedAtMillis, provider) VALUES ('ms:1', 'me@y.com', 'Me Myself', 1, 'MICROSOFT')")
            fun row(account: String, remote: String?, folder: String, to: String, sendAt: Long? = null) = execSQL(
                "INSERT INTO messages (accountId, remoteId, folder, senderName, senderEmail, subject, body, bodyHtml, timeMillis, read, starred, pinned, " +
                    "hasAttachment, sendAt) VALUES (?, ?, ?, ?, 'me@x.com', 's', 'text', '<p>text</p>', 1, 1, 0, 0, 0, ?)",
                arrayOf<Any?>(account, remote, folder, to, sendAt),
            )
            row("g", "r1", "INBOX", "Me Myself")
            row("g", "r2", "DRAFTS", "ana@x.com, b@x.com") // written on this phone
            row("g", "r3", "DRAFTS", "Me Myself") // came from the server
            row("g", null, "DRAFTS", "Me Myself") // only on this phone
            row("ms:1", "m1", "DRAFTS", "Me Myself")
            row("ms:1", null, "OUTBOX", "ana@x.com", sendAt = 9)
            close()
        }
        val db = helper.runMigrationsAndValidate("migration-test-12", 12, true, *migrations)
        val left = db.query("SELECT accountId, remoteId, folder, bodyHtml, body FROM messages ORDER BY localId").use { c ->
            generateSequence { if (c.moveToNext()) c else null }
                .map { listOf(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }.toList()
        }
        assertEquals(
            listOf(
                listOf("g", "r1", "INBOX", "<p>text</p>", "text"),
                listOf("g", "r2", "DRAFTS", "<p>text</p>", "text"),
                listOf("g", "r3", "DRAFTS", null, "text"), // downloaded again
                listOf("g", null, "DRAFTS", "<p>text</p>", "text"),
                listOf("ms:1", null, "OUTBOX", "<p>text</p>", "text"),
            ),
            left,
        )
        db.query("SELECT (SELECT COUNT(*) FROM pending_changes) + (SELECT COUNT(*) FROM send_states)").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        db.close()
    }
}
