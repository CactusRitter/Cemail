package com.cemail.app

import com.ce.kit.log.CrashLog
import com.ce.kit.log.AppLog
import android.app.Application
import com.cemail.app.data.SettingsRepository
import com.cemail.app.data.auth.AccountRepository
import com.cemail.app.data.auth.AccountTokenProvider
import com.ce.kit.auth.GoogleAuth
import com.cemail.app.data.auth.photoProvider
import com.cemail.app.data.gmail.HttpGmailApi
import com.cemail.app.data.mail.RoomMailRepository
import com.cemail.app.data.mail.UnifiedMailRepository
import com.cemail.app.sync.SyncWorker
import com.ce.kit.auth.TokenStore
import com.ce.kit.auth.MicrosoftAuth
import com.cemail.app.data.auth.AuthConfig
import com.cemail.app.data.db.CemailDatabase
import com.cemail.app.data.mail.AttachmentCache
import com.cemail.app.data.mail.DemoData
import com.cemail.app.data.mail.DemoMailRepository
import com.cemail.app.data.mail.MailRepository
import com.cemail.app.data.mail.recoverUnsent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import com.cemail.app.widget.updateWidgets
import kotlinx.coroutines.launch
import com.cemail.app.notify.MailNotifier

/**
 * Manual dependency container, like Cenotes: each piece is created lazily on first use.
 * (No Hilt: the "Ce" apps keep dependencies simple.)
 */
class CemailApplication : Application() {
    val settings: SettingsRepository by lazy { SettingsRepository(this) }
    val updates: com.ce.kit.update.Updates get() = com.ce.kit.CeKit.updates

    val database: CemailDatabase by lazy { CemailDatabase.create(this) }
    val googleAuth: GoogleAuth by lazy { GoogleAuth(this, AuthConfig.googleClientId(), AuthConfig.GOOGLE_SCOPES) }
    val microsoftAuth: MicrosoftAuth by lazy { MicrosoftAuth(this, AuthConfig.microsoftClientId(), AuthConfig.MICROSOFT_SCOPES, AuthConfig.MICROSOFT_REDIRECT) }
    val tokenStore: TokenStore by lazy { TokenStore(this, AuthConfig.TOKEN_ALIAS, AuthConfig.TOKEN_PREFS) }
    /** Proves to the push relay whose account this is; null if the user must sign in again. */
    suspend fun idTokenOf(accountId: String, provider: String): String? = com.ce.kit.auth.TokenProvider(tokenStore).idToken(accountId) {
        if (provider == "MICROSOFT") microsoftAuth.freshAccessToken(it) else googleAuth.freshAccessToken(it)
    }

    /** The picture of each account (kit); the access token comes from the same store and refresh as the mail APIs. */
    val photos: com.ce.kit.auth.AccountPhotos by lazy {
        com.ce.kit.auth.AccountPhotos(this, com.ce.kit.net.CeHttp.client) { key, provider ->
            com.ce.kit.auth.TokenProvider(tokenStore).accessToken(key) {
                if (provider == com.ce.kit.auth.PhotoProvider.GOOGLE) googleAuth.freshAccessToken(it) else microsoftAuth.freshAccessToken(it)
            }
        }
    }
    val accountRepository: AccountRepository by lazy {
        AccountRepository(
            database.accounts(), database.messages(), tokenStore, java.io.File(filesDir, "inline"),
            onRemoved = {
                photos.remove(it)
                java.io.File(downloads, AttachmentCache.folderOf(it)).deleteRecursively()
                com.cemail.app.data.push.Push.forget(this, it)
                signIns.forget(it)
                notifier.signInDone(it)
            },
            onSignedIn = { com.cemail.app.data.push.Push.forget(this, it) },
        )
    }
    /** What was downloaded from the messages, one folder per account (see [AttachmentCache]). */
    private val downloads: java.io.File by lazy { java.io.File(cacheDir, "attachments") }
    private val signIns: com.cemail.app.data.auth.SignInWatch by lazy { com.cemail.app.data.auth.SignInWatch(this) }

    /** Something work without a screen has to tell the user: shown (once) the next time the app is on screen. */
    val notice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val backup: com.cemail.app.data.backup.Backup by lazy {
        com.cemail.app.data.backup.Backup(this, settings, accountRepository, database.messages(), appScope)
    }

    private val repositories = HashMap<String, MailRepository>()

    /** The mail of the account with this id (Gmail, Microsoft or IMAP), created once and kept as long as the process lives. */
    fun mailRepositoryFor(accountId: String): MailRepository = synchronized(repositories) {
        repositories.getOrPut(accountId) {
            val provider = kotlinx.coroutines.runBlocking(Dispatchers.IO) { accountRepository.providerOf(accountId) }
            if (provider == "MICROSOFT") {
                return@getOrPut com.cemail.app.data.graph.MicrosoftMailRepository(
                    accountId,
                    com.cemail.app.data.graph.GraphApi(AccountTokenProvider(accountId, tokenStore) { microsoftAuth.freshAccessToken(it) }),
                    database.messages(), appScope,
                    java.io.File(downloads, AttachmentCache.folderOf(accountId)),
                    selfEmail = { accountRepository.accounts.first().firstOrNull { it.id == accountId }?.email },
                    onNewMail = ::notifyNewMail,
                    onSendProblem = ::tellSendProblem, onSignIn = ::noteSignIn,
                    idToken = { idTokenOf(accountId, "MICROSOFT") },
                    pushPrefs = getSharedPreferences("push-ms-${accountId.filter { it.isLetterOrDigit() }}", MODE_PRIVATE),
                    windowSize = { settings.state.value.syncWindow },
                    marks = com.cemail.app.data.mail.SyncMarks.Prefs(this, accountId),
                )
            }
            if (provider == "IMAP") {
                // Read each time: the password may be changed while the app runs.
                val client = com.cemail.app.data.imap.ImapClient {
                    accountRepository.imapConfig(accountId)
                        ?: com.cemail.app.data.imap.ImapConfig("", "", "", "invalid.invalid", smtpHost = "invalid.invalid")
                }
                return@getOrPut com.cemail.app.data.imap.ImapMailRepository(
                    accountId, client, database.messages(), appScope,
                    java.io.File(downloads, AttachmentCache.folderOf(accountId)),
                    selfEmail = { accountRepository.accounts.first().firstOrNull { it.id == accountId }?.email },
                    onNewMail = ::notifyNewMail,
                    onSendProblem = ::tellSendProblem, onSignIn = ::noteSignIn,
                    marks = com.cemail.app.data.mail.SyncMarks.Prefs(this, accountId),
                    senderName = { settings.state.value.lookOf(accountId).senderName },
                    windowSize = { settings.state.value.syncWindow },
                )
            }
            RoomMailRepository(
                accountId, database.messages(), database.labels(),
                HttpGmailApi(AccountTokenProvider(accountId, tokenStore) { googleAuth.freshAccessToken(it) }), appScope,
                java.io.File(filesDir, "inline/$accountId"),
                java.io.File(downloads, AttachmentCache.folderOf(accountId)),
                selfEmail = { accountRepository.accounts.first().firstOrNull { it.id == accountId }?.email },
                onNewMail = ::notifyNewMail,
                onSendProblem = ::tellSendProblem, onSignIn = ::noteSignIn,
                marks = com.cemail.app.data.mail.SyncMarks.Prefs(this, accountId),
                hidden = settings.state.map { it.hiddenLabels[accountId].orEmpty() }.distinctUntilChanged()
                    .stateIn(appScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, settings.state.value.hiddenLabels[accountId].orEmpty()),
                senderName = { settings.state.value.lookOf(accountId).senderName },
                windowSize = { settings.state.value.syncWindow },
            )
        }
    }

    /** The example messages of the demo mode (looking around without an account). */
    val demoRepository: MailRepository by lazy { DemoMailRepository(DemoData.seed(this), DemoData.labels(this)) }

    private val unified = HashMap<String, MailRepository>()

    /** All these accounts as one mailbox (the unified inbox). */
    fun unifiedRepository(accountIds: List<String>): MailRepository = synchronized(unified) {
        unified.getOrPut(accountIds.joinToString(" ")) { UnifiedMailRepository(accountIds.map(::mailRepositoryFor), appScope) }
    }


    /** With several accounts the launcher menu also offers "Write from <account>" for each (up to 3). */
    private fun updateShortcuts(accounts: List<com.cemail.app.data.db.AccountEntity>) {
        val shortcuts = if (accounts.size < 2) {
            emptyList()
        } else {
            accounts.take(3).map { account ->
                androidx.core.content.pm.ShortcutInfoCompat.Builder(this, "compose-${account.id}")
                    .setShortLabel(settings.state.value.lookOf(account.id).label ?: account.displayName ?: account.email.substringBefore('@'))
                    .setLongLabel(getString(R.string.shortcut_compose_from, account.email))
                    .setIcon(androidx.core.graphics.drawable.IconCompat.createWithResource(this, R.drawable.ic_action_compose))
                    .setIntent(Launches.intent(this, LaunchRequest.Compose(account.id)))
                    .build()
            }
        }
        try {
            androidx.core.content.pm.ShortcutManagerCompat.setDynamicShortcuts(this, shortcuts)
        } catch (e: Exception) {
            AppLog.e("shortcuts", "could not update the launcher shortcuts", e)
        }
    }
    val notifier: MailNotifier by lazy { MailNotifier(this) }

    /** Number of activities on screen: the app counts as open while it is above 0. */
    @Volatile private var visibleActivities = 0

    /** Notifies only when the user is not looking at the app (it already shows the new mail by itself). */
    private fun notifyNewMail(accountId: String, mails: List<com.cemail.app.data.mail.Mail>) {
        val skip = when {
            visibleActivities > 0 -> "app is open"
            !settings.state.value.notifications -> "notifications off"
            !notifier.allowed() -> "Android permission missing"
            else -> null
        }
        if (skip != null) {
            AppLog.i("notif", "${mails.size} new message(s) not announced: $skip")
            return
        }
        AppLog.i("notif", "announcing ${mails.size} new message(s)")
        appScope.launch {
            val accounts = accountRepository.accounts.first()
            // With several accounts the notification says which one: the name the user gave it, or its address.
            val label = accounts.firstOrNull { it.id == accountId }
                ?.let { settings.state.value.lookOf(it.id).label ?: it.email }
                ?.takeIf { accounts.size > 1 }
            notifier.show(accountId, label, mails)
        }
    }

    /** A message went back to Drafts without the server having confirmed it. */
    private fun tellSendProblem(accountId: String, mail: com.cemail.app.data.mail.Mail, problem: com.cemail.app.data.mail.SendProblem) {
        notifier.showSendProblem(accountId, mail, problem)
        notice.value = notifier.sendProblemText(mail, problem)
    }

    /** How the sign-in of an account went in a sync: if the server no longer takes it, the user is told (once, not at every check). */
    private fun noteSignIn(accountId: String, rejected: Boolean) {
        val news = signIns.note(accountId, rejected)
        if (news == com.cemail.app.data.auth.SignInWatch.News.WORKS_AGAIN) notifier.signInDone(accountId)
        if (news == com.cemail.app.data.auth.SignInWatch.News.NEEDS_SIGN_IN) appScope.launch {
            val email = accountRepository.accounts.first().firstOrNull { it.id == accountId }?.email ?: return@launch
            AppLog.i("account", "...${accountId.takeLast(4)} needs signing in again")
            notifier.showSignIn(accountId, email)
            notice.value = getString(R.string.sign_in_again_title, email)
        }
    }

    /** Takes away the notifications of messages that were read, here or elsewhere. */
    suspend fun tidyNotifications() = notifier.tidy(database.messages()::stillNew)

    @OptIn(kotlinx.coroutines.FlowPreview::class) // debounce, for the widgets
    override fun onCreate() {
        super.onCreate()
        com.ce.kit.CeKit.init(this, com.ce.kit.CeAppConfig("Cemail", BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, "CactusRitter/Cemail"))
        com.ce.kit.log.Health.counts = {
            val dao = database.messages()
            linkedMapOf(
                "messages" to dao.count(), "drafts" to dao.countIn("DRAFTS"), "outbox" to dao.countIn("OUTBOX"), "waiting" to dao.pendingCount(),
                "pictures" to java.io.File(filesDir, "inline").walk().count { it.isFile },
            )
        }
        com.cemail.app.data.mail.Outbox.init(java.io.File(filesDir, "outbox"))
        com.cemail.app.ui.mail.ComposeCopy.init(java.io.File(filesDir, "compose"))
        com.cemail.app.data.push.Push.initFirebase(this)
        // The first web view of the process is slow to create (it starts the browser engine): one is made now, when the app
        // is idle after starting, so the first message with pictures does not stall its opening animation.
        android.os.Looper.myQueue().addIdleHandler {
            try { android.webkit.WebView(this).destroy() } catch (e: Exception) { AppLog.e("webview", "could not warm up the web view", e) }
            false
        }
        notifier.createChannel()
        appScope.launch {
            kotlinx.coroutines.flow.combine(accountRepository.accounts, settings.state.map { it.accountLooks }.distinctUntilChanged()) { a, _ -> a }
                .collect { updateShortcuts(it) }
        }
        // Each account's picture comes from Google or Microsoft (unless the user picked one); checked every few days.
        appScope.launch {
            accountRepository.accounts.collect { list ->
                list.forEach { photos.refreshIfStale(it.id, it.photoProvider()) }
            }
        }
        // The widgets redraw whenever the Inbox or the look of the app changes (a short pause first, so a sync counts as one change).
        appScope.launch {
            val look = settings.state.map { listOf(it.themeMode, it.accentPalette, it.accountLooks) }.distinctUntilChanged()
            kotlinx.coroutines.flow.combine(database.messages().inboxSignature().distinctUntilChanged(), look) { inbox, _ -> inbox }.debounce(1_500).collect {
                try { updateWidgets(this@CemailApplication) } catch (e: Exception) { AppLog.e("widget", "could not update the widgets", e) }
            }
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) { visibleActivities++ }
            override fun onActivityStopped(activity: android.app.Activity) {
                visibleActivities--
                appScope.launch { tidyNotifications() } // of what was just read
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
        // The background check follows the shortest interval of any account (each account keeps its own pace inside the worker).
        appScope.launch {
            kotlinx.coroutines.flow.combine(settings.state, accountRepository.accounts) { s, accounts -> SyncWorker.periodFor(s, accounts.map { it.id }) }
                .distinctUntilChanged().collect { SyncWorker.schedule(this@CemailApplication, it) }
        }
        // Instant notifications: whenever the switch or the Gmail accounts change, the relay and Gmail are brought in line
        // (and the daily renewal is scheduled). Without the keys in local.properties this does nothing.
        if (com.cemail.app.data.push.Push.available) {
            appScope.launch {
                kotlinx.coroutines.flow.combine(
                    settings.state.map { it.pushEnabled }.distinctUntilChanged(),
                    accountRepository.accounts.map { list -> list.filter { it.provider == "GMAIL" || it.provider == "MICROSOFT" }.map { it.email }.toSet() }.distinctUntilChanged(),
                ) { on, _ -> on }.collect { on ->
                    com.cemail.app.data.push.PushRenewWorker.schedule(this@CemailApplication, on)
                    com.cemail.app.data.push.Push.sync(this@CemailApplication, on)
                }
            }
        }
        // The copy on the phone keeps to its limit (only now, with nothing on screen yet).
        appScope.launch(Dispatchers.IO) {
            try { com.cemail.app.data.mail.LocalLimit.apply(database.messages(), java.io.File(filesDir, "inline")) } catch (e: Exception) { AppLog.e("storage", "could not trim the local copy", e) }
            try { AttachmentCache.tidy(downloads, accountRepository.accounts.first().map { it.id }.toSet()) } catch (e: Exception) { AppLog.e("storage", "could not clear old downloads", e) }
        }
        // The Outbox: what an earlier run left half way first; then the delivery always follows the earliest message waiting.
        appScope.launch {
            try {
                database.messages().recoverUnsent().forEach { tellSendProblem(it.accountId, it, com.cemail.app.data.mail.SendProblem.UNSURE) }
            } catch (e: Exception) {
                AppLog.e("outbox", "could not recover what was left half way", e)
            }
            database.messages().nextSend().distinctUntilChanged().collect { com.cemail.app.sync.OutboxWorker.schedule(this@CemailApplication, it) }
        }
        // Pinned and snoozed marks of a restored backup go back on their messages as the sync brings them.
        appScope.launch(Dispatchers.IO) { backup.watch() }
        // Snoozed messages come back on time: the wake-up always follows the earliest pending snooze.
        appScope.launch {
            database.messages().nextSnooze().distinctUntilChanged().collect { com.cemail.app.sync.SnoozeWorker.schedule(this@CemailApplication, it) }
        }
    }

    /** Lives as long as the process: work started while leaving a screen always finishes. */
    val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            // Background work (sync, sending) must never close the app: the error is kept for Settings instead.
            CoroutineExceptionHandler { _, error -> CrashLog.write(this, error) },
    )
}
