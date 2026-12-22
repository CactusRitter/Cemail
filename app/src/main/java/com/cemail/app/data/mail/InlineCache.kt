package com.cemail.app.data.mail

import java.io.File
import java.util.Base64

/** A picture that travels inside a message and is referenced from its HTML as `cid:<cid>`. */
class FetchedImage(val cid: String, val mimeType: String, val bytes: ByteArray)

/**
 * Keeps the embedded pictures of a message in a folder (fetched once, then read from the phone) and hands them to
 * the page as `data:` URIs. Used by the IMAP and Microsoft accounts; Gmail has its own copy of this logic.
 */
object InlineCache {
    private const val INDEX = "index.v1"
    private const val MAX_BYTES = 4 * 1024 * 1024

    /** Cid → `data:` URI for the message whose pictures live in [dir]; [fetch] downloads them the first time. */
    fun load(dir: File, fetch: () -> List<FetchedImage>): Map<String, String> {
        val index = File(dir, INDEX)
        if (!index.exists()) {
            dir.mkdirs()
            val lines = fetch().filter { it.bytes.size <= MAX_BYTES }.mapIndexed { n, image ->
                File(dir, "$n").writeBytes(image.bytes)
                line(image.cid, image.mimeType, n)
            }
            index.writeText(lines.filterNotNull().joinToString("\n"))
        }
        return read(dir, index)
    }

    /** One line of the index, or null for a name that would break it: the sender writes it, and it can carry anything. */
    fun line(cid: String, mimeType: String, n: Int): String? =
        if ((cid + mimeType).any { it.isISOControl() }) null else "$cid\t$mimeType\t$n"

    /**
     * The pictures an index lists. The file is always one of the numbered ones of [dir] and nothing else: a Content-ID with
     * tabs in it could name any file of the app (its database), which would then go out inside the reply.
     */
    fun read(dir: File, index: File): Map<String, String> = index.readLines().mapNotNull { line ->
        val n = line.substringAfterLast('\t', "")
        val rest = line.substringBeforeLast('\t', "")
        val cid = rest.substringBefore('\t', "")
        val mimeType = rest.substringAfter('\t', "")
        if (cid.isEmpty() || n.isEmpty() || n.length > 6 || !n.all { it in '0'..'9' } || !mimeType.matches(PICTURE)) return@mapNotNull null
        val file = File(dir, n).takeIf { it.exists() } ?: return@mapNotNull null
        cid to "data:$mimeType;base64," + Base64.getEncoder().encodeToString(file.readBytes())
    }.toMap()

    private val PICTURE = Regex("""image/[\w.+\-]+""", RegexOption.IGNORE_CASE)

    /** `<abc@host>` → `abc@host` */
    fun cleanCid(raw: String?): String? = raw?.trim()?.removePrefix("<")?.removeSuffix(">")?.takeIf { it.isNotEmpty() }
}
