package com.cemail.app.data.mail

import com.cemail.app.data.gmail.GmailParser
import com.cemail.app.data.gmail.SignatureHtml

/** The text of a message, or of one of its parts, in its two versions (null: it does not come in that one). */
internal class Texts(val plain: String? = null, val html: String? = null) {
    private val nothing get() = plain.isNullOrBlank() && html.isNullOrBlank()

    companion object {
        /**
         * The text of a part made of [parts]. With [alternative] they are the same text in several formats; otherwise they go
         * one after the other (the words before and after a photo, what a mailing list adds at the end), also when some
         * of them come in one version only.
         */
        fun of(parts: List<Texts>, alternative: Boolean): Texts {
            val some = parts.filterNot { it.nothing }
            if (some.size < 2) return some.firstOrNull() ?: parts.firstOrNull { it.plain != null || it.html != null } ?: Texts()
            if (alternative) return Texts(some.firstNotNullOfOrNull { it.plain?.ifBlank { null } }, some.mapNotNull { it.html?.ifBlank { null } }.lastOrNull())
            val html = if (some.all { it.html.isNullOrBlank() }) null
            else some.joinToString("") { t -> t.html?.ifBlank { null } ?: SignatureHtml.plainToHtml(t.plain.orEmpty().trimEnd()) }
            val plain = if (some.all { it.plain.isNullOrBlank() }) null
            else some.joinToString("\n") { t -> (t.plain?.ifBlank { null } ?: GmailParser.htmlToText(t.html.orEmpty())).trimEnd() }
            return Texts(plain, html)
        }
    }
}

/**
 * Whether the [html] of a message shows the picture with that Content-ID. One that it does not show (a photo sent from an
 * iPhone together with plain text) would be nowhere to be seen: it is one more file of the message.
 */
internal fun showsPicture(html: String?, cid: String): Boolean =
    html != null && (html.contains("cid:$cid", ignoreCase = true) || html.contains("cid:" + java.net.URLEncoder.encode(cid, "UTF-8"), ignoreCase = true))

/** The name of a file that came without one. */
internal fun fileNameFor(mimeType: String): String {
    val type = mimeType.substringBefore(';').trim().lowercase()
    val extension = EXTENSIONS[type] ?: type.substringAfter('/').takeIf { type.startsWith("image/") || type.startsWith("audio/") || type.startsWith("video/") }
    return "attachment" + extension?.filter { it.isLetterOrDigit() }?.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
}

private val EXTENSIONS = mapOf(
    "application/pdf" to "pdf", "application/zip" to "zip", "message/rfc822" to "eml", "text/plain" to "txt", "text/html" to "html",
    "text/calendar" to "ics", "text/csv" to "csv", "image/jpeg" to "jpg", "image/svg+xml" to "svg", "audio/mpeg" to "mp3",
)
