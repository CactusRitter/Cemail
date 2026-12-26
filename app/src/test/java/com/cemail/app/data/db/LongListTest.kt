package com.cemail.app.data.db

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A list too long for one of Android's 2 MB windows, read while the sync takes messages away. */
@RunWith(RobolectricTestRunner::class)
class LongListTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    // In a file, as in the phone: in memory everything goes through one connection and nothing can happen in between.
    private val database = Room.databaseBuilder(context, CemailDatabase::class.java, "long.db").build()
    private val dao = database.messages()

    @After fun close() { database.close(); context.deleteDatabase("long.db") }

    private fun message(i: Int) = MessageEntity(
        accountId = "a", remoteId = "r$i", folder = "INBOX", senderName = "Ana", senderEmail = "ana@example.com", subject = "Subject $i",
        body = "x".repeat(4_000), timeMillis = i.toLong(), read = true, starred = false, pinned = false, snoozedUntil = null, hasAttachment = false,
    )

    private suspend fun bring(count: Int) = database.withTransaction { repeat(count) { dao.insert(message(it)) } }

    @Test fun messagesTakenAwayMeanwhileDoNotBreakTheList() = runBlocking {
        bring(1_500)
        val done = AtomicBoolean(false)
        // The sync, on its own: takes messages away and brings them back.
        val sync = launch(Dispatchers.IO) {
            while (!done.get()) {
                dao.deleteRemotes("a", List(400) { "r$it" })
                bring(400)
            }
        }
        try {
            repeat(60) {
                val size = dao.observe("a").first().size
                assertTrue("$size messages", size == 1_500 || size == 1_100)
            }
        } finally {
            done.set(true)
            sync.join()
        }
    }
}
