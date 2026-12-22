package com.cemail.app

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cemail.app.data.db.CemailDatabase
import com.cemail.app.data.db.KeptMessage
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.db.PendingChange
import com.cemail.app.data.db.SendState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The real queries of the Outbox and of the changes waiting for the server (the unit tests use a database in memory of their own). */
@RunWith(AndroidJUnit4::class)
class UnsentDaoTest {
    private val database = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, CemailDatabase::class.java).build()
    private val dao = database.messages()

    @After fun close() = database.close()

    private suspend fun row(remote: String?, folder: String = "INBOX", sendAt: Long? = null, read: Boolean = false, snoozed: Long? = null) = dao.insert(
        MessageEntity(
            accountId = "a", remoteId = remote, folder = folder, senderName = "Ana", senderEmail = "ana@x.com", subject = "s", body = "b", timeMillis = 1,
            read = read, starred = false, pinned = false, snoozedUntil = snoozed, hasAttachment = false, sendAt = sendAt,
        ),
    )

    @Test
    fun aMessageIsEitherTakenBackOrSent() = runBlocking {
        val id = row(null, "OUTBOX", sendAt = 5)
        dao.saveSendState(SendState(id, "<1@x>"))
        assertFalse(dao.takeBack(id, "b"))
        assertEquals(1, dao.startSending(id, 100))
        assertEquals(1, dao.startSending(id, 200))
        assertEquals(SendState(id, "<1@x>", firstTryAt = 100, startedAt = 200), dao.sendState(id))
        assertFalse(dao.takeBack(id, "a"))
        dao.didNotLeave(id)
        assertTrue(dao.takeBack(id, "a"))
        assertNull(dao.sendState(id))
        assertEquals(0, dao.startSending(id, 300))
    }

    @Test
    fun whatWasLeftHalfWayIsFound() = runBlocking {
        val sent = row(null, "SENT")
        val timeless = row(null, "OUTBOX")
        row("r", "SENT")
        row(null, "OUTBOX", sendAt = 5)
        row(null, "DRAFTS")
        assertEquals(listOf(sent, timeless), dao.leftHalfWay().sorted())
        dao.backToDrafts(timeless)
        assertEquals("DRAFTS", dao.light(timeless)?.folder)
        dao.saveSendState(SendState(999, "<gone@x>"))
        dao.forgetSendStatesWithoutMessage()
        assertNull(dao.sendState(999))
    }

    @Test
    fun aNewIdIsFollowedByAllThatIsNoted() = runBlocking {
        val id = row("inbox|1")
        row("trash|7") // the sync brought it in first
        dao.keep(listOf(KeptMessage("a", "inbox|1"), KeptMessage("a", "trash|7")))
        dao.applyChange(id, PendingChange("a", "inbox|1", read = true, folder = "TRASH", changedAt = 5)) { it.copy(folder = "TRASH", read = true) }
        assertEquals("TRASH" to true, dao.light(id)!!.let { it.folder to it.read })
        dao.enqueue(PendingChange("a", "inbox|1", folder = "INBOX", changedAt = 5))
        dao.relink("a", "inbox|1", "trash|7")
        assertEquals(id, dao.localIdOf("a", "trash|7"))
        assertNull(dao.localIdOf("a", "inbox|1"))
        assertEquals(listOf("trash|7"), dao.keptIds("a"))
        val waiting = dao.pendingOfAccount("a").single()
        assertEquals(PendingChange("a", "trash|7", read = true, folder = "INBOX", changedAt = 6), waiting)
        dao.forgetPending("a", "trash|7", 5)
        assertEquals("there is a later one", 1, dao.pendingOfAccount("a").size)
        dao.forgetPending("a", "trash|7", 6)
        assertEquals(0, dao.pendingOfAccount("a").size)
    }

    @Test
    fun onlyTheUnreadOnesOfTheInboxKeepTheirNotification() = runBlocking {
        val new = row("1")
        val seen = row("2", read = true)
        val trashed = row("3", "TRASH", snoozed = 5)
        assertEquals(listOf(new), dao.stillNew(listOf(new, seen, trashed, 999)))
        dao.forgetSnoozedInTrash()
        assertTrue(dao.dueSnoozed(100).isEmpty())
        dao.deleteRemotes("a", listOf("1", "2"))
        assertEquals(listOf("3"), dao.remoteIds("a"))
    }
}
