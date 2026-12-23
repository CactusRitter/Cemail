package com.cemail.app.data.gmail

import com.cemail.app.data.imap.isHtml
import com.cemail.app.data.mail.Texts
import com.cemail.app.data.imap.readablePlain
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.nio.charset.Charset
import java.util.Base64

/** A Gmail message boiled down to what Cemail shows. */
data class ParsedMessage(
    val subject: String,
    val fromName: String,
    val fromEmail: String,
    val to: String,
    val body: String,
    val timeMillis: Long,
    val hasAttachment: Boolean,
    val labels: Set<String>,
    /** The HTML part as sent by the author (unsanitized: run it through HtmlSanitizer before showing it). */
    val html: String = "",
    /** Gmail's conversation id; messages of one conversation share it. */
    val threadId: String? = null,
    /** Only for drafts: the copies, and the ids of the message it answers as "In-Reply-To\nReferences". */
    val cc: String = "",
    val bcc: String = "",
    val replyRefs: String = "",
)

/**
 * The recipients of a draft as the compose screen writes them: the addresses, without names. What has no address in it (a
 * recipient half written) stays as it is.
 */
internal fun draftRecipients(header: String): String =
    ReplyInfoParser.addresses(header).joinToString(", ").ifEmpty { header.trim() }

/** Turns Gmail API messages into [ParsedMessage]. Pure Kotlin, covered by unit tests. */
object GmailParser {
    private val NEWLINES = Regex("""\n{3,}""")
    /** The white space of the HTML source around a line break. */
    private val LINE_ENDS = Regex("""[ \t]*\n[ \t]*""")
    private val ENCODED_WORD = Regex("""=\?([^?]+)\?([bBqQ])\?([^?]*)\?=""")
    /** Whitespace between two encoded words is not part of the text (RFC 2047). */
    private val ADJACENT_WORDS = Regex("""\?=\s+=\?""")
    private val ADDRESS =Regex("""^\s*"?([^"<]*?)"?\s*<([^>]+)>\s*$""")

    fun parse(message: GmailMessage): ParsedMessage {
        val payload = message.payload
        val headers = payload?.headers.orEmpty()
        fun header(name: String) = headers.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value.orEmpty()
        val (name, email) = parseAddress(decodeWords(header("From")))
        val texts = payload?.let(::textsOf)
        val plain = texts?.plain.orEmpty()
        val html = texts?.html.orEmpty()
        val body = when {
            // Some senders put their HTML in the text part too: then the real HTML part is the one to read.
            plain.isNotBlank() && !(isHtml(plain) && html.isNotBlank()) -> readablePlain(plain).trim()
            html.isNotBlank() -> htmlToText(html)
            else -> message.snippet
        }
        return ParsedMessage(
            subject = decodeWords(header("Subject")),
            fromName = name.ifBlank { email },
            fromEmail = email,
            to = decodeWords(header("To")),
            body = body,
            timeMillis = message.internalDate?.toLongOrNull() ?: 0L,
            hasAttachment = AttachmentFinder.find(message).isNotEmpty(),
            labels = message.labelIds.toSet(),
            html = html,
            threadId = message.threadId,
            cc = decodeWords(header("Cc")),
            bcc = decodeWords(header("Bcc")),
            replyRefs = header("In-Reply-To").trim() + "\n" + header("References").trim(),
        )
    }

    /** The text of a part of a message, with everything inside it but the files (another message sent in it is one). */
    internal fun textsOf(part: MessagePart): Texts {
        if (part.parts.isNotEmpty()) {
            return if (part.mimeType.startsWith("message/", true) && part.body?.attachmentId != null) Texts()
            else Texts.of(part.parts.map(::textsOf), part.mimeType.equals("multipart/alternative", true))
        }
        val data = part.body?.data?.takeIf { part.filename.isEmpty() } ?: return Texts()
        return when {
            part.mimeType.equals("text/plain", true) -> Texts(plain = decodeBody(data, part))
            part.mimeType.equals("text/html", true) -> Texts(html = decodeBody(data, part))
            else -> Texts()
        }
    }

    /** "Ana López <ana@x.com>" → ("Ana López", "ana@x.com"); a bare address gives an empty name. */
    fun parseAddress(value: String): Pair<String, String> {
        val match = ADDRESS.matchEntire(value)
        return if (match != null) match.groupValues[1].trim() to match.groupValues[2].trim() else "" to value.trim()
    }

    /** Decodes RFC 2047 encoded words ("=?UTF-8?B?...?=") that Gmail leaves in headers. */
    fun decodeWords(value: String): String = ENCODED_WORD.replace(value.replace(ADJACENT_WORDS, "?==?")) { m ->
        try {
            val charset = Charset.forName(m.groupValues[1])
            val text = m.groupValues[3]
            val bytes = if (m.groupValues[2].equals("b", true)) {
                Base64.getMimeDecoder().decode(text)
            } else {
                decodeQuoted(text)
            }
            String(bytes, charset)
        } catch (_: Exception) {
            m.value
        }
    }

    private fun decodeQuoted(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '_') {
                out.write(' '.code)
            } else if (c == '=' && i + 2 < text.length) {
                out.write(text.substring(i + 1, i + 3).toInt(16))
                i += 2
            } else {
                out.write(c.code)
            }
            i++
        }
        return out.toByteArray()
    }

    private fun decodeBody(data: String, part: MessagePart): String {
        val charsetName = part.headers
            .firstOrNull { it.name.equals("Content-Type", true) }?.value
            ?.let { Regex("""charset="?([\w.-]+)"?""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
        val charset = try {
            if (charsetName != null) Charset.forName(charsetName) else Charsets.UTF_8
        } catch (_: Exception) {
            Charsets.UTF_8
        }
        return decodeText(Base64.getUrlDecoder().decode(data), charset)
    }

    /** Readable plain text from HTML: block elements and <br> become line breaks. */
    fun htmlToText(html: String): String {
        val doc = Jsoup.parse(html)
        doc.select("script,style,head").remove()
        val sb = StringBuilder()
        fun walk(node: Node) {
            when (node) {
                is TextNode -> sb.append(node.text())
                is Element -> {
                    if (node.tagName() == "br") sb.append('\n')
                    val block = node.isBlock
                    if (block && sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
                    node.childNodes().forEach(::walk)
                    if (block && !sb.endsWith("\n")) sb.append('\n')
                }
            }
        }
        doc.body().let(::walk)
        return sb.toString().replace('\u00A0', ' ').replace(LINE_ENDS, "\n").replace(NEWLINES, "\n\n").trim()
    }
}
