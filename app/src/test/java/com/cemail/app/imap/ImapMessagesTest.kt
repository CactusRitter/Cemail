package com.cemail.app.imap

import com.cemail.app.data.imap.ImapClient
import com.cemail.app.data.mail.Folder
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

/** What is read of a message on an IMAP server: well written, badly written and with files. */
@RunWith(RobolectricTestRunner::class)
class ImapMessagesTest {
    private val server = MailServer()
    @After fun close() = server.close()

    private fun mixed(subject: String, vararg parts: String) =
        "From: Leo <leo@example.com>\nTo: ana@example.com\nSubject: $subject\nMIME-Version: 1.0\nContent-Type: multipart/mixed; boundary=\"b\"\n\n" +
            parts.joinToString("") { "--b\n$it\n" } + "--b--\n"

    private val text = "Content-Type: text/plain; charset=UTF-8\n\nHello"

    /** One message written badly must not leave the folder without the others. */
    @Test
    fun strangeMessagesDoNotStopTheRest() = runBlocking {
        server.mail("before")
        server.put("Subject: no sender nor date\n\nx")
        server.put("From: =?UTF-8?Q?broken\nTo: <<>>, @, \"a\nSubject: bad addresses\nDate: yesterday\n\nx")
        server.put("From: undisclosed-recipients:;\nSubject: a group\n\nx")
        server.put("From: leo@example.com\nSubject: unknown letters\nContent-Type: text/plain; charset=klingon-8\n\nHello")
        server.put("From: leo@example.com\nSubject: unknown encoding\nContent-Type: text/plain\nContent-Transfer-Encoding: rot13\n\nHello")
        server.put("From: leo@example.com\nSubject: bad type\nContent-Type: whatever\n\nHello")
        server.put("From: leo@example.com\nSubject: never ends\nMIME-Version: 1.0\nContent-Type: multipart/mixed; boundary=\"b\"\n\n--b\nContent-Type: text/plain\n\nHello")
        server.put("From: leo@example.com\nSubject: no boundary\nMIME-Version: 1.0\nContent-Type: multipart/mixed\n\nHello")
        server.put("From: leo@example.com\nSubject: bad base64\nContent-Type: text/plain\nContent-Transfer-Encoding: base64\n\n!!!SGVsbG8=!!!")
        server.putBytes("From: leo@example.com\r\nSubject: old letters\r\nContent-Type: text/plain; charset=iso-8859-1\r\n\r\naño".toByteArray(Charsets.ISO_8859_1))
        server.put("From: leo@example.com\nSubject:\n\n")
        server.mail("after")
        assertTrue(server.account().refresh())
        assertEquals(server.at("INBOX") { it.messageCount }, server.rows().size)
        assertEquals("Hello", server.row("unknown letters").let { text(it.localId) })
        assertEquals("año", text(server.row("old letters").localId))
        assertEquals("Hello", text(server.row("never ends").localId))
        assertEquals("Hello", text(server.row("before").localId))
    }

    private suspend fun text(id: Long) = server.account().full(id)!!.body.trim()

    @Test
    fun namesAndSubjectsAreDecoded() = runBlocking {
        server.put(
            "From: =?ISO-8859-1?Q?Jos=E9_P=E9rez?= <jose@example.com>\nTo: ana@example.com\n" +
                "Subject: =?UTF-8?B?wqFGZWxpeiA=?=\n =?UTF-8?B?YcOxbyE=?=\nDate: Tue, 22 Dec 2026 10:00:00 +0100\n\nx",
        )
        server.account().refresh()
        val row = server.rows().single()
        assertEquals("José Pérez", row.senderName)
        assertEquals("jose@example.com", row.senderEmail)
        assertEquals("¡Feliz año!", row.subject)
    }

    @Test
    fun aMessageOnlyInHtmlHasItsTextToo() = runBlocking {
        server.put("From: leo@example.com\nSubject: html\nContent-Type: text/html; charset=UTF-8\n\n<p>Hola <b>Ana</b></p><p>Adiós</p>")
        server.account().refresh()
        val mail = server.account().full(server.row("html").localId)!!
        assertEquals("Hola Ana\nAdiós", mail.body)
        assertTrue(mail.bodyHtml!!.contains("<b>Ana</b>"))
        assertFalse(mail.hasAttachment)
    }

    @Test
    fun theFilesOfAMessageAreListedAndOpened() = runBlocking {
        server.put(mixed("files", text,
            "Content-Type: application/pdf; name=\"=?UTF-8?Q?a=C3=B1o.pdf?=\"\nContent-Disposition: attachment; filename=\"=?UTF-8?Q?a=C3=B1o.pdf?=\"\nContent-Transfer-Encoding: base64\n\nQUJD",
            "Content-Type: application/pdf\nContent-Disposition: attachment; filename*=UTF-8''a%C3%B1o.pdf\nContent-Transfer-Encoding: base64\n\nREVG",
            "Content-Type: text/plain; name=\"notes.txt\"\nContent-Disposition: attachment; filename=\"notes.txt\"\n\nnotes",
        ))
        val account = server.account()
        account.refresh()
        val row = server.row("files")
        assertTrue(row.hasAttachment)
        assertEquals("Hello", text(row.localId))
        val files = account.attachments(row.localId)
        assertEquals(listOf("año.pdf", "año.pdf", "notes.txt"), files.map { it.filename })
        assertEquals(listOf("ABC", "DEF", "notes"), files.map { account.attachmentFile(row.localId, it)!!.readText().trim() })
        // Without a connection: the ones already opened are still there; the list cannot be told, which is not "none".
        val offline = server.account(ImapClient(server.config.copy(imapPort = 1)))
        assertEquals("ABC", offline.attachmentFile(row.localId, files[0])!!.readText())
        assertNull(offline.attachmentsOrNull(row.localId))
    }

    /** Web pages (a bank's, an invoice) and other messages are sent as files too, with a name or without it. */
    @Test
    fun everyKindOfFileIsListed() = runBlocking {
        server.put(mixed("page", text, "Content-Type: text/html; name=\"invoice.html\"\nContent-Disposition: attachment; filename=\"invoice.html\"\n\n<p>12 EUR</p>"))
        server.put(mixed("forwarded", text, "Content-Type: message/rfc822\nContent-Disposition: attachment\n\nFrom: x@example.com\nSubject: The original\n\nold text"))
        server.put(mixed("nameless", text, "Content-Type: application/pdf\nContent-Disposition: attachment\nContent-Transfer-Encoding: base64\n\nQUJD"))
        val account = server.account()
        account.refresh()
        for (subject in listOf("page", "forwarded", "nameless")) {
            val row = server.row(subject)
            assertTrue("$subject has a file", row.hasAttachment)
            assertEquals("the text of $subject", "Hello", text(row.localId))
            val file = account.attachments(row.localId).singleOrNull() ?: throw AssertionError("$subject: its file is not in the list")
            assertTrue(subject, file.filename.isNotBlank())
            val content = account.attachmentFile(row.localId, file)!!.readText()
            assertTrue("$subject: $content", content.contains(when (subject) { "page" -> "12 EUR"; "forwarded" -> "old text"; else -> "ABC" }))
        }
        assertEquals("The original.eml", account.attachments(server.row("forwarded").localId).single().filename)
    }

    @Test
    fun thePicturesInTheTextAreNotFiles() = runBlocking {
        server.put(
            "From: leo@example.com\nSubject: picture\nMIME-Version: 1.0\nContent-Type: multipart/related; boundary=\"b\"\n\n" +
                "--b\nContent-Type: text/html\n\n<img src=\"cid:logo@x\">\n--b\nContent-Type: image/png; name=\"logo.png\"\nContent-ID: <logo@x>\nContent-Disposition: inline; filename=\"logo.png\"\nContent-Transfer-Encoding: base64\n\nQUJD\n--b--\n",
        )
        val account = server.account()
        account.refresh()
        val row = server.row("picture")
        assertFalse(row.hasAttachment)
        assertTrue(account.attachments(row.localId).isEmpty())
        assertEquals(mapOf("logo@x" to "data:image/png;base64,QUJD"), account.inlineImages(row.localId))
        // Kept on the phone: they show without a connection too.
        assertEquals(1, server.account(ImapClient(server.config.copy(imapPort = 1))).inlineImages(row.localId).size)
    }

    /** An iPhone puts a photo in the middle of the text, and a mailing list adds its own text at the end. */
    @Test
    fun theWholeTextIsReadNotOnlyItsFirstPart() = runBlocking {
        val photo = "Content-Type: image/jpeg; name=\"IMG_1.jpeg\"\nContent-ID: <photo-1>\nContent-Disposition: inline; filename=\"IMG_1.jpeg\"\nContent-Transfer-Encoding: base64\n\nQUJD"
        server.put(mixed("photo", "Content-Type: text/plain; charset=UTF-8\n\nLook:", photo, "Content-Type: text/plain; charset=UTF-8\n\nNice, isn't it?"))
        server.put(mixed("list",
            "Content-Type: multipart/alternative; boundary=\"a\"\n\n--a\nContent-Type: text/plain\n\nHello\n--a\nContent-Type: text/html\n\n<p>Hello</p>\n--a--",
            "Content-Type: text/plain; charset=UTF-8\n\nTo leave the list, write to us",
        ))
        val account = server.account()
        account.refresh()
        val photoId = server.row("photo").localId
        assertEquals("Look:\nNice, isn't it?", text(photoId))
        assertTrue("the photo is not in the text: it is a file", server.row("photo").hasAttachment)
        assertEquals(listOf("IMG_1.jpeg"), account.attachments(photoId).map { it.filename })
        val list = account.full(server.row("list").localId)!!
        assertEquals("Hello\nTo leave the list, write to us", list.body)
        assertTrue(list.bodyHtml!!, list.bodyHtml!!.contains("<p>Hello</p>") && list.bodyHtml!!.contains("To leave the list"))
        assertFalse(server.row("list").hasAttachment)
    }

    @Test
    fun aReplyKnowsWhoAndWhat() = runBlocking {
        server.put(
            "From: Leo <leo@example.com>\nTo: ana@example.com, Eva <eva@example.com>\nCc: sam@example.com\nReply-To: list@example.com\n" +
                "Message-ID: <2@x>\nReferences: <0@x>\n <1@x>\nList-Unsubscribe: <https://example.com/out>,\n <mailto:out@example.com>\nList-Unsubscribe-Post: List-Unsubscribe=One-Click\nList-Id: <l.example.com>\nSubject: list\n\nx",
        )
        server.mail("personal")
        val account = server.account()
        account.refresh()
        val (info, me) = account.replyInfo(server.row("list").localId)!!
        assertEquals("<2@x>", info.messageId)
        assertEquals("<0@x> <1@x>", info.references!!.replace(Regex("\\s+"), " "))
        assertEquals(listOf("list@example.com"), info.replyTo)
        assertEquals(listOf("ana@example.com", "eva@example.com"), info.to)
        assertEquals(listOf("sam@example.com"), info.cc)
        assertEquals("ana@example.com", me)
        assertTrue(account.isMailingList(server.row("list").localId)!!)
        assertFalse(account.isMailingList(server.row("personal").localId)!!)
        assertTrue(account.unsubscribeInfo(server.row("list").localId) != null)
        assertNull(account.unsubscribeInfo(server.row("personal").localId))
        assertNull(server.account(ImapClient(server.config.copy(imapPort = 1))).isMailingList(server.row("list").localId))
    }

    @Test
    fun theMessageAsAFileIsTheOneOnTheServer() = runBlocking {
        server.mail("as it is", body = "año")
        val account = server.account()
        account.refresh()
        val file = account.emlFile(server.row("as it is").localId)!!
        assertEquals("as it is.eml", file.name)
        val raw = server.at("INBOX") { f -> server.web.raw(f, f.getUID(f.messages.single()))!! }
        assertArrayEquals(raw, file.readBytes())
    }

    @Test
    fun anInvitationIsFound() = runBlocking {
        val ics = "BEGIN:VCALENDAR\nMETHOD:REQUEST\nBEGIN:VEVENT\nUID:1\nSUMMARY:Cena\nEND:VEVENT\nEND:VCALENDAR"
        server.put(mixed("dinner", text, "Content-Type: text/calendar; method=REQUEST; charset=UTF-8\n\n$ics"))
        val account = server.account()
        account.refresh()
        assertTrue(account.calendarTexts(server.row("dinner").localId).single().contains("SUMMARY:Cena"))
    }

    /** A very long message (a newsletter of several megabytes) is cut, not lost, and does not break the list. */
    @Test
    fun aHugeMessageIsRead() = runBlocking {
        server.mail("huge", body = ("palabra ".repeat(12) + "\n").repeat(40_000))
        server.mail("normal")
        val account = server.account()
        account.refresh()
        assertEquals(2, account.loaded().size.coerceAtLeast(server.rows().size))
        assertTrue(account.full(server.row("huge").localId)!!.body.length > 300_000)
        assertEquals(listOf("huge", "normal"), server.on(Folder.INBOX))
    }
}
