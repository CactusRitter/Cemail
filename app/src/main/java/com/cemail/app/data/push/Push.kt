package com.cemail.app.data.push

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ce.kit.log.AppLog
import com.cemail.app.BuildConfig
import com.cemail.app.CemailApplication
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Instant notifications ("push"), see docs/PUSH.md. Gmail publishes a note to a Google Pub/Sub topic whenever the Inbox
 * changes; a small relay (a Cloudflare Worker) turns that into a Firebase Cloud Messaging wake-up for this phone, and
 * [PushService] then syncs the account. The relay only learns the address, a history number and this phone's FCM token.
 */
object Push {
    /** All the keys are in local.properties; without them the app simply works without push (15-minute checks). */
    val available: Boolean
        get() = BuildConfig.PUSH_URL.isNotBlank() && BuildConfig.PUSH_APP_KEY.isNotBlank() &&
            BuildConfig.FIREBASE_APP_ID.isNotBlank() && BuildConfig.FIREBASE_API_KEY.isNotBlank()

    private val client = com.ce.kit.net.CeHttp.client
    private val json = "application/json; charset=utf-8".toMediaType()
    private val lock = Mutex()
    private const val RELAY = "relay.proven" // another name than up to 3.3.1: every phone tells the relay again, with proofs

    /** Starts Firebase from BuildConfig (no google-services file, so no keys in git). */
    fun initFirebase(context: Context) {
        if (!available || FirebaseApp.getApps(context).isNotEmpty()) return
        try {
            FirebaseApp.initializeApp(
                context,
                FirebaseOptions.Builder()
                    .setApplicationId(BuildConfig.FIREBASE_APP_ID)
                    .setApiKey(BuildConfig.FIREBASE_API_KEY)
                    .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
                    .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
                    .build(),
            )
        } catch (e: Exception) {
            AppLog.e("push", "could not start Firebase", e)
        }
    }

    private suspend fun token(): String? = suspendCancellableCoroutine { continuation ->
        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) AppLog.e("push", "no FCM token", task.exception)
                continuation.resume(if (task.isSuccessful) task.result else null)
            }
        } catch (e: Exception) {
            AppLog.e("push", "no FCM token", e)
            continuation.resume(null)
        }
    }

    /**
     * Brings both ends in line: this phone's token is registered at the relay for the Gmail accounts (none when
     * [enabled] is false), and every Gmail account is told to publish (or to stop). Safe to call as often as wanted: what is
     * already in place is left alone, unless [force] (the daily [PushRenewWorker], because Gmail's watch lasts about a week).
     */
    suspend fun sync(app: CemailApplication, enabled: Boolean, force: Boolean = false): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            if (!available) return@withContext true
            initFirebase(app)
            val accounts = app.accountRepository.accounts.first().filter { it.provider == "GMAIL" || it.provider == "MICROSOFT" }
            val prefs = app.getSharedPreferences("push", Context.MODE_PRIVATE)
            val previous = prefs.getStringSet("emails", emptySet()).orEmpty()
            val emails = if (enabled) accounts.map { it.email.lowercase() } else emptyList()
            val token = token() ?: return@withContext false
            val now = System.currentTimeMillis()
            fun due(what: String, wanted: String) =
                force || renewalDue(wanted, prefs.getString("told.$what", null), prefs.getLong("at.$what", 0L), now)
            fun told(what: String, wanted: String) = prefs.edit().putString("told.$what", wanted).putLong("at.$what", now).apply()

            var ok = true
            val registration = (listOf(token) + emails.sorted()).hashCode().toString()
            if (due(RELAY, registration)) {
                // The relay only adds this phone to an address with the proof that the account is ours; an account that needs
                // signing in again has none, and is told of after that (see forget).
                val proofs = try {
                    if (enabled) accounts.mapNotNull { a -> app.idTokenOf(a.id, a.provider)?.let { a.email.lowercase() to it } } else emptyList()
                } catch (e: java.io.IOException) {
                    AppLog.e("push", "no proof of the accounts for the relay", e)
                    return@withContext false
                }
                ok = register(token, proofs.map { it.first }, previous.toList(), proofs.map { it.second })
                if (ok) {
                    prefs.edit().putStringSet("emails", emails.toSet()).apply()
                    told(RELAY, registration)
                }
            }
            for (account in accounts) {
                if (!due(account.id, enabled.toString())) continue
                try {
                    app.mailRepositoryFor(account.id).setPush(if (enabled) BuildConfig.PUBSUB_TOPIC else null)
                    told(account.id, enabled.toString())
                    AppLog.i("push", "...${account.id.takeLast(4)} ${account.provider} ${if (enabled) "watching" else "stopped"}")
                } catch (e: Exception) {
                    ok = false
                    AppLog.e("push", "...${account.id.takeLast(4)} ${account.provider} watch failed", e)
                }
            }
            ok
        }
    }

    /** Signed in again, or removed: what its server was told may be gone, so it is told again the next time. */
    fun forget(context: Context, accountId: String) =
        context.getSharedPreferences("push", Context.MODE_PRIVATE).edit()
            .remove("told.$accountId").remove("at.$accountId").remove("told.$RELAY").apply()

    /** The address Microsoft Graph calls with change notifications (the relay's /graph). */
    fun graphUrl(): String = BuildConfig.PUSH_URL.trimEnd('/') + "/graph"

    /** Tells the relay which address a Graph subscription belongs to ([proof]: the account's ID token), and the secret Microsoft will send with it. */
    fun registerSubscription(subscriptionId: String, email: String, clientState: String, proof: String) {
        val body = JSONObject()
            .put("subscriptionId", subscriptionId).put("email", email).put("clientState", clientState)
            .put("proofs", JSONArray(listOf(proof)))
            .toString().toRequestBody(json)
        val request = Request.Builder()
            .url(BuildConfig.PUSH_URL.trimEnd('/') + "/register-ms")
            .header("X-Cemail-Key", BuildConfig.PUSH_APP_KEY)
            .post(body).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw java.io.IOException("relay answered ${response.code}")
        }
    }

    private fun register(token: String, emails: List<String>, previous: List<String>, proofs: List<String>): Boolean = try {
        val body = JSONObject()
            .put("token", token)
            .put("emails", JSONArray(emails))
            .put("previous", JSONArray(previous))
            .put("proofs", JSONArray(proofs))
            .toString().toRequestBody(json)
        val request = Request.Builder()
            .url(BuildConfig.PUSH_URL.trimEnd('/') + "/register")
            .header("X-Cemail-Key", BuildConfig.PUSH_APP_KEY)
            .post(body).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) AppLog.i("push", "relay answered ${response.code}")
            response.isSuccessful
        }
    } catch (e: Exception) {
        AppLog.e("push", "could not reach the relay", e)
        false
    }
}

/** How long what was told to a server is good for (Gmail's watch lasts a week, Microsoft's subscription under 3 days). */
private const val RENEW_MILLIS = 20L * 60 * 60 * 1000

/**
 * Whether something has to be told to a server again: it is not what it was told ([told], at [at]), or that was long ago.
 * The app starts many times a day (Android ends it to save battery) and used to register everything each time.
 */
internal fun renewalDue(wanted: String, told: String?, at: Long, now: Long): Boolean =
    wanted != told || now - at !in 0 until RENEW_MILLIS

/** Receives the wake-up and syncs the account it names. */
class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        val app = application as CemailApplication
        app.appScope.launch { Push.sync(app, app.settings.state.value.pushEnabled) }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["type"] != "gmail" && message.data["type"] != "microsoft") return
        val email = message.data["email"].orEmpty()
        val app = application as CemailApplication
        AppLog.i("push", "wake-up received")
        // A high-priority message gives the app a few seconds: the sync runs right here, with a limit.
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(20_000) {
                val account = app.accountRepository.accounts.first().firstOrNull { it.email.equals(email, ignoreCase = true) }
                account?.let { app.mailRepositoryFor(it.id).refresh(quick = true) }
                app.tidyNotifications() // read on another device meanwhile
            }
        }
    }
}

/** Once a day: tells Gmail again to publish (its watch expires after about a week) and refreshes the registration. */
class PushRenewWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as CemailApplication
        return if (Push.sync(app, app.settings.state.value.pushEnabled, force = true)) Result.success() else Result.retry()
    }

    companion object {
        private const val NAME = "push-renew"

        fun schedule(context: Context, on: Boolean) {
            val manager = WorkManager.getInstance(context)
            if (!on) {
                manager.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<PushRenewWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
