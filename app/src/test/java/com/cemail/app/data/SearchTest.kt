package com.cemail.app.data

import com.cemail.app.Phone
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.mail.ftsQuery
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The full-text search with the real database: whatever is typed, it finds what is written and it never breaks. */
@RunWith(RobolectricTestRunner::class)
class SearchTest {
    private val phone = Phone("a")
    @After fun close() = phone.close()

    private fun mail(subject: String, body: String, account: String = "a") = runBlocking {
        phone.dao.insert(
            MessageEntity(
                accountId = account, remoteId = "$account-$subject", folder = "INBOX", senderName = "Ana López", senderEmail = "ana.lopez@example.com", subject = subject,
                body = "x ".repeat(1500) + body, timeMillis = 1, read = false, starred = false, pinned = false, snoozedUntil = null, hasAttachment = false,
            ),
        )
    }

    private fun found(query: String): List<String> = runBlocking {
        val ids = ftsQuery(query)?.let { phone.dao.searchIds("a", it) }.orEmpty()
        ids.map { phone.dao.light(it)!!.subject }.sorted()
    }

    /** Far into the message, where the list on screen does not reach: only this search can find it. */
    @Test
    fun wordsWithSignsInThemAreFound() {
        mail("virus", "the covid-19 rules")
        mail("music", "AC/DC live, don't miss it at 20:30")
        mail("address", "write to eva@example.org")
        mail("price", "it is 1.250,50 EUR (3.5 %)")
        assertEquals(listOf("virus"), found("covid-19"))
        assertEquals(listOf("music"), found("AC/DC"))
        assertEquals(listOf("music"), found("don't"))
        assertEquals(listOf("music"), found("20:30"))
        assertEquals(listOf("address"), found("eva@example.org"))
        assertEquals(listOf("price"), found("1.250,50"))
        assertEquals(listOf("price"), found("3.5"))
        assertEquals("by the sender too", listOf("address", "music", "price", "virus"), found("ana.lopez@example.com"))
    }

    @Test
    fun accentsAndCapitalsDoNotMatter() {
        mail("song", "la CANCIÓN del pingüino, en la Straße")
        assertEquals(listOf("song"), found("cancion"))
        assertEquals(listOf("song"), found("Canción pinguino"))
        assertEquals(listOf("song"), found("straße"))
        assertEquals("the start of a word is enough", listOf("song"), found("canc ping"))
        assertEquals(emptyList<String>(), found("cancion perro"))
    }

    @Test
    fun nothingThatIsTypedBreaksIt() {
        mail("logic", "this or that and not those near here")
        for (typed in listOf("OR", "AND", "NOT", "NEAR", "or OR or", "(", "\"", "'", "*", "^", "-", "a -b", "\"open", "x:", "NEAR/2", ") (", "🎉", "%", "\\")) found(typed)
        assertEquals(listOf("logic"), found("or"))
        assertEquals(listOf("logic"), found("NOT those"))
        assertEquals("no operator: a word and two dots", listOf("logic"), found("near: here"))
    }

    /** The list itself filters by these. */
    @Test
    fun gmailWordsAreLeftToTheList() {
        for (typed in listOf("from:ana factura", "is:unread", "has:attachment", "-in:inbox")) assertNull(typed, ftsQuery(typed))
    }

    @Test
    fun onlyTheAccountThatAsks() {
        mail("mine", "secret")
        mail("theirs", "secret", account = "b")
        assertEquals(listOf("mine"), found("secret"))
    }
}
