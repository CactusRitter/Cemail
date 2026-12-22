package com.cemail.app

import com.cemail.app.data.gmail.OutAttachment
import com.cemail.app.data.mail.DemoMailRepository
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.MailRepository
import com.cemail.app.data.mail.Outbox
import com.cemail.app.ui.mail.ComposeCopy
import com.cemail.app.ui.mail.Draft
import com.cemail.app.ui.mail.DraftJson
import com.cemail.app.ui.mail.MailViewModel
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What the user is writing is always somewhere besides the memory of the app. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeKeepingTest {
    private val root: File = createTempDirectory("compose").toFile()
    private val copy = File(root, "compose")

    /** The demo store, counting what is saved and with an Outbox that may not give a message back. */
    private class Store(val demo: DemoMailRepository = DemoMailRepository(emptyList())) : MailRepository by demo {
        val saved = mutableListOf<Mail>()
        var onItsWay = false
        var full: Boolean = false
        override suspend fun saveDraft(mail: Mail, replacing: Long?) {
            if (full) throw java.io.IOException("no space left")
            saved += mail
            demo.saveDraft(mail, replacing)
        }
        override suspend fun takeBack(id: Long) = !onItsWay
        override suspend fun schedule(mail: Mail, at: Long): Long = 77L.also { saved += mail }
    }

    @Before
    fun open() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        appStarts()
    }

    @After
    fun close() {
        ComposeCopy.init(null)
        Dispatchers.resetMain()
        root.deleteRecursively()
    }

    /** A new process: nothing in memory, the files are there. */
    private fun appStarts() {
        ComposeCopy.init(copy)
        Outbox.init(File(root, "outbox"))
    }

    private fun TestScope.screen(store: Store) = MailViewModel(store).also { vm -> backgroundScope.launch { vm.state.collect { } } }

    /** Files are written in other threads, in real time. */
    private suspend fun until(what: () -> Boolean) = withContext(Dispatchers.Default) { withTimeout(10_000) { while (!what()) delay(10) } }

    private val reply = Draft(
        to = "ana@example.com, ", subject = "Re: Plan", body = "Hola", html = "<b>Hola</b>", signed = true, signatureHtml = "<i>César</i>",
        quoteMark = "1-ab", quoteHtml = "<p>original</p>", quoteCss = "p{}", quoteHeader = "Ana:", quoteText = "> original",
        attachments = listOf(OutAttachment("plan.pdf", "application/pdf", byteArrayOf(1, 2, 3))), fromAccountId = "a", inReplyTo = "<1@x>",
    )

    @Test
    fun whatWasBeingWrittenComesBackAfterAndroidEndsTheApp() = runTest {
        val vm = screen(Store())
        assertFalse(vm.recoverDraft("me@example.com"))
        vm.newDraft(reply)
        vm.keepCopy().join()
        vm.editDraft { it.copy(body = "Hola Ana") }
        vm.keepCopy().join()

        appStarts()
        val store = Store()
        val after = screen(store)
        assertTrue(after.recoverDraft("me@example.com"))
        val back = after.state.first { it.draft != null }.draft!!
        assertEquals(reply.copy(body = "Hola Ana"), back.copy(attachments = reply.attachments))
        assertEquals(listOf(1.toByte(), 2, 3), back.attachments.single().bytes.toList())
        assertFalse("once", after.recoverDraft("me@example.com"))
        assertTrue("nothing goes to the server by itself", store.saved.isEmpty())

        after.closeCompose("me@example.com")
        until { !copy.exists() }
        assertEquals(1, store.saved.size)
        appStarts()
        assertFalse(screen(store).recoverDraft("me@example.com"))
    }

    @Test
    fun aMessageThatCannotBeStoredStaysOnTheScreen() = runTest {
        val store = Store().apply { full = true }
        val vm = screen(store)
        vm.newDraft(reply)
        vm.closeCompose("me@example.com")
        assertEquals("Hola", vm.state.first { it.draft != null }.draft!!.body)
        assertTrue(vm.writing)
    }

    @Test
    fun aScheduledMessageOpensJustAsItWasWritten() = runTest {
        val store = Store()
        val vm = screen(store)
        vm.newDraft(reply.copy(body = "x".repeat(5_000)))
        vm.send("me@example.com", at = 9_999)
        val mail = store.saved.single()
        assertTrue("it goes out with the signature and the quote", "César" in mail.outgoingHtml!! && "original" in mail.outgoingHtml!!)
        Outbox.save(77, mail.outgoing, mail.outgoingImages, mail.editable)
        // The list only has its first 2,000 letters and no HTML.
        vm.editDraft(mail.copy(id = 77, folder = Folder.OUTBOX, body = mail.body.take(2_000), bodyHtml = null))
        val back = vm.state.first { it.draft != null }.draft!!
        assertEquals(5_000, back.body.length)
        assertEquals(listOf(reply.html, reply.signatureHtml, reply.quoteHtml), listOf(back.html, back.signatureHtml, back.quoteHtml))
        assertEquals(listOf("plan.pdf"), back.attachments.map { it.name })
        assertNull(back.savedId)
    }

    @Test
    fun aMessageOnItsWayIsNotOpenedNorTakenBack() = runTest {
        val store = Store()
        val vm = screen(store)
        vm.newDraft(reply)
        vm.send("me@example.com", undoMillis = 5_000)
        store.onItsWay = true
        vm.undo()
        assertEquals(R.string.undo_send_late, vm.state.first { it.undo?.message == R.string.undo_send_late }.undo!!.message)
        assertFalse(vm.writing)
        val mail = store.saved.single()
        Outbox.save(77, mail.outgoing, mail.outgoingImages, mail.editable)
        vm.editDraft(mail.copy(id = 77, folder = Folder.OUTBOX))
        vm.state.first { it.undo?.message == R.string.outbox_sending }
        assertFalse(vm.writing)
        assertTrue(Outbox.holds(77))
    }

    @Test
    fun anUndoneSendDoesNotThrowAwayWhatWasBegunMeanwhile() = runTest {
        val store = Store()
        val vm = screen(store)
        vm.newDraft(reply)
        vm.send("me@example.com", undoMillis = 5_000)
        vm.newDraft(Draft(to = "b@example.com", body = "otro"))
        vm.undo()
        assertEquals("Hola", vm.state.first { it.draft?.body == "Hola" }.draft!!.body)
        assertEquals("otro", store.saved.last().body)
        assertEquals(Folder.DRAFTS, store.saved.last().folder)
    }

    @Test
    fun aDraftOnlyLookedAtIsLeftAsItIs() = runTest {
        val store = Store()
        store.add(Mail(7, "ana@example.com", "me@example.com", "Plan", "Hola", 0, Folder.DRAFTS, bodyHtml = "<table><tr><td>Hola</td></tr></table>"))
        val vm = screen(store)
        fun open() {
            vm.editDraft(store.demo.mails.value.single())
            // What the editor does when it has the text: it writes it its own way.
            vm.editDraft { it.copy(to = "ana@example.com, ", html = "<p>Hola</p>") }
            vm.editorReady()
        }
        open()
        vm.closeCompose("me@example.com")
        assertTrue(store.saved.isEmpty())
        open()
        vm.editDraft { it.copy(html = "<p>Hola Ana</p>") }
        vm.editorReady() // the screen was made again (the phone went dark, say): this is not how it was opened
        vm.closeCompose("me@example.com")
        assertEquals(1, store.saved.size)
    }

    @Test
    fun aDraftStillToBeReadAgainIsNotOpened() = runTest {
        val vm = screen(Store())
        vm.editDraft(Mail(7, "César", "me@example.com", "Plan", "Hola", 0, Folder.DRAFTS, bodyHtml = null))
        assertFalse(vm.writing)
    }

    @Test
    fun aKeptMessageIsReadBackTheSame() {
        assertEquals(reply.copy(attachments = emptyList()), DraftJson.decode(DraftJson.encode(reply)))
        assertNull(DraftJson.decode("{broken"))
    }
}
