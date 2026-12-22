package com.cemail.app

import com.cemail.app.data.gmail.AttachmentFinder
import com.cemail.app.data.gmail.AttachmentInfo
import com.cemail.app.data.gmail.GmailMessage
import com.cemail.app.data.gmail.MessagePart
import com.cemail.app.data.gmail.PartBody
import com.cemail.app.data.mail.AttachmentCache
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentCacheTest {
    private val root: File = createTempDirectory("attachments").toFile()
    @After fun close() { root.deleteRecursively() }

    private fun part(id: String, name: String) = MessagePart("image/png", name, body = PartBody(3, attachmentId = id))

    @Test
    fun twoFilesWithTheSameNameAreNotMixedUp() = runTest {
        val message = GmailMessage("m", payload = MessagePart("multipart/mixed", parts = listOf(part("x", "image.png"), part("y", "image.png"))))
        val found = AttachmentFinder.find(message)
        assertEquals(listOf(0, 1), found.map { it.position })
        val dir = File(root, "a/m")
        val files = found.map { a -> AttachmentCache.file(dir, a) { a.attachmentId.toByteArray() }!! }
        assertEquals(listOf("x", "y"), files.map { it.readText() })
        assertEquals(listOf("image.png", "image.png"), files.map { it.name })
        assertEquals("already here", "x", AttachmentCache.file(dir, found[0]) { error("downloaded again") }!!.readText())
    }

    @Test
    fun aDownloadThatFailedLeavesNoFile() = runTest {
        val a = AttachmentInfo("x", "a.pdf", "application/pdf", 3)
        assertNull(AttachmentCache.file(File(root, "a/m"), a) { null })
        assertFalse(AttachmentCache.place(File(root, "a/m"), a).exists())
    }

    @Test
    fun oldDownloadsAndThoseOfRemovedAccountsGo() {
        val day = 24L * 60 * 60 * 1000
        val now = System.currentTimeMillis()
        fun file(path: String, days: Int) = File(root, path).apply { parentFile!!.mkdirs(); writeText("x"); setLastModified(now - days * day) }
        val old = file("ms1/m1/0/a.pdf", 31)
        val recent = file("ms1/m2/0/a.pdf", 2)
        val picture = file("ms1/inline/m3/0", 40)
        val list = file("ms1/inline/m3/index.v1", 1) // the files of a folder go together or not at all
        val oldMail = file("ms1/eml/old.eml", 31)
        val newMail = file("ms1/eml/new.eml", 1)
        val removed = file("gone/m1/0/a.pdf", 1)
        AttachmentCache.tidy(root, setOf("ms:1"), now)
        assertEquals(listOf(false, true, true, true, false, true, false), listOf(old, recent, picture, list, oldMail, newMail, removed).map { it.exists() })
        assertFalse(File(root, "gone").exists())
        assertTrue(File(root, "ms1").exists())
    }
}
