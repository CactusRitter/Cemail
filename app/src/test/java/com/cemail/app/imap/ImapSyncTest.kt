package com.cemail.app.imap

import com.cemail.app.until
import com.cemail.app.data.imap.ImapClient
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.MailPlace
import javax.mail.Flags
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** An IMAP account end to end: a real server on this computer and the real database. */
@RunWith(RobolectricTestRunner::class)
class ImapSyncTest {
    private val server = MailServer()
    @After fun close() = server.close()

    @Test
    fun theFirstSyncBringsEveryFolderAndAnnouncesNothing() = runBlocking {
        server.mail("in the inbox")
        server.mail("read", seen = true)
        server.mail("sent", "Sent", seen = true)
        server.mail("thrown away", "Trash")
        server.mail("kept", "Archive")
        server.mail("spam", "Junk")
        assertTrue(server.account().refresh())
        assertEquals(listOf("in the inbox", "read"), server.on(Folder.INBOX))
        assertEquals(listOf("sent"), server.on(Folder.SENT))
        assertEquals(listOf("thrown away"), server.on(Folder.TRASH))
        assertEquals(listOf("kept"), server.on(Folder.ARCHIVE))
        assertEquals(listOf("spam"), server.on(Folder.SPAM))
        assertTrue(server.row("read").read)
        assertTrue(!server.row("in the inbox").read)
        assertEquals("Leo", server.row("read").senderName)
        assertTrue(server.announced.isEmpty())
    }

    @Test
    fun onlyWhatIsNewAndUnreadIsAnnounced() = runBlocking {
        server.mail("old")
        val account = server.account()
        account.refresh()
        server.mail("new")
        server.mail("already read", seen = true)
        server.mail("archived by a filter", "Archive")
        server.put("From: leo@example.com\nTo: ana@example.com\nSubject: from last year\nDate: Mon, 1 Dec 2025 10:00:00 +0000\n\nold")
        assertTrue(account.refresh(quick = true))
        assertEquals(listOf("new"), server.announced.single().map { it.subject }.filter { it != "from last year" })
        assertEquals("the notification opens the row", server.row("new").localId, server.announced.single().single { it.subject == "new" }.id)
        account.refresh()
        assertEquals("only once", 1, server.announced.size)
    }

    @Test
    fun theFirstMessageOfAnEmptyMailboxIsAnnouncedToo() = runBlocking {
        val account = server.account()
        account.refresh()
        server.mail("welcome")
        account.refresh(quick = true)
        assertEquals(listOf("welcome"), server.announced.flatten().map { it.subject })
    }

    @Test
    fun whatWasDoneElsewhereArrives() = runBlocking {
        listOf("a", "b", "c", "d").forEach { server.mail(it) }
        val account = server.account()
        account.refresh()
        server.flag("INBOX", "a", Flags.Flag.SEEN)
        server.flag("INBOX", "b", Flags.Flag.FLAGGED)
        server.erase("INBOX", "c")
        server.at("INBOX") { f -> val m = f.messages.single { it.subject == "d" }; f.moveMessages(arrayOf(m), f.store.getFolder("Archive")) }
        account.refresh()
        assertTrue(server.row("a").read)
        assertTrue(server.row("b").starred)
        assertEquals(listOf("a", "b"), server.on(Folder.INBOX))
        assertEquals(listOf("d"), server.on(Folder.ARCHIVE))
    }

    /** Some mail apps only mark a message as deleted and leave it there until the folder is cleaned. */
    @Test
    fun aMessageMarkedAsDeletedIsNotShown() = runBlocking {
        server.mail("stays")
        server.mail("goes")
        val account = server.account()
        account.refresh()
        server.flag("INBOX", "goes", Flags.Flag.DELETED)
        account.refresh()
        assertEquals(listOf("stays"), server.on(Folder.INBOX))
    }

    @Test
    fun theUsersChangesReachTheServer() = runBlocking {
        listOf("read me", "star me", "archive me", "bin me", "spam me").forEach { server.mail(it) }
        val account = server.account()
        account.refresh()
        account.loaded()
        until("the list is read") { account.snapshot(server.rows().map { it.localId }.toSet()).size == 5 }
        fun id(subject: String) = setOf(server.row(subject).localId)
        account.update(id("read me")) { it.copy(read = true) }
        account.update(id("star me")) { it.copy(starred = true) }
        account.update(id("archive me")) { it.copy(folder = Folder.ARCHIVE) }
        account.update(id("bin me")) { it.copy(folder = Folder.TRASH, read = true) }
        account.update(id("spam me")) { it.copy(folder = Folder.SPAM) }
        until("sent") { server.dao.pendingCount() == 0 && server.subjects("INBOX").size == 2 }
        assertTrue(server.has("INBOX", "read me", Flags.Flag.SEEN))
        assertTrue(server.has("INBOX", "star me", Flags.Flag.FLAGGED))
        assertEquals(listOf("archive me"), server.subjects("Archive"))
        assertEquals(listOf("bin me"), server.subjects("Trash"))
        assertTrue(server.has("Trash", "bin me", Flags.Flag.SEEN))
        assertEquals(listOf("spam me"), server.subjects("Junk"))
        val before = server.rows().associate { it.subject to it.localId }
        account.refresh()
        assertEquals("the same rows, none twice", before, server.rows().associate { it.subject to it.localId })
        assertEquals(5, server.rows().size)
        assertTrue(server.announced.isEmpty())
    }

    @Test
    fun anUndoneArchiveComesBackToTheInbox() = runBlocking {
        server.mail("oops")
        val account = server.account()
        account.refresh()
        until("the list is read") { account.loaded().size == 1 && account.snapshot(setOf(server.row("oops").localId)).size == 1 }
        val before = account.snapshot(setOf(server.row("oops").localId))
        account.update(before.map { it.id }.toSet()) { it.copy(folder = Folder.ARCHIVE) }
        account.restore(before)
        until("done") { server.dao.pendingCount() == 0 && server.subjects("INBOX") == listOf("oops") && server.subjects("Archive").isEmpty() }
        account.refresh()
        assertEquals(listOf("oops"), server.on(Folder.INBOX))
        assertEquals(1, server.rows().size)
        assertTrue("it is not new mail", server.announced.isEmpty())
    }

    @Test
    fun whatIsDoneWithoutAConnectionWaits() = runBlocking {
        server.mail("a")
        server.account().refresh()
        val offline = server.account(ImapClient(server.config.copy(imapPort = 1)))
        until("the list is read") { offline.snapshot(setOf(server.row("a").localId)).size == 1 }
        offline.update(setOf(server.row("a").localId)) { it.copy(folder = Folder.ARCHIVE, starred = true) }
        until("on the phone") { server.row("a").folder == "ARCHIVE" }
        assertFalse(offline.refresh())
        assertEquals("a", server.row("a").subject)
        assertEquals(1, server.dao.pendingCount())
        assertTrue(server.account().refresh())
        assertEquals(listOf("a"), server.subjects("Archive"))
        assertTrue(server.has("Archive", "a", Flags.Flag.FLAGGED))
        assertEquals(0, server.dao.pendingCount())
        assertEquals(listOf("a"), server.on(Folder.ARCHIVE))
        assertEquals(1, server.rows().size)
    }

    @Test
    fun aWrongPasswordIsToldAndTouchesNothing() = runBlocking {
        server.mail("a")
        server.account().refresh()
        server.rejected.clear()
        assertFalse(server.account(ImapClient(server.config.copy(password = "old one"))).refresh())
        assertEquals(listOf(true), server.rejected)
        assertEquals(1, server.rows().size)
        // No connection is not a wrong password.
        server.rejected.clear()
        assertFalse(server.account(ImapClient(server.config.copy(imapPort = 1))).refresh())
        assertTrue(server.rejected.isEmpty())
    }

    /** Somebody in the middle (a hotel's Wi-Fi) with a certificate of their own must not get the password. */
    @Test
    fun aServerWithAnotherCertificateIsRefused() = runBlocking {
        server.mail("a")
        MailServer.trustUs(false)
        try {
            assertFalse(server.account().refresh())
        } finally {
            MailServer.trustUs(true)
        }
        // A good certificate, of another server.
        assertFalse(server.account(ImapClient(server.config.copy(imapHost = "127.0.0.1"))).refresh())
        assertTrue(server.rows().isEmpty())
        assertTrue(server.account().refresh())
    }

    /** The folder was made again on the server: the numbers of its messages mean others now. */
    @Test
    fun aFolderNumberedAgainIsReadAgain() = runBlocking {
        server.mail("old 1", "Archive")
        server.mail("old 2", "Archive")
        val account = server.account()
        account.refresh()
        server.web.withStore { it.getFolder("Archive").delete(true) }
        Thread.sleep(1_100) // the number is the time it was made, in seconds
        server.create("Archive")
        server.mail("another", "Archive")
        account.refresh()
        assertEquals(listOf("another"), server.on(Folder.ARCHIVE))
    }

    @Test
    fun aLongInboxIsCutAndLoadMoreGoesOn() = runBlocking {
        server.window = 10
        (1..75).forEach { server.mail("m%02d".format(it), seen = true) }
        val account = server.account()
        account.refresh()
        assertEquals((66..75).map { "m%02d".format(it) }, server.on(Folder.INBOX))
        assertEquals(50, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
        assertEquals((16..75).map { "m%02d".format(it) }, server.on(Folder.INBOX))
        account.refresh()
        assertEquals("what was brought by hand stays", 60, server.on(Folder.INBOX).size)
        assertEquals(15, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
        assertEquals(0, account.loadOlder(MailPlace.InFolder(Folder.INBOX)))
        assertEquals(75, server.rows().size)
        assertTrue(server.announced.isEmpty())
    }

    /** Brought by hand, outside the window: what happens to them on the server has to arrive too. */
    @Test
    fun theOnesBroughtByHandFollowTheServerToo() = runBlocking {
        server.window = 5
        (1..12).forEach { server.mail("m%02d".format(it)) }
        val account = server.account()
        account.refresh()
        account.loadOlder(MailPlace.InFolder(Folder.INBOX))
        assertEquals(12, server.rows().size)
        server.erase("INBOX", "m01")
        server.flag("INBOX", "m02", Flags.Flag.SEEN)
        account.refresh()
        assertFalse("deleted on the server", "m01" in server.on(Folder.INBOX))
        assertTrue("read elsewhere", server.row("m02").read)
    }

    @Test
    fun thePinnedAndSnoozedOnesStayUntilTheyAreDeleted() = runBlocking {
        server.window = 2
        server.mail("pinned", seen = true)
        server.mail("snoozed", seen = true)
        server.mail("deleted", seen = true)
        val account = server.account()
        server.window = 3
        account.refresh()
        server.dao.updateFlags(server.row("pinned").localId, "INBOX", true, false, pinned = true, snoozedUntil = null)
        server.dao.updateFlags(server.row("snoozed").localId, "INBOX", true, false, pinned = false, snoozedUntil = Long.MAX_VALUE)
        server.dao.updateFlags(server.row("deleted").localId, "INBOX", true, false, pinned = true, snoozedUntil = null)
        (1..4).forEach { server.mail("n$it", seen = true) }
        server.erase("INBOX", "deleted")
        account.refresh()
        assertEquals(listOf("n2", "n3", "n4", "pinned", "snoozed"), server.on(Folder.INBOX))
        assertTrue(server.row("pinned").pinned)
        assertEquals(Long.MAX_VALUE, server.row("snoozed").snoozedUntil)
    }

    @Test
    fun aSearchOnTheServerFindsOldMessagesAndAccents() = runBlocking {
        server.window = 5
        server.mail("Bestaetigung", body = "Ihre Bestätigung für Zürich")
        server.mail("Factura", "Archive", body = "la factura del piso")
        server.mail("other", body = "nothing")
        (1..6).forEach { server.mail("n$it", "Archive", seen = true); server.mail("i$it", seen = true) }
        val account = server.account()
        account.refresh()
        assertFalse("Factura" in server.on(Folder.ARCHIVE))
        assertEquals(1, account.searchServer("factura"))
        assertEquals(1, account.searchServer("Bestätigung Zürich"))
        assertEquals("already here", 0, account.searchServer("factura"))
        assertEquals(0, account.searchServer("piso nothing"))
        assertEquals(setOf(server.row("Factura").localId), account.searchIds("piso"))
        assertEquals(setOf(server.row("Bestaetigung").localId), account.searchIds("bestatigung"))
    }

    @Test
    fun emptyingTheTrashDeletesItForGood() = runBlocking {
        server.mail("a", "Trash")
        server.mail("b", "Trash")
        server.mail("mine")
        val account = server.account()
        account.refresh()
        assertTrue(account.emptyFolder(Folder.TRASH))
        assertTrue(server.subjects("Trash").isEmpty())
        assertEquals(listOf("mine"), server.rows().map { it.subject })
        assertFalse(server.account(ImapClient(server.config.copy(imapPort = 1))).emptyFolder(Folder.SPAM))
    }

    @Test
    fun twoSyncsAtOnceAreOne() = runBlocking {
        (1..20).forEach { server.mail("m$it") }
        val account = server.account()
        val jobs = (1..4).map { async(kotlinx.coroutines.Dispatchers.IO) { account.refresh() } }
        jobs.forEach { assertTrue(it.await()) }
        until("the sync ended") { !account.syncing.value }
        assertEquals(20, server.rows().size)
        assertNotNull(server.row("m1"))
        assertNull(server.rows().groupBy { it.remoteId }.values.firstOrNull { it.size > 1 })
    }
}
