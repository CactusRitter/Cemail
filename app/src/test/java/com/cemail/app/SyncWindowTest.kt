package com.cemail.app

import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.mail.nextBatch
import com.cemail.app.data.mail.unlisted
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncWindowTest {
    private fun row(id: String, pinned: Boolean = false, snoozed: Long? = null) = MessageEntity(
        accountId = "a", remoteId = id, folder = "INBOX", senderName = "", senderEmail = "", subject = "", body = "", timeMillis = 1,
        read = true, starred = false, pinned = pinned, snoozedUntil = snoozed, hasAttachment = false,
    )

    @Test
    fun theOnesTheUserMarkedOutliveTheWindow() {
        val cached = listOf(row("new"), row("old"), row("pinned", pinned = true), row("snoozed", snoozed = 99), row("kept"), row("new-pinned", pinned = true))
        val out = unlisted(cached, setOf("new", "new-pinned")) { it.remoteId == "kept" }
        assertEquals(listOf("old"), out.gone.map { it.remoteId })
        assertEquals(listOf("pinned", "snoozed", "kept"), out.toCheck.map { it.remoteId })
    }

    @Test
    fun everyoneGetsATurn() {
        val ids = listOf("e", "a", "c", "b", "d")
        assertEquals(listOf("a", "b"), nextBatch(ids, null, 2))
        assertEquals(listOf("c", "d"), nextBatch(ids, "b", 2))
        assertEquals("over the end and round again", listOf("e", "a"), nextBatch(ids, "d", 2))
        assertEquals("the last one is gone meanwhile", listOf("c", "d"), nextBatch(ids, "bb", 2))
        assertEquals(listOf("a", "b"), nextBatch(ids, "z", 2))
        assertEquals(ids.sorted(), nextBatch(ids, "c", 9))
        assertEquals(emptyList<String>(), nextBatch(emptyList(), "c", 9))
    }
}
