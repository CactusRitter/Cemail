package com.cemail.app.data.mail

import com.ce.kit.log.AppLog
import com.cemail.app.data.db.MessageDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Takes the drafts written on the phone to an account's server (Gmail, Microsoft), one at a time. One that could not go
 * (there was no connection) is noted in [Outbox] and goes with the next sync: otherwise it was only on this phone until it
 * was saved again, and another device showed the old text or nothing.
 */
internal class DraftUploads(
    private val dao: MessageDao,
    private val accountId: String,
    private val load: suspend (Long) -> Mail?,
    /** Saves a draft on the server, in place of the copy it had there ([before]). */
    private val upload: suspend (mail: Mail, before: String?) -> Copy,
) {
    /** The copy that is now on the server, the [old] one that is still there, if any, and how to [drop] one. */
    class Copy(val id: String?, val old: String? = null, val drop: suspend (String) -> Unit)

    private val lock = Mutex()

    /** The draft [localId] was saved just now, in place of the one whose copy on the server is [before]. */
    suspend fun first(localId: Long, mail: Mail, before: String?) = lock.withLock {
        // Not tied to its old copy yet: that one is about to go, and a sync at this moment would take the draft with it.
        if (!send(localId, mail, before) && before != null) dao.linkDraft(localId, accountId, before)
    }

    /** The ones the server still lacks. If one is on its way now, the others wait for the next sync. */
    suspend fun owed() {
        if (!lock.tryLock()) return
        try { sendOwed() } finally { lock.unlock() }
    }

    private suspend fun sendOwed() {
        for (draft in dao.drafts(accountId)) {
            if (draft.remoteId != null && !Outbox.owes(draft.localId)) continue
            val kept = if (Outbox.holds(draft.localId)) Outbox.load(draft.localId) else null
            // A message that could not be sent: it opens again just as it was written, which only this phone can do.
            if (kept?.editable != null) continue
            val mail = load(draft.localId) ?: continue
            val whole = mail.copy(outgoing = kept?.attachments.orEmpty(), outgoingImages = kept?.images.orEmpty(), outgoingHtml = mail.bodyHtml?.takeIf { it.isNotBlank() })
            // Never without its files: the server's copy may be the one that has them.
            if (mail.hasAttachment && whole.outgoing.isEmpty()) continue
            if (!send(draft.localId, whole, draft.remoteId ?: Outbox.owedInPlaceOf(draft.localId)) && offline) break
        }
    }

    /** Whether the last failure was of the connection (the others would fail too) and not of that draft. */
    private var offline = false

    private suspend fun send(localId: Long, mail: Mail, before: String?): Boolean {
        try {
            val copy = upload(mail, before)
            if (copy.id != null) {
                // If it was sent, thrown away or saved again in the meantime, this copy is one too many.
                if (dao.linkDraft(localId, accountId, copy.id)) Outbox.delete(localId) else copy.drop(copy.id)
            }
            copy.old?.let { copy.drop(it) }
            AppLog.i("draft", "saved on the server${if (before != null) " (old copy replaced)" else ""}")
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            offline = e is java.io.IOException && e !is com.cemail.app.data.gmail.GmailHttpException
            AppLog.e("draft", "could not save on the server, kept on the phone", e)
            return false
        }
    }
}
