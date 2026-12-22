package com.cemail.app.data.mail

import com.cemail.app.data.gmail.GmailHttpException
import com.sun.mail.smtp.SMTPAddressFailedException
import com.sun.mail.smtp.SMTPSendFailedException
import java.io.IOException
import java.util.UUID
import javax.mail.MessagingException
import javax.mail.SendFailedException

/** The message never left the phone: what failed came before (the sign-in, the connection to the server). */
class NotSentException(cause: Throwable) : IOException(cause.message, cause)

/** What an error while sending says about the message. */
internal enum class SendFailure {
    /** It surely did not go out: it can be tried again. */
    NOT_SENT,
    /** The server does not want it (an address that does not exist, too big): trying again gives the same. */
    REFUSED,
    /** The connection was lost after it left: the server may have it. Never sent again without asking first. */
    UNSURE,
}

internal fun sendFailureOf(e: Throwable): SendFailure = when (e) {
    is NotSentException -> SendFailure.NOT_SENT
    is GmailHttpException -> when (e.code) {
        400, 413 -> SendFailure.REFUSED
        in 500..599 -> SendFailure.UNSURE
        else -> SendFailure.NOT_SENT
    }
    is SMTPSendFailedException -> smtpFailure(e.returnCode)
    is SendFailedException -> smtpFailure(generateSequence(e.nextException) { (it as? MessagingException)?.nextException }
        .filterIsInstance<SMTPAddressFailedException>().firstOrNull()?.returnCode ?: 550)
    is java.net.ConnectException, is java.net.UnknownHostException, is java.net.NoRouteToHostException,
    is javax.net.ssl.SSLHandshakeException, is javax.net.ssl.SSLPeerUnverifiedException -> SendFailure.NOT_SENT
    // Android says it this way when the connection itself timed out; any other timeout came later.
    is java.net.SocketTimeoutException ->
        if (e.message.orEmpty().startsWith("failed to connect")) SendFailure.NOT_SENT else SendFailure.UNSURE
    is IOException, is MessagingException -> SendFailure.UNSURE
    else -> SendFailure.NOT_SENT // while the message was being put together
}

/** An SMTP answer: 4xx is "not now", 5xx is "no"; anything else is a connection that was cut. */
private fun smtpFailure(code: Int) = when (code) {
    in 400..499 -> SendFailure.NOT_SENT
    in 500..599 -> SendFailure.REFUSED
    else -> SendFailure.UNSURE
}

/** What becomes of a message of the Outbox whose sending did not end well. */
internal enum class SendStep {
    /** It stays in the Outbox and is tried again in a moment. */
    RETRY,
    /** It stays in the Outbox; in a moment the server is asked whether it has it. */
    CHECK_LATER,
    /** Nobody has it: it is sent now. */
    SEND,
    /** The server has it. */
    SENT,
    /** Back to Drafts, telling the user that it was not sent. */
    DRAFT_FAILED,
    /** Back to Drafts, telling the user that it may have been sent. */
    DRAFT_UNSURE,
}

/** After an attempt that failed with [failure]; the first one was at [firstTryAt]. */
internal fun stepAfter(failure: SendFailure, firstTryAt: Long, now: Long): SendStep = when {
    failure == SendFailure.REFUSED -> SendStep.DRAFT_FAILED
    failure == SendFailure.UNSURE -> SendStep.CHECK_LATER
    // Counted from the first attempt, not from the time it was scheduled for: the phone may have had no connection then.
    now - firstTryAt >= Outbox.GIVE_UP_MILLIS -> SendStep.DRAFT_FAILED
    else -> SendStep.RETRY
}

/**
 * Before trying again a message whose last attempt was cut short (the connection was lost, or Android ended the app).
 * [answered]: the server could be asked; [found]: what it said (null: this kind of account cannot tell).
 */
internal fun stepAfterAsking(answered: Boolean, found: Boolean?, firstTryAt: Long, now: Long): SendStep = when {
    answered && found == true -> SendStep.SENT
    answered && found == false -> SendStep.SEND
    answered || now - firstTryAt >= Outbox.GIVE_UP_MILLIS -> SendStep.DRAFT_UNSURE
    else -> SendStep.CHECK_LATER
}

/** A Message-ID of our own, so the message can be recognised later: "<random@domain of the sender>", as mail apps do. */
internal fun newMessageId(from: String?): String =
    "<${UUID.randomUUID()}@${from?.substringAfter('@', "")?.trim()?.ifEmpty { null } ?: "cemail.app"}>"

/** What the user is told about a message that did not go out as expected. */
enum class SendProblem { FAILED, UNSURE }
