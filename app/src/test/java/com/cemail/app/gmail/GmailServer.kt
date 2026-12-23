package com.cemail.app.gmail

import com.cemail.app.Phone
import com.cemail.app.data.gmail.HttpGmailApi
import com.cemail.app.data.mail.RoomMailRepository
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.mail.Session
import javax.mail.internet.MimeMessage
import kotlinx.coroutines.flow.MutableStateFlow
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

/** Gmail as its REST API shows it, with one mailbox in memory, and an account of Cemail on it with the real database. */
class GmailServer : Phone(ACCOUNT) {
    /** A message of the mailbox. [payload] is what Gmail answers with format=full. */
    class Message(val id: String, val thread: String, val time: Long, val payload: JSONObject, val raw: ByteArray?, @Volatile var labels: Set<String>) {
        val subject: String get() = header("Subject").orEmpty()
        fun header(name: String): String? = payload.getJSONArray("headers").objects().firstOrNull { it.getString("name").equals(name, true) }?.getString("value")
    }

    val messages = LinkedHashMap<String, Message>()
    val labels = LinkedHashMap<String, String>()

    /** Draft id → id of its message. */
    val drafts = LinkedHashMap<String, String>()
    private val history = mutableListOf<Pair<Int, JSONObject>>()
    private var now = 1
    private var next = 1

    /** Gmail forgets what changed before this. */
    private var oldest = 0

    /** Every request, as "GET messages/m1". */
    val asked = CopyOnWriteArrayList<String>()
    @Volatile var online = true

    /** Answers with this error (and [reason] in it) instead of doing what it is asked; null: goes on. */
    @Volatile var fail: (String) -> Int? = { null }
    var reason = ""

    /** The answer of a request is lost on the way: it was done, but the phone does not know. */
    @Volatile var loseAnswer: (String) -> Boolean = { false }
    @Volatile var token: String? = "token"
    val hidden = MutableStateFlow<Set<String>>(emptySet())

    fun account() = RoomMailRepository(
        ACCOUNT, dao, database.labels(), HttpGmailApi({ token }, OkHttpClient.Builder().addInterceptor(Interceptor(::answer)).build()), scope,
        File(files, "inline"), File(files, "downloads"), selfEmail = { ADDRESS }, onNewMail = { _, mails -> announced += mails },
        hidden = hidden, marks = marks, windowSize = { window }, onSendProblem = { _, mail, problem -> problems += mail to problem },
        onSignIn = { _, no -> rejected += no },
    )

    // --- what happens in the mailbox ---

    /** A message arrives (or is there already, for the first sync). [ago]: minutes since it did. */
    fun mail(subject: String, vararg labels: String = arrayOf("INBOX", "UNREAD"), ago: Long = 0, thread: String? = null, body: String = "Hello"): String {
        val payload = part("text/plain", body).put("headers", headers("From" to "Leo <leo@example.com>", "To" to ADDRESS, "Subject" to subject))
        return store(payload, labels.toSet(), ago, thread, null)
    }

    fun store(payload: JSONObject, labels: Set<String>, ago: Long = 0, thread: String? = null, raw: ByteArray? = null): String = synchronized(this) {
        val id = "m${next++}"
        messages[id] = Message(id, thread ?: "t$id", System.currentTimeMillis() - ago * 60_000, payload, raw, labels)
        record("messagesAdded", id)
        id
    }

    fun label(id: String, add: Set<String> = emptySet(), remove: Set<String> = emptySet()) = synchronized(this) {
        val m = messages.getValue(id)
        val added = add - m.labels
        val removed = remove intersect m.labels
        m.labels = m.labels - remove + add
        if (added.isNotEmpty()) record("labelsAdded", id, added)
        if (removed.isNotEmpty()) record("labelsRemoved", id, removed)
    }

    fun erase(id: String) = synchronized(this) {
        messages.remove(id)
        record("messagesDeleted", id)
    }

    /** So long passed that Gmail no longer knows what changed. */
    fun forgetHistory() = synchronized(this) {
        now += 10
        oldest = now
    }

    private fun record(kind: String, id: String, labels: Set<String>? = null) {
        val change = JSONObject().put("message", JSONObject().put("id", id).put("threadId", messages[id]?.thread ?: "t"))
        labels?.let { change.put("labelIds", JSONArray(it)) }
        history += ++now to JSONObject().put("id", "$now").put(kind, JSONArray().put(change))
    }

    fun sent(): List<Message> = messages.values.filter { "SENT" in it.labels }

    // --- the API ---

    private class Failure(val code: Int, val text: String = "") : Exception()

    private fun answer(chain: Interceptor.Chain): Response {
        val request = chain.request()
        check(request.header("Authorization") == "Bearer token")
        val path = request.url.encodedPath.substringAfter("/gmail/v1/users/me/")
        val what = "${request.method} $path"
        asked += what
        if (!online) throw java.net.SocketException("no connection")
        val (code, body) = synchronized(this) {
            try {
                fail(what)?.let { throw Failure(it, reason) }
                200 to handle(request, path.split('/')).toString()
            } catch (e: Failure) {
                e.code to """{"error":{"code":${e.code},"message":"${e.text}"}}"""
            }
        }
        if (code == 200 && loseAnswer(what)) throw java.net.SocketException("connection reset")
        return Response.Builder().request(request).protocol(Protocol.HTTP_2).code(code).message("")
            .header("Retry-After", "0").body(body.toResponseBody("application/json".toMediaType())).build()
    }

    private fun handle(request: Request, path: List<String>): JSONObject {
        fun query(name: String) = request.url.queryParameter(name)
        val body by lazy { JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()) }
        return when (path[0]) {
            "profile" -> JSONObject().put("historyId", "$now")
            "labels" -> JSONObject().put("labels", JSONArray().apply {
                put(JSONObject().put("id", "INBOX").put("name", "INBOX").put("type", "system"))
                labels.forEach { (id, name) -> put(JSONObject().put("id", id).put("name", name).put("type", "user")) }
            })
            "history" -> {
                val start = query("startHistoryId")!!.toInt()
                if (start < oldest) throw Failure(404)
                val from = query("pageToken")?.toInt() ?: 0
                val all = history.filter { it.first > start }.map { it.second }
                JSONObject().put("history", JSONArray(all.drop(from).take(PAGE))).put("historyId", "$now")
                    .apply { if (all.size > from + PAGE) put("nextPageToken", "${from + PAGE}") }
            }
            "messages" -> when {
                path.size == 1 -> list(query("q").orEmpty(), query("labelIds"), query("pageToken")?.toInt() ?: 0, query("maxResults")!!.toInt())
                path[1] == "send" -> {
                    val raw = Base64.getUrlDecoder().decode(body.getString("raw"))
                    JSONObject().put("id", store(payloadOf(raw), setOf("SENT"), thread = body.optString("threadId").ifEmpty { null }, raw = raw))
                }
                path.size == 4 -> { // messages/<id>/attachments/<id>
                    val bytes = path[3].substringAfter("file-").toByteArray()
                    JSONObject().put("size", bytes.size).put("data", Base64.getUrlEncoder().encodeToString(bytes))
                }
                else -> {
                    val m = messages[path[1]] ?: throw Failure(404)
                    if (path.getOrNull(2) == "modify") {
                        fun set(name: String) = body.optJSONArray(name)?.let { a -> (0 until a.length()).map(a::getString).toSet() }.orEmpty()
                        if ((set("addLabelIds") + set("removeLabelIds")).any { it == "SENT" || it == "DRAFT" }) throw Failure(400, "Invalid label")
                        label(m.id, set("addLabelIds"), set("removeLabelIds"))
                    }
                    one(m, query("format"), request.url.queryParameterValues("metadataHeaders").map { it!!.lowercase() })
                }
            }
            "drafts" -> when (request.method) {
                "GET" -> JSONObject().put("drafts", JSONArray(drafts.map { (id, m) -> JSONObject().put("id", id).put("message", JSONObject().put("id", m)) }))
                "DELETE" -> {
                    val message = drafts.remove(path[1]) ?: throw Failure(404)
                    erase(message)
                    JSONObject()
                }
                else -> { // Each save gives the draft another message.
                    val id = path.getOrNull(1) ?: "d${next++}"
                    drafts[id]?.let(::erase) ?: check(request.method == "POST")
                    val draft = body.getJSONObject("message")
                    val raw = Base64.getUrlDecoder().decode(draft.getString("raw"))
                    val message = store(payloadOf(raw), setOf("DRAFT"), thread = draft.optString("threadId").ifEmpty { null }, raw = raw)
                    drafts[id] = message
                    JSONObject().put("id", id).put("message", JSONObject().put("id", message))
                }
            }
            else -> error("not in this Gmail: $path")
        }
    }

    private fun list(query: String, label: String?, from: Int, size: Int): JSONObject {
        check(size in 1..500) { "maxResults=$size" }
        val all = messages.values.filter { matches(it, query) && (label == null || label in it.labels) }.sortedByDescending { it.time }
        return JSONObject().put("messages", JSONArray(all.drop(from).take(size).map { JSONObject().put("id", it.id).put("threadId", it.thread) }))
            .apply { if (all.size > from + size) put("nextPageToken", "${from + size}") }
    }

    private fun one(m: Message, format: String?, wanted: List<String>): JSONObject {
        val o = JSONObject().put("id", m.id).put("threadId", m.thread).put("labelIds", JSONArray(m.labels)).put("internalDate", "${m.time}").put("snippet", "snippet")
        return when (format) {
            "full" -> o.put("payload", m.payload)
            "raw" -> o.put("raw", Base64.getUrlEncoder().encodeToString(m.raw ?: "raw".toByteArray()))
            "metadata" -> o.put("payload", JSONObject().put("headers", JSONArray(m.payload.getJSONArray("headers").objects().filter { it.getString("name").lowercase() in wanted })))
            else -> o
        }
    }

    /** The few search words the app uses. */
    private fun matches(m: Message, query: String): Boolean = query.split(' ').filter { it.isNotBlank() }.all { word ->
        when (val w = word.removePrefix("-")) {
            "in:anywhere" -> true
            "in:chats" -> "CHAT" in m.labels
            "in:draft" -> "DRAFT" in m.labels
            "in:inbox", "in:spam", "in:trash", "in:sent" -> w.removePrefix("in:").uppercase() in m.labels
            "is:starred" -> "STARRED" in m.labels
            else -> if (w.startsWith("after:")) m.time / 1000 > w.removePrefix("after:").toLong() else m.payload.toString().contains(w, ignoreCase = true)
        } != word.startsWith("-")
    }

    companion object {
        const val ACCOUNT = "1234567890"
        const val ADDRESS = "ana@example.com"
        private const val PAGE = 7

        fun headers(vararg all: Pair<String, String>) = JSONArray(all.map { JSONObject().put("name", it.first).put("value", it.second) })

        fun part(type: String, text: String): JSONObject = JSONObject().put("mimeType", type).put("filename", "")
            .put("headers", headers("Content-Type" to "$type; charset=UTF-8"))
            .put("body", JSONObject().put("size", text.length).put("data", Base64.getUrlEncoder().encodeToString(text.toByteArray())))

        /** A file: what it holds is in its id. */
        fun file(type: String, name: String, content: String, vararg more: Pair<String, String>): JSONObject =
            JSONObject().put("mimeType", type).put("filename", name).put("headers", headers(*more))
                .put("body", JSONObject().put("size", content.length).put("attachmentId", "file-$content"))

        fun multi(kind: String, vararg parts: JSONObject): JSONObject = JSONObject().put("mimeType", "multipart/$kind").put("filename", "")
            .put("headers", JSONArray()).put("body", JSONObject()).put("parts", JSONArray(parts.toList()))

        fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)

        /** What Gmail answers of a message it was given whole: its headers and its parts. */
        private fun payloadOf(raw: ByteArray): JSONObject {
            fun read(part: javax.mail.Part): JSONObject {
                val content = part.content
                val type = part.contentType.substringBefore(';').trim().lowercase()
                return when {
                    content is javax.mail.Multipart ->
                        multi(type.substringAfter('/'), *(0 until content.count).map { read(content.getBodyPart(it)) }.toTypedArray())
                    part.fileName != null -> file(
                        type, javax.mail.internet.MimeUtility.decodeText(part.fileName), part.inputStream.readBytes().decodeToString(),
                        "Content-Disposition" to "attachment",
                    )
                    else -> part(type, part.inputStream.readBytes().decodeToString())
                }
            }
            val message = MimeMessage(null as Session?, ByteArrayInputStream(raw))
            val all = java.util.Collections.list(message.allHeaders).map { it.name to javax.mail.internet.MimeUtility.unfold(it.value) }
            return read(message).put("headers", headers(*all.toTypedArray()))
        }
    }
}
