package com.cemail.app

import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.db.PendingChange
import com.cemail.app.data.gmail.GmailHttpException
import com.cemail.app.data.mail.ChangeQueue
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.PushFailure
import com.cemail.app.data.mail.changeOf
import com.cemail.app.data.mail.edited
import com.cemail.app.data.mail.mergedWith
import com.cemail.app.data.mail.pushFailure
import com.cemail.app.data.mail.toMail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the user does to a message reaches the server, also if there was no connection then, and an Undo ends undone. */
class PendingChangesTest {
    private val db = FakeMessageDao()
    private val dao = db.dao
    private val inbox = Mail(1, "Ana", "ana@example.com", "s", "b", 1, accountId = "a")

    private fun row(remote: String) = MessageEntity(
        accountId = "a", remoteId = remote, folder = "INBOX", senderName = "Ana", senderEmail = "ana@example.com", subject = "s", body = "b",
        timeMillis = 1, read = false, starred = false, pinned = false, snoozedUntil = null, hasAttachment = false,
    )

    /** What the repositories do with each change: on the phone and noted, in one go. */
    private suspend fun edit(id: Long, transform: (Mail) -> Mail) {
        val before = db.rows.getValue(id).toMail()
        val after = transform(before)
        dao.applyChange(id, changeOf("a", db.rows.getValue(id).remoteId, before, after, System.currentTimeMillis())) { it.edited(before, after) }
    }

    /** The screen takes a moment to see a change: the next one is made on what it still shows. */
    @Test
    fun twoQuickChangesDoNotUndoEachOther() {
        val row = row("r").copy(labelIds = "INBOX Label_1 Label_2")
        val shown = row.toMail()
        val read = row.edited(shown, shown.copy(read = true, labelIds = shown.labelIds - "Label_1"))
        val both = read.edited(shown, shown.copy(folder = Folder.TRASH, labelIds = shown.labelIds + "Label_3"))
        assertEquals(Triple("TRASH", true, "INBOX Label_2 Label_3"), Triple(both.folder, both.read, both.labelIds))
        assertEquals(row.copy(pinned = true, snoozedUntil = 9), row.edited(shown, shown.copy(pinned = true, snoozedUntil = 9)))
    }

    @Test
    fun onlyWhatTheServerKnowsAboutIsNoted() {
        assertNull(changeOf("a", "r", inbox, inbox.copy(pinned = true), 1))
        assertNull(changeOf("a", null, inbox, inbox.copy(read = true), 1))
        val change = changeOf("a", "r", inbox, inbox.copy(folder = Folder.ARCHIVE, read = true), 1)!!
        assertEquals("INBOX TRASH UNREAD", change.removeLabels)
        assertEquals(Triple(true, null, "ARCHIVE"), Triple(change.read, change.starred, change.folder))
    }

    @Test
    fun theLaterChangeWins() {
        val archivedMail = inbox.copy(folder = Folder.ARCHIVE, read = true)
        val archived = changeOf("a", "r", inbox, archivedMail, 5)!!
        val undone = changeOf("a", "r", archivedMail, inbox, 5)!!
        val both = archived.mergedWith(undone)
        assertEquals(setOf("INBOX", "UNREAD"), both.addLabels.split(" ").toSet())
        assertEquals("TRASH", both.removeLabels)
        assertEquals(false, both.read)
        assertEquals("INBOX", both.folder)
        assertTrue("the same millisecond is still another change", both.changedAt > archived.changedAt)
        val starred = both.mergedWith(PendingChange("a", "r", addLabels = "STARRED", starred = true, changedAt = 9))
        assertEquals("INBOX", starred.folder)
        assertEquals(true, starred.starred)
    }

    @Test
    fun whatIsWorthTryingAgain() {
        val week = 7L * 24 * 60 * 60 * 1000
        assertEquals(PushFailure.OFFLINE, pushFailure(java.net.UnknownHostException("x"), 0, 1))
        assertEquals(PushFailure.OFFLINE, pushFailure(GmailHttpException(401, "x"), 0, 1))
        assertEquals(PushFailure.OFFLINE, pushFailure(javax.mail.MessagingException("x", java.net.ConnectException("y")), 0, 1))
        assertEquals("this one only", PushFailure.LATER, pushFailure(javax.mail.MessagingException("NO such folder"), 0, 1))
        assertEquals(PushFailure.LATER, pushFailure(GmailHttpException(503, "x"), 0, 1))
        assertEquals(PushFailure.DROP, pushFailure(GmailHttpException(404, "x"), 0, 1))
        assertEquals(PushFailure.DROP, pushFailure(GmailHttpException(503, "x"), 0, week + 1))
    }

    @Test
    fun withoutConnectionItWaitsForTheNextSync() = runTest {
        val a = dao.insert(row("r1"))
        val b = dao.insert(row("r2"))
        var online = false
        val asked = mutableListOf<String>()
        val queue = ChangeQueue(dao, "a") { change ->
            asked += change.remoteId
            if (!online) throw java.net.UnknownHostException("x")
            change.remoteId
        }
        edit(a) { it.copy(folder = Folder.ARCHIVE) }
        edit(b) { it.copy(folder = Folder.TRASH) }
        assertFalse(queue.send(a))
        assertEquals(2, db.pending.size)
        queue.flush()
        assertEquals("one is enough to know", 2, asked.size)
        online = true
        queue.flush()
        assertTrue(db.pending.isEmpty())
        assertEquals(setOf("r1", "r2"), asked.drop(2).toSet())
    }

    @Test
    fun oneTheServerRefusesDoesNotHoldBackTheOthers() = runTest {
        val ids = listOf("gone", "stuck", "good").map { dao.insert(row(it)) }
        ids.forEach { id -> edit(id) { it.copy(read = true) } }
        ChangeQueue(dao, "a") { change ->
            when (change.remoteId) {
                "gone" -> throw GmailHttpException(404, "x")
                "stuck" -> throw GmailHttpException(500, "x")
                else -> change.remoteId
            }
        }.flush()
        assertEquals(listOf("stuck"), db.pending.values.map { it.remoteId })
    }

    /** Outlook and IMAP: the message has another id in its new folder, and an Undo has to move that one. */
    @Test
    fun anUndoFollowsTheMessageToItsNewId() = runTest {
        val id = dao.insert(row("inbox|1"))
        val gate = CompletableDeferred<Unit>()
        val moves = mutableListOf<Pair<String, String?>>()
        val queue = ChangeQueue(dao, "a") { change ->
            moves += change.remoteId to change.folder
            if (moves.size == 1) gate.await()
            if (change.folder == "TRASH") "trash|7" else "inbox|2"
        }
        edit(id) { it.copy(folder = Folder.TRASH) }
        val first = async { queue.send(id) }
        testScheduler.runCurrent()
        // Undone while the first move is still on its way.
        edit(id) { it.copy(folder = Folder.INBOX) }
        val second = async { queue.send(id) }
        gate.complete(Unit)
        assertTrue(first.await() && second.await())
        assertEquals(listOf("inbox|1" to "TRASH", "trash|7" to "INBOX"), moves)
        assertEquals("inbox|2", db.rows.getValue(id).remoteId)
        assertEquals("INBOX", db.rows.getValue(id).folder)
        assertTrue(db.pending.isEmpty())
    }

    @Test
    fun aCopyTheSyncBroughtInWithTheNewIdIsDropped() = runTest {
        val id = dao.insert(row("inbox|1").copy(pinned = true))
        dao.insert(row("archive|3"))
        dao.relink("a", "inbox|1", "archive|3")
        assertEquals(id, db.rows.values.single().localId)
        assertTrue(db.rows.values.single().pinned)
    }
}
