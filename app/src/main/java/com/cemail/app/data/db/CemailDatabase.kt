package com.cemail.app.data.db

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.cemail.app.data.mail.mergedWith
import kotlinx.coroutines.flow.Flow

/** A signed-in account. [id] is stable: Google's subject id, "ms:" + Microsoft's object id, or "imap:" + the address. */
@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey val id: String,
    val email: String,
    val displayName: String?,
    val addedAtMillis: Long,
    /** GMAIL, IMAP or MICROSOFT: which kind of server the account talks to. */
    @ColumnInfo(defaultValue = "GMAIL") val provider: String = "GMAIL",
)

/**
 * A cached message. [localId] is what the UI uses; [remoteId] is Gmail's id (null for messages that
 * only exist on the phone, like drafts). [pinned] and [snoozedUntil] are Cemail-only and never sent to Gmail.
 */
@Entity(tableName = "messages", indices = [Index(value = ["accountId", "remoteId"], unique = true)])
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val localId: Long = 0,
    val accountId: String,
    val remoteId: String?,
    val folder: String,
    val senderName: String,
    val senderEmail: String,
    val subject: String,
    val body: String,
    val timeMillis: Long,
    val read: Boolean,
    val starred: Boolean,
    val pinned: Boolean,
    val snoozedUntil: Long?,
    val hasAttachment: Boolean,
    /** Gmail label ids joined with spaces. */
    @ColumnInfo(defaultValue = "") val labelIds: String = "",
    /** null = not downloaded yet, empty = the message has no HTML part. */
    val bodyHtml: String? = null,
    /** Gmail's conversation id (null for messages saved before it was kept, and for local drafts). */
    val threadId: String? = null,
    /** Copy and blind-copy recipients of a saved draft (comma separated), and the reply ids as "In-Reply-To
References". */
    @ColumnInfo(defaultValue = "") val cc: String = "",
    @ColumnInfo(defaultValue = "") val bcc: String = "",
    @ColumnInfo(defaultValue = "") val replyRefs: String = "",
    /** Outbox only: when to send the message (null for everything else). */
    val sendAt: Long? = null,
)

/**
 * The searchable copy of a message (Room keeps it in step with `messages`): subject, text and sender, so any word of
 * a message is found without a connection. Letters are folded (case, accents).
 */
@Fts4(contentEntity = MessageEntity::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "messages_fts")
data class MessageFts(val subject: String, val body: String, val senderName: String, val senderEmail: String)

/**
 * A change the user made to a message (read, starred, moved, labels) that the server has not taken yet. It is written
 * together with the change itself and goes away once the server has it, so nothing done without a connection is lost.
 * One row per message: a later change is joined to the one that was waiting (see `mergedWith`).
 */
@Entity(tableName = "pending_changes", primaryKeys = ["accountId", "remoteId"])
data class PendingChange(
    val accountId: String,
    val remoteId: String,
    /** Gmail: the label ids to put on and to take off, joined with spaces. */
    val addLabels: String = "",
    val removeLabels: String = "",
    /** Outlook and IMAP, that have no labels: how the message has to end up (null = that part did not change). */
    val read: Boolean? = null,
    val starred: Boolean? = null,
    val folder: String? = null,
    /** When it was made. Also tells a change apart from a later one that was joined to it while it was being sent. */
    val changedAt: Long,
)

/**
 * How the sending of a message of the Outbox is going. [startedAt] is set just before the message leaves and only taken
 * away when it surely did not: if it is still there, nobody knows whether the message went out, and the server has to
 * be asked (by [messageId], the same one in every attempt) before it is ever sent again.
 */
@Entity(tableName = "send_states")
data class SendState(
    @PrimaryKey val localId: Long,
    val messageId: String,
    val firstTryAt: Long? = null,
    val startedAt: Long? = null,
)

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts ORDER BY addedAtMillis")
    fun observeAll(): Flow<List<AccountEntity>>

    @Upsert
    suspend fun upsert(account: AccountEntity)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT provider FROM accounts WHERE id = :id")
    suspend fun providerOf(id: String): String?
}

@Dao
interface MessageDao {
    /**
     * The list: every column except the HTML, with the text cut to the start (drafts keep it whole, they are
     * edited from here; a message of the Outbox is read whole when it is opened). Android reads query results through a 2 MB window, so one huge newsletter in a
     * `SELECT *` made the whole list fail ("Couldn't read row 14"). The full message comes from [get].
     *
     * A long list takes several windows and each one asks the database again: in a transaction all see the same messages.
     * Without it, a sync that removed some in between closed Cemail ("Couldn't read row 310", 2026-12-24 and 25).
     */
    @androidx.room.Transaction
    @Query(
        "SELECT localId, accountId, remoteId, folder, senderName, senderEmail, subject, " +
            "CASE WHEN folder = 'DRAFTS' THEN body ELSE substr(body, 1, 2000) END AS body, " +
            "timeMillis, read, starred, pinned, snoozedUntil, hasAttachment, labelIds, " +
            "CASE WHEN folder = 'DRAFTS' THEN bodyHtml ELSE NULL END AS bodyHtml, threadId, cc, bcc, replyRefs, sendAt " +
            "FROM messages WHERE accountId = :accountId ORDER BY timeMillis DESC",
    )
    fun observe(accountId: String): Flow<List<MessageEntity>>

    /**
     * What the sync needs to compare with the server, without the texts. [MessageEntity.bodyHtml] is null if
     * the HTML was never downloaded and empty otherwise. Never write these rows back: use [updateState].
     * In a transaction, as [observe].
     */
    @androidx.room.Transaction
    @Query(
        "SELECT localId, accountId, remoteId, folder, senderName, senderEmail, subject, '' AS body, " +
            "timeMillis, read, starred, pinned, snoozedUntil, hasAttachment, labelIds, " +
            "CASE WHEN bodyHtml IS NULL THEN NULL ELSE '' END AS bodyHtml, threadId, cc, bcc, replyRefs, sendAt " +
            "FROM messages WHERE accountId = :accountId AND remoteId IS NOT NULL",
    )
    suspend fun remoteOnes(accountId: String): List<MessageEntity>

    /** true if the message is one of this account's (several accounts may be asked about the same one). */
    suspend fun owns(localId: Long, accountId: String): Boolean = light(localId)?.accountId == accountId

    /** One message without its texts (see [bodyChunk] and [htmlChunk] for those). */
    @Query(
        "SELECT localId, accountId, remoteId, folder, senderName, senderEmail, subject, '' AS body, " +
            "timeMillis, read, starred, pinned, snoozedUntil, hasAttachment, labelIds, NULL AS bodyHtml, threadId, cc, bcc, replyRefs, sendAt " +
            "FROM messages WHERE localId = :localId",
    )
    suspend fun light(localId: Long): MessageEntity?

    /** Characters [start]..[start]+[length] of the text; read piece by piece so no row nears the 2 MB window. */
    @Query("SELECT substr(body, :start, :length) FROM messages WHERE localId = :localId")
    suspend fun bodyChunk(localId: Long, start: Int, length: Int): String?

    @Query("SELECT substr(bodyHtml, :start, :length) FROM messages WHERE localId = :localId")
    suspend fun htmlChunk(localId: Long, start: Int, length: Int): String?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun mute(row: MutedThread)

    @Query("DELETE FROM muted_threads WHERE accountId = :accountId AND threadId = :threadId")
    suspend fun unmute(accountId: String, threadId: String)

    /** Every muted conversation, of every account (for the backup). */
    @Query("SELECT * FROM muted_threads")
    suspend fun allMuted(): List<MutedThread>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun muteAll(rows: List<MutedThread>)

    /** The Cemail-only marks of the messages that have one (pinned, snoozed), by their id on the server (for the backup). */
    @Query("SELECT accountId, remoteId, pinned, snoozedUntil FROM messages WHERE remoteId IS NOT NULL AND (pinned = 1 OR snoozedUntil IS NOT NULL)")
    suspend fun localMarks(): List<LocalMarks>

    /** Puts back the Cemail-only marks of one message from a backup; returns how many rows it found (0 = not here yet). */
    @Query("UPDATE messages SET pinned = :pinned, snoozedUntil = :snoozedUntil WHERE accountId = :accountId AND remoteId = :remoteId")
    suspend fun restoreMarks(accountId: String, remoteId: String, pinned: Boolean, snoozedUntil: Long?): Int

    /** For the health report (see `Health`), like the two below. */
    @Query("SELECT COUNT(*) FROM messages")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM messages WHERE folder = :folder")
    suspend fun countIn(folder: String): Int

    @Query("SELECT COUNT(*) FROM pending_changes")
    suspend fun pendingCount(): Int

    /** Changes whenever the messages do (a sync brought, changed or removed some). */
    @Query("SELECT COUNT(*) FROM messages")
    fun changes(): Flow<Int>

    /** Messages brought by hand (Load more, server search): the automatic sync leaves them on the phone. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun keep(rows: List<KeptMessage>)

    @Query("SELECT remoteId FROM kept_messages WHERE accountId = :accountId")
    suspend fun keptIds(accountId: String): List<String>

    @Query("DELETE FROM kept_messages WHERE accountId = :accountId")
    suspend fun forgetKept(accountId: String)

    /** The folders of the server that hold more than [limit] messages on the phone (drafts and the Outbox are never cut). */
    @Query(
        "SELECT accountId, folder, COUNT(*) AS total FROM messages WHERE remoteId IS NOT NULL AND folder NOT IN ('DRAFTS', 'OUTBOX') " +
            "GROUP BY accountId, folder HAVING COUNT(*) > :limit",
    )
    suspend fun crowdedFolders(limit: Int): List<FolderCount>

    /** The messages of a folder past its newest [limit], leaving out those the user marked (starred, pinned, snoozed). */
    @Query(
        "SELECT localId FROM messages WHERE accountId = :accountId AND folder = :folder AND remoteId IS NOT NULL " +
            "AND starred = 0 AND pinned = 0 AND snoozedUntil IS NULL ORDER BY timeMillis DESC, localId DESC LIMIT -1 OFFSET :limit",
    )
    suspend fun beyondNewest(accountId: String, folder: String, limit: Int): List<Long>

    /** Marks of messages brought by hand that are no longer on the phone. */
    @Query(
        "DELETE FROM kept_messages WHERE NOT EXISTS (SELECT 1 FROM messages " +
            "WHERE messages.accountId = kept_messages.accountId AND messages.remoteId = kept_messages.remoteId)",
    )
    suspend fun forgetKeptWithoutMessage(): Int

    @Query("SELECT remoteId FROM messages WHERE accountId = :accountId AND remoteId IS NOT NULL")
    suspend fun remoteIds(accountId: String): List<String>

    /** How many messages of a folder (or starred, or with a label) the phone holds: Load more looks past them. */
    @Query("SELECT COUNT(*) FROM messages WHERE accountId = :accountId AND folder = :folder AND remoteId IS NOT NULL")
    suspend fun countIn(accountId: String, folder: String): Int

    @Query("SELECT COUNT(*) FROM messages WHERE accountId = :accountId AND starred = 1 AND remoteId IS NOT NULL")
    suspend fun countStarred(accountId: String): Int

    @Query("SELECT COUNT(*) FROM messages WHERE accountId = :accountId AND (' ' || labelIds || ' ') LIKE '% ' || :labelId || ' %' AND remoteId IS NOT NULL")
    suspend fun countWithLabel(accountId: String, labelId: String): Int

    @Query("SELECT COUNT(*) FROM muted_threads WHERE accountId = :accountId AND threadId = :threadId")
    suspend fun mutedCount(accountId: String, threadId: String): Int

    @Query("SELECT threadId FROM messages WHERE localId = :localId")
    suspend fun threadIdOf(localId: Long): String?

    /** Messages of the account that contain every word of [query] (an FTS expression, see [ftsQuery]). */
    @Query("SELECT localId FROM messages WHERE rowid IN (SELECT rowid FROM messages_fts WHERE messages_fts MATCH :query) AND accountId = :accountId")
    suspend fun searchIds(accountId: String, query: String): List<Long>

    @Query("SELECT remoteId FROM messages WHERE accountId = :accountId AND remoteId IS NOT NULL AND bodyHtml LIKE '%cid:%'")
    suspend fun remoteIdsWithInlineImages(accountId: String): List<String>

    @Query("SELECT remoteId FROM messages WHERE localId = :localId AND accountId = :accountId")
    suspend fun remoteIdOf(localId: Long, accountId: String): String?

    @Query("SELECT remoteId FROM messages WHERE localId = :localId")
    suspend fun remoteIdOf(localId: Long): String?

    @Query("UPDATE messages SET folder = :folder, read = :read, starred = :starred, pinned = :pinned, snoozedUntil = :snoozedUntil WHERE localId = :localId")
    suspend fun updateFlags(localId: Long, folder: String, read: Boolean, starred: Boolean, pinned: Boolean, snoozedUntil: Long?)

    @Query("UPDATE messages SET folder = :folder, read = :read, starred = :starred, labelIds = :labelIds WHERE localId = :localId")
    suspend fun updateState(localId: Long, folder: String, read: Boolean, starred: Boolean, labelIds: String)

    /** The earliest time a snoozed message has to come back (null if none is snoozed). */
    @Query("SELECT MIN(snoozedUntil) FROM messages WHERE snoozedUntil IS NOT NULL")
    fun nextSnooze(): Flow<Long?>

    @Query("SELECT MIN(snoozedUntil) FROM messages WHERE snoozedUntil IS NOT NULL")
    suspend fun nextSnoozeOnce(): Long?

    /** Snoozed messages whose time has come (no texts). */
    @Query(
        "SELECT localId, accountId, remoteId, folder, senderName, senderEmail, subject, '' AS body, " +
            "timeMillis, read, starred, pinned, snoozedUntil, hasAttachment, labelIds, NULL AS bodyHtml, threadId, cc, bcc, replyRefs, sendAt " +
            "FROM messages WHERE snoozedUntil IS NOT NULL AND snoozedUntil <= :now ORDER BY snoozedUntil",
    )
    suspend fun dueSnoozed(now: Long): List<MessageEntity>

    /** Brings snoozed messages back: no snooze, unread, in the Inbox. */
    @Query("UPDATE messages SET snoozedUntil = NULL, read = 0, folder = 'INBOX' WHERE localId IN (:ids)")
    suspend fun wake(ids: List<Long>)

    /** A message thrown away elsewhere while it was snoozed does not come back. */
    @Query("UPDATE messages SET snoozedUntil = NULL WHERE snoozedUntil IS NOT NULL AND folder IN ('TRASH', 'SPAM')")
    suspend fun forgetSnoozedInTrash()

    /** Which of these messages are still unread in the Inbox (the others need no notification any more). */
    @Query("SELECT localId FROM messages WHERE localId IN (:ids) AND read = 0 AND folder = 'INBOX'")
    suspend fun stillNew(ids: List<Long>): List<Long>

    /** The earliest time a message of the Outbox has to go out (null if the Outbox is empty). */
    @Query("SELECT MIN(sendAt) FROM messages WHERE folder = 'OUTBOX' AND sendAt IS NOT NULL")
    fun nextSend(): Flow<Long?>

    @Query("SELECT MIN(sendAt) FROM messages WHERE folder = 'OUTBOX' AND sendAt IS NOT NULL")
    suspend fun nextSendOnce(): Long?

    /** Messages of the Outbox whose time has come (no texts). */
    @Query(
        "SELECT localId, accountId, remoteId, folder, senderName, senderEmail, subject, '' AS body, " +
            "timeMillis, read, starred, pinned, snoozedUntil, hasAttachment, labelIds, NULL AS bodyHtml, threadId, cc, bcc, replyRefs, sendAt " +
            "FROM messages WHERE folder = 'OUTBOX' AND sendAt IS NOT NULL AND sendAt <= :now ORDER BY sendAt",
    )
    suspend fun dueOutbox(now: Long): List<MessageEntity>

    @Query("UPDATE messages SET sendAt = :at WHERE localId = :localId")
    suspend fun setSendAt(localId: Long, at: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveSendState(state: SendState)

    @Query("SELECT * FROM send_states WHERE localId = :localId")
    suspend fun sendState(localId: Long): SendState?

    @Query("DELETE FROM send_states WHERE localId = :localId")
    suspend fun forgetSendState(localId: Long)

    @Query("DELETE FROM send_states WHERE localId NOT IN (SELECT localId FROM messages)")
    suspend fun forgetSendStatesWithoutMessage()

    /** Marks that the message is leaving now; 0 if it is no longer in the Outbox (the user took it back). */
    @Query(
        "UPDATE send_states SET startedAt = :now, firstTryAt = COALESCE(firstTryAt, :now) " +
            "WHERE localId = :localId AND EXISTS (SELECT 1 FROM messages WHERE messages.localId = :localId AND folder = 'OUTBOX')",
    )
    suspend fun startSending(localId: Long, now: Long): Int

    /** The attempt failed before the message left: it surely was not sent. */
    @Query("UPDATE send_states SET startedAt = NULL WHERE localId = :localId")
    suspend fun didNotLeave(localId: Long)

    /** The server has the message: the waiting copy goes (the real one arrives with the next sync). */
    @androidx.room.Transaction
    suspend fun finishSending(localId: Long) {
        delete(localId)
        forgetSendState(localId)
    }

    /** Takes a message out of the Outbox; false if it is already on its way (or gone), so it cannot be taken back. */
    @androidx.room.Transaction
    suspend fun takeBack(localId: Long, accountId: String): Boolean {
        val row = light(localId)
        if (row == null || row.accountId != accountId || row.folder != "OUTBOX" || sendState(localId)?.startedAt != null) return false
        finishSending(localId)
        return true
    }

    @Query("UPDATE messages SET folder = 'DRAFTS', sendAt = NULL WHERE localId = :localId")
    suspend fun moveToDrafts(localId: Long)

    /** A message that could not be sent goes back to Drafts, with everything it had. */
    @androidx.room.Transaction
    suspend fun backToDrafts(localId: Long) {
        moveToDrafts(localId)
        forgetSendState(localId)
    }

    /**
     * Messages left half way by a process that ended: put in Sent before the server had them (as it was done up to
     * 3.3.0), or saved in the Outbox without a time yet.
     */
    @Query("SELECT localId FROM messages WHERE remoteId IS NULL AND (folder = 'SENT' OR (folder = 'OUTBOX' AND sendAt IS NULL))")
    suspend fun leftHalfWay(): List<Long>

    /** The messages that may have files of their own on the phone (see `Outbox`). */
    @Query("SELECT localId FROM messages WHERE folder IN ('OUTBOX', 'DRAFTS')")
    suspend fun unsentIds(): List<Long>

    @Query("UPDATE messages SET labelIds = :labelIds WHERE localId = :localId")
    suspend fun updateLabelIds(localId: Long, labelIds: String)

    @Query("UPDATE messages SET folder = :folder WHERE localId = :localId")
    suspend fun updateFolder(localId: Long, folder: String)

    /**
     * Links a draft saved on the phone to its copy on the server; a copy of it the sync brought in first is dropped.
     * False (and nothing done) if the draft is no longer on the phone.
     */
    @androidx.room.Transaction
    suspend fun linkDraft(localId: Long, accountId: String, remoteId: String): Boolean {
        if (light(localId) == null) return false
        deleteByRemote(accountId, remoteId, keep = localId)
        setRemoteId(localId, remoteId)
        return true
    }

    @Query("SELECT localId, remoteId FROM messages WHERE accountId = :accountId AND folder = 'DRAFTS'")
    suspend fun drafts(accountId: String): List<DraftRef>

    /** Saves a draft in place of [replacing]: never a moment without one of the two. */
    @androidx.room.Transaction
    suspend fun replaceDraft(draft: MessageEntity, replacing: Long?): Long {
        val localId = insert(draft)
        replacing?.let { delete(it) }
        return localId
    }

    /**
     * The server gave a message a new id (Outlook and IMAP do when it changes folder): the copy on the phone, and what is
     * noted about it, follow it. Otherwise the next change (an Undo) would go to a message that no longer exists.
     */
    @androidx.room.Transaction
    suspend fun relink(accountId: String, from: String, to: String) {
        if (from == to) return
        localIdOf(accountId, from)?.let { local ->
            deleteByRemote(accountId, to, keep = local)
            setRemoteId(local, to)
        }
        relinkKept(accountId, from, to)
        relinkPending(accountId, from, to)
    }

    @Query("SELECT localId FROM messages WHERE accountId = :accountId AND remoteId = :remoteId")
    suspend fun localIdOf(accountId: String, remoteId: String): Long?

    @Query("UPDATE OR REPLACE kept_messages SET remoteId = :to WHERE accountId = :accountId AND remoteId = :from")
    suspend fun relinkKept(accountId: String, from: String, to: String)

    @Query("UPDATE OR REPLACE pending_changes SET remoteId = :to WHERE accountId = :accountId AND remoteId = :from")
    suspend fun relinkPending(accountId: String, from: String, to: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun savePending(change: PendingChange)

    @Query("SELECT * FROM pending_changes WHERE accountId = :accountId AND remoteId = :remoteId")
    suspend fun pendingOf(accountId: String, remoteId: String): PendingChange?

    /** The changes the server does not have yet, oldest first. */
    @Query("SELECT * FROM pending_changes WHERE accountId = :accountId ORDER BY changedAt")
    suspend fun pendingOfAccount(accountId: String): List<PendingChange>

    /** The server has the change (or will never take it), unless a later one was joined to it meanwhile. */
    @Query("DELETE FROM pending_changes WHERE accountId = :accountId AND remoteId = :remoteId AND changedAt = :changedAt")
    suspend fun forgetPending(accountId: String, remoteId: String, changedAt: Long)

    @Query("DELETE FROM pending_changes WHERE accountId = :accountId")
    suspend fun forgetAllPending(accountId: String)

    /** Notes a change for the server, joined to the one already waiting for the same message. */
    @androidx.room.Transaction
    suspend fun enqueue(change: PendingChange) {
        savePending(pendingOf(change.accountId, change.remoteId)?.mergedWith(change) ?: change)
    }

    /**
     * What the user did to a message ([edit]): written on the phone and noted for the server in one go. It is done on the
     * message as it is now, not as the screen had it: two quick changes would undo each other.
     */
    @androidx.room.Transaction
    suspend fun applyChange(localId: Long, change: PendingChange?, edit: (MessageEntity) -> MessageEntity) {
        // Only the flags are written, so the (possibly huge) texts are never loaded here.
        val row = light(localId) ?: return
        val new = edit(row)
        updateFlags(localId, new.folder, new.read, new.starred, new.pinned, new.snoozedUntil)
        if (new.labelIds != row.labelIds) updateLabelIds(localId, new.labelIds)
        if (change != null) enqueue(change)
    }

    @Query("DELETE FROM messages WHERE accountId = :accountId AND remoteId = :remoteId AND localId != :keep")
    suspend fun deleteByRemote(accountId: String, remoteId: String, keep: Long)

    @Query("UPDATE messages SET remoteId = :remoteId WHERE localId = :localId")
    suspend fun setRemoteId(localId: Long, remoteId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity): Long

    @Update
    suspend fun update(message: MessageEntity)

    @Query("SELECT * FROM messages WHERE localId = :localId")
    suspend fun get(localId: Long): MessageEntity?

    @Query("DELETE FROM messages WHERE localId = :localId")
    suspend fun delete(localId: Long)

    @Query("DELETE FROM messages WHERE accountId = :accountId AND localId IN (:localIds)")
    suspend fun deleteAll(accountId: String, localIds: List<Long>)

    /** By the server's id, not the phone's: a message that got a new id while the sync was looking is not one of these. */
    @Query("DELETE FROM messages WHERE accountId = :accountId AND remoteId IN (:remoteIds)")
    suspend fun deleteRemotes(accountId: String, remoteIds: List<String>)

    /** Forgets the cached copies of a folder (the messages that exist on the server). */
    @Query("DELETE FROM messages WHERE accountId = :accountId AND folder = :folder AND remoteId IS NOT NULL")
    suspend fun deleteRemoteInFolder(accountId: String, folder: String)

    @Query("DELETE FROM messages WHERE accountId = :accountId")
    suspend fun deleteAccount(accountId: String)

    /** The newest Inbox messages of every account, without their texts (for the widgets). */
    @Query(
        "SELECT localId, accountId, remoteId, folder, senderName, senderEmail, subject, '' AS body, " +
            "timeMillis, read, starred, pinned, snoozedUntil, hasAttachment, labelIds, NULL AS bodyHtml, threadId, cc, bcc, replyRefs, sendAt " +
            "FROM messages WHERE folder = 'INBOX' AND (snoozedUntil IS NULL OR snoozedUntil < :now) " +
            "ORDER BY timeMillis DESC LIMIT :limit",
    )
    suspend fun recentInbox(now: Long, limit: Int): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages WHERE folder = 'INBOX' AND read = 0 AND (snoozedUntil IS NULL OR snoozedUntil < :now)")
    suspend fun unreadInboxCount(now: Long): Int

    /** Changes whenever the Inbox does: the widgets redraw then. */
    @Query(
        "SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN read = 0 THEN 1 ELSE 0 END), 0) AS unread, " +
            "COALESCE(MAX(timeMillis), 0) AS latest FROM messages WHERE folder = 'INBOX'",
    )
    fun inboxSignature(): Flow<InboxSignature>
}

/** A Gmail label the user created (system labels like INBOX are not stored). */
/** A conversation the user muted: its new messages go straight to the archive (a Cemail-only rule). */
@Entity(tableName = "muted_threads", primaryKeys = ["accountId", "threadId"])
data class MutedThread(val accountId: String, val threadId: String)

/** A draft of the phone and its copy on the server (null: the server has none). */
data class DraftRef(val localId: Long, val remoteId: String?)

/** How many messages of one folder of an account the phone holds. */
data class FolderCount(val accountId: String, val folder: String, val total: Int)

/** The Cemail-only marks of one message, by its id on the server (what the backup keeps of it). */
data class LocalMarks(val accountId: String, val remoteId: String, val pinned: Boolean, val snoozedUntil: Long?)

/** A message the user brought by hand (Load more, server search), by its id on the server. */
@Entity(tableName = "kept_messages", primaryKeys = ["accountId", "remoteId"])
data class KeptMessage(val accountId: String, val remoteId: String)

@Entity(tableName = "labels", primaryKeys = ["accountId", "id"])
data class LabelEntity(val accountId: String, val id: String, val name: String)

@Dao
interface LabelDao {
    @Query("SELECT * FROM labels WHERE accountId = :accountId")
    fun observe(accountId: String): Flow<List<LabelEntity>>

    @Query("DELETE FROM labels WHERE accountId = :accountId")
    suspend fun clear(accountId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(labels: List<LabelEntity>)
}

@Database(
    entities = [
        AccountEntity::class, MessageEntity::class, LabelEntity::class, MessageFts::class, MutedThread::class, KeptMessage::class,
        PendingChange::class, SendState::class,
    ],
    version = 12,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3)],
)
abstract class CemailDatabase : RoomDatabase() {
    abstract fun accounts(): AccountDao
    abstract fun messages(): MessageDao
    abstract fun labels(): LabelDao

    companion object {
        fun create(context: Context): CemailDatabase =
            Room.databaseBuilder(context, CemailDatabase::class.java, "cemail.db").addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12).build()
    }
}

/** 0.4.0 fixed how message text is decoded: forget the cached bodies so the next sync downloads them again. */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE messages SET bodyHtml = NULL")
    }
}

/** 0.25.0 keeps each message's conversation id: the cached messages are downloaded again once to fill it in. */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN threadId TEXT")
        db.execSQL("UPDATE messages SET bodyHtml = NULL WHERE remoteId IS NOT NULL")
    }
}

/** 0.28.0: saved drafts keep Cc, Bcc and the reply ids. */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN cc TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE messages ADD COLUMN bcc TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE messages ADD COLUMN replyRefs TEXT NOT NULL DEFAULT ''")
    }
}

/** 0.30.0: messages can wait in an Outbox (scheduled send, undo send). */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN sendAt INTEGER")
    }
}

/** 2.0.0: messages brought by hand (Load more, server search) stay when they fall out of the synced window. */
val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `kept_messages` (`accountId` TEXT NOT NULL, `remoteId` TEXT NOT NULL, PRIMARY KEY(`accountId`, `remoteId`))")
    }
}

/** The statements Room generates for [PendingChange] and [SendState] (they are in schemas/12.json; a test compares them). */
internal val TABLES_12 = listOf(
    "CREATE TABLE IF NOT EXISTS `pending_changes` (`accountId` TEXT NOT NULL, `remoteId` TEXT NOT NULL, `addLabels` TEXT NOT NULL, " +
        "`removeLabels` TEXT NOT NULL, `read` INTEGER, `starred` INTEGER, `folder` TEXT, `changedAt` INTEGER NOT NULL, " +
        "PRIMARY KEY(`accountId`, `remoteId`))",
    "CREATE TABLE IF NOT EXISTS `send_states` (`localId` INTEGER NOT NULL, `messageId` TEXT NOT NULL, `firstTryAt` INTEGER, " +
        "`startedAt` INTEGER, PRIMARY KEY(`localId`))",
)

/**
 * The changes still to be sent and the state of each sending. Besides, the drafts that came from the server had the
 * account's own name where the recipients go (and saving them again would have written that on the server): they are
 * read again. Only those: a draft written on this phone has addresses there, and its text may be newer than the server's.
 */
val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        TABLES_12.forEach(db::execSQL)
        val fromServer = "folder = 'DRAFTS' AND remoteId IS NOT NULL AND senderName NOT LIKE '%@%' AND " +
            "senderName = (SELECT displayName FROM accounts WHERE accounts.id = messages.accountId)"
        // Gmail downloads again what has no HTML; the others only what is not on the phone.
        db.execSQL("DELETE FROM messages WHERE $fromServer AND (accountId LIKE 'ms:%' OR accountId LIKE 'imap:%')")
        db.execSQL("UPDATE messages SET bodyHtml = NULL WHERE $fromServer")
    }
}

/** 0.30.0: muted conversations. */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `muted_threads` (`accountId` TEXT NOT NULL, `threadId` TEXT NOT NULL, PRIMARY KEY(`accountId`, `threadId`))")
    }
}

/**
 * 0.30.0: full-text search over the messages. The statements are the ones Room generates for [MessageFts] (they are
 * in schemas/9.json); the index is then built from the messages already stored.
 */
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE VIRTUAL TABLE IF NOT EXISTS `messages_fts` USING FTS4(`subject` TEXT NOT NULL, `body` TEXT NOT NULL, " +
                "`senderName` TEXT NOT NULL, `senderEmail` TEXT NOT NULL, tokenize=unicode61, content=`messages`)",
        )
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_messages_fts_BEFORE_UPDATE BEFORE UPDATE ON `messages` BEGIN DELETE FROM `messages_fts` WHERE `docid`=OLD.`rowid`; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_messages_fts_BEFORE_DELETE BEFORE DELETE ON `messages` BEGIN DELETE FROM `messages_fts` WHERE `docid`=OLD.`rowid`; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_messages_fts_AFTER_UPDATE AFTER UPDATE ON `messages` BEGIN INSERT INTO `messages_fts`(`docid`, `subject`, `body`, `senderName`, `senderEmail`) VALUES (NEW.`rowid`, NEW.`subject`, NEW.`body`, NEW.`senderName`, NEW.`senderEmail`); END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_messages_fts_AFTER_INSERT AFTER INSERT ON `messages` BEGIN INSERT INTO `messages_fts`(`docid`, `subject`, `body`, `senderName`, `senderEmail`) VALUES (NEW.`rowid`, NEW.`subject`, NEW.`body`, NEW.`senderName`, NEW.`senderEmail`); END")
        db.execSQL("INSERT INTO `messages_fts`(`messages_fts`) VALUES ('rebuild')")
    }
}

/** 0.26.0: accounts can be IMAP (or Microsoft), not only Google. */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE accounts ADD COLUMN provider TEXT NOT NULL DEFAULT 'GMAIL'")
    }
}

data class InboxSignature(val total: Int, val unread: Int, val latest: Long)
