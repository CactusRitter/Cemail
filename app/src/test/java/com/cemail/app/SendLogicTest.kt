package com.cemail.app

import com.cemail.app.data.gmail.GmailHttpException
import com.cemail.app.data.gmail.MimeBuilder
import com.cemail.app.data.mail.NotSentException
import com.cemail.app.data.mail.Outbox
import com.cemail.app.data.mail.SendFailure
import com.cemail.app.data.mail.SendStep
import com.cemail.app.data.mail.newMessageId
import com.cemail.app.data.mail.sendFailureOf
import com.cemail.app.data.mail.stepAfter
import com.cemail.app.data.mail.stepAfterAsking
import com.sun.mail.smtp.SMTPSendFailedException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.mail.MessagingException
import javax.mail.SendFailedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SendLogicTest {
    private fun smtp(code: Int) = SMTPSendFailedException(".", code, "", null, emptyArray(), emptyArray(), emptyArray())

    private fun check(expected: SendFailure, vararg errors: Throwable) =
        errors.forEach { assertEquals(it.toString(), expected, sendFailureOf(it)) }

    @Test
    fun onlyWhatSurelyDidNotLeaveCountsAsNotSent() {
        check(
            SendFailure.NOT_SENT,
            NotSentException(IOException("x")), java.net.UnknownHostException("x"), java.net.ConnectException("x"),
            SocketTimeoutException("failed to connect to graph.microsoft.com/20.20.41.160 (port 443) after 15000ms"),
            GmailHttpException(401, "not signed in"), GmailHttpException(429, "busy"), smtp(451), IllegalStateException("while building it"),
        )
        check(
            SendFailure.UNSURE,
            SocketTimeoutException("timeout"), IOException("unexpected end of stream"), java.net.SocketException("Connection reset"),
            GmailHttpException(503, "down"), MessagingException("Exception reading response", IOException("x")), smtp(-1),
        )
        check(
            SendFailure.REFUSED,
            GmailHttpException(400, "Invalid To header"), GmailHttpException(413, "too big"), smtp(552), SendFailedException("Invalid Addresses"),
        )
    }

    @Test
    fun whatToDoAfterAFailure() {
        val limit = Outbox.GIVE_UP_MILLIS
        assertEquals(SendStep.RETRY, stepAfter(SendFailure.NOT_SENT, firstTryAt = 100, now = 100))
        assertEquals(SendStep.RETRY, stepAfter(SendFailure.NOT_SENT, 100, 100 + limit - 1))
        assertEquals(SendStep.DRAFT_FAILED, stepAfter(SendFailure.NOT_SENT, 100, 100 + limit))
        assertEquals(SendStep.DRAFT_FAILED, stepAfter(SendFailure.REFUSED, 100, 100))
        assertEquals("never simply again", SendStep.CHECK_LATER, stepAfter(SendFailure.UNSURE, 100, 100 + limit))
    }

    @Test
    fun whatToDoAfterAskingTheServer() {
        val late = 100 + Outbox.GIVE_UP_MILLIS
        assertEquals(SendStep.SENT, stepAfterAsking(answered = true, found = true, firstTryAt = 100, now = late))
        assertEquals(SendStep.SEND, stepAfterAsking(true, false, 100, 200))
        assertEquals(SendStep.DRAFT_UNSURE, stepAfterAsking(true, null, 100, 200))
        assertEquals(SendStep.CHECK_LATER, stepAfterAsking(false, null, 100, 200))
        assertEquals(SendStep.DRAFT_UNSURE, stepAfterAsking(false, null, 100, late))
    }

    @Test
    fun theMessageCarriesItsOwnId() {
        val id = newMessageId("ana@example.com")
        assertTrue(id, Regex("<[0-9a-f-]{36}@example\\.com>").matches(id))
        assertNotEquals(id, newMessageId("ana@example.com"))
        assertTrue(newMessageId(null).endsWith("@cemail.app>"))
        val raw = String(MimeBuilder.build("b@example.com", "s", "t", messageId = id))
        assertTrue(raw.contains("\r\nMessage-ID: $id\r\n") && raw.contains("\r\n${MimeBuilder.SEND_HEADER}: $id\r\n"))
        assertTrue("Message-ID" !in String(MimeBuilder.build("b@example.com", "s", "t")))
    }
}
