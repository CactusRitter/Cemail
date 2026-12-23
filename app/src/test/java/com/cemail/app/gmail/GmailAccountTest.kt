package com.cemail.app.gmail

import com.cemail.app.data.gmail.GmailParser
import com.cemail.app.data.gmail.OutAttachment
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.MailPlace
import com.cemail.app.data.mail.Outbox
import com.cemail.app.data.mail.RoomMailRepository
import com.cemail.app.data.mail.SendProblem
import com.cemail.app.gmail.GmailServer.Companion.file
import com.cemail.app.gmail.GmailServer.Companion.headers
import com.cemail.app.gmail.GmailServer.Companion.multi
import com.cemail.app.gmail.GmailServer.Companion.part
import com.cemail.app.until
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A Gmail account end to end: what it asks over HTTP and what ends up in the real database. */
@RunWith(RobolectricTestRunner::class)
class GmailAccountTest {
    private val server = GmailServer()
    @After fun close() = server.close()

    private suspend fun RoomMailRepository.shows(vararg subjects: String) =
        until("the list shows ${subjects.toList()}") { mails.first().map { it.subject }.containsAll(subjects.toList()) }
    private fun ids(vararg subjects: String) = subjects.map { server.row(it).localId }.toSet()

    @Test
    fun theFirstSyncBringsEachMessageToItsFolder() = runBlocking {
        server.labels["Label_1"] = "Casa"
        server.mail("new")
        server.mail("read and starred", "INBOX", "STARRED")
        server.mail("archived", "Label_1")
        server.mail("sent", "SENT")
        server.mail("thrown away", "TRASH")
        server.mail("spam", "SPAM", "UNREAD")
        server.mail("a chat", "CHAT")
        val account = server.account()
        assertTrue(account.refresh())
        assertEquals(listOf("new", "read and starred"), server.on(Folder.INBOX))
        assertEquals(listOf("archived"), server.on(Folder.ARCHIVE))
        assertEquals(listOf("sent"), server.on(Folder.SENT))
        assertEquals(listOf("thrown away"), server.on(Folder.TRASH))
        assertEquals(listOf("spam"), server.on(Folder.SPAM))
        assertEquals(6, server.rows().size)
        assertTrue(server.row("read and starred").run { read && starred })
        assertFalse(server.row("new").read)
        assertEquals(listOf("Casa"), account.labels.first().map { it.name })
        assertTrue(server.announced.isEmpty())
        assertEquals(listOf(false), server.rejected)
    }

    @Test
    fun aBigMailboxIsReadUpToItsWindow() = runBlocking {
        (1..260).forEach { server.mail("m%03d".format(it), ago = 1000L - it) }
        val account = server.account()
        account.refresh()
        assertEquals((141..260).map { "m%03d".format(it) }, server.on(Folder.INBOX))
        assertEquals(50, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
        assertEquals(50, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
        assertEquals(40, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
        assertEquals(0, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
        assertEquals(260, server.rows().size)
        server.forgetHistory()
        account.refresh()
        assertEquals("what was brought by hand stays", 260, server.rows().size)
    }

    @Test
    fun onlyWhatChangedIsAsked() = runBlocking {
        val a = server.mail("a")
        val b = server.mail("b")
        val c = server.mail("c")
        val account = server.account()
        account.refresh()
        server.asked.clear()
        account.refresh(quick = true)
        assertEquals("nothing changed: one request", listOf("GET history"), server.asked)
        server.label(a, remove = setOf("UNREAD"))
        server.label(b, remove = setOf("INBOX"))
        server.erase(c)
        server.mail("d")
        (1..9).forEach { server.mail("e$it", "INBOX") } // the history comes in several pages
        account.refresh(quick = true)
        assertTrue(server.row("a").read)
        assertEquals("ARCHIVE", server.row("b").folder)
        assertEquals(listOf("a", "d") + (1..9).map { "e$it" }, server.on(Folder.INBOX))
        assertEquals(listOf(listOf("d")), server.announced.map { all -> all.map { it.subject } })
        assertEquals(server.row("d").localId, server.announced.single().single().id)
    }

    @Test
    fun afterALongTimeOffEverythingIsLookedAtAgain() = runBlocking {
        val a = server.mail("a")
        val b = server.mail("b")
        val account = server.account()
        account.refresh()
        server.label(a, add = setOf("TRASH"), remove = setOf("INBOX"))
        server.erase(b)
        server.mail("c")
        server.forgetHistory()
        assertTrue(account.refresh(quick = true))
        assertEquals("TRASH", server.row("a").folder)
        assertEquals(listOf("c"), server.on(Folder.INBOX))
        assertEquals(listOf("c"), server.announced.flatten().map { it.subject })
    }

    /** Moved to the Inbox (or its snooze ended) on Gmail's page: the phone does not have it, because it is an old one. */
    @Test
    fun anOldMessageThatComesBackToTheInboxShows() = runBlocking {
        server.window = 3
        val old = server.mail("old", "Label_9", ago = 100_000)
        val starred = server.mail("old and starred", "INBOX", ago = 100_000)
        (1..3).forEach { server.mail("m$it") }
        val account = server.account()
        account.refresh()
        assertEquals(3, server.rows().size)
        server.label(old, add = setOf("INBOX"))
        server.label(starred, add = setOf("STARRED"))
        account.refresh(quick = true)
        assertEquals(listOf("m1", "m2", "m3", "old", "old and starred"), server.on(Folder.INBOX))
        assertTrue("it is not new mail", server.announced.isEmpty())
        server.forgetHistory()
        account.refresh()
        assertTrue("and it stays", "old" in server.on(Folder.INBOX))
    }

    @Test
    fun theUsersChangesReachGmail() = runBlocking {
        val a = server.mail("a")
        val b = server.mail("b")
        val c = server.mail("c", "SPAM")
        val account = server.account()
        account.refresh()
        account.shows("a", "b", "c")
        account.update(ids("a")) { it.copy(folder = Folder.ARCHIVE, read = true, labelIds = it.labelIds + "Label_1") }
        account.update(ids("b")) { it.copy(folder = Folder.TRASH, starred = true) }
        account.update(ids("c")) { it.copy(folder = Folder.INBOX) }
        until("noted and sent") { server.pending() == 0 && "INBOX" in server.messages.getValue(c).labels && "TRASH" in server.messages.getValue(b).labels && "INBOX" !in server.messages.getValue(a).labels }
        assertEquals(setOf("Label_1"), server.messages.getValue(a).labels)
        assertEquals(setOf("UNREAD", "TRASH", "STARRED"), server.messages.getValue(b).labels)
        assertEquals(setOf("INBOX"), server.messages.getValue(c).labels)
        account.refresh()
        assertEquals(listOf("ARCHIVE", "TRASH", "INBOX"), listOf("a", "b", "c").map { server.row(it).folder })
    }

    /** What Gmail cannot take now waits; what it never will is forgotten, without stopping the rest. */
    @Test
    fun aChangeGmailRefusesDoesNotStopTheOthers() = runBlocking {
        val gone = server.mail("gone")
        val busy = server.mail("busy")
        val fine = server.mail("fine")
        val account = server.account()
        account.refresh()
        account.shows("gone", "busy", "fine")
        server.messages.remove(gone)
        server.fail = { if (it == "POST messages/$busy/modify") 500 else null }
        account.update(ids("gone", "busy", "fine")) { it.copy(read = true) }
        until("the good one is sent") { "UNREAD" !in server.messages.getValue(fine).labels }
        until("one waits") { server.pending() == 1 }
        server.fail = { null }
        account.refresh(quick = true)
        assertFalse("UNREAD" in server.messages.getValue(busy).labels)
        assertEquals(0, server.pending())
    }

    @Test
    fun tooManyRequestsAreAskedAgain() = runBlocking {
        server.mail("a")
        var left = 2
        server.reason = "Quota exceeded"
        server.fail = { if (it.startsWith("GET messages/") && left-- > 0) 403 else null }
        assertTrue(server.account().refresh())
        assertEquals(listOf("a"), server.on(Folder.INBOX))
    }

    @Test
    fun aRejectedSignInIsToldAndNothingIsLost() = runBlocking {
        server.mail("a")
        val account = server.account()
        account.refresh()
        server.rejected.clear()
        server.token = null
        assertFalse(account.refresh())
        server.token = "token"
        server.fail = { 401 }
        assertFalse(account.refresh())
        assertEquals(listOf(true, true), server.rejected)
        server.rejected.clear()
        server.fail = { null }
        server.online = false
        assertFalse(account.refresh())
        assertTrue("no connection is something else", server.rejected.isEmpty())
        assertEquals(1, server.rows().size)
    }

    @Test
    fun aMutedConversationGoesToTheArchive() = runBlocking {
        val first = server.mail("first", thread = "t")
        server.mail("other")
        val account = server.account()
        account.refresh()
        account.shows("first")
        account.setMuted(server.row("first").localId, true)
        until("archived") { "INBOX" !in server.messages.getValue(first).labels }
        assertTrue(account.isMuted(server.row("first").localId))
        val second = server.mail("second", thread = "t")
        account.refresh(quick = true)
        assertEquals("ARCHIVE", server.row("second").folder)
        assertEquals(emptySet<String>(), server.messages.getValue(second).labels)
        assertTrue("without a notification", server.announced.isEmpty())
        account.setMuted(server.row("first").localId, false)
        until("no longer") { !account.isMuted(server.row("first").localId) }
        server.mail("third", thread = "t")
        account.refresh(quick = true)
        assertEquals("INBOX", server.row("third").folder)
    }

    @Test
    fun aLabelSwitchedOffIsOnlyFetchedByHand() = runBlocking {
        server.labels["Label_1"] = "Lists"
        server.hidden.value = setOf("Label_1")
        server.mail("a")
        val account = server.account()
        account.refresh()
        server.mail("filtered", "Label_1", "UNREAD")
        server.mail("in the inbox too", "Label_1", "INBOX")
        account.refresh(quick = true)
        assertEquals(listOf("a", "in the inbox too"), server.rows().map { it.subject }.sorted())
        assertTrue(account.refreshLabel("Label_1"))
        assertEquals("ARCHIVE", server.row("filtered").folder)
        account.refresh()
        assertTrue("and it stays", "filtered" in server.on(Folder.ARCHIVE))
    }

    @Test
    fun openingTheArchiveBringsWhatIsNewInIt() = runBlocking {
        server.window = 2
        (1..60).forEach { server.mail("old%02d".format(it), "Label_1", ago = 10_000L - it) }
        server.mail("a")
        server.mail("b")
        val account = server.account()
        account.refresh()
        assertTrue(account.refreshArchive())
        assertEquals((11..60).map { "old%02d".format(it) }, server.on(Folder.ARCHIVE))
        server.mail("today", "Label_1")
        assertTrue(account.refreshArchive())
        assertEquals(51, server.on(Folder.ARCHIVE).size)
        server.online = false
        assertFalse(account.refreshArchive())
    }

    @Test
    fun aSearchOnTheServerKeepsWhatItFinds() = runBlocking {
        server.window = 1
        server.mail("invoice", "Label_1", ago = 9_000)
        server.mail("invoice thrown away", "TRASH", ago = 9_000)
        server.mail("a")
        val account = server.account()
        account.refresh()
        assertEquals(2, account.searchServer(" invoice "))
        assertEquals(0, account.searchServer("invoice"))
        assertEquals(0, account.searchServer("  "))
        assertEquals("ARCHIVE", server.row("invoice").folder)
        server.online = false
        assertEquals(-1, account.searchServer("invoice"))
    }

    // --- drafts ---

    private fun draft(subject: String, to: String = "leo@example.com") =
        Mail(0, to, GmailServer.ADDRESS, subject, "text", System.currentTimeMillis(), Folder.DRAFTS, read = true)
    private fun drafts() = runBlocking { server.dao.observe(GmailServer.ACCOUNT).first() }.filter { it.folder == "DRAFTS" }

    /** The draft of the phone and the only one of Gmail are the same, and it says [subject]. */
    private suspend fun oneDraft(subject: String) = until("one draft, \"$subject\"") {
        val there = server.drafts.values.singleOrNull()
        drafts().singleOrNull()?.let { it.subject == subject && it.remoteId == there } == true && server.messages[there]?.subject == subject
    }

    @Test
    fun aDraftIsOneHereAndThere() = runBlocking {
        val account = server.account()
        server.mail("a")
        account.refresh()
        account.saveDraft(draft("one"), null)
        oneDraft("one")
        account.refresh()
        account.saveDraft(draft("two").copy(cc = "eva@example.com"), drafts().single().localId)
        oneDraft("two")
        account.refresh()
        assertEquals(listOf("two"), drafts().map { it.subject })
        assertEquals("leo@example.com", drafts().single().senderName)
        assertEquals("eva@example.com", drafts().single().cc)
        account.discardDraft(drafts().single().localId)
        until("gone from both") { server.drafts.isEmpty() && drafts().isEmpty() }
        account.refresh()
        assertTrue(drafts().isEmpty())
    }

    @Test
    fun aDraftSavedWithoutAConnectionIsNotLostNorTwo() = runBlocking {
        val account = server.account()
        server.mail("a")
        account.refresh()
        account.saveDraft(draft("one"), null)
        oneDraft("one")
        server.online = false
        val file = OutAttachment("a.txt", "text/plain", "abc".toByteArray())
        account.saveDraft(draft("two").copy(outgoing = listOf(file), hasAttachment = true), drafts().single().localId)
        until("tied to its copy") { drafts().single().run { subject == "two" && remoteId != null } }
        assertTrue("its file is on the phone", Outbox.holds(drafts().single().localId))
        server.online = true
        account.saveDraft(draft("three").copy(outgoing = listOf(file), hasAttachment = true), drafts().single().localId)
        oneDraft("three")
        account.refresh()
        assertEquals(listOf("three"), drafts().map { it.subject })
        assertEquals(listOf("a.txt"), account.attachments(drafts().single().localId).map { it.filename })
    }

    /** Saved offline, and never opened again: Gmail has to get it when the connection is back. */
    @Test
    fun aDraftSavedWithoutAConnectionReachesGmailLater() = runBlocking {
        val account = server.account()
        server.mail("a")
        account.refresh()
        server.online = false
        account.saveDraft(draft("offline"), null)
        until("the attempt failed") { "POST drafts" in server.asked }
        server.online = true
        account.refresh()
        assertEquals(listOf("offline"), drafts().map { it.subject })
        oneDraft("offline")
    }

    // --- sending ---

    private fun mail(subject: String) =
        Mail(0, "leo@example.com", GmailServer.ADDRESS, subject, "text", 0, Folder.SENT, bcc = "eva@example.com", threadId = "t1", inReplyTo = "<1@x>")

    @Test
    fun aMessageIsSentOnce() = runBlocking {
        val account = server.account()
        server.mail("a")
        account.refresh()
        val id = account.schedule(mail("Año"), 1)
        assertTrue(account.deliver(id))
        assertFalse(account.deliver(id))
        val sent = server.sent().single()
        assertEquals("Año", GmailParser.decodeWords(sent.subject))
        assertEquals("t1", sent.thread)
        assertEquals("eva@example.com", sent.header("Bcc"))
        assertEquals("<1@x>", sent.header("In-Reply-To"))
        assertEquals(listOf("Año"), server.on(Folder.SENT))
    }

    /** The answer never came: Gmail is asked before anything is sent again. */
    @Test
    fun whenTheAnswerIsLostGmailIsAskedFirst() = runBlocking {
        val account = server.account()
        server.mail("a")
        account.refresh()
        server.loseAnswer = { it == "POST messages/send" }
        val id = account.schedule(mail("x"), 1)
        assertFalse(account.deliver(id))
        server.loseAnswer = { false }
        assertEquals("OUTBOX", server.dao.light(id)!!.folder)
        val state = server.dao.sendState(id)!!
        server.dao.saveSendState(state.copy(startedAt = state.startedAt!! - 120_000)) // two minutes later
        assertTrue(account.deliver(id))
        assertEquals(1, server.sent().size)
        assertNull(server.dao.light(id))
    }

    @Test
    fun aMessageGmailRefusesGoesBackToDrafts() = runBlocking {
        val account = server.account()
        server.mail("a")
        account.refresh()
        server.fail = { if (it == "POST messages/send") 400 else null }
        val id = account.schedule(mail("x"), 1)
        assertFalse(account.deliver(id))
        assertEquals(listOf(SendProblem.FAILED), server.problems.map { it.second })
        assertEquals("DRAFTS", server.dao.light(id)!!.folder)
        account.refresh()
        assertEquals("the sync leaves it alone", listOf("x"), drafts().map { it.subject })
    }

    // --- what is inside ---

    @Test
    fun theFilesAndPicturesOfAMessage() = runBlocking {
        server.store(
            multi(
                "mixed",
                multi("related", part("text/html", "<p>Hi</p><img src=\"cid:logo@x\">"), file("image/png", "logo.png", "PNG", "Content-ID" to "<logo@x>")),
                file("application/pdf", "a.pdf", "one"), file("application/pdf", "a.pdf", "two"),
            ).put("headers", headers("Subject" to "files", "From" to "leo@example.com")),
            setOf("INBOX"),
        )
        val account = server.account()
        account.refresh()
        val id = server.row("files").localId
        assertTrue(server.row("files").hasAttachment)
        val listed = account.attachments(id)
        assertEquals(listOf("a.pdf", "a.pdf"), listed.map { it.filename })
        assertEquals(listOf("one", "two").toString(), listed.map { account.attachmentFile(id, it)?.readText() }.toString())
        server.online = false
        assertEquals("the pictures came with the message", mapOf("logo@x" to "data:image/png;base64,UE5H"), account.inlineImages(id))
        assertEquals("two", account.attachmentFile(id, listed[1])!!.readText())
        assertEquals("Hi", account.full(id)!!.body)
        assertNull(account.attachmentsOrNull(id))
    }
}
