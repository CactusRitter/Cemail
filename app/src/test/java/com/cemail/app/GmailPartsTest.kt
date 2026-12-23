package com.cemail.app

import com.cemail.app.data.gmail.AttachmentFinder
import com.cemail.app.data.gmail.GmailMessage
import com.cemail.app.data.gmail.GmailParser
import com.cemail.app.data.gmail.Header
import com.cemail.app.data.gmail.MessagePart
import com.cemail.app.data.gmail.MimeBuilder
import com.cemail.app.data.gmail.PartBody
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The parts of a Gmail message: which ones are its text and which are files. */
class GmailPartsTest {
    private fun text(type: String, text: String) = MessagePart("text/$type", body = PartBody(data = Base64.getUrlEncoder().encodeToString(text.toByteArray())))
    private fun file(type: String, name: String = "", vararg headers: Pair<String, String>, parts: List<MessagePart> = emptyList()) =
        MessagePart(type, name, headers.map { Header(it.first, it.second) }, PartBody(size = 3, attachmentId = "a-$type"), parts)
    private fun multi(type: String, vararg parts: MessagePart) = MessagePart("multipart/$type", parts = parts.toList())
    private fun message(top: MessagePart) = GmailMessage(id = "m", payload = top)
    private fun files(top: MessagePart) = AttachmentFinder.find(message(top)).map { it.filename }

    @Test
    fun theTextAroundAPhotoAndTheOneOfAMailingListAreRead() {
        val photo = file("image/jpeg", "IMG_1.jpeg", "Content-ID" to "<p1>", "Content-Disposition" to "inline")
        val around = multi("mixed", text("plain", "Look:"), photo, text("plain", "Nice!"))
        assertEquals("Look:\nNice!", GmailParser.parse(message(around)).body)
        assertEquals("the text does not show it", listOf("IMG_1.jpeg"), files(around))
        assertTrue(GmailParser.parse(message(around)).hasAttachment)

        val list = GmailParser.parse(message(multi("mixed", multi("alternative", text("plain", "Hi"), text("html", "<p>Hi</p>")), text("plain", "Leave <here>"))))
        assertEquals("Hi\nLeave <here>", list.body)
        assertEquals("<p>Hi</p><div>Leave &lt;here&gt;</div>", list.html)
    }

    @Test
    fun aPictureOfTheTextIsNotAFile() {
        val logo = file("image/png", "logo.png", "Content-ID" to "<logo@x>")
        val signed = multi("related", text("html", "<img src=\"cid:logo@x\">"), logo)
        assertTrue(files(signed).isEmpty())
        assertFalse("nor a clip in the list", GmailParser.parse(message(signed)).hasAttachment)
        val sent = file("image/png", "logo.png", "Content-ID" to "<logo@x>", "Content-Disposition" to "attachment; filename=logo.png")
        assertEquals(listOf("logo.png"), files(multi("related", text("html", "<img src=\"cid:logo@x\">"), sent)))
    }

    @Test
    fun aMessageInsideAnotherIsAFileAndNotItsText() {
        val inside = MessagePart("multipart/mixed", headers = listOf(Header("Subject", "=?UTF-8?Q?El_a=C3=B1o?=")), parts = listOf(text("plain", "old text"), file("application/pdf", "old.pdf")))
        val top = multi("mixed", text("plain", "See below"), file("message/rfc822", parts = listOf(inside)))
        assertEquals("See below", GmailParser.parse(message(top)).body)
        assertEquals(listOf("El año.eml"), files(top))
        // Gmail does not offer it as a file: at least it is read.
        val bare = multi("mixed", text("plain", "See below"), MessagePart("message/rfc822", parts = listOf(inside)))
        assertEquals("See below\nold text", GmailParser.parse(message(bare)).body)
        assertEquals(listOf("old.pdf"), files(bare))
    }

    @Test
    fun aFileWithoutANameGetsOne() {
        assertEquals(listOf("attachment.pdf", "attachment.jpg", "attachment"), files(multi("mixed",
            file("application/pdf", "", "Content-Disposition" to "attachment"), file("image/jpeg", "", "Content-Disposition" to "attachment"),
            file("application/x-something", "", "Content-Disposition" to "attachment"),
        )))
    }

    @Test
    fun theHeadersAreCutIntoShortLines() {
        val people = (1..200).joinToString(", ") { "p$it@example.com" }
        val raw = String(MimeBuilder.build(people, "Año 🎉 ".repeat(100), "x", references = (1..100).joinToString(" ") { "<$it@example.com>" }))
        val headers = raw.substringBefore("\r\n\r\n").split("\r\n")
        assertTrue(headers.all { it.length <= 78 })
        assertTrue("a line that goes on starts with a space", headers.all { it.startsWith(" ") || Regex("^[A-Za-z-]+: ").containsMatchIn(it) })
        val joined = raw.substringBefore("\r\n\r\n").replace("\r\n ", " ").split("\r\n")
        assertEquals("To: $people", joined.first { it.startsWith("To:") })
        assertEquals("Año 🎉 ".repeat(100), GmailParser.decodeWords(joined.first { it.startsWith("Subject:") }.removePrefix("Subject: ")))
        assertEquals("Subject: Hello  there", MimeBuilder.folded("Subject: Hello  there"))
        assertEquals("nothing to cut it at", "X: " + "a".repeat(200), MimeBuilder.folded("X: " + "a".repeat(200)))
    }
}
