package com.cemail.app.data.auth

import android.content.Context
import com.cemail.app.data.gmail.GmailHttpException

/** true when the server answered that the saved sign-in (or password) is not valid, not that it could not be reached. */
internal fun signInRejected(e: Throwable): Boolean =
    (e as? GmailHttpException)?.code == 401 || e is javax.mail.AuthenticationFailedException

/** How often in a row an account's sign-in was rejected, and when the user was last told (0: not yet). */
internal data class SignInState(val rejections: Int = 0, val warnedAt: Long = 0)

/** The state after a sync, and whether to tell the user now. */
internal fun SignInState.after(rejected: Boolean, now: Long): Pair<SignInState, Boolean> {
    if (!rejected) return SignInState() to false
    val next = copy(rejections = rejections + 1)
    // Once is not enough: Microsoft now and then rejects a good token. And no more than a reminder every few days.
    val tell = next.rejections >= 2 && (warnedAt == 0L || now - warnedAt > REMIND_MILLIS)
    return (if (tell) next.copy(warnedAt = now) else next) to tell
}

private const val REMIND_MILLIS = 3L * 24 * 60 * 60 * 1000

/** Notices accounts that stopped working until the user signs in again: without this they just went quiet. */
class SignInWatch(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("sign_in_watch", Context.MODE_PRIVATE)

    enum class News { NOTHING, NEEDS_SIGN_IN, WORKS_AGAIN }

    /** Notes how a sync of the account went, and says whether there is something to tell the user. */
    @Synchronized
    fun note(accountId: String, rejected: Boolean): News {
        val state = SignInState(prefs.getInt("$accountId.rejections", 0), prefs.getLong("$accountId.warned", 0L))
        if (!rejected && state == SignInState()) return News.NOTHING
        val (next, tell) = state.after(rejected, System.currentTimeMillis())
        prefs.edit().putInt("$accountId.rejections", next.rejections).putLong("$accountId.warned", next.warnedAt).apply()
        return if (tell) News.NEEDS_SIGN_IN else if (rejected) News.NOTHING else News.WORKS_AGAIN
    }

    /** The account was removed. */
    fun forget(accountId: String) = prefs.edit().remove("$accountId.rejections").remove("$accountId.warned").apply()
}
