package com.cemail.app.data.mail

import java.security.MessageDigest

/**
 * Which message a saved reply quotes, written inside the draft. The draft travels to the server and to the user's other
 * devices, so it cannot be this phone's own number for the message (on another phone that number is another message, and
 * its text would be sent to whoever the reply is for): it is when the message arrived and a digest of the account, the
 * sender and the subject, which mean the same everywhere and tell nothing to others.
 */
object QuoteMark {
    fun of(mail: Mail): String = "${mail.timeMillis}-${digest(mail)}"

    /** The message [mark] stands for; null unless there is exactly one: rather no quote than somebody else's text. */
    fun find(mark: String, mails: List<Mail>): Mail? {
        val time = mark.substringBefore('-', "").toLongOrNull() ?: return null // marks of older versions had only a number
        return mails.filter { it.timeMillis == time && it.folder != Folder.DRAFTS && of(it) == mark }.singleOrNull()
    }

    private fun digest(mail: Mail): String =
        MessageDigest.getInstance("SHA-256").digest("${mail.accountId}\n${mail.senderEmail}\n${mail.subject}\n${mail.timeMillis}".toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }
}
