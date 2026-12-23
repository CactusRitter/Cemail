package com.cemail.app.imap

import com.cemail.app.until
import com.cemail.app.data.imap.ImapClient
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Drafts of an IMAP account: the ones of the phone, and the ones another mail app left on the server. */
@RunWith(RobolectricTestRunner::class)
class ImapDraftsTest {
    private val server = MailServer()
    @After fun close() = server.close()

    private suspend fun drafts(): List<Mail> = server.account().loaded().filter { it.folder == Folder.DRAFTS }
    private fun draft(subject: String) = Mail(0, "leo@example.com", MailServer.ADDRESS, subject, "text", System.currentTimeMillis(), Folder.DRAFTS, read = true)

    private fun leftByAnotherApp() = server.put(
        "From: Ana <ana@example.com>\nTo: Leo <leo@example.com>\nCc: eva@example.com\nBcc: sam@example.com\nSubject: from the PC\n" +
            "In-Reply-To: <1@x>\nReferences: <0@x> <1@x>\nMessage-ID: <d@x>\n\nHalf written",
        "Drafts", seen = true,
    )

    @Test
    fun aDraftOfTheServerIsReadWhole() = runBlocking {
        leftByAnotherApp()
        server.account().refresh()
        val d = drafts().single()
        assertEquals("leo@example.com", d.senderName)
        assertEquals("eva@example.com", d.cc)
        assertEquals("sam@example.com", d.bcc)
        assertEquals("Half written", d.body.trim())
        assertEquals("a reply stays in its conversation", "<1@x>", d.inReplyTo)
        assertEquals("<0@x> <1@x>", d.references)
    }

    /** Edited here: the one of the server is replaced, or there would be two (and the old one could be sent later). */
    @Test
    fun aDraftOfTheServerEditedHereIsNotTwo() = runBlocking {
        leftByAnotherApp()
        val account = server.account()
        account.refresh()
        account.saveDraft(draft("finished here"), replacing = drafts().single().id)
        account.refresh()
        assertEquals(listOf("finished here"), drafts().map { it.subject })
        until("the old one is gone from the server's Drafts") { server.subjects("Drafts").isEmpty() }
        account.refresh()
        assertEquals(listOf("finished here"), drafts().map { it.subject })
    }

    /** Sent, or thrown away: it must not come back with the next sync. */
    @Test
    fun aDraftOfTheServerThrownAwayDoesNotComeBack() = runBlocking {
        leftByAnotherApp()
        val account = server.account()
        account.refresh()
        account.discardDraft(drafts().single().id)
        until("it is gone here") { drafts().isEmpty() }
        until("and on the server") { server.subjects("Drafts").isEmpty() }
        account.refresh()
        assertTrue(drafts().isEmpty())
    }

    /** The same without a connection: the server is told later, and meanwhile it does not reappear. */
    @Test
    fun aDraftThrownAwayOfflineGoesWhenTheConnectionIsBack() = runBlocking {
        leftByAnotherApp()
        server.account().refresh()
        val offline = server.account(ImapClient(server.config.copy(imapPort = 1)))
        offline.discardDraft(drafts().single().id)
        until("it is gone here") { drafts().isEmpty() }
        server.account().refresh()
        assertTrue(drafts().isEmpty())
        assertTrue(server.subjects("Drafts").isEmpty())
    }

    @Test
    fun aDraftOfThePhoneIsReplacedEachTime() = runBlocking {
        val account = server.account()
        account.refresh()
        account.saveDraft(draft("one"), null)
        account.saveDraft(draft("two"), drafts().single().id)
        account.refresh()
        assertEquals(listOf("two"), drafts().map { it.subject })
        account.discardDraft(drafts().single().id)
        until("gone") { drafts().isEmpty() }
        account.refresh()
        assertTrue(drafts().isEmpty())
    }
}
