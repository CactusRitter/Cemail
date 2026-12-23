package com.cemail.app.data.imap

import com.ce.kit.log.AppLog
import com.cemail.app.data.db.LabelDao
import com.cemail.app.data.db.MessageDao
import com.cemail.app.data.db.KeptMessage
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.db.PendingChange
import com.cemail.app.data.gmail.AttachmentFinder
import com.cemail.app.data.gmail.AttachmentInfo
import com.cemail.app.data.gmail.MimeBuilder
import com.cemail.app.data.gmail.ReplyInfo
import com.cemail.app.data.gmail.ReplyInfoParser
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Label
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.MailPlace
import com.cemail.app.data.mail.MailRepository
import com.cemail.app.data.mail.OLDER_PAGE
import com.cemail.app.data.mail.InlineCache
import com.cemail.app.data.mail.SyncMarks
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
import com.cemail.app.data.mail.capped
import com.cemail.app.data.mail.toEntity
import com.cemail.app.data.mail.ftsQuery
import com.cemail.app.data.mail.toMail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import kotlinx.coroutines.withContext
import java.io.File

/**
 * One IMAP/SMTP account cached in Room, like [com.cemail.app.data.mail.RoomMailRepository] does for Gmail: the UI reads
 * only from Room and the network writes into it. A message is identified on the server by its folder and UID, kept as
 * "folder|uid" in `remoteId`. Folders are not labels here: a message lives in exactly one of them.
 */
class ImapMailRepository(
    private val accountId: String,
    private val client: ImapClient,
    private val dao: MessageDao,
    private val scope: CoroutineScope,
    private val attachmentsDir: File,
    private val selfEmail: suspend () -> String? = { null },
    private val onNewMail: (accountId: String, mails: List<Mail>) -> Unit = { _, _ -> },
    private val marks: SyncMarks = SyncMarks.InMemory(),
    /** The name the user chose to send with (Settings); null keeps the one given when the account was added. */
    private val senderName: () -> String? = { null },
    /** How many messages the automatic sync keeps in the Inbox (Settings → Synced messages); 0 = the usual amount. */
    private val windowSize: () -> Int = { 0 },
    /** Tells the user about a message that could not be sent. */
    private val onSendProblem: (accountId: String, mail: Mail, problem: SendProblem) -> Unit = { _, _, _ -> },
    /** Called after each sync: whether the server rejected the password. */
    private val onSignIn: (accountId: String, rejected: Boolean) -> Unit = { _, _ -> },
    /** How long the copy in Sent waits before it is tried again. */
    private val copyPause: Long = 2_000,
) : MailRepository {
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

    /** The user's changes on their way to the server; the ones made without a connection wait for the next sync. */
    private val changes = ChangeQueue(dao, accountId) { change ->
        val (path, uid) = parseRemote(change.remoteId)
        client.withStore { store ->
            client.inFolder(store, path) { folder ->
                change.read?.let { client.setSeen(folder, uid, it) }
                change.starred?.let { client.setFlagged(folder, uid, it) }
                val to = change.folder?.let { Folder.valueOf(it) }
                val target = to?.let { marks.get("role.${roleOf(it)}") }
                when {
                    to == null || target == path -> change.remoteId
                    // The message is numbered again in its new folder: an Undo needs the new number.
                    target != null -> client.move(store, folder, uid, target)?.let { "$target|$it" } ?: change.remoteId
                    to == Folder.TRASH -> change.remoteId.also { client.expunge(folder, uid) }
                    else -> change.remoteId.also { AppLog.i("imap", "no folder for $to: the message stays where it is on the server") }
                }
            }
        }
    }

    /** Applies the change here at once and then on the server. */
    private fun write(edits: List<Pair<Mail, Mail>>) {
        scope.launch(Dispatchers.IO) {
            // All of them on the phone first (and noted for the server), so nothing depends on the connection.
            for ((before, after) in edits) {
                dao.applyChange(after.id, changeOf(accountId, dao.remoteIdOf(after.id), before, after, System.currentTimeMillis())) { it.edited(before, after) }
            }
            for ((_, after) in edits) if (!changes.send(after.id)) break
        }
    }

    override fun add(mail: Mail) {
        scope.launch(Dispatchers.IO) { dao.insert(mail.toEntity(accountId, remoteId = null).copy(localId = 0)) }
    }

    /** The drafts written here live on the phone only, files included. One that another mail app left on the server becomes one of them. */
    override suspend fun saveDraft(mail: Mail, replacing: Long?) = withContext(Dispatchers.IO) {
        val before = replacing?.let { dao.remoteIdOf(it, accountId) }
        val localId = dao.replaceDraft(mail.toEntity(accountId, remoteId = null).copy(localId = 0, folder = Folder.DRAFTS.name), replacing)
        Outbox.save(localId, mail.outgoing, emptyList())
        replacing?.let(Outbox::delete)
        before?.let { binOnServer(it) }
        Unit
    }

    override fun discardDraft(id: Long) {
        scope.launch(Dispatchers.IO) {
            if (!dao.owns(id, accountId)) return@launch
            val remote = dao.remoteIdOf(id, accountId)
            remote?.let { binOnServer(it, now = false) } // noted first: without it, the next sync would bring the draft back
            dao.delete(id)
            Outbox.delete(id)
            if (remote != null) changes.flush()
        }
    }

    /**
     * The copy on the server of a draft that is no longer wanted there (saved again here, sent, or thrown away) goes to its
     * Trash; without a connection, with the next sync.
     */
    private suspend fun binOnServer(remote: String, now: Boolean = true) {
        dao.enqueue(PendingChange(accountId, remote, read = true, folder = Folder.TRASH.name, changedAt = System.currentTimeMillis()))
        if (now) scope.launch(Dispatchers.IO) { changes.flush() }
    }

    /** The IMAP way of sending: SMTP, then a copy in Sent (SMTP servers do not keep one). */
    private val post = OutboxPost(
        load = ::full,
        transmit = { mail, messageId ->
            withContext(Dispatchers.IO) {
                val raw = MimeBuilder.build(
                    mail.senderName, mail.subject, mail.body, mail.outgoing, mail.cc, mail.bcc, mail.outgoingHtml,
                    mail.inReplyTo, mail.references, mail.outgoingImages, messageId = messageId,
                )
                keepCopy(client.send(raw, senderName()))
            }
        },
        // The copy in Sent is put there after sending: if it is there it went out; if not, nobody can tell.
        wasSent = { messageId ->
            withContext(Dispatchers.IO) {
                marks.get("role.SENT")?.let { path -> client.withStore { store -> client.find(store, path, messageId) } }?.let { true }
            }
        },
        onProblem = { mail, problem -> onSendProblem(accountId, mail, problem) },
    )

    /**
     * The copy in Sent of a message that has just gone out: the only one there will be, so it is tried again if it fails, and
     * the folder is made if the server has none.
     */
    private suspend fun keepCopy(sent: ByteArray) {
        for (attempt in 1..COPY_TRIES) {
            try {
                client.withStore { store ->
                    // What was noted of the folder may be old (renamed, or never there): after a failure it is looked for again.
                    val path = marks.get("role.SENT")?.takeIf { attempt == 1 } ?: mainFolders(client.folders(store))[Role.SENT] ?: client.createSent(store)
                    marks.put("role.SENT", path)
                    client.appendTo(store, path, sent, seen = true)
                }
                return
            } catch (e: Exception) {
                AppLog.e("send", "sent, but the copy in Sent could not be saved (attempt $attempt)", e)
                if (attempt < COPY_TRIES) kotlinx.coroutines.delay(copyPause * attempt)
            }
        }
    }

    /** IMAP messages have no conversation id here, so there is nothing to mute. */
    override suspend fun isMuted(id: Long): Boolean = false
    override fun setMuted(id: Long, muted: Boolean) = Unit

    override suspend fun unsubscribeInfo(id: Long): UnsubscribeInfo? = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext null
        val (path, uid) = parseRemote(remote)
        try {
            val h = client.withStore { store -> client.inFolder(store, path, readOnly = true) { client.headers(it, uid, Unsubscribe.HEADERS) } }
            Unsubscribe.parse(h["List-Unsubscribe"], h["List-Unsubscribe-Post"])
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

    override suspend fun refresh(quick: Boolean): Boolean {
        if (!_syncing.compareAndSet(expect = false, update = true)) return true
        // Runs in the app's scope: see RoomMailRepository.refresh.
        return scope.async(Dispatchers.IO) {
            try {
                changes.flush()
                sync(quick)
                onSignIn(accountId, false)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (signInRejected(e)) onSignIn(accountId, true)
                AppLog.e("sync", "...${accountId.takeLast(4)} IMAP ${if (quick) "quick" else "full"} sync failed", e)
                false
            } finally {
                _syncing.value = false
            }
        }.await()
    }

    override suspend fun loadOlder(place: MailPlace): Int = withContext(Dispatchers.IO) {
        // IMAP has folders only (no labels, and the starred messages are spread over all of them).
        val folder = (place as? MailPlace.InFolder)?.folder?.takeIf { it != Folder.DRAFTS && it != Folder.OUTBOX } ?: return@withContext 0
        try {
            client.withStore { store ->
                val path = marks.get("role.${roleOf(folder)}") ?: return@withStore 0
                // What the phone already holds of that folder: Load more brings the newest of the rest.
                val have = db { dao.remoteOnes(accountId) }.mapNotNull { row ->
                    row.remoteId?.takeIf { folderOf(it) == path }?.let { parseRemote(it).second }
                }.toHashSet()
                client.inFolder(store, path, readOnly = true) { f ->
                    bring(path, folder, client.missingNewest(f, have, OLDER_PAGE), "load more")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("sync", "...${accountId.takeLast(4)} IMAP load more failed", e)
            -1
        }
    }

    override suspend fun searchServer(query: String): Int = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext 0
        try {
            client.withStore { store ->
                // Where mail is usually looked for; each folder answers with its newest matches.
                var fresh = 0
                val remotes = db { dao.remoteOnes(accountId) }.mapNotNull { it.remoteId }
                for (folder in SEARCHED) {
                    val path = marks.get("role.${roleOf(folder)}") ?: continue
                    val have = remotes.filter { folderOf(it) == path }.map { parseRemote(it).second }.toHashSet()
                    fresh += client.inFolder(store, path, readOnly = true) { f ->
                        bring(path, folder, client.search(f, query, have, OLDER_PAGE / SEARCHED.size), "server search")
                    }
                }
                fresh
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("search", "...${accountId.takeLast(4)} IMAP server search failed", e)
            -1
        }
    }

    /** Saves the messages of [path] the phone does not have yet and keeps all of them. Returns how many were new. */
    private fun bring(path: String, folder: Folder, messages: List<RemoteMessage>, what: String): Int {
        val cached = db { dao.remoteOnes(accountId) }.mapNotNull { it.remoteId }.toHashSet()
        var fresh = 0
        for (m in messages) {
            val remote = "$path|${m.uid}"
            if (remote in cached) continue
            db { dao.insert(entityOf(remote, folder, m)) } // never announced as new mail
            fresh++
        }
        db { dao.keep(messages.map { KeptMessage(accountId, "$path|${it.uid}") }) }
        AppLog.i("sync", "...${accountId.takeLast(4)} IMAP $what: ${messages.size} listed, $fresh new")
        return fresh
    }

    /** The row for a message of the server, read whole. */
    private fun entityOf(remote: String, folder: Folder, m: RemoteMessage): MessageEntity {
        val parsed = client.parse(m.message)
        val draft = folder == Folder.DRAFTS
        return MessageEntity(
            accountId = accountId, remoteId = remote, folder = folder.name,
            // A draft shows (and is edited with) the people it is for, not the user's own name.
            senderName = if (draft) parsed.to else parsed.fromName, cc = if (draft) parsed.cc else "", bcc = if (draft) parsed.bcc else "",
            senderEmail = parsed.fromEmail, subject = parsed.subject,
            body = parsed.body, timeMillis = parsed.timeMillis, read = m.seen, starred = m.flagged,
            pinned = false, snoozedUntil = null, hasAttachment = parsed.hasAttachment,
            labelIds = "", bodyHtml = parsed.html, threadId = null, replyRefs = if (draft) client.replyRefs(m.message) else "",
        ).capped()
    }

    private fun <T> db(block: suspend () -> T): T = runBlocking { block() } // already on an IO thread

    private fun sync(quick: Boolean) {
        client.withStore { store ->
            val folders = client.folders(store)
            val byRole = mainFolders(folders)
            for (role in listOf(Role.INBOX, Role.SENT, Role.DRAFTS, Role.TRASH, Role.ARCHIVE, Role.JUNK)) {
                byRole[role]?.let { marks.put("role.$role", it) }
            }
            val wanted = folders.filter { it.role in SYNCED }.sortedBy { it.role.ordinal }
                .filter { !quick || it.role == Role.INBOX }
            val cached = db { dao.remoteOnes(accountId) }.associateBy { it.remoteId!! }.toMutableMap()
            // Changes the server does not have yet: what it says of those messages is older.
            val waiting = db { dao.pendingOfAccount(accountId) }.map { it.remoteId }.toHashSet()
            val kept = db { dao.keptIds(accountId) }.toHashSet()
            // The first sync of an account brings in its whole window: that is not "new mail". But a mailbox that was empty has had it.
            val first = cached.isEmpty() && marks.get("wasEmpty") != "1"
            val seen = HashSet<String>()
            val done = HashSet<String>()
            val arrived = ArrayList<MessageEntity>()
            for (f in wanted) {
                try {
                    client.inFolder(store, f.path) { folder ->
                        val validity = folder.uidValidity.toString()
                        val before = marks.get("uidv.${f.path}")
                        if (before != validity) {
                            // The server renumbered this folder: what is cached from it no longer matches.
                            cached.entries.filter { folderOf(it.key) == f.path }.forEach { (key, row) ->
                                db { dao.delete(row.localId) }
                                cached.remove(key)
                            }
                            // The files downloaded from it are kept by number too.
                            if (before != null) attachmentsDir.deleteRecursively()
                            marks.put("uidv.${f.path}", validity)
                        }
                        val size = windowSize()
                        val limit = if (f.role == Role.INBOX) size.takeIf { it > 0 } ?: INBOX_LIMIT else (size * 2 / 5).takeIf { it > 0 } ?: OTHER_LIMIT
                        for (m in client.window(folder, limit)) {
                            val remote = "${f.path}|${m.uid}"
                            seen += remote
                            val old = cached[remote]
                            if (old == null) {
                                if (remote in waiting) continue // a draft thrown away here that the server still has
                                if (db { dao.localIdOf(accountId, remote) } != null) continue // moved here by the user while this was looking
                                val entity = entityOf(remote, folderOf(f.role), m)
                                val localId = db { dao.insert(entity) } // the notification points at this row
                                if (!entity.read && f.role == Role.INBOX && entity.timeMillis > System.currentTimeMillis() - RECENT_MILLIS) {
                                    arrived += entity.copy(localId = localId)
                                }
                            } else if (remote !in waiting && (old.read != m.seen || old.starred != m.flagged)) {
                                db { dao.updateState(old.localId, old.folder, m.seen, m.flagged, old.labelIds) }
                            }
                        }
                        // The ones older than the window that stay (pinned, snoozed, brought by hand): the server says how they are
                        // now, and the ones it no longer has go.
                        val outside = cached.values.filter { row ->
                            val remote = row.remoteId!!
                            (row.marked || remote in kept) && folderOf(remote) == f.path && remote !in seen && remote !in waiting
                        }
                        val now = client.flags(folder, outside.map { parseRemote(it.remoteId!!).second })
                        for (row in outside) {
                            val flags = now[parseRemote(row.remoteId!!).second]
                            if (flags == null) {
                                db { dao.deleteRemotes(accountId, listOf(row.remoteId)) }
                            } else {
                                val read = flags.contains(javax.mail.Flags.Flag.SEEN)
                                val starred = flags.contains(javax.mail.Flags.Flag.FLAGGED)
                                if (row.read != read || row.starred != starred) db { dao.updateState(row.localId, row.folder, read, starred, row.labelIds) }
                            }
                        }
                    }
                    done += f.path
                } catch (e: Exception) {
                    // One folder failing must not stop the others; its messages are left as they are.
                    AppLog.e("sync", "...${accountId.takeLast(4)} IMAP folder could not be read", e)
                }
            }
            val gone = unlisted(cached.values.filter { folderOf(it.remoteId!!) in done }, seen) { it.remoteId in kept || it.remoteId in waiting }
                .gone.mapNotNull { it.remoteId }
            gone.chunked(500).forEach { chunk -> db { dao.deleteRemotes(accountId, chunk) } }
            AppLog.i("sync", "...${accountId.takeLast(4)} IMAP ${if (quick) "quick" else "full"} ok: ${done.size} folder(s), ${seen.size} listed, ${arrived.size} new unread, ${gone.size} removed")
            if (!first && arrived.isNotEmpty()) {
                onNewMail(accountId, arrived.sortedByDescending { it.timeMillis }.map { it.toMail() })
            }
            if (!quick) marks.put("wasEmpty", if (seen.isEmpty() && done.size == wanted.size) "1" else "0")
        }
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
        val (path, uid) = parseRemote(remote)
        try {
            val h = client.withStore { store ->
                client.inFolder(store, path, readOnly = true) { client.headers(it, uid, ReplyInfoParser.HEADERS) }
            }
            ReplyInfo(
                threadId = null,
                messageId = h["Message-ID"]?.trim()?.takeIf { it.isNotEmpty() },
                references = h["References"]?.trim()?.takeIf { it.isNotEmpty() },
                replyTo = ReplyInfoParser.addresses(h["Reply-To"]),
                from = ReplyInfoParser.addresses(h["From"]),
                to = ReplyInfoParser.addresses(h["To"]),
                cc = ReplyInfoParser.addresses(h["Cc"]),
            ) to selfEmail()
        } catch (e: Exception) {
            AppLog.e("reply", "could not read the headers of the message", e)
            null
        }
    }

    override suspend fun emptyFolder(folder: Folder): Boolean = withContext(Dispatchers.IO) {
        val path = marks.get("role.${roleOf(folder)}") ?: return@withContext false
        try {
            client.withStore { store -> client.inFolder(store, path) { client.expungeAll(it) } }
            dao.deleteRemoteInFolder(accountId, folder.name)
            AppLog.i("empty", "...${accountId.takeLast(4)} IMAP ${folder.name} emptied")
            true
        } catch (e: Exception) {
            AppLog.e("empty", "could not empty ${folder.name}", e)
            false
        }
    }

    override suspend fun emlFile(id: Long): File? = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext null
        val (path, uid) = parseRemote(remote)
        try {
            val bytes = client.withStore { store -> client.inFolder(store, path, readOnly = true) { client.raw(it, uid) } }
                ?: return@withContext null
            val subject = dao.light(id)?.subject.orEmpty()
            val dir = File(attachmentsDir, "eml").apply { mkdirs() }
            File(dir, AttachmentFinder.safeFileName(subject.ifBlank { "message" }).take(60) + ".eml").also { it.writeBytes(bytes) }
        } catch (e: Exception) {
            AppLog.e("eml", "could not save the message as .eml", e)
            null
        }
    }

    override suspend fun calendarTexts(id: Long): List<String> = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext emptyList()
        try {
            com.cemail.app.data.mail.CalendarParts.cached(attachmentsDir, remote) {
                val (path, uid) = parseRemote(remote)
                client.withStore { store -> client.inFolder(store, path, readOnly = true) { client.calendarParts(it, uid) } }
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
            val (path, uid) = parseRemote(remote)
            client.withStore { store ->
                client.inFolder(store, path, readOnly = true) { client.headers(it, uid, com.cemail.app.data.mail.Unsubscribe.LIST_HEADERS) }
            }.isNotEmpty()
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
        val (path, uid) = parseRemote(remote)
        try {
            client.withStore { store -> client.inFolder(store, path, readOnly = true) { client.attachments(it, uid) } }
        } catch (e: Exception) {
            AppLog.e("attach", "could not list attachments", e)
            null
        }
    }

    override suspend fun attachmentFile(id: Long, attachment: AttachmentInfo): File? = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext null
        val (path, uid) = parseRemote(remote)
        try {
            AttachmentCache.file(File(attachmentsDir, remote.filter { it.isLetterOrDigit() }), attachment) {
                client.withStore { store ->
                    client.inFolder(store, path, readOnly = true) { client.attachmentBytes(it, uid, attachment.attachmentId) }
                }
            }
        } catch (e: Exception) {
            AppLog.e("attach", "download failed", e)
            null
        }
    }

    /** The pictures embedded in a message, fetched when it is opened and then kept in the cache folder. */
    override suspend fun inlineImages(id: Long): Map<String, String> = withContext(Dispatchers.IO) {
        val remote = dao.remoteIdOf(id, accountId) ?: return@withContext emptyMap()
        val (path, uid) = parseRemote(remote)
        try {
            val dir = File(attachmentsDir, "inline/" + remote.filter { it.isLetterOrDigit() }.takeLast(60))
            InlineCache.load(dir) {
                client.withStore { store -> client.inFolder(store, path, readOnly = true) { client.inlineImages(it, uid) } }
            }
        } catch (e: Exception) {
            AppLog.e("inline", "could not fetch the embedded pictures", e)
            emptyMap()
        }
    }

    private fun folderOf(remote: String) = remote.substringBeforeLast('|')

    private fun parseRemote(remote: String): Pair<String, Long> =
        remote.substringBeforeLast('|') to remote.substringAfterLast('|').toLong()

    private fun folderOf(role: Role) = when (role) {
        Role.INBOX -> Folder.INBOX
        Role.SENT -> Folder.SENT
        Role.DRAFTS -> Folder.DRAFTS
        Role.TRASH -> Folder.TRASH
        Role.JUNK -> Folder.SPAM
        else -> Folder.ARCHIVE
    }

    private fun roleOf(folder: Folder) = when (folder) {
        Folder.INBOX -> Role.INBOX
        Folder.SENT -> Role.SENT
        Folder.DRAFTS -> Role.DRAFTS
        Folder.TRASH -> Role.TRASH
        Folder.ARCHIVE -> Role.ARCHIVE
        Folder.SPAM -> Role.JUNK
        Folder.OUTBOX -> Role.OTHER
    }

    private companion object {
        val SYNCED = setOf(Role.INBOX, Role.SENT, Role.DRAFTS, Role.TRASH, Role.ARCHIVE, Role.JUNK)
        val SEARCHED = listOf(Folder.INBOX, Folder.SENT, Folder.ARCHIVE)
        const val INBOX_LIMIT = 80
        const val OTHER_LIMIT = 30
        const val RECENT_MILLIS = 3L * 24 * 60 * 60 * 1000
        const val CHUNK = 250_000
        const val COPY_TRIES = 3
    }
}
