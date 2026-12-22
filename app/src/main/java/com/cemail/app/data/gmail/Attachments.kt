package com.cemail.app.data.gmail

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
     * The real attachments of [message]: parts with a file name that Gmail keeps as a separate download.
     * Pictures that belong to the message body (they have a Content-ID and are not marked as attachments)
     * are shown inside it instead. Gmail also gives a Content-ID to ordinary attached photos, so the
     * `Content-Disposition: attachment` mark wins.
     */
    fun find(message: GmailMessage): List<AttachmentInfo> {
        val found = mutableListOf<AttachmentInfo>()
        fun walk(part: MessagePart) {
            val id = part.body?.attachmentId
            if (part.filename.isNotBlank() && id != null) {
                val inlinePicture = part.mimeType.startsWith("image/", ignoreCase = true) &&
                    part.headers.any { it.name.equals("Content-ID", true) } &&
                    part.headers.none { it.name.equals("Content-Disposition", true) && it.value.trim().startsWith("attachment", true) }
                if (!inlinePicture) {
                    found += AttachmentInfo(id, part.filename, part.mimeType.ifBlank { "application/octet-stream" }, part.body.size)
                }
            }
            part.parts.forEach(::walk)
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
