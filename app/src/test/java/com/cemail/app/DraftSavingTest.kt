package com.cemail.app

import com.cemail.app.data.gmail.AttachmentInfo
import com.cemail.app.data.mail.DemoMailRepository
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.MailRepository
import com.cemail.app.ui.mail.Draft
import com.cemail.app.ui.mail.MailViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Saved drafts keep no signature (only a mark of it) and get their attachments back when they are reopened. */
@OptIn(ExperimentalCoroutinesApi::class)
class DraftSavingTest {
    private val signature = "<table><tr><td><b>César</b></td><td><img src=\"data:image/png;base64,iVBORw0KGgo=\"></td></tr></table>"
    private val file = java.io.File.createTempFile("cemail", ".pdf").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
    private val pdf = AttachmentInfo("a1", "plan.pdf", "application/pdf", 3)

    /** The demo store, whose saved draft 7 has one attachment on the "server": listed after [gate], or not at all. */
    private class Store(val listed: List<AttachmentInfo>?, val gate: CompletableDeferred<Unit>, val file: java.io.File, val demo: DemoMailRepository = DemoMailRepository(emptyList())) :
        MailRepository by demo {
        override suspend fun attachmentsOrNull(id: Long): List<AttachmentInfo>? {
            gate.await()
            return listed
        }
        override suspend fun attachmentFile(id: Long, attachment: AttachmentInfo) = file
    }

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() = Dispatchers.resetMain()

    private fun saved(store: Store) = store.demo.mails.value.single { it.folder == Folder.DRAFTS }

    @Test
    fun theSignatureIsNotSavedButPutBack() = runTest {
        val store = Store(emptyList(), CompletableDeferred(Unit), file)
        val vm = MailViewModel(store)
        backgroundScope.launch { vm.state.collect { } }
        vm.newDraft(Draft(to = "ana@example.com", body = "Hola", signed = true, signatureHtml = signature))
        vm.closeCompose("me@example.com")
        val draft = saved(store)
        assertFalse(draft.outgoingHtml!!, "César" in draft.outgoingHtml!! || "César" in draft.body)
        assertTrue(draft.outgoingHtml!!.contains("data-cemail-signature"))
        assertTrue(draft.outgoingImages.isEmpty())

        vm.editDraft(draft.copy(bodyHtml = draft.outgoingHtml))
        val reopened = vm.state.first { it.draft != null }.draft!!
        assertFalse("not signed yet: the compose screen adds the account's signature", reopened.signed)
        assertFalse(reopened.html!!, reopened.html!!.contains("cemail"))
    }

    @Test
    fun aDraftLeftWithoutSignatureStaysWithout() = runTest {
        val store = Store(emptyList(), CompletableDeferred(Unit), file)
        val vm = MailViewModel(store)
        backgroundScope.launch { vm.state.collect { } }
        vm.newDraft(Draft(to = "ana@example.com", body = "Hola", signed = true, signatureHtml = null))
        vm.closeCompose("me@example.com")
        val draft = saved(store)
        vm.editDraft(draft.copy(bodyHtml = draft.outgoingHtml ?: "<p>Hola</p>"))
        assertTrue(vm.state.first { it.draft != null }.draft!!.signed)
    }

    @Test
    fun attachmentsComeBackEvenIfClosedBeforeTheyArrive() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = Store(listOf(pdf), gate, file)
        store.add(Mail(7, "ana@example.com", "me@example.com", "Plan", "Hola", 0, Folder.DRAFTS, hasAttachment = true, bodyHtml = "<p>Hola</p>"))
        val vm = MailViewModel(store)
        backgroundScope.launch { vm.state.collect { } }
        vm.editDraft(store.demo.mails.value.single())
        assertTrue(vm.state.first { it.draft != null }.draft!!.attachmentsPending)
        vm.closeCompose("me@example.com")
        assertEquals(1, store.demo.mails.value.size) // nothing saved yet: it waits for the files
        gate.complete(Unit)
        val draft = saved(store)
        assertEquals(listOf("plan.pdf"), draft.outgoing.map { it.name })
        assertTrue(draft.hasAttachment)
        assertTrue(draft.id != 7L)
    }

    @Test
    fun attachmentsThatCannotBeFetchedKeepTheOldCopy() = runTest {
        val store = Store(null, CompletableDeferred(Unit), file)
        store.add(Mail(7, "ana@example.com", "me@example.com", "Plan", "Hola", 0, Folder.DRAFTS, hasAttachment = true, bodyHtml = "<p>Hola</p>"))
        val vm = MailViewModel(store)
        backgroundScope.launch { vm.state.collect { } }
        vm.editDraft(store.demo.mails.value.single())
        val draft = vm.state.first { it.draft?.attachmentsPending == false }.draft
        assertNotNull(draft)
        assertTrue(draft!!.attachmentsMissing)
        vm.closeCompose("me@example.com")
        assertEquals(2, store.demo.mails.value.size)
        assertTrue(store.demo.mails.value.any { it.id == 7L })
    }
}
