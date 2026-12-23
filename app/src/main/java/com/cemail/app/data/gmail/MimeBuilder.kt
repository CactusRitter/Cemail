package com.cemail.app.data.gmail

import java.net.URLEncoder
import java.util.Base64
import java.util.UUID

/**
 * Builds the raw RFC 822 message that Gmail's `messages.send` expects (UTF-8). The text goes as plain text, or as
 * plain text + HTML ("alternative") when it was written with formatting, and everything is wrapped in "mixed"
 * when there are attached files.
 */
object MimeBuilder {
    private val CRLF = "\r\n".toByteArray()

    /** Repeats the Message-ID a message was sent with. */
    const val SEND_HEADER = "X-Cemail-Id"

    fun build(
        to: String,
        subject: String,
        body: String,
        attachments: List<OutAttachment> = emptyList(),
        cc: String = "",
        bcc: String = "",
        html: String? = null,
        inReplyTo: String? = null,
        references: String? = null,
        inlineImages: List<InlineImage> = emptyList(),
        /** A ready From header (see [fromHeader]); null leaves it to the server. */
        from: String? = null,
        /** The message's own id, to recognise it later among the sent ones; null lets the server give it one. */
        messageId: String? = null,
    ): ByteArray {
        val head = StringBuilder().apply {
            if (!from.isNullOrBlank()) append(folded("From: " + oneLine(from))).append("\r\n")
            append(folded("To: " + oneLine(to))).append("\r\n")
            if (cc.isNotBlank()) append(folded("Cc: " + oneLine(cc))).append("\r\n")
            // Gmail delivers to the Bcc addresses and removes the header from the copies it sends.
            if (bcc.isNotBlank()) append(folded("Bcc: " + oneLine(bcc))).append("\r\n")
            append(folded("Subject: " + encodeHeader(subject))).append("\r\n")
            // A reply points at the message it answers, so the conversation stays together in every mail app.
            if (!inReplyTo.isNullOrBlank()) append(folded("In-Reply-To: " + oneLine(inReplyTo))).append("\r\n")
            if (!references.isNullOrBlank()) append(folded("References: " + oneLine(references))).append("\r\n")
            if (!messageId.isNullOrBlank()) {
                append("Message-ID: ").append(oneLine(messageId)).append("\r\n")
                // Some servers put their own Message-ID over it; they leave this one alone.
                append(SEND_HEADER).append(": ").append(oneLine(messageId)).append("\r\n")
            }
            append("MIME-Version: 1.0\r\n")
        }
        val text = textPart(body)
        val content = if (html.isNullOrBlank()) {
            text
        } else {
            val alt = boundary()
            "Content-Type: multipart/alternative; boundary=\"$alt\"\r\n\r\n" +
                "--$alt\r\n$text\r\n--$alt\r\n${htmlPart(html, inlineImages)}\r\n--$alt--"
        }
        if (attachments.isEmpty()) return (head.toString() + content).toByteArray(Charsets.US_ASCII)

        val mixed = boundary()
        val message = StringBuilder(head)
        message.append("Content-Type: multipart/mixed; boundary=\"$mixed\"\r\n\r\n")
        message.append("--$mixed\r\n").append(content).append("\r\n")
        for (file in attachments) {
            val ascii = file.name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
            val star = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
            message.append("--$mixed\r\n")
            message.append("Content-Type: ${file.mimeType.ifBlank { "application/octet-stream" }}; name=\"$ascii\"\r\n")
            message.append("Content-Disposition: attachment; filename=\"$ascii\"; filename*=UTF-8''$star\r\n")
            message.append("Content-Transfer-Encoding: base64\r\n\r\n")
            message.append(Base64.getMimeEncoder(76, CRLF).encodeToString(file.bytes)).append("\r\n")
        }
        message.append("--$mixed--\r\n")
        return message.toString().toByteArray(Charsets.US_ASCII)
    }

    private fun boundary() = "cemail_" + UUID.randomUUID().toString().replace("-", "")

    private fun oneLine(value: String) = value.replace(Regex("[\r\n]"), " ")

    /**
     * A header cut into lines of a normal length, always before one of its spaces (whoever reads it joins them again). Mail
     * servers refuse or cut the lines over 998 characters, and a long conversation or a message to many people made them.
     */
    internal fun folded(header: String): String {
        if (header.length <= LINE) return header
        val out = StringBuilder()
        var length = 0
        // Each word with the space before it; the first one is the name of the header and stays with what follows.
        for ((n, word) in Regex(" *[^ ]+| +$").findAll(header).map { it.value }.withIndex()) {
            if (n > 1 && length + word.length > LINE && word.isNotBlank()) {
                out.append("\r\n")
                length = 0
            }
            out.append(word)
            length += word.length
        }
        return out.toString()
    }

    private const val LINE = 76

    private fun textPart(body: String) =
        "Content-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n" +
            Base64.getMimeEncoder(76, CRLF).encodeToString(body.toByteArray(Charsets.UTF_8))

    /** The HTML half; with pictures it becomes "related": the HTML followed by each picture (referenced by cid). */
    private fun htmlPart(html: String, images: List<InlineImage>): String {
        val htmlOnly = "Content-Type: text/html; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n" +
            Base64.getMimeEncoder(76, CRLF).encodeToString(html.toByteArray(Charsets.UTF_8))
        if (images.isEmpty()) return htmlOnly
        val related = boundary()
        return buildString {
            append("Content-Type: multipart/related; type=\"text/html\"; boundary=\"$related\"\r\n\r\n")
            append("--$related\r\n").append(htmlOnly).append("\r\n")
            for (image in images) {
                append("--$related\r\n")
                append("Content-Type: ${image.mimeType}\r\n")
                append("Content-ID: <${image.cid}>\r\n")
                append("Content-Disposition: inline\r\n")
                append("Content-Transfer-Encoding: base64\r\n\r\n")
                append(Base64.getMimeEncoder(76, CRLF).encodeToString(image.bytes)).append("\r\n")
            }
            append("--$related--")
        }
    }

    /**
     * The From header for the name the user chose to send with ("César Caballero <a@b.com>"), or null to let the
     * server put the account's own name.
     */
    fun fromHeader(name: String?, email: String?): String? {
        val clean = name?.replace(Regex("[\r\n\"<>]"), " ")?.trim()
        if (clean.isNullOrEmpty() || email.isNullOrBlank()) return null
        val shown = if (clean.all { it.code in 32..126 }) "\"$clean\"" else encodeHeader(clean)
        return "$shown <${oneLine(email.trim())}>"
    }

    /**
     * ASCII subjects go as they are; anything else becomes RFC 2047 encoded words, each of at most 75 characters and with
     * whole letters in it (the space between two of them is not part of the text).
     */
    fun encodeHeader(value: String): String {
        val clean = value.replace(Regex("[\r\n]"), " ")
        if (clean.all { it.code in 32..126 }) return clean
        val words = mutableListOf(StringBuilder())
        var bytes = 0
        clean.codePoints().forEach { point ->
            val letter = String(Character.toChars(point))
            val size = letter.toByteArray(Charsets.UTF_8).size
            if (bytes + size > WORD_BYTES) {
                words += StringBuilder()
                bytes = 0
            }
            words.last().append(letter)
            bytes += size
        }
        return words.joinToString(" ") { "=?UTF-8?B?" + Base64.getEncoder().encodeToString(it.toString().toByteArray(Charsets.UTF_8)) + "?=" }
    }

    /** What fits in an encoded word, leaving room for the name of the header in the first line: 39 bytes are 52 letters of Base64. */
    private const val WORD_BYTES = 39
}
