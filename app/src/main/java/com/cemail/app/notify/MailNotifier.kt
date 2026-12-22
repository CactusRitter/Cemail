package com.cemail.app.notify

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.cemail.app.LaunchRequest
import com.cemail.app.Launches
import com.cemail.app.R
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.MailBox
import com.cemail.app.data.mail.SendProblem

/**
 * Tells the user about new mail that arrived while the app was closed. Every message has its own notification, so a later
 * one never takes the place of one not seen yet; those of an account go together, under a summary (Android folds them).
 */
class MailNotifier(private val context: Context) {

    fun createChannel() {
        com.ce.kit.notify.Notifications.ensureChannel(
            context, CHANNEL, context.getString(R.string.notif_channel_name), context.getString(R.string.notif_channel_body),
        )
        // Apart from new mail: someone who silences that still wants to know that a message was not sent.
        com.ce.kit.notify.Notifications.ensureChannel(
            context, CHANNEL_PROBLEMS, context.getString(R.string.notif_problems_name), context.getString(R.string.notif_problems_body),
        )
    }

    /** true if Android lets us show notifications (the runtime permission exists from Android 13). */
    fun allowed(): Boolean = com.ce.kit.notify.Notifications.permissionGranted(context)

    /** @param accountLabel the account's address, shown only when there is more than one account. */
    @SuppressLint("MissingPermission") // checked by allowed()
    fun show(accountId: String, accountLabel: String?, mails: List<Mail>) {
        if (mails.isEmpty() || !allowed()) return
        val manager = NotificationManagerCompat.from(context)
        val newest = mails.sortedByDescending { it.timeMillis }
        // The newest last, and only that one makes a sound: several at once are a single event.
        for (mail in newest.take(MAX_EACH).reversed()) {
            manager.notify(tag(accountId), mail.id.toInt(), single(accountId, accountLabel, mail, silent = mail !== newest.first()))
        }
        val count = (shown(accountId) + mails.map { it.id }).size
        val summary = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open(accountId.hashCode(), LaunchRequest.OpenBox(MailBox.INBOX, accountId)))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .setContentTitle(context.resources.getQuantityString(R.plurals.notif_new_messages, count, count))
            .setContentText(newest.take(MAX_EACH).joinToString(", ") { it.senderName }.take(80))
            .setSubText(accountLabel)
            .setGroup(tag(accountId)).setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
        manager.notify(tag(accountId), SUMMARY, summary.build())
    }

    private fun single(accountId: String, accountLabel: String?, mail: Mail, silent: Boolean): android.app.Notification {
        val subject = mail.subject.ifBlank { context.getString(R.string.no_subject) }
        // The clean body; if nothing readable is left, the subject alone.
        val body = NotificationText.clean(mail.body)
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open(code(mail, 0), LaunchRequest.OpenMail(accountId, mail.id)))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .setWhen(mail.timeMillis)
            .setSubText(accountLabel)
            .setContentTitle(mail.senderName)
            .setContentText(subject)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (body.isEmpty()) subject else subject + "\n" + body))
            .addAction(0, context.getString(R.string.notif_action_read), action(MailActionReceiver.ACTION_READ, accountId, mail, 1))
            // Snooze opens the app's own snooze choices (not Android's, which only hides the notification for a while).
            .addAction(0, context.getString(R.string.action_snooze), open(code(mail, 3), LaunchRequest.Snooze(accountId, listOf(mail.id))))
            .addAction(0, context.getString(R.string.notif_action_delete), action(MailActionReceiver.ACTION_DELETE, accountId, mail, 2))
            .setGroup(tag(accountId))
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setSilent(silent)
            .build()
    }

    /** These messages need no notification any more (one of its buttons was used). */
    fun done(accountId: String, ids: Collection<Long>) {
        val manager = NotificationManagerCompat.from(context)
        ids.forEach { manager.cancel(tag(accountId), it.toInt()) }
        // Android leaves the summary behind when the app takes away the last message under it.
        if ((shown(accountId) - ids.toSet()).isEmpty()) manager.cancel(tag(accountId), SUMMARY)
    }

    /** Takes away the notifications of messages already seen, here or on another device; [stillNew] says which are not. */
    suspend fun tidy(stillNew: suspend (List<Long>) -> List<Long>) {
        val accounts = active().mapNotNull { it.tag?.takeIf { tag -> tag.startsWith(TAG) }?.removePrefix(TAG) }.toSet() - MailActionReceiver.TEST_ACCOUNT
        for (account in accounts) {
            val ids = shown(account)
            done(account, ids - (if (ids.isEmpty()) emptySet() else stillNew(ids.toList()).toSet()))
        }
    }

    private fun active() = context.getSystemService(NotificationManager::class.java).activeNotifications.orEmpty()

    /** The messages of an account with a notification on screen now. */
    private fun shown(accountId: String): Set<Long> =
        active().filter { it.tag == tag(accountId) && it.id != SUMMARY }.map { it.id.toLong() }.toSet()

    /** Messages that came back from a snooze. Their ids are not remembered: they are announced once, as they return. */
    @SuppressLint("MissingPermission") // checked by allowed()
    fun showSnoozed(accountLabel: String?, mails: List<Mail>) {
        if (mails.isEmpty() || !allowed()) return
        for (mail in mails.take(MAX_SNOOZED)) {
            val subject = mail.subject.ifBlank { context.getString(R.string.no_subject) }
            val builder = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                // Tapping opens the message that came back.
                .setContentIntent(open(("snoozed" + mail.id).hashCode(), LaunchRequest.OpenMail(mail.accountId, mail.id)))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setContentTitle(context.getString(R.string.notif_snoozed_title, mail.senderName))
                .setContentText(subject)
                .setSubText(accountLabel)
                .setStyle(NotificationCompat.BigTextStyle().bigText(NotificationText.clean(mail.body).let { if (it.isEmpty()) subject else subject + "\n" + it }))
            NotificationManagerCompat.from(context).notify(("snoozed" + mail.id).hashCode(), builder.build())
        }
    }

    /** A message that did not go out as expected: it is in Drafts, where tapping leads. */
    fun showSendProblem(accountId: String, mail: Mail, problem: SendProblem) = showProblem(
        "send", mail.id.toInt(), context.getString(if (problem == SendProblem.FAILED) R.string.send_failed_title else R.string.send_unsure_title),
        sendProblemText(mail, problem), LaunchRequest.OpenBox(MailBox.DRAFTS, accountId),
    )

    fun sendProblemText(mail: Mail, problem: SendProblem): String = context.getString(
        if (problem == SendProblem.FAILED) R.string.send_failed_body else R.string.send_unsure_body,
        mail.subject.ifBlank { context.getString(R.string.no_subject) },
    )

    /** The server no longer accepts the saved sign-in of an account: no mail arrives until the user signs in again. */
    fun showSignIn(accountId: String, email: String) = showProblem(
        "signin:$accountId", 0, context.getString(R.string.sign_in_again_title, email), context.getString(R.string.sign_in_again_body),
        LaunchRequest.OpenBox(MailBox.INBOX, accountId),
    )

    fun signInDone(accountId: String) = NotificationManagerCompat.from(context).cancel("signin:$accountId", 0)

    @SuppressLint("MissingPermission") // checked by allowed()
    private fun showProblem(tag: String, id: Int, title: String, text: String, request: LaunchRequest) {
        if (!allowed()) return
        val builder = NotificationCompat.Builder(context, CHANNEL_PROBLEMS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open((tag + id).hashCode(), request))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        NotificationManagerCompat.from(context).notify(tag, id, builder.build())
    }

    private fun open(code: Int, request: LaunchRequest): PendingIntent = PendingIntent.getActivity(
        context, code, Launches.intent(context, request), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** A button that acts on the message of the notification. */
    private fun action(name: String, accountId: String, mail: Mail, n: Int): PendingIntent {
        val intent = Intent(context, MailActionReceiver::class.java).setAction(name)
            .setData(Uri.parse("cemail://mail/${mail.id}")) // tells one message's button from another's
            .putExtra(MailActionReceiver.EXTRA_ACCOUNT, accountId)
            .putExtra(MailActionReceiver.EXTRA_IDS, longArrayOf(mail.id))
        return PendingIntent.getBroadcast(context, code(mail, n), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun code(mail: Mail, n: Int) = mail.id.toInt() * 10 + n
    private fun tag(accountId: String) = TAG + accountId

    private companion object {
        const val CHANNEL = "new_mail"
        const val CHANNEL_PROBLEMS = "problems"
        const val TAG = "mail:"
        /** The summary's id: no message has it. */
        const val SUMMARY = -1
        /** Messages with a notification of their own at once; the summary counts the rest. */
        const val MAX_EACH = 8
        const val MAX_SNOOZED = 5
    }
}
