package com.cemail.app.data.gmail

import com.cemail.app.data.mail.InlineCache
import com.cemail.app.data.mail.fileNameFor
import com.cemail.app.data.mail.showsPicture

/** A file attached to a received message, as listed by Gmail (the bytes are downloaded when it is opened). */
data class AttachmentInfo(
    val attachmentId: String,
    val filename: String,
    val mimeType: String,
    val size: Int,
    /** Its place among the attachments of the message: what tells apart two with the same name. */
    val position: Int = 0,
)

/** Each attachment with its place in the list, and a name that shows as it is (see [AttachmentFinder.honestName]). */
internal fun List<AttachmentInfo>.numbered(): List<AttachmentInfo> = mapIndexed { n, a -> a.copy(position = n, filename = AttachmentFinder.honestName(a.filename)) }

/** A file the user is attaching to a message being written. */
class OutAttachment(val name: String, val mimeType: String, val bytes: ByteArray) {
    val size: Int get() = bytes.size
}

object AttachmentFinder {
    /**
     * The real attachments of [message]: the parts that Gmail keeps as a separate download and that have a file name or are
     * marked as a file (a message sent inside this one often has no name). Pictures that belong to the message body (its
     * HTML shows them by their Content-ID) are not among them. Gmail also gives a Content-ID to ordinary attached
     * photos, so the `Content-Disposition: attachment` mark wins.
     */
    fun find(message: GmailMessage): List<AttachmentInfo> {
        val found = mutableListOf<AttachmentInfo>()
        val html by lazy { message.payload?.let { GmailParser.textsOf(it).html } }
        fun walk(part: MessagePart) {
            val id = part.body?.attachmentId
            val marked = part.headers.any { it.name.equals("Content-Disposition", true) && it.value.trim().startsWith("attachment", true) }
            val isMessage = part.mimeType.equals("message/rfc822", ignoreCase = true)
            if (id != null && (part.filename.isNotBlank() || marked || isMessage)) {
                val cid = part.headers.firstOrNull { it.name.equals("Content-ID", true) }?.value?.let(InlineCache::cleanCid)
                val shown = !marked && part.mimeType.startsWith("image/", ignoreCase = true) && cid != null && showsPicture(html, cid)
                if (!shown) {
                    val subject = if (isMessage) part.parts.firstOrNull()?.headers?.firstOrNull { it.name.equals("Subject", true) }?.value else null
                    val name = part.filename.ifBlank { subject?.takeIf { it.isNotBlank() }?.let { GmailParser.decodeWords(it).trim().take(100) + ".eml" } ?: fileNameFor(part.mimeType) }
                    found += AttachmentInfo(id, name, part.mimeType.ifBlank { "application/octet-stream" }, part.body.size)
                }
            }
            if (!isMessage || id == null) part.parts.forEach(::walk) // what a message inside this one carries is inside its file
        }
        message.payload?.let(::walk)
        return found.numbered()
    }

    /** Without the invisible characters that turn part of a name around ("cod.apk" can be made to look like "kpa.doc"). */
    fun honestName(name: String): String = name.filterNot { it.isISOControl() || it in '\u200b'..'\u200f' || it in '\u202a'..'\u202e' || it in '\u2060'..'\u2069' }

    private val APP_FILES = setOf("apk", "apks", "apkm", "xapk", "aab")

    /**
     * Whether a file that came in a message is an app, whatever its name and type say. Android lets Cemail install its own
     * updates, so opening one from here would skip the warning about apps from unknown places.
     */
    fun isApp(name: String, mimeType: String, file: java.io.File?): Boolean =
        name.substringAfterLast('.', "").trim().lowercase() in APP_FILES || mimeType.contains("android.package", ignoreCase = true) ||
            file != null && runCatching { java.util.zip.ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null } }.getOrDefault(false)

    /** A name that is safe to use as a file name on the phone. */
    fun safeFileName(name: String): String =
        honestName(name).replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().trim('.').take(120).ifEmpty { "attachment" }
}
