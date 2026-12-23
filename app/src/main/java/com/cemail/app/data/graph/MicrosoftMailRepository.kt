package com.cemail.app.data.graph

import com.ce.kit.log.AppLog
import com.cemail.app.data.db.MessageDao
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.db.KeptMessage
import com.cemail.app.data.db.MutedThread
import com.cemail.app.data.db.PendingChange
import com.cemail.app.data.gmail.AttachmentFinder
import com.cemail.app.data.gmail.AttachmentInfo
import com.cemail.app.data.gmail.GmailHttpException
import com.cemail.app.data.gmail.MimeBuilder
import com.cemail.app.data.gmail.ReplyInfo
import com.cemail.app.data.gmail.ReplyInfoParser
import com.cemail.app.data.mail.DraftUploads
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Label
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.MailPlace
import com.cemail.app.data.mail.MailRepository
import com.cemail.app.data.mail.OLDER_PAGE
import com.cemail.app.data.mail.SEARCH_SCAN
import com.cemail.app.data.mail.capped
import com.cemail.app.data.mail.Unsubscribe
import com.cemail.app.data.mail.UnsubscribeInfo
import com.cemail.app.data.auth.signInRejected
import com.cemail.app.data.mail.AttachmentCache
import com.cemail.app.data.mail.ChangeQueue
import com.cemail.app.data.mail.Outbox
import com.cemail.app.data.mail.OutboxPost
import com.cemail.app.data.mail.SendProblem
import com.cemail.app.data.mail.changeOf
import com.cemail.app.data.mail.deliverOutbox
import com.cemail.app.data.mail.edited
import com.cemail.app.data.mail.marked
import com.cemail.app.data.mail.scheduleOutbox
import com.cemail.app.data.mail.sinceThen
import com.cemail.app.data.mail.takeBackFromOutbox
import com.cemail.app.data.mail.unlisted
import com.cemail.app.data.mail.SyncMarks
import com.cemail.app.data.mail.nextBatch
import com.cemail.app.data.mail.toEntity
import com.cemail.app.data.mail.ftsQuery
import com.cemail.app.data.mail.toMail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * One Microsoft account (Outlook.com, Hotmail, Microsoft 365) cached in Room, read through Microsoft Graph. Like the
 * other repositories, the UI reads only from Room and the network writes into it. Microsoft's folders map to
 * Cemail's folders; its conversation id becomes the thread id. Messages are listed folder by folder (a window of the
 * newest ones), not with Graph's delta queries yet.
 */
class MicrosoftMailRepository(
    private val accountId: String,
    private val api: GraphApi,
    private val dao: MessageDao,
    private val scope: CoroutineScope,
    private val attachmentsDir: File,
    private val selfEmail: suspend () -> String? = { null },
    private val onNewMail: (accountId: String, mails: List<Mail>) -> Unit = { _, _ -> },
    /** Where this account's Graph subscription (id and secret) is kept between runs; null disables push. */
    private val pushPrefs: android.content.SharedPreferences? = null,
    /** How many messages the automatic sync keeps in the Inbox (Settings → Synced messages); 0 = the usual amount. */
    private val windowSize: () -> Int = { 0 },
    /** Proves to the push relay whose account this is (see `TokenProvider.idToken`). */
    private val idToken: suspend () -> String? = { null },
    /** Tells the user about a message that could not be sent. */
    private val onSendProblem: (accountId: String, mail: Mail, problem: SendProblem) -> Unit = { _, _, _ -> },
    /** Called after each sync: whether the server rejected the saved sign-in. */
    private val onSignIn: (accountId: String, rejected: Boolean) -> Unit = { _, _ -> },
    private val marks: SyncMarks = SyncMarks.InMemory(),
) : MailRepository {
    // No "name for sending" here: Microsoft always puts the Microsoft account's own name on outgoing mail.
    /** null until they are read from the database (the app has just started). */
    private val rows: StateFlow<List<Mail>?> = dao.observe(accountId)
        .map { list -> list.map { it.toMail() } }
        .stateIn(scope, SharingStarted.Eagerly, null)
    override val mails: Flow<List<Mail>> = rows.map { it.orEmpty() }
    override suspend fun loaded(): List<Mail> = rows.filterNotNull().first()

    override val labels: Flow<List<Label>> = flowOf(emptyList())
    override suspend fun userLabels(accountId: String): List<Label> = emptyList()

    private val _syncing = MutableStateFlow(false)
    override val syncing: StateFlow<Boolean> = _syncing

    /** Changes still on their way to Microsoft: a sync in the meantime would see half-moved messages. */
    private val pending = AtomicInteger(0)

    override fun snapshot(ids: Set<Long>) = rows.value.orEmpty().filter { it.id in ids }

    /** Right after a cold start (a notification's button) the messages are not read yet: the change waits for them. */
    private fun whenLoaded(change: () -> Unit) {
        if (rows.value != null) change() else scope.launch { loaded(); change() }
    }

    override fun update(ids: Set<Long>, transform: (Mail) -> Mail) = whenLoaded {
        write(snapshot(ids).map { it to transform(it) })
    }

    override fun restore(previous: List<Mail>) {
        scope.launch(Dispatchers.IO) { write(dao.sinceThen(accountId, previous)) }
    }

    /** The user's changes on their way to Microsoft; the ones made without a connection wait for the next sync. */
    private val changes = ChangeQueue(dao, accountId) { change ->
        if (change.read != null || change.starred != null) api.update(change.remoteId, change.read, change.starred)
        // The message gets a new id in its new folder: an Undo needs it.
        change.folder?.let { wellKnown(Folder.valueOf(it)) }?.let { api.move(change.remoteId, it) } ?: change.remoteId
    }

    private fun write(edits: List<Pair<Mail, Mail>>) {
        pending.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            try {
                // All of them on the phone first (and noted for the server), so nothing depends on the connection.
                for ((before, after) in edits) {
                    dao.applyChange(after.id, changeOf(accountId, dao.remoteIdOf(after.id), before, after, System.currentTimeMillis())) { it.edited(before, after) }
                }
                for ((_, after) in edits) if (!changes.send(after.id)) break
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    override fun add(mail: Mail) {
        scope.launch(Dispatchers.IO) { dao.insert(mail.toEntity(accountId, remoteId = null).copy(localId = 0)) }
    }

    override suspend fun saveDraft(mail: Mail, replacing: Long?): Unit = withContext(Dispatchers.IO) {
        val before = replacing?.let { dao.remoteIdOf(it, accountId) }
        val localId = dao.replaceDraft(mail.toEntity(accountId, remoteId = null).copy(localId = 0, folder = Folder.DRAFTS.name), replacing)
        // Its files stay on the phone until Microsoft has them.
        Outbox.save(localId, mail.outgoing, emptyList())
        Outbox.owe(localId, before)
        replacing?.let(Outbox::delete)
        scope.launch(Dispatchers.IO) { drafts.first(localId, mail, before) }
    }

    /** The drafts on their way to Microsoft; the ones saved without a connection go with the next sync. */
    private val drafts = DraftUploads(dao, accountId, ::full) { mail, before ->
        // Microsoft cannot replace a draft's MIME in place: the new copy is saved and the old one deleted for good,
        // so Drafts still holds just one.
        val remote = api.createDraft(
            MimeBuilder.build(
                mail.senderName, mail.subject, mail.body, mail.outgoing, mail.cc, mail.bcc, mail.outgoingHtml,
                mail.inReplyTo, mail.references, mail.outgoingImages,
            ),
        )
        DraftUploads.Copy(remote, old = before) { if (!dropRemoteDraft(it)) AppLog.e("draft", "could not delete a copy on Microsoft") }
    }

    override fun discardDraft(id: Long) {
        scope.launch(Dispatchers.IO) {
            if (!dao.owns(id, accountId)) return@launch
            val remote = dao.remoteIdOf(id, accountId)
            dao.delete(id)
            Outbox.delete(id)
            if (remote != null) {
                // A second try if Microsoft is briefly unavailable; if both fail the draft comes back with the next sync.
                if (!dropRemoteDraft(remote)) AppLog.e("draft", "could not delete on Microsoft")
            }
        }
    }

    /**
     * Takes a draft's copy off Microsoft: deleted for good or, if Microsoft refuses that, moved to Deleted Items (out of
     * Drafts either way); a second try after a short pause. False if it is still there.
     */
    private suspend fun dropRemoteDraft(id: String): Boolean {
        repeat(2) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(3_000)
            if (runCatching { api.permanentDelete(id) }.isSuccess) return true
            if (runCatching { api.delete(id) }.isSuccess) {
                AppLog.i("draft", "copy moved to Deleted Items (permanent delete refused)")
                return true
            }
        }
        return false
    }

    /** The Microsoft way of sending (Graph, which keeps the copy in Sent Items). */
    private val post = OutboxPost(
        load = ::full,
        transmit = { mail, messageId ->
            api.sendMime(
                MimeBuilder.build(
                    mail.senderName, mail.subject, mail.body, mail.outgoing, mail.cc, mail.bcc, mail.outgoingHtml,
                    mail.inReplyTo, mail.references, mail.outgoingImages, messageId = messageId,
                ),
            )
        },
        // Microsoft only accepts the message and sends it afterwards: not finding it yet does not mean it will not go out.
        wasSent = { messageId -> if (messageId in api.sentMessageIds(SENT_LOOKBACK)) true else null },
        onProblem = { mail, problem -> onSendProblem(accountId, mail, problem) },
    )

    override suspend fun isMuted(id: Long): Boolean = withContext(Dispatchers.IO) {
        val thread = dao.threadIdOf(id) ?: return@withContext false
        dao.mutedCount(accountId, thread) > 0
    }

    override fun setMuted(id: Long, muted: Boolean) {
        scope.launch(Dispatchers.IO) {
            val thread = dao.threadIdOf(id) ?: return@launch
            if (muted) {
                dao.mute(MutedThread(accountId, thread))
                write(rows.value.orEmpty().filter { it.accountId == accountId && it.threadId == thread && it.folder == Folder.INBOX }
                    .map { it to it.copy(folder = Folder.ARCHIVE, read = true) })
            } else {
                dao.unmute(accountId, thread)
            }
        }
    }

    override suspend fun unsubscribeInfo(id: Long): UnsubscribeInfo? = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext null
        try {
            val h = api.message(remote, "internetMessageHeaders").internetMessageHeaders
            fun header(name: String) = h.firstOrNull { it.name.equals(name, true) }?.value
            Unsubscribe.parse(header("List-Unsubscribe"), header("List-Unsubscribe-Post"))
        } catch (e: Exception) {
            AppLog.e("unsubscribe", "could not read the headers", e)
            null
        }
    }

    override suspend fun searchIds(query: String): Set<Long> = withContext(Dispatchers.IO) {
        val q = ftsQuery(query) ?: return@withContext emptySet()
        try {
            dao.searchIds(accountId, q).toSet()
        } catch (e: Exception) {
            AppLog.e("search", "full-text search failed", e)
            emptySet()
        }
    }

    override suspend fun schedule(mail: Mail, at: Long): Long = withContext(Dispatchers.IO) { dao.scheduleOutbox(accountId, mail, at) }

    override suspend fun takeBack(id: Long): Boolean = withContext(Dispatchers.IO) { dao.takeBackFromOutbox(id, accountId) }

    override suspend fun deliver(id: Long): Boolean = withContext(Dispatchers.IO) {
        deliverOutbox(dao, accountId, id, post).also { if (it) refresh() }
    }

    override fun nextId() = 0L

    override fun remove(id: Long) {
        scope.launch(Dispatchers.IO) {
            if (!dao.owns(id, accountId)) return@launch
            dao.delete(id)
            Outbox.delete(id)
        }
    }

    /**
     * Instant notifications: keeps a Graph subscription alive (renewing it, or creating it again if it expired) and tells
     * the relay which address it belongs to. [topic] is only a switch here: null turns the subscription off.
     */
    override suspend fun setPush(topic: String?) {
        val prefs = pushPrefs ?: return
        val id = prefs.getString("subId", null)
        if (topic == null) {
            if (id != null) api.unsubscribe(id)
            prefs.edit().remove("subId").remove("subState").apply()
            return
        }
        val expires = Instant.now().plusSeconds(4200L * 60)
        var state = prefs.getString("subState", null)
        var current = id
        if (current == null || state == null || !api.renewSubscription(current, expires)) {
            state = java.util.UUID.randomUUID().toString()
            current = api.subscribe(com.cemail.app.data.push.Push.graphUrl(), state, expires)
            prefs.edit().putString("subId", current).putString("subState", state).apply()
        }
        val email = selfEmail() ?: return
        com.cemail.app.data.push.Push.registerSubscription(current, email.lowercase(), state, idToken() ?: throw java.io.IOException("the account needs signing in again"))
    }

    override suspend fun refresh(quick: Boolean): Boolean {
        if (pending.get() > 0) return true // changes are on their way; the next sync will see them done
        if (!_syncing.compareAndSet(expect = false, update = true)) return true
        // Runs in the app's scope: see RoomMailRepository.refresh.
        return scope.async(Dispatchers.IO) {
            try {
                changes.flush()
                drafts.owed()
                sync(quick)
                onSignIn(accountId, false)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (signInRejected(e)) onSignIn(accountId, true)
                AppLog.e("sync", "...${accountId.takeLast(4)} Microsoft ${if (quick) "quick" else "full"} sync failed", e)
                false
            } finally {
                _syncing.value = false
            }
        }.await()
    }

    override suspend fun loadOlder(place: MailPlace): Int = withContext(Dispatchers.IO) {
        // Microsoft has folders only: no labels, and the starred messages are not a folder of their own.
        val folder = (place as? MailPlace.InFolder)?.folder ?: return@withContext 0
        val target = wellKnown(folder)?.takeIf { folder != Folder.DRAFTS } ?: return@withContext 0
        try {
            // The newest messages of the folder the phone does not have yet (so a gap is filled, never skipped): their
            // ids first, which is cheap, then each of the missing ones whole.
            val cached = dao.remoteOnes(accountId).mapNotNull { it.remoteId }.toHashSet()
            val missing = api.ids(target, dao.countIn(accountId, folder.name) + OLDER_PAGE).filter { it !in cached }.take(OLDER_PAGE)
            bring(missing.map { api.listed(it) to folder }, "load more")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("sync", "...${accountId.takeLast(4)} Microsoft load more failed", e)
            -1
        }
    }

    override suspend fun searchServer(query: String): Int = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext 0
        try {
            // Where mail is usually looked for; each folder answers with its best matches.
            // The newest matches the phone does not have yet: each search goes further back than the one before.
            val cached = dao.remoteOnes(accountId).mapNotNull { it.remoteId }.toHashSet()
            val found = SEARCHED.flatMap { folder ->
                api.search(wellKnown(folder)!!, query, SEARCH_SCAN / SEARCHED.size).filter { it !in cached }
                    .take(OLDER_PAGE / SEARCHED.size).map { api.listed(it) to folder }
            }
            bring(found, "server search")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("search", "...${accountId.takeLast(4)} Microsoft server search failed", e)
            -1
        }
    }

    /** Saves the messages the phone does not have yet and keeps all of them. Returns how many were new. */
    private suspend fun bring(found: List<Pair<GraphMessage, Folder>>, what: String): Int {
        val cached = dao.remoteOnes(accountId).associateBy { it.remoteId!! }
        var fresh = 0
        for ((m, folder) in found) {
            if (m.id in cached) continue
            dao.insert(m.toEntity(accountId, folder)) // never announced as new mail
            fresh++
        }
        dao.keep(found.map { KeptMessage(accountId, it.first.id) })
        AppLog.i("sync", "...${accountId.takeLast(4)} Microsoft $what: ${found.size} listed, $fresh new")
        return fresh
    }

    private suspend fun sync(quick: Boolean) {
        val cached = dao.remoteOnes(accountId).associateBy { it.remoteId!! }
        // Changes Microsoft does not have yet: what it says of those messages is older.
        val waiting = dao.pendingOfAccount(accountId).map { it.remoteId }.toHashSet()
        val seen = HashSet<String>()
        val done = HashSet<Folder>()
        val arrived = ArrayList<MessageEntity>()
        for (folder in FOLDERS) {
            if (quick && folder != Folder.INBOX) continue
            val target = wellKnown(folder) ?: continue
            try {
                val size = windowSize()
                val listed = api.messages(target, if (folder == Folder.INBOX) size.takeIf { it > 0 } ?: INBOX_LIMIT else (size * 2 / 5).takeIf { it > 0 } ?: OTHER_LIMIT)
                for (m in listed) {
                    seen += m.id
                    val old = cached[m.id]
                    val read = m.isRead
                    val starred = m.flag?.flagStatus == "flagged"
                    if (old == null) {
                        if (dao.localIdOf(accountId, m.id) != null) continue // moved here by the user while this was looking
                        var entity = m.toEntity(accountId, folder)
                        // A message of a muted conversation goes straight to the archive.
                        val thread = entity.threadId
                        if (folder == Folder.INBOX && thread != null && dao.mutedCount(accountId, thread) > 0) {
                            // Sent to Microsoft below, once the message is on the phone.
                            dao.enqueue(PendingChange(accountId, m.id, read = true, folder = Folder.ARCHIVE.name, changedAt = System.currentTimeMillis()))
                            entity = entity.copy(folder = Folder.ARCHIVE.name, read = true)
                        }
                        val localId = dao.insert(entity) // the notification points at this row
                        if (!entity.read && folder == Folder.INBOX && entity.timeMillis > System.currentTimeMillis() - RECENT_MILLIS) {
                            arrived += entity.copy(localId = localId)
                        }
                    } else if (m.id !in waiting && (old.read != read || old.starred != starred || old.folder != folder.name)) {
                        dao.updateState(old.localId, folder.name, read, starred, old.labelIds)
                    }
                }
                done += folder
            } catch (e: GmailHttpException) {
                if (e.code == 401 || e.code == 403) throw e // signed out or no permission: the whole sync fails
                AppLog.e("sync", "...${accountId.takeLast(4)} a Microsoft folder could not be read", e)
            }
        }
        val kept = dao.keptIds(accountId).toHashSet()
        val outside = unlisted(cached.values.filter { row -> runCatching { Folder.valueOf(row.folder) }.getOrNull() in done }, seen) {
            it.remoteId in kept || it.remoteId in waiting
        }
        if (!quick) checkOutside(outside.toCheck.filter { it.remoteId !in waiting })
        changes.flush()
        val gone = outside.gone.mapNotNull { it.remoteId }
        gone.chunked(500).forEach { dao.deleteRemotes(accountId, it) }
        AppLog.i("sync", "...${accountId.takeLast(4)} Microsoft ${if (quick) "quick" else "full"} ok: ${done.size} folder(s), ${seen.size} listed, ${arrived.size} new unread, ${gone.size} removed")
        if (cached.isNotEmpty() && arrived.isNotEmpty()) {
            onNewMail(accountId, arrived.sortedByDescending { it.timeMillis }.map { it.toMail() })
        }
    }

    /**
     * The messages older than the window that stay on the phone: Microsoft says how they are now, and the ones it no longer has
     * there go (one that changes folder gets another id). All the pinned and snoozed ones; of the ones brought by hand, that
     * may be hundreds, a few each time, taking turns.
     */
    private suspend fun checkOutside(rows: List<MessageEntity>) {
        val byId = rows.associateBy { it.remoteId!! }
        val (marked, others) = rows.partition { it.marked }
        val batch = nextBatch(others.map { it.remoteId!! }, marks.get(OUTSIDE_MARK), OUTSIDE_CHECK_LIMIT)
        val gate = Semaphore(4) // as many at a time as Microsoft allows for one mailbox
        coroutineScope {
            for (id in marked.map { it.remoteId!! } + batch) launch {
                gate.withPermit {
                    val row = byId.getValue(id)
                    try {
                        val now = api.message(id, "id,isRead,flag")
                        val starred = now.flag?.flagStatus == "flagged"
                        if (row.read != now.isRead || row.starred != starred) {
                            // Not over something the user has done with it in the meantime.
                            if (dao.pendingOf(accountId, id) == null) dao.updateState(row.localId, row.folder, now.isRead, starred, row.labelIds)
                        }
                    } catch (e: GmailHttpException) {
                        if (e.code == 404) dao.deleteRemotes(accountId, listOf(id)) // any other answer says nothing of the message
                    }
                }
            }
        }
        batch.lastOrNull()?.let { marks.put(OUTSIDE_MARK, it) }
    }

    override suspend fun full(id: Long): Mail? = withContext(Dispatchers.IO) {
        try {
            val light = dao.light(id)?.takeIf { it.accountId == accountId } ?: return@withContext null
            val body = StringBuilder()
            var start = 1
            while (true) {
                val piece = dao.bodyChunk(id, start, CHUNK).orEmpty()
                body.append(piece)
                if (piece.length < CHUNK) break
                start += CHUNK
            }
            var html: StringBuilder? = null
            start = 1
            while (true) {
                val piece = dao.htmlChunk(id, start, CHUNK) ?: break
                (html ?: StringBuilder().also { html = it }).append(piece)
                if (piece.length < CHUNK) break
                start += CHUNK
            }
            light.copy(body = body.toString(), bodyHtml = html?.toString()).toMail()
        } catch (e: Exception) {
            AppLog.e("db", "could not read message $id", e)
            null
        }
    }

    override suspend fun replyInfo(id: Long): Pair<ReplyInfo, String?>? = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext null
        try {
            val m = api.message(remote, "internetMessageId,internetMessageHeaders,conversationId,from,toRecipients,ccRecipients,replyTo")
            fun addresses(list: List<GraphRecipient>) = list.mapNotNull { it.emailAddress?.address }
            ReplyInfo(
                threadId = m.conversationId,
                messageId = m.internetMessageId?.trim()?.takeIf { it.isNotEmpty() },
                references = m.internetMessageHeaders.firstOrNull { it.name.equals("References", true) }?.value?.trim()?.takeIf { it.isNotEmpty() },
                replyTo = addresses(m.replyTo),
                from = listOfNotNull(m.from?.emailAddress?.address),
                to = addresses(m.toRecipients),
                cc = addresses(m.ccRecipients),
            ) to selfEmail()
        } catch (e: Exception) {
            AppLog.e("reply", "could not read the headers of the message", e)
            null
        }
    }

    override suspend fun emptyFolder(folder: Folder): Boolean = withContext(Dispatchers.IO) {
        try {
            val target = wellKnown(folder) ?: return@withContext false
            // Deleting from Deleted Items or Junk is permanent.
            val ids = api.messages(target, 1000).map { it.id }
            ids.forEach { api.delete(it) }
            dao.deleteRemoteInFolder(accountId, folder.name)
            AppLog.i("empty", "...${accountId.takeLast(4)} Microsoft ${folder.name} emptied (${ids.size})")
            true
        } catch (e: Exception) {
            AppLog.e("empty", "could not empty ${folder.name}", e)
            false
        }
    }

    override suspend fun emlFile(id: Long): File? = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext null
        try {
            val subject = dao.light(id)?.subject.orEmpty()
            val dir = File(attachmentsDir, "eml").apply { mkdirs() }
            File(dir, AttachmentFinder.safeFileName(subject.ifBlank { "message" }).take(60) + ".eml").also { it.writeBytes(api.raw(remote)) }
        } catch (e: Exception) {
            AppLog.e("eml", "could not save the message as .eml", e)
            null
        }
    }

    override suspend fun calendarTexts(id: Long): List<String> = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext emptyList()
        try {
            com.cemail.app.data.mail.CalendarParts.cached(attachmentsDir, remote) {
                val message = api.message(remote, "id,hasAttachments")
                // A meeting request carries its calendar part only in the original MIME, not among its attachments.
                val meeting = message.type?.contains("eventMessage", ignoreCase = true) == true
                val parts = if (meeting) com.cemail.app.data.mail.CalendarParts.find(api.raw(remote)) else emptyList()
                parts.ifEmpty {
                    if (!meeting && !message.hasAttachments) {
                        emptyList()
                    } else {
                        api.attachments(remote)
                            .filter {
                                com.cemail.app.data.mail.CalendarParts.isCalendar(it.mimeType, it.filename) &&
                                    it.size <= com.cemail.app.data.mail.CalendarParts.MAX_BYTES
                            }
                            .take(com.cemail.app.data.mail.CalendarParts.MAX_FILES)
                            .map { api.attachmentBytes(remote, it.attachmentId) }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("invite", "could not read the invitation", e)
            emptyList()
        }
    }

    override suspend fun isMailingList(id: Long): Boolean? = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext null
        try {
            api.message(remote, "internetMessageHeaders").internetMessageHeaders
                .any { header -> com.cemail.app.data.mail.Unsubscribe.LIST_HEADERS.any { it.equals(header.name, ignoreCase = true) } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("dates", "could not read the headers", e)
            null
        }
    }

    override suspend fun attachmentsOrNull(id: Long): List<AttachmentInfo>? = withContext(Dispatchers.IO) {
        // Only on this phone: there is nowhere to ask for them, which is not the same as having none.
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext if (dao.owns(id, accountId)) null else emptyList()
        try {
            api.attachments(remote)
        } catch (e: Exception) {
            AppLog.e("attach", "could not list attachments", e)
            null
        }
    }

    override suspend fun attachmentFile(id: Long, attachment: AttachmentInfo): File? = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext null
        try {
            AttachmentCache.file(File(attachmentsDir, remote.filter { it.isLetterOrDigit() }.takeLast(40)), attachment) {
                api.attachmentBytes(remote, attachment.attachmentId)
            }
        } catch (e: Exception) {
            AppLog.e("attach", "download failed", e)
            null
        }
    }

    /** The pictures embedded in a message, fetched when it is opened and then kept in the cache folder. */
    override suspend fun inlineImages(id: Long): Map<String, String> = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext emptyMap()
        try {
            val dir = File(attachmentsDir, "inline/" + remote.filter { it.isLetterOrDigit() }.takeLast(60))
            com.cemail.app.data.mail.InlineCache.load(dir) { runBlocking { api.inlineImages(remote) } }
        } catch (e: Exception) {
            AppLog.e("inline", "could not fetch the embedded pictures", e)
            emptyMap()
        }
    }

    private fun wellKnown(folder: Folder): String? = when (folder) {
        Folder.INBOX -> "inbox"
        Folder.SENT -> "sentitems"
        Folder.DRAFTS -> "drafts"
        Folder.TRASH -> "deleteditems"
        Folder.ARCHIVE -> "archive"
        Folder.SPAM -> "junkemail"
        Folder.OUTBOX -> null
    }

    private companion object {
        val FOLDERS = listOf(Folder.INBOX, Folder.SENT, Folder.DRAFTS, Folder.TRASH, Folder.ARCHIVE, Folder.SPAM)
        val SEARCHED = listOf(Folder.INBOX, Folder.SENT, Folder.ARCHIVE)
        const val INBOX_LIMIT = 100
        const val OTHER_LIMIT = 40
        /** How many of the newest sent messages are looked through for one that may have gone out. */
        const val SENT_LOOKBACK = 25
        const val RECENT_MILLIS = 3L * 24 * 60 * 60 * 1000
        const val CHUNK = 250_000
        const val OUTSIDE_CHECK_LIMIT = 40
        /** The last message outside the window that was checked, in [SyncMarks]: the next full sync goes on from there. */
        const val OUTSIDE_MARK = "outsideChecked"
    }
}

private fun GraphMessage.toEntity(accountId: String, folder: Folder): MessageEntity {
    val isHtml = body?.contentType.equals("html", ignoreCase = true)
    val html = if (isHtml) body?.content.orEmpty() else ""
    val plain = if (isHtml) com.cemail.app.data.gmail.GmailParser.htmlToText(html) else body?.content.orEmpty()
    val draft = folder == Folder.DRAFTS
    fun addresses(list: List<GraphRecipient>) = list.mapNotNull { it.emailAddress?.address }.joinToString(", ")
    return MessageEntity(
        accountId = accountId, remoteId = id, folder = folder.name,
        // A draft shows (and is edited with) the people it is for, not the user's own name.
        senderName = if (draft) addresses(toRecipients) else from?.emailAddress?.name?.takeIf { it.isNotBlank() } ?: from?.emailAddress?.address.orEmpty(),
        cc = if (draft) addresses(ccRecipients) else "", bcc = if (draft) addresses(bccRecipients) else "",
        senderEmail = from?.emailAddress?.address.orEmpty(), subject = subject.orEmpty(), body = plain,
        timeMillis = receivedDateTime?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L,
        read = isRead, starred = flag?.flagStatus == "flagged", pinned = false, snoozedUntil = null,
        hasAttachment = hasAttachments, labelIds = "", bodyHtml = html, threadId = conversationId,
    ).capped()
}
