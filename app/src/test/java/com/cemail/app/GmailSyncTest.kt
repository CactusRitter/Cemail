package com.cemail.app

import com.cemail.app.data.db.LabelDao
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.gmail.GmailApi
import com.cemail.app.data.gmail.GmailLabel
import com.cemail.app.data.gmail.GmailMessage
import com.cemail.app.data.gmail.MailboxChanges
import com.cemail.app.data.gmail.ReplyInfo
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.RoomMailRepository
import com.cemail.app.data.mail.SyncMarks
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Gmail account end to end, with a server and a database in memory. */
class GmailSyncTest {
    private val db = FakeMessageDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val labels = Proxy.newProxyInstance(LabelDao::class.java.classLoader, arrayOf(LabelDao::class.java)) { _, method, _ ->
        if (method.name == "observe") emptyFlow<Any>() else Unit
    } as LabelDao

    /** Gmail: the labels of each message; [listed] are the ones in the synced window. */
    private inner class Server(val mailbox: MutableMap<String, Set<String>>, val listed: List<String>) : GmailApi {
        var online = true
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun listMessageIds(query: String, max: Int) = if (query == "in:spam") emptyList() else listed
        override suspend fun getMessage(id: String): GmailMessage = error("nothing new")
        override suspend fun getLabels(id: String): List<String> {
            asked += id
            return mailbox[id]?.toList() ?: throw com.cemail.app.data.gmail.GmailHttpException(404, "gone")
        }
        override suspend fun listUserLabels() = emptyList<GmailLabel>()
        override suspend fun getAttachment(messageId: String, attachmentId: String) = ByteArray(0)
        override suspend fun modify(id: String, add: List<String>, remove: List<String>) {
            if (!online) throw java.net.UnknownHostException("no address")
            mailbox[id] = mailbox.getValue(id) - remove.toSet() + add
        }
        override suspend fun getReplyInfo(id: String): ReplyInfo = error("not asked")
        override suspend fun getHeaders(id: String, names: List<String>) = emptyMap<String, String>()
        override suspend fun getRaw(id: String) = ByteArray(0)
        override suspend fun send(raw: ByteArray, threadId: String?) = Unit
        override suspend fun batchDelete(ids: List<String>) = Unit
        override suspend fun currentHistoryId() = "2"
        override suspend fun changesSince(historyId: String) = MailboxChanges(emptySet(), emptySet(), emptySet(), "2")
    }

    private fun repository(server: Server, marks: SyncMarks = SyncMarks.InMemory()) =
        RoomMailRepository("a", db.dao, labels, server, scope, File("unused"), File("unused"), marks = marks)

    private suspend fun row(remote: String, pinned: Boolean = false, snoozed: Long? = null) = db.dao.insert(
        MessageEntity(
            accountId = "a", remoteId = remote, folder = "INBOX", senderName = "Ana", senderEmail = "ana@example.com", subject = "s", body = "b",
            timeMillis = 1, read = false, starred = false, pinned = pinned, snoozedUntil = snoozed, hasAttachment = false,
            labelIds = "INBOX UNREAD", bodyHtml = "",
        ),
    )

    /** Looked at between two transactions, never in the middle of one. */
    private suspend fun until(what: () -> Boolean) = withTimeout(10_000) { while (!synchronized(db.rows) { what() }) delay(10) }

    @After fun close() = scope.cancel()

    /** A button of a notification, or the notification itself, with the app just started: its messages are not read yet. */
    @Test
    fun aChangeMadeBeforeTheMessagesAreReadIsNotLost() = runBlocking {
        val id = row("m")
        val server = Server(mutableMapOf("m" to setOf("INBOX", "UNREAD")), listOf("m"))
        val repo = repository(server)
        repo.update(setOf(id)) { it.copy(read = true) }
        repo.update(setOf(id)) { it.copy(folder = Folder.TRASH) }
        assertEquals(emptyList<Long>(), repo.snapshot(setOf(id)).map { it.id })
        db.emit()
        assertEquals(1, repo.loaded().size)
        until { db.rows.getValue(id).folder == "TRASH" && db.pending.isEmpty() }
        assertEquals(setOf("TRASH"), server.mailbox["m"]!! - "UNREAD")
    }

    /** The list on screen still shows the message as it was: the Undo must not think that nothing changed. */
    @Test
    fun anUndoWorksHoweverSoonItComes() = runBlocking {
        val id = row("m")
        db.emit()
        val server = Server(mutableMapOf("m" to setOf("INBOX", "UNREAD")), listOf("m"))
        val repo = repository(server)
        val before = repo.loaded()
        repo.update(setOf(id)) { it.copy(folder = Folder.TRASH) }
        until { db.rows.getValue(id).folder == "TRASH" }
        repo.restore(before)
        until { db.rows.getValue(id).folder == "INBOX" && db.pending.isEmpty() }
        assertEquals(setOf("INBOX", "UNREAD"), server.mailbox["m"])
    }

    @Test
    fun theFullSyncIsCompleteWhoeverAsksForIt() = runBlocking {
        val moved = row("moved")
        val old = row("old")
        val pinned = row("pinned", pinned = true)
        val snoozed = row("snoozed", snoozed = 99)
        val deleted = row("deleted", pinned = true)
        db.emit()
        val inbox = setOf("INBOX", "UNREAD")
        val server = Server(mutableMapOf("moved" to setOf("TRASH"), "old" to inbox, "pinned" to inbox, "snoozed" to setOf("INBOX")), listOf("moved"))
        val marks = SyncMarks.InMemory().apply { save("1", fullToo = false) } // the last complete one was long ago
        assertTrue(repository(server, marks).refresh(quick = true))
        assertEquals("a change that had been missed", "TRASH", db.rows.getValue(moved).folder)
        assertEquals("only the window is kept", null, db.rows[old])
        assertTrue(db.rows.getValue(pinned).pinned)
        assertEquals(99L, db.rows.getValue(snoozed).snoozedUntil)
        assertTrue("the marked ones are looked at too", db.rows.getValue(snoozed).read)
        assertEquals("deleted on the server", null, db.rows[deleted])
        assertTrue(marks.lastFullMillis() > 0)
        server.asked.clear()
        repository(server, marks).refresh(quick = true)
        assertTrue("not again until it is due", server.asked.isEmpty())
    }

    @Test
    fun whatWasDoneOfflineIsSentBeforeAskingTheServer() = runBlocking {
        val id = row("m")
        db.emit()
        val server = Server(mutableMapOf("m" to setOf("INBOX", "UNREAD")), listOf("m"))
        server.online = false
        val repo = repository(server)
        repo.loaded()
        repo.update(setOf(id)) { it.copy(folder = Folder.ARCHIVE) }
        until { db.rows.getValue(id).folder == "ARCHIVE" }
        assertTrue(repo.refresh(quick = true)) // still offline for changes: the phone keeps what the user did
        assertEquals("ARCHIVE", db.rows.getValue(id).folder)
        assertEquals(1, db.pending.size)
        server.online = true
        // Another run of the app: nothing of the first one is left but the database.
        assertTrue(repository(server).refresh(quick = true))
        assertEquals(setOf("UNREAD"), server.mailbox["m"])
        assertEquals("ARCHIVE", db.rows.getValue(id).folder)
        assertTrue(db.pending.isEmpty())
    }
}
