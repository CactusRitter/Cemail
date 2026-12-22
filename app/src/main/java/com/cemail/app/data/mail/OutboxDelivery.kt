package com.cemail.app.data.mail

import com.ce.kit.log.AppLog
import com.cemail.app.data.db.MessageDao
import com.cemail.app.data.db.SendState
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Puts a message in the Outbox: a row with the text, and its attachments in files. Returns the row's id. It gets its time
 * last, when everything is in place: until then nobody sends it.
 */
internal suspend fun MessageDao.scheduleOutbox(accountId: String, mail: Mail, at: Long): Long {
    val id = insert(
        mail.toEntity(accountId, remoteId = null)
            .copy(localId = 0, folder = Folder.OUTBOX.name, timeMillis = at, sendAt = null, read = true),
    )
    Outbox.save(id, mail.outgoing, mail.outgoingImages, mail.editable)
    saveSendState(SendState(id, newMessageId(mail.senderEmail)))
    setSendAt(id, at)
    return id
}

/** Takes a message out of the Outbox, with its files; false if it is already on its way. */
internal suspend fun MessageDao.takeBackFromOutbox(id: Long, accountId: String): Boolean {
    if (id in sendingNow || !takeBack(id, accountId)) return false
    Outbox.delete(id)
    return true
}

/** How one account sends the messages of its Outbox. */
internal class OutboxPost(
    /** The whole message (text and HTML). */
    val load: suspend (id: Long) -> Mail?,
    /** Sends it with that Message-ID; returns only when the server has taken it. */
    val transmit: suspend (mail: Mail, messageId: String) -> Unit,
    /** Whether the server has a sent message with that Message-ID; null if this kind of account cannot be sure. */
    val wasSent: suspend (messageId: String) -> Boolean?,
    /** Tells the user about a message that went back to Drafts. */
    val onProblem: (mail: Mail, problem: SendProblem) -> Unit,
)

/** The messages this process is sending right now (two workers may be told to send the same one). */
private val sendingNow: MutableSet<Long> = ConcurrentHashMap.newKeySet()

/**
 * Sends a message of the Outbox. It stays there until the server has confirmed it, so it never looks sent when it was
 * not. If it fails it is tried again every couple of minutes and, after half an hour, it goes back to Drafts, whole, and
 * the user is told. An attempt that was cut short is never repeated without asking the server first: better a message
 * kept and warned about than one sent twice. Returns true if it was sent.
 */
internal suspend fun deliverOutbox(dao: MessageDao, accountId: String, id: Long, post: OutboxPost): Boolean {
    if (!sendingNow.add(id)) return false
    try {
        // NonCancellable: what is being sent must run to the end, whatever happens to the worker that started it.
        return withContext(NonCancellable) { deliver(dao, accountId, id, post) }
    } finally {
        sendingNow.remove(id)
    }
}

private suspend fun deliver(dao: MessageDao, accountId: String, id: Long, post: OutboxPost): Boolean {
    val row = dao.light(id)?.takeIf { it.accountId == accountId && it.folder == Folder.OUTBOX.name && it.sendAt != null } ?: return false
    val stored = post.load(id)
    if (stored == null) { // the database could not give it now
        dao.setSendAt(id, System.currentTimeMillis() + Outbox.RETRY_MILLIS)
        return false
    }
    // Messages put in the Outbox by an earlier version have no state yet.
    val state = dao.sendState(id) ?: SendState(id, newMessageId(row.senderEmail)).also { dao.saveSendState(it) }

    fun log(what: String) = AppLog.i("outbox", what)
    suspend fun sent(): Boolean {
        dao.finishSending(id)
        Outbox.delete(id)
        return true
    }
    suspend fun follow(step: SendStep): Boolean {
        when (step) {
            SendStep.RETRY -> {
                dao.didNotLeave(id)
                dao.setSendAt(id, System.currentTimeMillis() + Outbox.RETRY_MILLIS)
            }
            SendStep.CHECK_LATER -> dao.setSendAt(id, System.currentTimeMillis() + Outbox.RETRY_MILLIS)
            SendStep.DRAFT_FAILED, SendStep.DRAFT_UNSURE -> {
                dao.backToDrafts(id) // its files stay: it opens with its attachments
                log("back to Drafts (${step.name.lowercase()})")
                post.onProblem(stored, if (step == SendStep.DRAFT_FAILED) SendProblem.FAILED else SendProblem.UNSURE)
            }
            SendStep.SEND, SendStep.SENT -> error("not an outcome of a failure")
        }
        return false
    }

    if (state.startedAt != null) {
        // The server may still be busy with it (the app was closed and opened again at once).
        val askAt = state.startedAt + Outbox.ASK_AFTER_MILLIS
        if (System.currentTimeMillis() in state.startedAt..<askAt) {
            dao.setSendAt(id, askAt)
            return false
        }
        var answered = true
        val found = try {
            post.wasSent(state.messageId)
        } catch (e: Exception) {
            AppLog.e("outbox", "could not ask whether the message was sent", e)
            answered = false
            null
        }
        val step = stepAfterAsking(answered, found, state.firstTryAt ?: state.startedAt, System.currentTimeMillis())
        log("the last attempt was cut short: ${step.name.lowercase()}")
        if (step == SendStep.SENT) return sent()
        if (step != SendStep.SEND) return follow(step)
        dao.didNotLeave(id)
    }

    val kept = if (Outbox.holds(id)) Outbox.load(id) else null
    val mail = stored.copy(
        outgoing = kept?.attachments.orEmpty(), outgoingImages = kept?.images.orEmpty(), outgoingHtml = stored.bodyHtml?.takeIf { it.isNotBlank() },
    )
    // Never without its files: something is wrong with them, and the user has to know.
    if (stored.hasAttachment && mail.outgoing.isEmpty()) return follow(SendStep.DRAFT_FAILED)
    val now = System.currentTimeMillis()
    if (dao.startSending(id, now) == 0) return false // taken back in the meantime
    try {
        post.transmit(mail, state.messageId)
    } catch (e: Exception) {
        val failure = sendFailureOf(e)
        AppLog.e("outbox", "could not send from the Outbox (${failure.name.lowercase()})", e)
        return follow(stepAfter(failure, state.firstTryAt ?: now, System.currentTimeMillis()))
    }
    log("sent a message from the Outbox, ${mail.outgoing.size} attachment(s)")
    return sent()
}

/**
 * When the app starts: messages an earlier process left half way go back to Drafts, where they can be seen. Returns them
 * (without their texts), to tell the user. The ones that were being sent are not here: they are still in the Outbox and
 * [deliverOutbox] finds out what became of them.
 */
internal suspend fun MessageDao.recoverUnsent(): List<Mail> {
    val rows = leftHalfWay().mapNotNull { light(it) }
    rows.forEach { backToDrafts(it.localId) }
    forgetSendStatesWithoutMessage()
    Outbox.tidy(unsentIds().toHashSet())
    if (rows.isNotEmpty()) AppLog.i("outbox", "${rows.size} message(s) left half way are back in Drafts")
    return rows.map { it.toMail() }
}
