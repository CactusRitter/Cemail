package com.cemail.app.imap

import com.cemail.app.data.gmail.InlineImage
import com.cemail.app.data.gmail.OutAttachment
import com.cemail.app.data.imap.ImapClient
import com.cemail.app.data.imap.ImapConfig
import com.cemail.app.data.imap.ImapMailRepository
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.Outbox
import com.cemail.app.data.mail.SendProblem
import java.io.ByteArrayOutputStream
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.internet.MimeMessage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Sending from an IMAP account: out over SMTP, a copy in Sent, and what happens when something goes wrong. */
@RunWith(RobolectricTestRunner::class)
class ImapSendTest {
    private val server = MailServer()
    /** The mailbox of who receives. */
    private val leo = ImapClient(server.config.copy(username = "leo"))
    @After fun close() = server.close()

    private fun mail(subject: String = "Hi", to: String = MailServer.OTHER, body: String = "Hello") = Mail(
        id = 0, senderName = to, senderEmail = MailServer.ADDRESS, subject = subject, body = body, timeMillis = 0, folder = Folder.SENT,
    )

    private suspend fun ImapMailRepository.send(mail: Mail): Pair<Long, Boolean> = schedule(mail, 1).let { it to deliver(it) }

    private fun raw(client: ImapClient, path: String): List<String> = client.withStore { store ->
        client.inFolder(store, path, readOnly = true) { f -> f.messages.map { m -> ByteArrayOutputStream().also(m::writeTo).toString("UTF-8") } }
    }
    private fun <T> received(block: (MimeMessage) -> T): T =
        leo.withStore { store -> leo.inFolder(store, "INBOX", readOnly = true) { block(it.messages.single() as MimeMessage) } }

    private fun parts(part: Part): List<Part> =
        if (part.isMimeType("multipart/*")) (part.content as Multipart).let { m -> (0 until m.count).flatMap { parts(m.getBodyPart(it)) } } else listOf(part)

    @Test
    fun aMessageGoesOutAndStaysInSent() = runBlocking {
        val account = server.account()
        account.refresh()
        val (id, sent) = account.send(mail("Año nuevo 🎉", body = "¿Vienes?\nUn beso"))
        assertTrue(sent)
        received { m ->
            assertEquals("Año nuevo 🎉", m.subject)
            assertEquals("Ana <ana@example.com>", m.from.single().toString())
            assertEquals("¿Vienes?\nUn beso", (m.content as String).replace("\r\n", "\n").trim())
        }
        assertEquals(listOf("Año nuevo 🎉"), server.on(Folder.SENT))
        assertTrue(server.row("Año nuevo 🎉").read)
        assertNull("no longer in the Outbox", server.dao.light(id))
        assertNull(server.dao.sendState(id))
        assertTrue(server.problems.isEmpty())
    }

    @Test
    fun everythingInTheMessageArrives() = runBlocking {
        val account = server.account()
        account.refresh()
        val file = ByteArray(300_000) { (it * 31).toByte() }
        val picture = byteArrayOf(1, 2, 3)
        assertTrue(account.send(mail().copy(
            hasAttachment = true, outgoingHtml = "<p>Hello <b>you</b><img src=\"cid:logo@x\"></p>", cc = "cc@example.com",
            outgoing = listOf(OutAttachment("Año «1».pdf", "application/pdf", file), OutAttachment("b.txt", "text/plain", "b".toByteArray())),
            outgoingImages = listOf(InlineImage("logo@x", "image/png", picture)), inReplyTo = "<1@x>", references = "<0@x> <1@x>",
        )).second)
        received { m ->
            val all = parts(m)
            assertEquals(listOf("text/plain", "text/html", "image/png", "application/pdf", "text/plain"), all.map { it.contentType.substringBefore(';').lowercase() })
            assertArrayEquals(file, all[3].inputStream.readBytes())
            assertEquals("Año «1».pdf", all[3].fileName)
            assertArrayEquals(picture, all[2].inputStream.readBytes())
            assertEquals("<1@x>", m.getHeader("In-Reply-To").single())
            assertEquals("cc@example.com", m.getHeader("Cc").single())
        }
        // The files on the phone are no longer needed.
        assertEquals(0, java.io.File(server.files, "outbox").listFiles().orEmpty().size)
    }

    /** Nobody but the sender may know who got a blind copy. */
    @Test
    fun theBlindCopiesAreNotTold() = runBlocking {
        val account = server.account()
        account.refresh()
        assertTrue(account.send(mail(to = "someone@example.com").copy(bcc = MailServer.OTHER)).second)
        val text = raw(leo, "INBOX").single()
        assertFalse(text, text.contains("bcc", ignoreCase = true) || text.contains(MailServer.OTHER))
        assertTrue("in one's own copy it is", raw(server.web, "Sent").single().contains("Bcc: ${MailServer.OTHER}"))
    }

    /** Mail servers refuse, or cut, lines over 998 characters: a long conversation or many people make them. */
    @Test
    fun noLineIsTooLong() = runBlocking {
        val account = server.account()
        account.refresh()
        val many = (1..60).joinToString(", ") { "person$it@a-rather-long-domain.example.com" }
        val references = (1..40).joinToString(" ") { "<message-number-$it-of-a-long-conversation@mail.example.com>" }
        val subject = "Año ".repeat(120).trim()
        assertTrue(account.send(mail(subject, body = "x".repeat(5_000)).copy(cc = many, references = references)).second)
        val text = raw(leo, "INBOX").single()
        val long = text.lines().filter { it.length > 998 }
        assertTrue("${long.size} too long: ${long.map { it.take(40) }}", long.isEmpty())
        received { m ->
            assertEquals(subject, m.subject)
            assertEquals(60, m.getRecipients(javax.mail.Message.RecipientType.CC).size)
            assertEquals(references, javax.mail.internet.MimeUtility.unfold(m.getHeader("References").single()).replace(Regex("\\s+"), " "))
        }
    }

    @Test
    fun withoutAConnectionItWaitsInTheOutbox() = runBlocking {
        server.account().refresh()
        val offline = server.account(ImapClient(server.config.copy(smtpPort = 1)))
        val (id, sent) = offline.send(mail().copy(hasAttachment = true, outgoing = listOf(OutAttachment("a.txt", "text/plain", "a".toByteArray()))))
        assertFalse(sent)
        assertEquals("OUTBOX", server.dao.light(id)!!.folder)
        assertTrue(server.dao.light(id)!!.sendAt!! > System.currentTimeMillis())
        assertTrue(server.problems.isEmpty())
        // The connection is back, in another run of the app.
        assertTrue(server.account().deliver(id))
        received { m -> assertEquals(2, parts(m).size) }
        assertFalse("not twice", server.account().deliver(id))
    }

    @Test
    fun aWrongPasswordDoesNotLoseTheMessage() = runBlocking {
        server.account().refresh()
        val (id, sent) = server.account(ImapClient(server.config.copy(password = "old one"))).send(mail())
        assertFalse(sent)
        assertEquals("OUTBOX", server.dao.light(id)!!.folder)
        assertTrue(server.account().deliver(id))
    }

    /** An address the server does not take (a typo): it goes back to Drafts at once and the user is told. */
    @Test
    fun anAddressTheServerRefusesSendsItBackToDrafts() = runBlocking {
        val refusing = RefusingSmtp()
        server.account().refresh()
        val account = server.account(ImapClient(server.config.copy(smtpPort = refusing.port, smtpSecurity = refusing.security)))
        val (id, sent) = account.send(mail(to = "nobody@example.com"))
        refusing.close()
        assertFalse(sent)
        assertEquals(listOf(SendProblem.FAILED), server.problems.map { it.second })
        assertEquals("DRAFTS", server.dao.light(id)!!.folder)
        assertEquals("nobody@example.com", server.dao.light(id)!!.senderName)
    }

    /** The server hangs up just after getting the message: nobody knows if it went out, so it is not sent again. */
    @Test
    fun aConnectionCutAtTheEndIsNotSentTwice() = runBlocking {
        val cutting = RefusingSmtp(cutAfterData = true)
        server.account().refresh()
        val account = server.account(ImapClient(server.config.copy(smtpPort = cutting.port, smtpSecurity = cutting.security)))
        val (id, sent) = account.send(mail())
        assertFalse(sent)
        assertEquals("OUTBOX", server.dao.light(id)!!.folder)
        assertTrue(server.dao.sendState(id)!!.startedAt != null)
        assertFalse("asked too soon", account.deliver(id))
        assertEquals(1, cutting.messages)
        cutting.close()
    }

    /** The message went out but the copy in Sent could not be made (or there is no such folder): it must not vanish. */
    @Test
    fun aSentMessageIsNeverWithoutACopy() = runBlocking {
        server.web.withStore { it.getFolder("Sent").delete(true) }
        val account = server.account()
        account.refresh()
        assertTrue(account.send(mail("important")).second)
        assertEquals("important", received { it.subject })
        assertEquals(listOf("important"), server.on(Folder.SENT))
    }

    @Test
    fun theNameChosenInSettingsIsUsed() = runBlocking {
        server.account().refresh()
        val named = ImapMailRepository(
            MailServer.ACCOUNT, ImapClient(server.config), server.dao, kotlinx.coroutines.GlobalScope, server.files,
            marks = server.marks, copyPause = 1, senderName = { "Aña \"la jefa\"" },
        )
        assertTrue(named.send(mail()).second)
        received { m -> assertEquals("Aña \"la jefa\"", (m.from.single() as javax.mail.internet.InternetAddress).personal) }
        assertFalse(Outbox.holds(1))
    }
}
