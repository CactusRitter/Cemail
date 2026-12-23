package com.cemail.app.graph

import com.cemail.app.Phone
import com.cemail.app.data.graph.GraphApi
import com.cemail.app.data.graph.MicrosoftMailRepository
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.mail.Message.RecipientType
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

/** Outlook as Microsoft Graph shows it, with one mailbox in memory, and an account of Cemail on it with the real database. */
class OutlookServer : Phone(ACCOUNT) {
    class Attachment(val id: String, val name: String, val type: String, val content: String, val inline: Boolean = false, val cid: String? = null)

    /** A message. It gets another [id] each time it changes folder, as in Outlook. */
    class Message(
        @Volatile var id: String, @Volatile var folder: String, val subject: String, val time: Long, val html: String, val thread: String,
        @Volatile var read: Boolean, @Volatile var flagged: Boolean, val from: String, val to: String, val cc: String, val bcc: String,
        val files: List<Attachment>, val headers: Map<String, String>, val messageId: String, val raw: ByteArray?,
    )

    val messages = CopyOnWriteArrayList<Message>()
    private var next = 1
    val asked = CopyOnWriteArrayList<String>()
    @Volatile var online = true

    /** Answers with this error instead of doing what it is asked; null: goes on. */
    @Volatile var fail: (String) -> Int? = { null }

    /** The answer of a request is lost on the way: it was done, but the phone does not know. */
    @Volatile var loseAnswer: (String) -> Boolean = { false }
    @Volatile var token: String? = "token"

    fun account() = MicrosoftMailRepository(
        ACCOUNT, GraphApi({ token }, OkHttpClient.Builder().addInterceptor(Interceptor(::answer)).build()), dao, scope, File(files, "downloads"),
        selfEmail = { ADDRESS }, onNewMail = { _, mails -> announced += mails }, windowSize = { window },
        onSendProblem = { _, mail, problem -> problems += mail to problem }, onSignIn = { _, no -> rejected += no },
    )

    // --- what happens in the mailbox ---

    fun mail(
        subject: String, folder: String = "inbox", read: Boolean = false, ago: Long = 0, thread: String = "t-$subject", html: String = "<p>Hello</p>",
        files: List<Attachment> = emptyList(), headers: Map<String, String> = emptyMap(),
    ): Message = store(folder, subject, ago, html, thread, read, files = files, headers = headers)

    private fun store(
        folder: String, subject: String, ago: Long, html: String, thread: String, read: Boolean, from: String = "leo@example.com", to: String = ADDRESS,
        cc: String = "", bcc: String = "", files: List<Attachment> = emptyList(), headers: Map<String, String> = emptyMap(), messageId: String = "<${next}@outlook>", raw: ByteArray? = null,
    ): Message = synchronized(this) {
        Message("AAMk-${next++}", folder, subject, System.currentTimeMillis() - ago * 60_000, html, thread, read, false, from, to, cc, bcc, files, headers, messageId, raw).also { messages += it }
    }

    fun find(subject: String): Message = messages.single { it.subject == subject }
    fun subjects(folder: String): List<String> = messages.filter { it.folder == folder }.map { it.subject }.sorted()
    fun move(m: Message, folder: String) = synchronized(this) {
        m.folder = folder
        m.id = "AAMk-${next++}"
    }

    // --- the API ---

    private class Failure(val code: Int) : Exception()

    private fun answer(chain: Interceptor.Chain): Response {
        val request = chain.request()
        check(request.header("Authorization") == "Bearer token")
        val path = request.url.encodedPath.substringAfter("/v1.0/me/")
        val what = "${request.method} $path"
        asked += what
        if (!online) throw java.net.SocketException("no connection")
        val (code, body) = synchronized(this) {
            try {
                fail(what)?.let { throw Failure(it) }
                200 to handle(request, path.split('/'))
            } catch (e: Failure) {
                e.code to """{"error":{"code":"test"}}""".toByteArray()
            }
        }
        if (code == 200 && loseAnswer(what)) throw java.net.SocketException("connection reset")
        return Response.Builder().request(request).protocol(Protocol.HTTP_2).code(code).message("")
            .header("Retry-After", "0").body(body.toResponseBody("application/json".toMediaType())).build()
    }

    private fun handle(request: Request, path: List<String>): ByteArray {
        fun query(name: String) = request.url.queryParameter(name)
        val text by lazy { Buffer().also { request.body!!.writeTo(it) }.readUtf8() }
        fun one(id: String) = messages.firstOrNull { it.id == id } ?: throw Failure(404)
        val nothing = "{}".toByteArray()
        return when {
            path[0] == "mailFolders" -> {
                val words = query("\$search")?.trim('"')
                check(words == null || query("\$orderby") == null) { "Outlook does not order what it searches" }
                val from = query("\$skip")?.toInt() ?: 0
                val size = query("\$top")!!.toInt()
                val all = messages.filter { it.folder == path[1] && (words == null || (it.subject + it.html).contains(words, true)) }.sortedByDescending { it.time }
                val page = JSONObject().put("value", JSONArray(all.drop(from).take(size).map { json(it, query("\$select")) }))
                if (all.size > from + size && words == null) page.put("@odata.nextLink", request.url.newBuilder().setQueryParameter("\$skip", "${from + size}").build().toString())
                page.toString().toByteArray()
            }
            path[0] == "sendMail" -> nothing.also { parse(text, "sentitems") }
            path.size == 1 -> json(parse(text, "drafts"), null).toString().toByteArray()
            path.size == 2 -> when (request.method) {
                "GET" -> json(one(path[1]), query("\$select")).toString().toByteArray()
                "PATCH" -> nothing.also {
                    val change = JSONObject(text)
                    if (change.has("isRead")) one(path[1]).read = change.getBoolean("isRead")
                    change.optJSONObject("flag")?.let { one(path[1]).flagged = it.getString("flagStatus") == "flagged" }
                }
                else -> nothing.also { one(path[1]).let { if (it.folder == "deleteditems" || it.folder == "junkemail") messages.remove(it) else move(it, "deleteditems") } }
            }
            path[2] == "move" -> JSONObject().put("id", one(path[1]).also { move(it, JSONObject(text).getString("destinationId")) }.id).toString().toByteArray()
            path[2] == "permanentDelete" -> nothing.also { messages.remove(one(path[1])) }
            path[2] == "\$value" -> one(path[1]).raw ?: "raw".toByteArray()
            path[2] == "attachments" && path.size == 3 -> {
                val inlineOnly = query("\$filter") == "isInline eq true"
                JSONObject().put("value", JSONArray(one(path[1]).files.filter { !inlineOnly || it.inline }.map { f ->
                    JSONObject().put("id", f.id).put("name", f.name).put("contentType", f.type).put("size", f.content.length).put("isInline", f.inline)
                        .put("contentId", f.cid ?: JSONObject.NULL).put("contentBytes", Base64.getEncoder().encodeToString(f.content.toByteArray()))
                })).toString().toByteArray()
            }
            path[2] == "attachments" -> one(path[1]).files.first { it.id == path[3] }.content.toByteArray()
            else -> error("not in this Outlook: $path")
        }
    }

    private fun json(m: Message, select: String?): JSONObject {
        fun people(text: String) = JSONArray(text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { JSONObject().put("emailAddress", JSONObject().put("address", it).put("name", it.substringBefore('@'))) })
        val all = JSONObject().put("id", m.id).put("subject", m.subject).put("from", people(m.from).getJSONObject(0)).put("toRecipients", people(m.to))
            .put("ccRecipients", people(m.cc)).put("bccRecipients", people(m.bcc)).put("replyTo", JSONArray()).put("receivedDateTime", Instant.ofEpochMilli(m.time).toString())
            .put("isRead", m.read).put("flag", JSONObject().put("flagStatus", if (m.flagged) "flagged" else "notFlagged")).put("hasAttachments", m.files.any { !it.inline })
            .put("body", JSONObject().put("contentType", "html").put("content", m.html)).put("conversationId", m.thread).put("internetMessageId", m.messageId)
            .put("internetMessageHeaders", JSONArray(m.headers.map { JSONObject().put("name", it.key).put("value", it.value) }))
        val wanted = select?.split(',')?.toSet() ?: return all
        return JSONObject().put("id", m.id).apply { wanted.forEach { put(it, all.opt(it)) } }
    }

    /** A message given whole (Base64 of its MIME): sent, or a draft. */
    private fun parse(encoded: String, folder: String): Message {
        val raw = Base64.getDecoder().decode(encoded)
        val m = MimeMessage(null as Session?, ByteArrayInputStream(raw))
        var html = ""
        val files = mutableListOf<Attachment>()
        fun walk(part: javax.mail.Part) {
            val content = part.content
            when {
                content is javax.mail.Multipart -> (0 until content.count).forEach { walk(content.getBodyPart(it)) }
                part.fileName != null -> files += Attachment("f${files.size}", part.fileName, part.contentType.substringBefore(';'), part.inputStream.readBytes().decodeToString())
                part.isMimeType("text/html") || html.isEmpty() -> html = part.inputStream.readBytes().decodeToString()
            }
        }
        walk(m)
        fun people(type: RecipientType) = m.getRecipients(type).orEmpty().joinToString(",") { (it as InternetAddress).address }
        val mine = m.getHeader(com.cemail.app.data.gmail.MimeBuilder.SEND_HEADER)?.firstOrNull()
        return store(
            folder, m.subject.orEmpty(), 0, html, "t-sent", read = true, from = ADDRESS, to = people(RecipientType.TO), cc = people(RecipientType.CC), bcc = people(RecipientType.BCC),
            files = files, headers = mine?.let { mapOf(com.cemail.app.data.gmail.MimeBuilder.SEND_HEADER to it) }.orEmpty(), raw = raw,
        )
    }

    companion object {
        const val ACCOUNT = "ms:0000"
        const val ADDRESS = "ana@example.com"
    }
}
