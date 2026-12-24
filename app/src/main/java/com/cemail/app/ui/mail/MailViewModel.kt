package com.cemail.app.ui.mail

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.cemail.app.R
import com.cemail.app.data.mail.DateSection
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Label
import com.cemail.app.data.gmail.AttachmentInfo
import com.cemail.app.data.gmail.OutAttachment
import com.cemail.app.data.gmail.ReplyInfoParser
import com.cemail.app.data.gmail.SignatureHtml
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.MailBox
import com.cemail.app.data.mail.MailRepository
import com.cemail.app.data.mail.Outbox
import com.cemail.app.data.mail.QuoteMark
import com.cemail.app.data.mail.matches
import com.cemail.app.data.mail.withKnownNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.util.Calendar

/** Something the user just did, offered to be undone for a few seconds (Spark-style). */
data class UndoEvent(
    val id: Long,
    @StringRes val message: Int,
    val previous: List<Mail>,
    /** "Undo send": the Outbox message to take back, and the draft to give back to the user. */
    val cancelSend: Long? = null,
    val restore: Draft? = null,
    /** How long the bar stays (an undoable send stays as long as its delay). */
    val durationMillis: Long = 5_000,
    /** The address the message was sent from (with [restore]). */
    val me: String = "",
)

/** A message being written. Saved as text (see [DraftJson]) while it is only on this phone. */
@Serializable
data class Draft(
    val to: String = "",
    val subject: String = "",
    val body: String = "",
    val cc: String = "",
    val bcc: String = "",
    /** The text with its formatting, as HTML (null while nothing is formatted or in plain replies). */
    val html: String? = null,
    @Transient val attachments: List<OutAttachment> = emptyList(),
    /** Set while answering a message: which one, and the ids that keep the reply in its conversation. */
    val replyToId: Long? = null,
    /** true once the account's signature was put into the text, or deliberately left out (it is added only once). */
    val signed: Boolean = false,
    /** The account's HTML signature, added when the message is sent (null = none, or removed for this message). */
    val signatureHtml: String? = null,
    /** A reopened draft's attachments are being fetched from its saved copy, or some of them could not be. */
    val attachmentsPending: Boolean = false,
    val attachmentsMissing: Boolean = false,
    /** The message being answered, as sanitized HTML with its pictures (shown below the text, appended when sending). */
    val quoteHtml: String? = null,
    /** The message's own style sheet, for showing [quoteHtml]. */
    val quoteCss: String = "",
    /** "On <date>, <name> wrote:" and the plain-text version of the original, for the plain half of the message. */
    val quoteHeader: String = "",
    val quoteText: String = "",
    /** Which message [quoteHtml] is, for a saved draft to find it again on any device (see [QuoteMark]). */
    val quoteMark: String? = null,
    /** The original's remote pictures are shown in the preview only if the reader had them on. */
    val quoteShowImages: Boolean = false,
    /** A reopened draft that answers a message: its original is being looked up (quotePending) or no longer exists (quoteMissing). */
    val quotePending: Boolean = false,
    val quoteMissing: Boolean = false,
    /** The saved draft this text was reopened from (and its account): saving again replaces it, sending deletes it. */
    val savedId: Long? = null,
    val savedAccountId: String? = null,
    /** The account (id) the message is sent from; null until the compose screen picks the default one. */
    val fromAccountId: String? = null,
    val threadId: String? = null,
    val inReplyTo: String? = null,
    val references: String? = null,
)

private data class Ui(
    val box: MailBox = MailBox.INBOX,
    val query: String = "",
    val searching: Boolean = false,
    val selection: Set<Long> = emptySet(),
    val openId: Long? = null,
    val draft: Draft? = null,
    val composeId: Int = 0,
    val snoozeTargets: Set<Long>? = null,
    val undo: UndoEvent? = null,
    val labelId: String? = null,
    val expanded: Set<String> = emptySet(),
    val collapsedSections: Set<DateSection> = emptySet(),
    /** A label's messages are being fetched by hand (pull-to-refresh inside it). */
    val labelSyncing: Boolean = false,
    /** Load more / a server search is running, and how many messages the last one brought (null: none yet here). */
    val moreLoading: Boolean = false,
    val moreResult: Int? = null,
)

data class MailUiState(
    val box: MailBox = MailBox.INBOX,
    val query: String = "",
    val searching: Boolean = false,
    val selection: Set<Long> = emptySet(),
    val open: Mail? = null,
    val draft: Draft? = null,
    /** Another number for each message that comes to the compose screen. */
    val composeId: Int = 0,
    val snoozeTargets: Set<Long>? = null,
    val undo: UndoEvent? = null,
    val pinned: List<Mail> = emptyList(),
    val others: List<Mail> = emptyList(),
    val unreadByBox: Map<MailBox, Int> = emptyMap(),
    val syncing: Boolean = false,
    val labels: List<Label> = emptyList(),
    val labelId: String? = null,
    val expanded: Set<String> = emptySet(),
    val unreadByLabel: Map<String, Int> = emptyMap(),
    /** Unread mails in the sub-labels of each label, by its full name. */
    val unreadInside: Map<String, Int> = emptyMap(),
    val collapsedSections: Set<DateSection> = emptySet(),
    /** The other messages of the open message's conversation, newest first. */
    val thread: List<Mail> = emptyList(),
    /** Load more (or a server search, while searching) is running, and how many messages the last one brought. */
    val moreLoading: Boolean = false,
    val moreResult: Int? = null,
    /** Where Load more can look from the list on screen (null: it does not apply there, e.g. Drafts). */
    val olderPlace: com.cemail.app.data.mail.MailPlace? = null,
)

class MailViewModel(
    private val repo: MailRepository,
    /** The store of another account (by id), so a message can be sent from an account other than the one on screen. */
    private val outgoing: (String) -> MailRepository? = { null },
) : ViewModel() {
    private val ui = MutableStateFlow(Ui())

    /** Where a message written from [accountId] is saved and sent: that account's own store, or this one. */
    private fun sender(accountId: String?): MailRepository = accountId?.let(outgoing) ?: repo
    private var undoCounter = 0L

    /** Ids found by the full-text search for the current query (empty while there is no query or it uses operators). */
    private val searchHits = MutableStateFlow<Set<Long>>(emptySet())

    val state: StateFlow<MailUiState> = combine(repo.mails, ui, repo.syncing, repo.labels, searchHits) { rawMails, u, syncing, labels, hits ->
        val mails = withKnownNames(rawMails)
        val now = System.currentTimeMillis()
        val inBox = if (u.labelId != null) mails.filter { u.labelId in it.labelIds && !it.discarded } else mails.filter { it.inBox(u.box, now) }
        val shown = (if (u.query.isBlank()) inBox else mails.filter { !it.discarded && (it.matches(u.query) || it.id in hits) })
            .sortedByDescending { it.timeMillis }
        val showPinned = u.box == MailBox.INBOX && u.labelId == null && u.query.isBlank()
        val open = u.openId?.let { id -> mails.firstOrNull { it.id == id } }
        val conversation = open?.threadId?.let { thread ->
            mails.filter { it.threadId == thread && it.accountId == open.accountId && it.id != open.id && !it.discarded }
                .sortedByDescending { it.timeMillis }
        }.orEmpty()
        MailUiState(
            thread = conversation,
            moreLoading = u.moreLoading, moreResult = u.moreResult, olderPlace = placeOf(u),
            box = u.box, query = u.query, searching = u.searching, selection = u.selection, syncing = syncing || u.labelSyncing,
            labels = labels, labelId = u.labelId, expanded = u.expanded, collapsedSections = u.collapsedSections,
            unreadByLabel = labels.associate { l -> l.id to mails.count { !it.read && l.id in it.labelIds && !it.discarded } },
            unreadInside = com.cemail.app.data.mail.unreadInside(labels, mails.filter { !it.read && !it.discarded }),
            open = open,
            draft = u.draft, composeId = u.composeId, snoozeTargets = u.snoozeTargets, undo = u.undo,
            pinned = if (showPinned) shown.filter { it.pinned } else emptyList(),
            others = if (showPinned) shown.filter { !it.pinned } else shown,
            // The Trash shows no count (what is in it is not pending).
            unreadByBox = MailBox.entries.associateWith { b -> if (b == MailBox.TRASH) 0 else mails.count { !it.read && it.inBox(b, now) } },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MailUiState())

    private fun Mail.inBox(box: MailBox, now: Long) = when (box) {
        MailBox.INBOX -> folder == Folder.INBOX && !isSnoozed(now)
        MailBox.STARRED -> starred && !discarded
        MailBox.SNOOZED -> folder == Folder.INBOX && isSnoozed(now)
        MailBox.SENT -> folder == Folder.SENT
        MailBox.DRAFTS -> folder == Folder.DRAFTS
        MailBox.ARCHIVE -> folder == Folder.ARCHIVE
        MailBox.OUTBOX -> folder == Folder.OUTBOX
        MailBox.SPAM -> folder == Folder.SPAM
        MailBox.TRASH -> folder == Folder.TRASH
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class) // debounce
    private fun followSearch() {
        // The full-text search follows what is typed, a moment after the last key.
        viewModelScope.launch {
            ui.map { it.query }.distinctUntilChanged().debounce(200).collect { query ->
                searchHits.value = if (query.isBlank()) emptySet() else repo.searchIds(query)
            }
        }
    }

    init {
        refresh()
        followSearch()
        // A copy of what is being written, once the typing pauses (see ComposeCopy).
        viewModelScope.launch { ui.map { it.draft }.distinctUntilChanged().debounce(2_000).collect { keepCopy() } }
    }

    /** A message is being written now ([state] tells it a moment later). */
    val writing: Boolean get() = ui.value.draft != null

    /** Saves the message being written on this phone (the app is leaving the screen, or the typing stopped). */
    fun keepCopy(): Job = viewModelScope.launch { withContext(NonCancellable) { ComposeCopy.save { ui.value.draft } } }

    /** Brings back what was being written when Android ended the app, if it did. True if there was something. */
    suspend fun recoverDraft(me: String): Boolean = withContext(NonCancellable) {
        val draft = ComposeCopy.leftover() ?: return@withContext false
        if (writing) {
            putAway(draft, me) // the screen is taken: it goes to Drafts
        } else {
            val job = fetchFiles(draft)
            show(draft)
            job?.start()
        }
        true
    }

    /**
     * Syncs with the server; a failure is told with the same bar that offers Undo. Inside a label, that label's
     * newest messages are fetched too (also when it does not sync on its own).
     */
    fun refresh() {
        viewModelScope.launch {
            var ok = repo.refresh()
            // A failure right after adding an account or changing the network is often over in seconds: ask once more before warning.
            if (!ok) {
                kotlinx.coroutines.delay(4_000)
                ok = repo.refresh()
            }
            val label = ui.value.labelId
            if (label != null) {
                ok = byHand { repo.refreshLabel(label) } && ok
            } else if (ui.value.box == MailBox.ARCHIVE) {
                ok = byHand { repo.refreshArchive() } && ok
            }
            if (!ok) ui.update { it.copy(undo = UndoEvent(++undoCounter, R.string.sync_failed, emptyList())) }
        }
    }

    /** Runs a fetch the sync does not do on its own, with the same spinner as a sync. */
    private suspend fun byHand(fetch: suspend () -> Boolean): Boolean {
        ui.update { it.copy(labelSyncing = true) }
        return try {
            fetch()
        } finally {
            ui.update { it.copy(labelSyncing = false) }
        }
    }

    // --- navigation ---
    fun selectBox(box: MailBox) {
        ui.update { it.copy(box = box, labelId = null, query = "", searching = false, selection = emptySet(), moreResult = null) }
        // Silent if it fails (offline): pulling down tries again and says so.
        if (box == MailBox.ARCHIVE) viewModelScope.launch { byHand { repo.refreshArchive() } }
    }
    fun selectLabel(id: String) = ui.update { it.copy(labelId = id, query = "", searching = false, selection = emptySet(), moreResult = null) }
    fun toggleSection(section: DateSection) = ui.update {
        it.copy(collapsedSections = if (section in it.collapsedSections) it.collapsedSections - section else it.collapsedSections + section)
    }
    fun toggleExpanded(fullName: String) = ui.update {
        it.copy(expanded = if (fullName in it.expanded) it.expanded - fullName else it.expanded + fullName)
    }
    fun setSearching(on: Boolean) = ui.update { it.copy(searching = on, query = if (on) it.query else "") }
    fun setQuery(q: String) = ui.update { it.copy(query = q, moreResult = null) }

    /** Where Load more looks for the list on screen; null where it does not apply (Snoozed, Drafts, Scheduled). */
    private fun placeOf(u: Ui): com.cemail.app.data.mail.MailPlace? {
        u.labelId?.let { return com.cemail.app.data.mail.MailPlace.InLabel(it) }
        return when (u.box) {
            MailBox.STARRED -> com.cemail.app.data.mail.MailPlace.Starred
            MailBox.INBOX -> com.cemail.app.data.mail.MailPlace.InFolder(Folder.INBOX)
            MailBox.SENT -> com.cemail.app.data.mail.MailPlace.InFolder(Folder.SENT)
            MailBox.ARCHIVE -> com.cemail.app.data.mail.MailPlace.InFolder(Folder.ARCHIVE)
            MailBox.SPAM -> com.cemail.app.data.mail.MailPlace.InFolder(Folder.SPAM)
            MailBox.TRASH -> com.cemail.app.data.mail.MailPlace.InFolder(Folder.TRASH)
            MailBox.SNOOZED, MailBox.DRAFTS, MailBox.OUTBOX -> null
        }
    }

    /** Load more, at the end of the list: older messages of this folder or label come from the server. */
    fun loadOlder() {
        val u = ui.value
        val place = placeOf(u) ?: return
        if (u.moreLoading) return
        viewModelScope.launch {
            ui.update { it.copy(moreLoading = true) }
            val n = repo.loadOlder(place)
            ui.update { it.copy(moreLoading = false, moreResult = n) }
            if (n < 0) ui.update { it.copy(undo = UndoEvent(++undoCounter, R.string.load_more_failed, emptyList())) }
        }
    }

    /** Search on the server: what it finds (of any date) is kept on the phone and joins the results. */
    fun searchServer() {
        val u = ui.value
        val query = u.query.trim()
        if (query.isEmpty() || u.moreLoading) return
        viewModelScope.launch {
            ui.update { it.copy(moreLoading = true) }
            val n = repo.searchServer(query)
            // The full-text search runs again, now over what just arrived too.
            searchHits.value = repo.searchIds(query)
            ui.update { it.copy(moreLoading = false, moreResult = if (it.query.trim() == query) n else null) }
            if (n < 0) ui.update { it.copy(undo = UndoEvent(++undoCounter, R.string.search_server_failed, emptyList())) }
        }
    }
    fun open(id: Long) {
        ui.update { it.copy(openId = id) }
        repo.update(setOf(id)) { it.copy(read = true) }
    }
    fun closeMail() = ui.update { it.copy(openId = null) }

    // --- selection ---
    fun toggleSelect(id: Long) = ui.update {
        it.copy(selection = if (id in it.selection) it.selection - id else it.selection + id)
    }
    fun clearSelection() = ui.update { it.copy(selection = emptySet()) }

    /** How long the "Undo" bar stays after an action; the screen keeps it in line with Settings. */
    @Volatile var actionUndoMillis: Long = 5_000

    // --- actions (each one can be undone) ---
    private fun act(ids: Set<Long>, @StringRes message: Int?, closeOpen: Boolean = false, undoable: Boolean = true, transform: (Mail) -> Mail) {
        if (ids.isEmpty()) return
        val before = repo.snapshot(ids)
        // An action that changes nothing (a swipe that fires twice, say) must not replace the "Undo" of the one before it.
        if (before.isEmpty() || before.all { transform(it) == it }) return
        repo.update(ids, transform)
        ui.update {
            it.copy(
                selection = it.selection - ids,
                undo = message?.let { m -> UndoEvent(++undoCounter, m, if (undoable) before else emptyList(), durationMillis = actionUndoMillis) } ?: it.undo,
                openId = if (closeOpen && it.openId in ids) null else it.openId,
            )
        }
    }

    fun archive(ids: Set<Long>) = act(ids, R.string.done_archived, true) { it.copy(folder = Folder.ARCHIVE, snoozedUntil = null) }
    fun trash(ids: Set<Long>) = act(ids, R.string.done_trashed, true) { it.copy(folder = Folder.TRASH, snoozedUntil = null) }
    val canEmptyFolder: Boolean get() = repo.canEmptyFolder
    /** Deletes everything in the Trash or Spam for good (the screen asked first); tells how it went. */
    fun emptyFolder(box: MailBox) {
        val folder = when (box) {
            MailBox.TRASH -> Folder.TRASH
            MailBox.SPAM -> Folder.SPAM
            else -> return
        }
        viewModelScope.launch {
            val ok = repo.emptyFolder(folder)
            ui.update { it.copy(undo = UndoEvent(++undoCounter, if (ok) R.string.done_emptied else R.string.empty_failed, emptyList())) }
        }
    }
    fun spam(ids: Set<Long>) = act(ids, R.string.done_spammed, true) { it.copy(folder = Folder.SPAM, snoozedUntil = null) }
    fun moveToInbox(ids: Set<Long>) = act(ids, null, true) { it.copy(folder = Folder.INBOX, snoozedUntil = null) }
    fun toggleStar(ids: Set<Long>) {
        val turnOn = repo.snapshot(ids).any { !it.starred }
        act(ids, null) { it.copy(starred = turnOn) }
    }
    fun togglePin(ids: Set<Long>) {
        val turnOn = repo.snapshot(ids).any { !it.pinned }
        act(ids, null) { it.copy(pinned = turnOn) }
    }
    fun markRead(ids: Set<Long>, read: Boolean) = act(ids, null, true) { it.copy(read = read) }
    /** Puts a label of the user on the messages, or takes it off. */
    fun setLabel(ids: Set<Long>, labelId: String, on: Boolean) =
        act(ids, null) { it.copy(labelIds = if (on) it.labelIds + labelId else it.labelIds - labelId) }
    fun askSnooze(ids: Set<Long>) = ui.update { it.copy(snoozeTargets = ids) }
    fun dismissSnooze() = ui.update { it.copy(snoozeTargets = null) }
    fun snooze(option: SnoozeOption) {
        val ids = ui.value.snoozeTargets ?: return
        ui.update { it.copy(snoozeTargets = null) }
        val until = option.at(System.currentTimeMillis())
        act(ids, R.string.done_snoozed, true, undoable = false) { it.copy(snoozedUntil = until, read = true) }
    }
    fun undo() {
        val u = ui.value.undo ?: return
        com.ce.kit.log.AppLog.i("undo", "restoring ${u.previous.size} message(s), folder before: ${u.previous.map { it.folder }}")
        if (u.previous.isNotEmpty()) repo.restore(u.previous)
        ui.update { it.copy(undo = null) }
        u.cancelSend?.let { id ->
            viewModelScope.launch {
                // Another message was begun in these seconds: it goes to Drafts, the screen is for this one.
                ui.value.draft?.let { other -> ui.update { it.copy(draft = null) }; putAway(other, u.me) }
                u.restore?.let { draft -> ComposeCopy.save { draft } } // before it leaves the Outbox: never in memory only
                if (!sender(u.restore?.fromAccountId).takeBack(id)) {
                    ComposeCopy.clear()
                    ui.update { it.copy(undo = UndoEvent(++undoCounter, R.string.undo_send_late, emptyList())) }
                    return@launch
                }
                u.restore?.let { show(it) }
            }
        }
    }
    fun dismissUndo(id: Long) = ui.update { if (it.undo?.id == id) it.copy(undo = null) else it }

    // --- compose ---
    fun newDraft(draft: Draft = Draft()) = show(draft)

    /** Puts another message on the compose screen; [saved]: just as it is in Drafts. */
    private fun show(draft: Draft, saved: Boolean = false) {
        untouched = null
        waitingForEditor = saved
        // The number makes the screen anew: the text editor of the message before would write its text into this one.
        ui.update { it.copy(draft = draft, composeId = it.composeId + 1) }
    }

    /**
     * Opens the compose screen at once with [base] (quoted text, subject), then, if the message's headers can be
     * read, fills in the real recipients and the ids that keep the reply in the same conversation.
     * [all] = "reply all"; a forward ([forward]) starts a new conversation with nobody filled in.
     */
    fun startReply(base: Draft, messageId: Long, all: Boolean, forward: Boolean) {
        show(base.copy(replyToId = messageId))
        if (forward) return
        viewModelScope.launch {
            val (info, me) = repo.replyInfo(messageId) ?: return@launch
            val (to, cc) = ReplyInfoParser.recipients(info, me, all)
            val chain = listOfNotNull(info.references, info.messageId).joinToString(" ").ifBlank { null }
            ui.update { s ->
                val d = s.draft?.takeIf { it.replyToId == messageId } ?: return@update s
                s.copy(
                    draft = d.copy(
                        to = if (to.isEmpty()) d.to else committedRecipients(to.joinToString(", ")),
                        cc = if (cc.isEmpty()) d.cc else committedRecipients(cc.joinToString(", ")),
                        threadId = info.threadId, inReplyTo = info.messageId, references = chain,
                    ),
                )
            }
        }
    }

    /** The bin while writing: the text goes away, and so does the draft it was reopened from (here and on the server). */
    fun discardDraft() {
        val d = ui.value.draft ?: return
        ui.update { it.copy(draft = null) }
        dropSavedDraft(d)
        viewModelScope.launch { withContext(NonCancellable) { ComposeCopy.clear() } }
    }

    /** Changes the draft being written from its latest state (several fields can be edited at the same time). */
    fun editDraft(transform: (Draft) -> Draft) = ui.update { s -> s.draft?.let { s.copy(draft = transform(it)) } ?: s }

    /**
     * Re-opens a saved draft for editing. The stored copy stays (here and on the server) while it is edited; closing
     * replaces it with the new text and sending deletes it, so there is never more than one copy of a draft.
     */
    fun editDraft(mail: Mail) {
        if (mail.folder == Folder.DRAFTS && mail.bodyHtml == null) {
            // Being read again from the server: what the phone has of it is not good to be edited (nor saved over it).
            ui.update { it.copy(undo = UndoEvent(++undoCounter, R.string.draft_not_ready, emptyList())) }
            refresh()
            return
        }
        viewModelScope.launch {
            val fromOutbox = mail.folder == Folder.OUTBOX
            // What the phone keeps of a message that only it has: scheduled, or a draft that did not get to the server.
            val kept = if (Outbox.holds(mail.id)) withContext(Dispatchers.IO) { Outbox.load(mail.id) } else null
            // The list holds only the start of a scheduled message: opened from it, the rest was lost.
            val whole = if (fromOutbox && kept?.editable == null) repo.full(mail.id) ?: return@launch else mail
            val draft = (kept?.editable?.let(DraftJson::decode) ?: savedDraft(whole)).copy(
                attachments = kept?.attachments.orEmpty(),
                savedId = mail.id.takeIf { !fromOutbox }, savedAccountId = mail.accountId.takeIf { !fromOutbox },
                // The attachments of a draft are kept in its copy on the server: they are fetched again, and saving waits for them.
                attachmentsPending = mail.hasAttachment && !fromOutbox && kept?.attachments.isNullOrEmpty(), attachmentsMissing = false,
            )
            // A scheduled message is taken out of the Outbox, unless it is just being sent.
            if (fromOutbox) {
                ComposeCopy.save { draft } // first: it will be nowhere else
                if (!repo.takeBack(mail.id)) {
                    ComposeCopy.clear()
                    ui.update { it.copy(undo = UndoEvent(++undoCounter, R.string.outbox_sending, emptyList())) }
                    return@launch
                }
            }
            val job = fetchFiles(draft)
            show(draft, saved = !fromOutbox)
            job?.start() // only once the draft is on screen: the files may already be there
        }
    }

    /** A saved draft as the compose screen edits it. */
    private fun savedDraft(mail: Mail): Draft {
        val savedHtml = mail.bodyHtml?.takeIf { h -> h.isNotBlank() }
        val quoteMark = savedHtml?.let { h -> QUOTE_MARK.find(h)?.groupValues?.get(1) }
        return Draft(
            to = mail.senderName, subject = mail.subject, body = mail.body,
            cc = mail.cc, bcc = mail.bcc, html = savedHtml?.replace(QUOTE_MARK, "")?.replace(SIGNATURE_MARK_FOUND, ""),
            quoteMark = quoteMark, quotePending = quoteMark != null,
            // The signature is not saved in a draft, only that it had one: it is put back as the account has it now.
            signed = savedHtml?.contains(SIGNATURE_MARK_FOUND) != true,
            fromAccountId = mail.accountId.takeIf { id -> id.isNotBlank() }, threadId = mail.threadId, inReplyTo = mail.inReplyTo, references = mail.references,
        )
    }

    /** Starts fetching the attachments a reopened draft still lacks; they join it on screen as soon as they come. */
    private fun fetchFiles(draft: Draft): Job? {
        val id = draft.savedId.takeIf { draft.attachmentsPending }
        if (id == null) {
            draftFiles = null
            return null
        }
        val files = viewModelScope.async { savedFiles(id) }
        draftFiles = files
        return viewModelScope.launch(start = CoroutineStart.LAZY) {
            val (found, complete) = files.await()
            editDraft { d ->
                if (d.savedId != id || !d.attachmentsPending) d
                else d.copy(attachments = found + d.attachments, attachmentsPending = false, attachmentsMissing = !complete)
            }
        }
    }

    /** The message a reopened reply quotes, whole; null if it is not on this phone or cannot be told for sure. */
    suspend fun quoted(mark: String): Mail? = QuoteMark.find(mark, repo.loaded())?.let { repo.full(it.id) }

    /** The attachments of the saved message [id], read from its copy on the server, and whether all of them came. */
    private suspend fun savedFiles(id: Long): Pair<List<OutAttachment>, Boolean> {
        val listed = repo.attachmentsOrNull(id) ?: return emptyList<OutAttachment>() to false
        val files = listed.mapNotNull { info ->
            repo.attachmentFile(id, info)?.let { file -> runCatching { OutAttachment(info.filename, info.mimeType, file.readBytes()) }.getOrNull() }
        }
        return files to (files.size == listed.size)
    }

    /**
     * What the user can change of the draft reopened from Drafts, as the editor first showed it: closed without touching
     * it, it is left alone. Saving it would replace what another app wrote with only what this editor understands of it.
     */
    private var untouched: List<Any?>? = null
    private var waitingForEditor = false

    private fun Draft.edits() = listOf(
        savedId, cleanRecipients(to), cleanRecipients(cc), cleanRecipients(bcc), subject, body, html, signatureHtml, fromAccountId,
        quoteHtml != null || quotePending || quoteMissing,
    )

    /** The editor shows the text of the draft (called again if the screen is made again: only the first time counts). */
    fun editorReady() {
        if (waitingForEditor) untouched = ui.value.draft?.edits()
        waitingForEditor = false
    }

    /** The attachments of the draft being fetched when it was reopened (null: none to fetch). */
    private var draftFiles: kotlinx.coroutines.Deferred<Pair<List<OutAttachment>, Boolean>>? = null

    /**
     * Runs [action] with the draft once its saved attachments are in: they are not lost when the message is closed
     * or sent before they arrived. It runs to the end even if the screen goes away meanwhile, and only then is the copy of
     * what was being written (see [ComposeCopy]) no longer needed.
     */
    private suspend fun withFiles(d: Draft, action: suspend (Draft) -> Unit) = withContext(NonCancellable) {
        var whole = d
        try {
            draftFiles?.takeIf { d.attachmentsPending }?.let { job ->
                val (files, complete) = try { job.await() } catch (_: CancellationException) { emptyList<OutAttachment>() to false }
                whole = d.copy(attachments = files + d.attachments, attachmentsPending = false, attachmentsMissing = !complete)
            }
            action(whole)
            if (!writing) ComposeCopy.clear()
        } catch (e: Exception) {
            // It could not be stored (no room left, say): back on the screen instead of lost.
            com.ce.kit.log.AppLog.e("draft", "the message could not be saved", e)
            if (!writing) show(whole)
        }
    }

    /** Leaves the compose screen: an empty draft is dropped, anything else is kept in Drafts. */
    fun closeCompose(me: String) {
        val draft = ui.value.draft ?: return
        ui.update { it.copy(draft = null) }
        viewModelScope.launch {
            if (draft.savedId != null && draft.edits() == untouched) withContext(NonCancellable) { ComposeCopy.clear() }
            else putAway(draft, me)
        }
    }

    private suspend fun putAway(draft: Draft, me: String) = withFiles(draft) { d -> keepDraft(d, me) }

    private suspend fun keepDraft(d: Draft, me: String) {
        if (d.hasContent) {
            val store = sender(d.fromAccountId)
            // Saved once, on leaving (never while typing), in place of the copy it was reopened from: one draft only.
            val sameAccount = d.savedId != null && d.savedAccountId.orEmpty() == d.fromAccountId.orEmpty()
            // Attachments that could not be fetched again: the old copy, which has them, is kept beside the new one.
            val replace = d.savedId.takeIf { sameAccount && !d.attachmentsMissing }
            store.saveDraft(d.toMail(store.nextId(), me, Folder.DRAFTS), replacing = replace)
            if (d.savedId != null && !sameAccount && !d.attachmentsMissing) sender(d.savedAccountId).discardDraft(d.savedId)
            ui.update { it.copy(undo = UndoEvent(++undoCounter, R.string.done_draft_saved, emptyList())) }
        } else if (d.savedId != null && !d.attachmentsMissing) {
            // Everything was erased: the draft goes away instead of staying empty.
            sender(d.savedAccountId).discardDraft(d.savedId)
        }
    }

    /** After sending (or scheduling) a reopened draft, its saved copy is no longer needed, here or on the server. */
    private fun dropSavedDraft(d: Draft) {
        // Not if its attachments could not be fetched again: they are still in it.
        if (d.attachmentsMissing) return
        d.savedId?.let { sender(d.savedAccountId).discardDraft(it) }
    }

    /**
     * Sends the message. It always goes through the Outbox: it is a saved row, so it goes out even if the app closes
     * meanwhile, and it stays there until the server has it. With an undo delay ([undoMillis]) or a chosen time ([at]) it
     * waits there first, and Undo takes it back into the editor.
     */
    fun send(me: String, undoMillis: Long = 0, at: Long? = null) {
        val draft = ui.value.draft ?: return
        ui.update { it.copy(draft = null) }
        viewModelScope.launch { withFiles(draft) { d -> deliver(d, me, undoMillis, at) } }
    }

    private suspend fun deliver(d: Draft, me: String, undoMillis: Long, at: Long?) {
        val store = sender(d.fromAccountId)
        // Undo brings the text back as a new draft-to-be (its old saved copy is gone).
        val restoreDraft = d.copy(savedId = null, savedAccountId = null)
        val mail = d.toMail(store.nextId(), me, Folder.SENT).copy(editable = DraftJson.encode(restoreDraft))
        val id = store.schedule(mail, at ?: (System.currentTimeMillis() + undoMillis))
        dropSavedDraft(d) // only now that it is safe in the Outbox
        ui.update {
            it.copy(
                undo = UndoEvent(
                    ++undoCounter, if (at != null) R.string.done_scheduled else R.string.done_sending, emptyList(),
                    cancelSend = id.takeIf { at != null || undoMillis > 0 }, restore = restoreDraft,
                    durationMillis = if (at != null) 8_000 else maxOf(5_000, undoMillis), me = me,
                ),
            )
        }
    }

    private fun Draft.toMail(id: Long, me: String, folder: Folder): Mail {
        // An HTML signature goes after the text, in both halves of the message (its pictures become inline parts).
        var finalBody = body
        var finalHtml = html
        var images = emptyList<com.cemail.app.data.gmail.InlineImage>()
        // A draft keeps only a mark of it: the signature is put back, as it is then, when the draft is reopened.
        if (folder == Folder.DRAFTS && signatureHtml != null) {
            finalHtml = (html ?: SignatureHtml.plainToHtml(body)) + SIGNATURE_MARK
        } else signatureHtml?.let { signature ->
            val (merged, inline) = SignatureHtml.merge(html ?: SignatureHtml.plainToHtml(body), signature)
            finalHtml = merged
            images = inline
            finalBody = body.trimEnd() + "\n\n-- \n" + SignatureHtml.toText(signature)
        }
        if (folder == Folder.DRAFTS && quoteMark != null && (quoteHtml != null || quotePending || quoteMissing)) {
            // A saved draft keeps only a mark of the message it answers; the original is looked up again when it is reopened
            // (perhaps on another device, that has it although this one does not).
            finalHtml = (finalHtml ?: SignatureHtml.plainToHtml(finalBody)) + QUOTE_MARK_PREFIX + quoteMark + QUOTE_MARK_SUFFIX
        } else quoteHtml?.let { quote ->
            val (merged, inline) = SignatureHtml.appendQuote(finalHtml ?: SignatureHtml.plainToHtml(finalBody), quoteHeader, quote)
            finalHtml = merged
            images = images + inline
            finalBody = finalBody.trimEnd() + "\n\n" + quoteHeader + "\n" + quoteText
        }
        return Mail(
            id = id, accountId = fromAccountId.orEmpty(), senderName = cleanRecipients(to).joinToString(", "), senderEmail = me, subject = subject, body = finalBody,
            timeMillis = System.currentTimeMillis(), folder = folder, read = true,
            hasAttachment = attachments.isNotEmpty(), outgoing = attachments,
            cc = cleanRecipients(cc).joinToString(", "), bcc = cleanRecipients(bcc).joinToString(", "),
            outgoingHtml = finalHtml, outgoingImages = images,
            threadId = threadId, inReplyTo = inReplyTo, references = references,
        )
    }

    /** Adds files to the message being written, within Gmail's size limit; returns false if some did not fit. */
    fun attach(files: List<OutAttachment>): Boolean {
        val d = ui.value.draft ?: return true
        var total = d.attachments.sumOf { it.size.toLong() }
        val accepted = files.filter { f -> (total + f.size <= MAX_ATTACHMENT_BYTES).also { ok -> if (ok) total += f.size } }
        untouched = null
        ui.update { it.copy(draft = d.copy(attachments = d.attachments + accepted)) }
        return accepted.size == files.size
    }

    fun detach(file: OutAttachment) {
        untouched = null
        ui.update { s -> s.draft?.let { s.copy(draft = it.copy(attachments = it.attachments - file)) } ?: s }
    }

    suspend fun attachments(id: Long): List<AttachmentInfo> = repo.attachments(id)
    suspend fun attachmentFile(id: Long, attachment: AttachmentInfo): java.io.File? = repo.attachmentFile(id, attachment)

    /** Automatic check for new mail: cheap and silent (a failure is simply retried at the next one). */
    fun poll() {
        viewModelScope.launch { repo.refresh(quick = true) }
    }

    suspend fun calendarTexts(id: Long): List<String> = repo.calendarTexts(id)
    suspend fun isMailingList(id: Long): Boolean? = repo.isMailingList(id)
    suspend fun inlineImages(id: Long): Map<String, String> = repo.inlineImages(id)
    suspend fun full(id: Long): Mail? = repo.full(id)
    suspend fun unsubscribeInfo(id: Long) = repo.unsubscribeInfo(id)
    suspend fun isMuted(id: Long) = repo.isMuted(id)

    /** Mutes or unmutes the conversation of a message; muting also closes it and says so. */
    fun setMuted(id: Long, muted: Boolean) {
        repo.setMuted(id, muted)
        if (muted) ui.update { it.copy(openId = null, undo = UndoEvent(++undoCounter, R.string.done_muted, emptyList())) }
    }
    suspend fun userLabels(accountId: String) = repo.userLabels(accountId)

    /** The people who wrote to the user, to offer as recipients while typing. */
    suspend fun senders(): List<com.cemail.app.data.mail.Suggestion> =
        com.cemail.app.data.mail.sendersOf(repo.mails.first())
    suspend fun emlFile(id: Long): java.io.File? = repo.emlFile(id)

    class Factory(
        private val repo: MailRepository,
        private val outgoing: (String) -> MailRepository? = { null },
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = MailViewModel(repo, outgoing) as T
    }
}

enum class SnoozeOption(@StringRes val label: Int) {
    LATER(R.string.snooze_later), TOMORROW(R.string.snooze_tomorrow),
    WEEKEND(R.string.snooze_weekend), NEXT_WEEK(R.string.snooze_next_week);

    fun at(now: Long): Long {
        val c = Calendar.getInstance().apply { timeInMillis = now }
        fun morning() { c.set(Calendar.HOUR_OF_DAY, 8); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0) }
        when (this) {
            LATER -> c.add(Calendar.HOUR_OF_DAY, 3)
            TOMORROW -> { c.add(Calendar.DAY_OF_YEAR, 1); morning() }
            WEEKEND -> {
                do { c.add(Calendar.DAY_OF_YEAR, 1) } while (c.get(Calendar.DAY_OF_WEEK) != Calendar.SATURDAY)
                morning()
            }
            NEXT_WEEK -> {
                do { c.add(Calendar.DAY_OF_YEAR, 1) } while (c.get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY)
                morning()
            }
        }
        return c.timeInMillis
    }
}

/** Gmail refuses messages over 25 MB; files grow by a third when encoded, so the files may add up to 10 MB. */
const val MAX_ATTACHMENT_BYTES = 10L * 1024 * 1024

/** Mark inside a saved draft: which message the draft answers (its original is quoted again when the draft is reopened). */
const val QUOTE_MARK_PREFIX = "<div data-cemail-quote=\""
const val QUOTE_MARK_SUFFIX = "\"></div>"
/** In a saved draft: it ends with the account's signature (added again when it is reopened). */
const val SIGNATURE_MARK = "<div data-cemail-signature=\"\"></div>"
private val SIGNATURE_MARK_FOUND = Regex("""<div data-cemail-signature(?:="")?></div>""")
private val QUOTE_MARK = Regex("""<div data-cemail-quote="([^"]*)"></div>""")
