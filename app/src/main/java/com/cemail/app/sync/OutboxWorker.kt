package com.cemail.app.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ce.kit.log.AppLog
import com.cemail.app.CemailApplication
import com.cemail.app.data.mail.Outbox
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException

/**
 * Sends the messages of the Outbox (scheduled, or waiting out their "undo send" seconds) when their time comes.
 * One work request follows the earliest pending message; when it has run it plans the next one. It needs a connection
 * (Android waits for it); a message that still fails is retried by `deliverOutbox` and goes back to Drafts, telling the
 * user, if it never goes.
 */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as CemailApplication
        val dao = app.database.messages()
        working.incrementAndGet()
        try {
            val due = dao.dueOutbox(System.currentTimeMillis())
            if (due.isNotEmpty()) AppLog.i("outbox", "${due.size} message(s) due")
            for (row in due) {
                try {
                    app.mailRepositoryFor(row.accountId).deliver(row.localId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One message that cannot even be read must not hold back the others, nor be asked for without pause.
                    AppLog.e("outbox", "a message could not be processed", e)
                    dao.setSendAt(row.localId, System.currentTimeMillis() + Outbox.RETRY_MILLIS)
                }
            }
        } finally {
            working.decrementAndGet()
        }
        schedule(applicationContext, dao.nextSendOnce())
        return Result.success()
    }

    companion object {
        private const val NAME = "outbox-send"

        /** Workers sending right now. */
        private val working = AtomicInteger(0)

        /** Plans the next delivery for [at] (the earliest message of the Outbox); null cancels it. */
        fun schedule(context: Context, at: Long?) {
            // A new plan replaces the worker there is, also the one that is sending: without it Android may freeze the app
            // in the middle of the message. It plans the next delivery itself when it is done.
            if (working.get() > 0) return
            val manager = WorkManager.getInstance(context)
            if (at == null) {
                manager.cancelUniqueWork(NAME)
                return
            }
            val delay = (at - System.currentTimeMillis()).coerceAtLeast(0)
            manager.enqueueUniqueWork(
                NAME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<OutboxWorker>()
                    .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }
    }
}
