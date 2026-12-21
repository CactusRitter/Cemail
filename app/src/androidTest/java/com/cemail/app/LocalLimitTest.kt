package com.cemail.app

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cemail.app.data.db.CemailDatabase
import com.cemail.app.data.db.KeptMessage
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.mail.LocalLimit
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The copy on the phone is cut to the newest messages of each folder, and nothing the user marked or wrote is lost. */
@RunWith(AndroidJUnit4::class)
class LocalLimitTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = Room.inMemoryDatabaseBuilder(context, CemailDatabase::class.java).build()
    private val dao = database.messages()

    private fun mail(id: String?, time: Long, folder: String = "INBOX", account: String = "a", starred: Boolean = false, pinned: Boolean = false, snoozed: Long? = null) =
        MessageEntity(
            accountId = account, remoteId = id, folder = folder, senderName = "Ana", senderEmail = "ana@x.com", subject = "s$time",
            body = "b", timeMillis = time, read = true, starred = starred, pinned = pinned, snoozedUntil = snoozed, hasAttachment = false,
        )

    @Test
    fun onlyTheOldestUnmarkedOnesGo() = runBlocking {
        val root = File(context.cacheDir, "limit-test").apply { deleteRecursively() }
        try {
            for (t in 1L..12L) dao.insert(mail("m$t", t))
            dao.insert(mail("star", 0, starred = true))
            dao.insert(mail("pin", 0, pinned = true))
            dao.insert(mail("snooze", 0, snoozed = 99))
            for (t in 1L..3L) dao.insert(mail("sent$t", t, folder = "SENT"))
            for (t in 1L..12L) dao.insert(mail("draft$t", t, folder = "DRAFTS"))
            for (t in 1L..12L) dao.insert(mail(null, t, folder = "ARCHIVE"))
            dao.insert(mail("m1", 1, account = "b"))
            dao.keep(listOf(KeptMessage("a", "m1"), KeptMessage("a", "m12"), KeptMessage("b", "m1")))
            val day = 24L * 60 * 60 * 1000
            val now = System.currentTimeMillis()
            fun pictures(name: String, age: Long) = File(root, "a/$name").apply { mkdirs(); File(this, "0").writeText("x"); setLastModified(now - age) }
            val gone = pictures("m1", 2 * day)
            val stays = pictures("m12", 2 * day)
            val fresh = pictures("not-saved-yet", 0)

            LocalLimit.apply(dao, root, perFolder = 10, now = now)

            val a = dao.remoteIds("a").toSet()
            assertEquals((3L..12L).map { "m$it" }.toSet() + setOf("star", "pin", "snooze"), a.filterNot { it.startsWith("sent") || it.startsWith("draft") }.toSet())
            assertEquals(3, a.count { it.startsWith("sent") })
            assertEquals(12, a.count { it.startsWith("draft") })
            assertEquals(listOf("m1"), dao.remoteIds("b"))
            assertEquals(listOf("m12"), dao.keptIds("a"))
            assertEquals(listOf("m1"), dao.keptIds("b"))
            assertFalse(gone.exists())
            assertTrue(stays.exists())
            assertTrue(fresh.exists())
            // A second pass finds nothing else to do.
            LocalLimit.apply(dao, root, perFolder = 10, now = now)
            assertEquals(a, dao.remoteIds("a").toSet())
        } finally {
            root.deleteRecursively()
            database.close()
        }
    }
}
