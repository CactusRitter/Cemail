package com.cemail.app

import com.cemail.app.data.db.SendState
import com.cemail.app.data.gmail.GmailHttpException
import com.cemail.app.data.gmail.OutAttachment
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.NotSentException
import com.cemail.app.data.mail.Outbox
import com.cemail.app.data.mail.OutboxPost
import com.cemail.app.data.mail.SendProblem
import com.cemail.app.data.mail.deliverOutbox
import com.cemail.app.data.mail.recoverUnsent
import com.cemail.app.data.mail.scheduleOutbox
import com.cemail.app.data.mail.takeBackFromOutbox
import com.cemail.app.data.mail.toMail
import java.io.File
import java.net.SocketTimeoutException
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A message is sent once, never looks sent when it was not, and is never lost. */
class OutboxDeliveryTest {
    private val db = FakeMessageDao()
    private val dao = db.dao
    private val folder: File = createTempDirectory("outbox").toFile()
    private val mail = Mail(
        0, "ana@example.com", "me@example.com", "Plan", "Hola", 0, hasAttachment = true, outgoingHtml = "<b>Hola</b>",
        outgoing = listOf(OutAttachment("plan.pdf", "application/pdf", byteArrayOf(1, 2, 3))), editable = "{}",
    )

    /** Every message that left, with its Message-ID. */
    private val sent = mutableListOf<Pair<Mail, String>>()
    private val problems = mutableListOf<SendProblem>()
    private var onSend: () -> Unit = {}
    private var onServer: Boolean? = false

    private val post = OutboxPost(
        load = { db.rows[it]?.toMail() },
        transmit = { mail, id -> sent += mail to id; onSend() },
        wasSent = { onServer },
        onProblem = { _, problem -> problems += problem },
    )

    @Before fun open() = Outbox.init(folder)
    @After fun close() { folder.deleteRecursively() }

    private suspend fun deliver(id: Long) = deliverOutbox(dao, "a", id, post)

    /** As if the last attempt had been a while ago. */
    private fun anHourLater(id: Long) {
        db.states[id] = db.states.getValue(id).let { s -> s.copy(startedAt = s.startedAt?.minus(HOUR), firstTryAt = s.firstTryAt?.minus(HOUR)) }
    }

    @Test
    fun aSentMessageLeavesNothingBehind() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        assertEquals(5L, db.rows.getValue(id).sendAt)
        assertTrue(deliver(id))
        assertEquals(listOf("plan.pdf"), sent.single().first.outgoing.map { it.name })
        assertEquals("<b>Hola</b>", sent.single().first.outgoingHtml)
        assertTrue(sent.single().second.endsWith("@example.com>"))
        assertTrue(db.rows.isEmpty() && db.states.isEmpty())
        assertFalse(Outbox.holds(id))
        assertFalse(deliver(id))
        assertEquals(1, sent.size)
    }

    @Test
    fun itStaysInTheOutboxWhileItIsBeingSent() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        onSend = { assertEquals(Folder.OUTBOX.name, db.rows.getValue(id).folder) }
        assertTrue(deliver(id))
    }

    @Test
    fun aLostConnectionIsNeverAnsweredBySendingAgainBlindly() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        onSend = { throw SocketTimeoutException("timeout") }
        assertFalse(deliver(id))
        assertEquals(Folder.OUTBOX.name, db.rows.getValue(id).folder)
        assertFalse("nobody can take it back now", dao.takeBackFromOutbox(id, "a"))

        // Asked too soon, the server may still be busy with it.
        assertFalse(deliver(id))
        assertEquals(1, sent.size)

        anHourLater(id)
        onServer = true
        assertTrue(deliver(id))
        assertEquals("the server had it", 1, sent.size)
        assertTrue(db.rows.isEmpty())
    }

    @Test
    fun ifTheServerDoesNotHaveItItIsSentWithTheSameId() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        onSend = { throw java.io.IOException("unexpected end of stream") }
        deliver(id)
        anHourLater(id)
        onSend = {}
        assertTrue(deliver(id))
        assertEquals(2, sent.size)
        assertEquals(sent[0].second, sent[1].second)
    }

    @Test
    fun ifNobodyCanTellItGoesToDraftsWholeAndTheUserIsTold() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        onSend = { throw SocketTimeoutException("timeout") }
        deliver(id)
        anHourLater(id)
        onServer = null
        assertFalse(deliver(id))
        assertEquals(1, sent.size)
        assertEquals(listOf(SendProblem.UNSURE), problems)
        assertEquals(Folder.DRAFTS.name, db.rows.getValue(id).folder)
        assertNull(db.rows.getValue(id).sendAt)
        assertEquals(listOf("plan.pdf"), Outbox.load(id).attachments.map { it.name })
        assertEquals("{}", Outbox.load(id).editable)
    }

    @Test
    fun theAppEndingInTheMiddleIsLikeALostConnection() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        // What the database has when Android ends the process while the message is going out.
        val then = System.currentTimeMillis() - HOUR
        db.states[id] = SendState(id, "<x@example.com>", firstTryAt = then, startedAt = then)
        onServer = true
        assertTrue(deliver(id))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun withoutConnectionItIsTriedForHalfAnHourFromTheFirstAttempt() = runTest {
        // Scheduled for hours ago: the phone had no connection until now.
        val id = dao.scheduleOutbox("a", mail, System.currentTimeMillis() - 5 * HOUR)
        onSend = { throw java.net.UnknownHostException("no address") }
        assertFalse(deliver(id))
        assertEquals(Folder.OUTBOX.name, db.rows.getValue(id).folder)
        assertTrue(db.rows.getValue(id).sendAt!! > System.currentTimeMillis())
        assertTrue(problems.isEmpty())
        assertNull("it did not leave: it can be taken back", db.states.getValue(id).startedAt)

        anHourLater(id)
        assertFalse(deliver(id))
        assertEquals(listOf(SendProblem.FAILED), problems)
        assertEquals(Folder.DRAFTS.name, db.rows.getValue(id).folder)
        assertTrue(Outbox.holds(id))
    }

    @Test
    fun aRefusedMessageIsNotTriedAgain() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        onSend = { throw GmailHttpException(400, "Invalid To header") }
        assertFalse(deliver(id))
        assertEquals(listOf(SendProblem.FAILED), problems)
        assertEquals(Folder.DRAFTS.name, db.rows.getValue(id).folder)
    }

    @Test
    fun itNeverGoesOutWithoutItsAttachments() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        Outbox.delete(id)
        assertFalse(deliver(id))
        assertTrue(sent.isEmpty())
        assertEquals(listOf(SendProblem.FAILED), problems)
    }

    @Test
    fun theSignInFailingMeansItWasNotSent() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        onSend = { throw NotSentException(java.io.IOException("token refresh failed")) }
        assertFalse(deliver(id))
        assertNull(db.states.getValue(id).startedAt)
    }

    @Test
    fun twoWorkersSendItOnce() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        val gate = CompletableDeferred<Unit>()
        val slow = OutboxPost(post.load, { mail, key -> sent += mail to key; gate.await() }, post.wasSent, post.onProblem)
        val first = async { deliverOutbox(dao, "a", id, slow) }
        testScheduler.runCurrent()
        assertFalse(deliver(id))
        assertFalse(dao.takeBackFromOutbox(id, "a"))
        gate.complete(Unit)
        assertTrue(first.await())
        assertEquals(1, sent.size)
    }

    @Test
    fun takenBackItIsNotSent() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        assertFalse("not another account's", dao.takeBackFromOutbox(id, "b"))
        assertTrue(dao.takeBackFromOutbox(id, "a"))
        assertFalse(deliver(id))
        assertTrue(sent.isEmpty() && db.rows.isEmpty())
        assertFalse(Outbox.holds(id))
    }

    @Test
    fun whatAnEarlierVersionLeftInSentGoesBackToDrafts() = runTest {
        val id = dao.scheduleOutbox("a", mail, 5)
        db.rows[id] = db.rows.getValue(id).copy(folder = Folder.SENT.name) // 3.3.0 and before: moved before it was sent
        val real = dao.insert(db.rows.getValue(id).copy(localId = 0, remoteId = "r1"))
        val waiting = dao.scheduleOutbox("a", mail, 9)
        assertEquals(listOf(id), dao.recoverUnsent().map { it.id })
        assertEquals(Folder.DRAFTS.name, db.rows.getValue(id).folder)
        assertEquals(Folder.SENT.name, db.rows.getValue(real).folder)
        assertEquals(9L, db.rows.getValue(waiting).sendAt)
        assertTrue(Outbox.holds(id))
    }

    private companion object {
        const val HOUR = 60L * 60 * 1000
    }
}
