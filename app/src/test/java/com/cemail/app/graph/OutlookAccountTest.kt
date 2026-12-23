package com.cemail.app.graph

import com.cemail.app.data.gmail.OutAttachment
import com.cemail.app.data.graph.MicrosoftMailRepository
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.MailPlace
import com.cemail.app.data.mail.SendProblem
import com.cemail.app.graph.OutlookServer.Attachment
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

/** An Outlook account end to end: what it asks Microsoft over HTTP and what ends up in the real database. */
@RunWith(RobolectricTestRunner::class)
class OutlookAccountTest {
    private val server = OutlookServer()
    @After fun close() = server.close()

    private suspend fun MicrosoftMailRepository.shows(vararg subjects: String) =
        until("the list shows ${subjects.toList()}") { mails.first().map { it.subject }.containsAll(subjects.toList()) }
    private fun ids(vararg subjects: String) = subjects.map { server.row(it).localId }.toSet()

    @Test
    fun theFirstSyncBringsEachFolder() = runBlocking {
        server.mail("new")
        server.mail("read", read = true)
        listOf("sentitems", "drafts", "deleteditems", "archive", "junkemail").forEach { server.mail("in $it", it) }
        val account = server.account()
        assertTrue(account.refresh())
        assertEquals(listOf("new", "read"), server.on(Folder.INBOX))
        assertEquals(listOf("SENT", "DRAFTS", "TRASH", "ARCHIVE", "SPAM"), listOf("sentitems", "drafts", "deleteditems", "archive", "junkemail").map { server.row("in $it").folder })
        assertTrue(server.row("read").read && !server.row("new").read)
        assertEquals("leo", server.row("new").senderName)
        assertEquals("Hello", account.full(server.row("new").localId)!!.body)
        assertTrue(server.announced.isEmpty())
    }

    @Test
    fun whatHappensElsewhereArrives() = runBlocking {
        listOf("a", "b", "c", "d").forEach { server.mail(it) }
        val account = server.account()
        account.refresh()
        server.find("a").read = true
        server.find("b").flagged = true
        server.move(server.find("c"), "archive")
        server.messages.remove(server.find("d"))
        server.mail("e")
        account.refresh()
        assertTrue(server.row("a").read && server.row("b").starred)
        assertEquals(listOf("a", "b", "e"), server.on(Folder.INBOX))
        assertEquals(listOf("c"), server.on(Folder.ARCHIVE))
        assertEquals(listOf(listOf("e")), server.announced.map { all -> all.map { it.subject } })
    }

    @Test
    fun theUsersChangesReachOutlook() = runBlocking {
        listOf("read me", "star me", "archive me", "bin me").forEach { server.mail(it) }
        val account = server.account()
        account.refresh()
        account.shows("read me", "star me", "archive me", "bin me")
        account.update(ids("read me")) { it.copy(read = true) }
        account.update(ids("star me")) { it.copy(starred = true) }
        account.update(ids("archive me")) { it.copy(folder = Folder.ARCHIVE) }
        account.update(ids("bin me")) { it.copy(folder = Folder.TRASH) }
        until("done") { server.pending() == 0 && server.subjects("inbox").size == 2 && server.find("read me").read && server.find("star me").flagged }
        assertEquals(listOf("archive me"), server.subjects("archive"))
        assertEquals(listOf("bin me"), server.subjects("deleteditems"))
        until("nothing on its way") { server.rows().all { row -> server.messages.any { it.id == row.remoteId } } }
        account.refresh()
        assertEquals(4, server.rows().size)
        assertEquals("ARCHIVE", server.row("archive me").folder)
        // And back: the message has another id now.
        val before = account.snapshot(ids("archive me"))
        account.update(ids("archive me")) { it.copy(folder = Folder.INBOX) }
        until("back") { "archive me" in server.subjects("inbox") }
        account.restore(before)
        until("undone") { "archive me" in server.subjects("archive") }
    }

    /** Brought by hand (Load more, a search), outside what each sync lists: what happens to them has to arrive too. */
    @Test
    fun theOnesBroughtByHandFollowTheServerToo() = runBlocking {
        server.window = 5
        (1..12).forEach { server.mail("m%02d".format(it), ago = 100L - it) }
        val account = server.account()
        account.refresh()
        assertEquals(5, server.rows().size)
        assertEquals(7, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
        account.refresh()
        assertEquals("they stay", 12, server.rows().size)
        server.messages.remove(server.find("m01"))
        server.move(server.find("m02"), "deleteditems")
        server.find("m03").read = true
        account.refresh()
        assertFalse("deleted for good", "m01" in server.on(Folder.INBOX))
        assertFalse("thrown away", "m02" in server.on(Folder.INBOX))
        assertTrue("read elsewhere", server.row("m03").read)
        assertEquals(0, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
    }

    @Test
    fun aFolderThatFailsDoesNotStopTheOthers() = runBlocking {
        server.mail("a")
        server.mail("kept", "archive")
        val account = server.account()
        account.refresh()
        server.mail("b")
        server.fail = { if (it.contains("archive")) 404 else null }
        assertTrue(account.refresh())
        assertEquals(listOf("a", "b"), server.on(Folder.INBOX))
        assertEquals("not taken as empty", listOf("kept"), server.on(Folder.ARCHIVE))
    }

    @Test
    fun whenMicrosoftIsBusyItIsAskedAgain() = runBlocking {
        server.mail("a")
        var left = 2
        server.fail = { if (left-- > 0) 503 else null }
        assertTrue(server.account().refresh())
        assertEquals(listOf("a"), server.on(Folder.INBOX))
    }

    @Test
    fun aRejectedSignInIsTold() = runBlocking {
        server.mail("a")
        val account = server.account()
        account.refresh()
        server.rejected.clear()
        server.fail = { 401 }
        assertFalse(account.refresh())
        assertEquals(listOf(true), server.rejected)
        assertEquals(1, server.rows().size)
        server.fail = { null }
        server.online = false
        assertFalse(account.refresh())
        assertEquals("no connection is something else", 1, server.rejected.size)
    }

    @Test
    fun aMutedConversationGoesToTheArchive() = runBlocking {
        server.mail("first", thread = "t")
        val account = server.account()
        account.refresh()
        account.shows("first")
        account.setMuted(server.row("first").localId, true)
        until("archived") { "first" in server.subjects("archive") && server.pending() == 0 }
        server.mail("second", thread = "t")
        until("synced") { account.refresh(quick = true); "second" in server.subjects("archive") }
        assertEquals("ARCHIVE", server.row("second").folder)
        assertTrue(server.announced.isEmpty())
    }

    @Test
    fun aSearchOnTheServerKeepsWhatItFinds() = runBlocking {
        server.window = 1
        server.mail("invoice", "archive", ago = 9_000, html = "<p>12 EUR</p>")
        (1..45).forEach { server.mail("a$it", "archive") }
        server.mail("b")
        val account = server.account()
        account.refresh()
        assertEquals(1, account.searchServer("12 \"EUR"))
        assertEquals(0, account.searchServer("12 EUR"))
        assertEquals("ARCHIVE", server.row("invoice").folder)
        assertEquals(setOf(server.row("invoice").localId), account.searchIds("eur"))
    }

    // --- drafts ---

    private fun draft(subject: String) = Mail(0, "leo@example.com", OutlookServer.ADDRESS, subject, "text", System.currentTimeMillis(), Folder.DRAFTS, read = true)
    private fun drafts() = runBlocking { server.dao.observe(OutlookServer.ACCOUNT).first() }.filter { it.folder == "DRAFTS" }
    private suspend fun oneDraft(subject: String) = until("one draft, \"$subject\"") {
        val there = server.messages.filter { it.folder == "drafts" }.singleOrNull()
        there?.subject == subject && drafts().singleOrNull()?.let { it.subject == subject && it.remoteId == there.id } == true
    }

    @Test
    fun aDraftIsOneHereAndThere() = runBlocking {
        server.mail("a")
        val account = server.account()
        account.refresh()
        account.saveDraft(draft("one"), null)
        oneDraft("one")
        account.saveDraft(draft("two"), drafts().single().localId)
        oneDraft("two")
        assertTrue("the old one is not in the bin either", server.subjects("deleteditems").isEmpty())
        account.refresh()
        oneDraft("two")
        account.discardDraft(drafts().single().localId)
        until("gone") { drafts().isEmpty() && server.subjects("drafts").isEmpty() }
    }

    @Test
    fun aDraftSavedWithoutAConnectionReachesOutlookLater() = runBlocking {
        server.mail("a")
        val account = server.account()
        account.refresh()
        account.saveDraft(draft("one"), null)
        oneDraft("one")
        server.online = false
        val file = OutAttachment("a.txt", "text/plain", "abc".toByteArray())
        account.saveDraft(draft("two").copy(outgoing = listOf(file), hasAttachment = true), drafts().single().localId)
        until("it failed") { drafts().single().run { subject == "two" && remoteId != null } }
        server.online = true
        account.refresh()
        oneDraft("two")
        assertEquals(listOf("abc"), server.find("two").files.map { it.content })
        assertEquals(listOf("a.txt"), account.attachments(drafts().single().localId).map { it.filename })
    }

    // --- sending ---

    private fun mail(subject: String) = Mail(0, "leo@example.com", OutlookServer.ADDRESS, subject, "text", 0, Folder.SENT, bcc = "eva@example.com")

    @Test
    fun aMessageIsSentOnce() = runBlocking {
        server.mail("a")
        val account = server.account()
        account.refresh()
        val id = account.schedule(mail("Año"), 1)
        assertTrue(account.deliver(id))
        assertFalse(account.deliver(id))
        assertEquals("eva@example.com", server.find("Año").bcc)
        assertEquals(listOf("Año"), server.on(Folder.SENT))
        // The answer is lost: it is asked for, not sent again.
        server.loseAnswer = { it == "POST sendMail" }
        val second = account.schedule(mail("again"), 1)
        assertFalse(account.deliver(second))
        server.loseAnswer = { false }
        val state = server.dao.sendState(second)!!
        server.dao.saveSendState(state.copy(startedAt = state.startedAt!! - 120_000))
        assertTrue(account.deliver(second))
        assertEquals(listOf("Año", "again"), server.subjects("sentitems").sortedBy { it != "Año" })
    }

    /** Microsoft may still have it: it is not sent twice, and the user decides. */
    @Test
    fun aMessageNobodyCanTellAboutGoesBackToDrafts() = runBlocking {
        server.mail("a")
        val account = server.account()
        account.refresh()
        server.fail = { if (it == "POST sendMail") 503 else null }
        val id = account.schedule(mail("x"), 1)
        assertFalse(account.deliver(id))
        val state = server.dao.sendState(id)!!
        server.dao.saveSendState(state.copy(startedAt = state.startedAt!! - 3_600_000, firstTryAt = state.firstTryAt!! - 3_600_000))
        server.fail = { null }
        assertFalse(account.deliver(id))
        assertEquals(listOf(SendProblem.UNSURE), server.problems.map { it.second })
        assertEquals("DRAFTS", server.dao.light(id)!!.folder)
        assertTrue(server.subjects("sentitems").isEmpty())
    }

    // --- what is inside ---

    @Test
    fun theFilesAndPicturesOfAMessage() = runBlocking {
        server.mail(
            "files", html = "<p>Hi</p><img src=\"cid:logo@x\">",
            files = listOf(
                Attachment("1", "a.pdf", "application/pdf", "one"), Attachment("2", "a.pdf", "application/pdf", "two"),
                Attachment("3", "logo.png", "image/png", "PNG", inline = true, cid = "logo@x"),
            ),
            headers = mapOf("References" to "<0@x>", "List-Unsubscribe" to "<https://example.com/out>"),
        )
        val account = server.account()
        account.refresh()
        val id = server.row("files").localId
        assertTrue(server.row("files").hasAttachment)
        val listed = account.attachments(id)
        assertEquals(listOf("one", "two"), listed.map { account.attachmentFile(id, it)!!.readText() })
        assertEquals(mapOf("logo@x" to "data:image/png;base64,UE5H"), account.inlineImages(id))
        assertEquals("<0@x>", account.replyInfo(id)!!.first.references)
        assertTrue(account.isMailingList(id)!!)
        server.online = false
        assertEquals("two", account.attachmentFile(id, listed[1])!!.readText())
        assertEquals(1, account.inlineImages(id).size)
        assertNull(account.attachmentsOrNull(id))
        assertNull(account.isMailingList(id))
    }

    @Test
    fun emptyingTheTrashDeletesAllOfIt() = runBlocking {
        (1..120).forEach { server.mail("t$it", "deleteditems") }
        server.mail("mine")
        val account = server.account()
        account.refresh()
        assertTrue(account.emptyFolder(Folder.TRASH))
        assertEquals(listOf("mine"), server.messages.map { it.subject })
        assertEquals(listOf("mine"), server.rows().map { it.subject })
    }
}
