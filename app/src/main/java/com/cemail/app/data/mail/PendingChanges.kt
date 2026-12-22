package com.cemail.app.data.mail

import com.ce.kit.log.AppLog
import com.cemail.app.data.db.MessageDao
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.db.PendingChange
import com.cemail.app.data.auth.signInRejected
import com.cemail.app.data.gmail.GmailHttpException
import java.io.IOException
import javax.mail.FolderClosedException
import javax.mail.MessagingException
import javax.mail.StoreClosedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private fun words(ids: String) = ids.split(" ").filter { it.isNotEmpty() }
private fun joined(ids: Collection<String>) = ids.distinct().joinToString(" ")

/** This waiting change and a [later] one to the same message as a single one: where they disagree the later one wins. */
internal fun PendingChange.mergedWith(later: PendingChange): PendingChange {
    val add = words(later.addLabels)
    val remove = words(later.removeLabels)
    return copy(
        addLabels = joined(words(addLabels) - remove.toSet() + add),
        removeLabels = joined(words(removeLabels) - add.toSet() + remove),
        read = later.read ?: read, starred = later.starred ?: starred, folder = later.folder ?: folder,
        // Always a different stamp, also for two changes in the same millisecond: it says whether the latest was sent.
        changedAt = maxOf(later.changedAt, changedAt + 1),
    )
}

/** This message with what the user changed when [before] became [after], and nothing else. */
internal fun MessageEntity.edited(before: Mail, after: Mail): MessageEntity = copy(
    folder = if (after.folder != before.folder) after.folder.name else folder,
    read = if (after.read != before.read) after.read else read,
    starred = if (after.starred != before.starred) after.starred else starred,
    pinned = if (after.pinned != before.pinned) after.pinned else pinned,
    snoozedUntil = if (after.snoozedUntil != before.snoozedUntil) after.snoozedUntil else snoozedUntil,
    labelIds = if (after.labelIds == before.labelIds) labelIds
    else joined((words(labelIds) - (before.labelIds - after.labelIds) + (after.labelIds - before.labelIds)).sorted()),
)

/**
 * For an Undo: how each of these messages of the account is now, and how it was. Asked to the database and not to the list on
 * screen, that takes a moment to show the change and would say there is nothing to undo.
 */
internal suspend fun MessageDao.sinceThen(accountId: String, previous: List<Mail>): List<Pair<Mail, Mail>> =
    previous.mapNotNull { old -> light(old.id)?.takeIf { it.accountId == accountId }?.let { it.toMail() to old } }

/** What the server has to be told after the user turned [before] into [after]; null if nothing of it is for the server. */
internal fun changeOf(accountId: String, remoteId: String?, before: Mail, after: Mail, now: Long): PendingChange? {
    if (remoteId == null) return null
    val (add, remove) = LabelDiff.between(before, after)
    if (add.isEmpty() && remove.isEmpty()) return null
    return PendingChange(
        accountId, remoteId, joined(add), joined(remove),
        read = after.read.takeIf { it != before.read }, starred = after.starred.takeIf { it != before.starred },
        folder = after.folder.name.takeIf { after.folder != before.folder }, changedAt = now,
    )
}

/** What to do with a change the server did not take. */
internal enum class PushFailure {
    /** It never will (the message is gone, or the request makes no sense to it). */
    DROP,
    /** The server did not take this one now: it waits for the next sync, the others are tried. */
    LATER,
    /** The server cannot be reached, or asks to sign in again: neither this one nor the others can be sent now. */
    OFFLINE,
}

internal fun pushFailure(error: Throwable, changedAt: Long, now: Long): PushFailure = when {
    // Nothing waits for ever: what the server refused for a week is left as the server has it.
    now - changedAt > PENDING_DAYS * 24L * 60 * 60 * 1000 -> PushFailure.DROP
    signInRejected(error) -> PushFailure.OFFLINE
    error is GmailHttpException -> if (error.code in setOf(400, 404, 410)) PushFailure.DROP else PushFailure.LATER
    causes(error).any { it is IOException || it is StoreClosedException || it is FolderClosedException } -> PushFailure.OFFLINE
    else -> PushFailure.LATER
}

/** An error and what caused it (the mail library keeps its own chain). */
private fun causes(error: Throwable): Sequence<Throwable> =
    generateSequence(error) { (it as? MessagingException)?.nextException ?: it.cause }.take(8)

private const val PENDING_DAYS = 7

/**
 * Sends the changes that wait in the database (see [PendingChange]) to an account's server, one at a time and in order,
 * so an Undo reaches it after the change it undoes. [push] makes one change and returns the id the message has after it
 * (Outlook and IMAP give it a new one when it changes folder).
 */
internal class ChangeQueue(private val dao: MessageDao, private val accountId: String, private val push: suspend (PendingChange) -> String) {
    private val lock = Mutex()

    /** Sends what waits for one message. False if there is no way to reach the server now. */
    suspend fun send(localId: Long): Boolean = lock.withLock {
        // Asked for here, with the lock: the change before this one may have given the message another id.
        val change = dao.remoteIdOf(localId, accountId)?.let { dao.pendingOf(accountId, it) } ?: return@withLock true
        send(change)
    }

    /** Sends everything that waits; every sync starts with it, so what the server answers already has the user's changes. */
    suspend fun flush() = lock.withLock {
        val waiting = dao.pendingOfAccount(accountId)
        if (waiting.isEmpty()) return@withLock
        AppLog.i("changes", "...${accountId.takeLast(4)} ${waiting.size} change(s) waiting to be sent")
        for (change in waiting) if (!send(change)) break
    }

    private suspend fun send(change: PendingChange): Boolean {
        try {
            val id = push(change)
            dao.relink(accountId, change.remoteId, id)
            dao.forgetPending(accountId, id, change.changedAt)
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = pushFailure(e, change.changedAt, System.currentTimeMillis())
            AppLog.e("changes", "...${accountId.takeLast(4)} a change could not be sent (${failure.name.lowercase()})", e)
            if (failure == PushFailure.DROP) dao.forgetPending(accountId, change.remoteId, change.changedAt)
            return failure != PushFailure.OFFLINE
        }
    }
}
