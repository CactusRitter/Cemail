package com.cemail.app.ui.mail

import com.ce.kit.log.AppLog
import com.cemail.app.data.gmail.OutAttachment
import java.io.File
import java.util.IdentityHashMap
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A [Draft] as text, all but its attached files. */
internal object DraftJson {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(draft: Draft): String = json.encodeToString(draft)

    fun decode(text: String): Draft? = try {
        json.decodeFromString<Draft>(text)
    } catch (e: Exception) {
        AppLog.e("draft", "a kept message could not be read", e)
        null
    }
}

/**
 * The message being written, also on disk: saved a moment after the typing stops and when the app leaves the screen, so it
 * is not lost if Android ends the app. It is only this phone's safety copy (nothing of it goes to the server) and it
 * goes away once the message is in Drafts, in the Outbox or thrown away.
 */
object ComposeCopy {
    @Serializable
    private data class KeptFile(val file: String, val name: String, val mimeType: String)

    private var dir: File? = null
    private val lock = Mutex()

    /** The copy the previous run left was already looked at; until then nothing is written over it. */
    private var looked = false
    private var last: Draft? = null
    private val names = IdentityHashMap<OutAttachment, String>()

    /** Called when the process starts (a null [root], in tests: nothing is kept). */
    fun init(root: File?) {
        dir = root
        looked = false
        last = null
        names.clear()
    }

    /** What was being written when the app's process ended; null if nothing was, or if it was already asked in this run. */
    suspend fun leftover(): Draft? = locked { root ->
        if (looked) return@locked null
        looked = true
        val draft = File(root, TEXT).takeIf { it.exists() }?.let { DraftJson.decode(it.readText()) } ?: return@locked null
        val quote = File(root, QUOTE).takeIf { it.exists() }?.let { DraftJson.decode(it.readText()) }
        val files = File(root, FILES).takeIf { it.exists() }?.readText()?.let { Json.decodeFromString<List<KeptFile>>(it) }.orEmpty()
        val attachments = files.mapNotNull { kept ->
            File(root, kept.file).takeIf { it.exists() }?.let { OutAttachment(kept.name, kept.mimeType, it.readBytes()).also { a -> names[a] = kept.file } }
        }
        AppLog.i("draft", "a message that was being written is back, ${attachments.size} attachment(s)")
        draft.copy(
            quoteHtml = quote?.quoteHtml, quoteCss = quote?.quoteCss.orEmpty(), quoteText = quote?.quoteText.orEmpty(), attachments = attachments,
        ).also { last = it }
    }

    /** Saves what [current] says is being written now (null: nothing is, so nothing is saved). */
    suspend fun save(current: () -> Draft?) {
        locked { root ->
            val draft = current()?.takeIf { looked && it != last && it.hasContent } ?: return@locked
            val before = last
            root.mkdirs()
            // The quoted original (it can be big) and the files are written once, not every time the text changes.
            if (before == null || before.quoteHtml != draft.quoteHtml) {
                replace(File(root, QUOTE), DraftJson.encode(Draft(quoteHtml = draft.quoteHtml, quoteCss = draft.quoteCss, quoteText = draft.quoteText)))
            }
            if (before == null || before.attachments != draft.attachments) {
                val kept = draft.attachments.map { a ->
                    val name = names.getOrPut(a) { "att_" + UUID.randomUUID().also { id -> File(root, "att_$id").writeBytes(a.bytes) } }
                    KeptFile(name, a.name, a.mimeType)
                }
                replace(File(root, FILES), Json.encodeToString(kept))
            }
            replace(File(root, TEXT), DraftJson.encode(draft.copy(quoteHtml = null, quoteCss = "", quoteText = "")))
            last = draft
        }
    }

    /** The message is safe somewhere else, or the user threw it away. */
    suspend fun clear() {
        locked { root ->
            if (!looked) return@locked
            last = null
            names.clear()
            root.deleteRecursively()
        }
    }

    /** Whole or not at all: a process that ends in the middle leaves the previous one. */
    private fun replace(file: File, text: String) {
        val new = File(file.path + ".new")
        new.writeText(text)
        java.nio.file.Files.move(new.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    private suspend fun <T> locked(work: (File) -> T): T? {
        val root = dir ?: return null
        return lock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    work(root)
                } catch (e: Exception) {
                    AppLog.e("draft", "the copy of the message being written failed", e)
                    null
                }
            }
        }
    }

    private const val TEXT = "text.json"
    private const val QUOTE = "quote.json"
    private const val FILES = "files.json"
}

/** Something to lose: an untouched compose screen is not worth keeping. */
internal val Draft.hasContent: Boolean get() = to.isNotBlank() || subject.isNotBlank() || body.isNotBlank() || attachments.isNotEmpty()
