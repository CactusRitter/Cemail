package com.cemail.app.data.mail

import com.cemail.app.data.gmail.InlineImage
import com.cemail.app.data.gmail.OutAttachment
import java.io.File

/**
 * The files of the messages that are only on this phone: the ones waiting in the Outbox (scheduled, or in the few seconds
 * of "undo send") and the drafts the server does not have as they are (saved without a connection, or a message that
 * could not be sent). Attachments, the pictures of an HTML signature and the message as it was being written live here,
 * one folder per message. The text itself is a row in the database.
 */
object Outbox {
    private var root: File? = null

    fun init(dir: File) {
        root = dir
    }

    /** What the phone keeps of a message. [editable] is the compose screen's own copy of it (see `DraftJson`). */
    class Kept(val attachments: List<OutAttachment>, val images: List<InlineImage>, val editable: String?)

    private fun dir(id: Long) = File(root ?: error("Outbox not initialised"), id.toString())

    /** true if the phone keeps files of this message. */
    fun holds(id: Long): Boolean = root != null && dir(id).exists()

    fun save(id: Long, attachments: List<OutAttachment>, images: List<InlineImage>, editable: String? = null) {
        if (attachments.isEmpty() && images.isEmpty() && editable == null) return
        val d = dir(id).apply { mkdirs() }
        File(d, "attachments.idx").writeText(attachments.mapIndexed { n, a ->
            File(d, "att_$n").writeBytes(a.bytes)
            "$n\t${a.mimeType}\t${a.name.replace('\n', ' ').replace('\t', ' ')}"
        }.joinToString("\n"))
        File(d, "images.idx").writeText(images.mapIndexed { n, i ->
            File(d, "img_$n").writeBytes(i.bytes)
            "$n\t${i.mimeType}\t${i.cid}"
        }.joinToString("\n"))
        editable?.let { File(d, EDITABLE).writeText(it) }
    }

    fun load(id: Long): Kept {
        val d = dir(id)
        val attachments = File(d, "attachments.idx").takeIf { it.exists() }?.readLines().orEmpty().filter { it.isNotBlank() }.mapNotNull { line ->
            val (n, mime, name) = line.split("\t", limit = 3).takeIf { it.size == 3 } ?: return@mapNotNull null
            File(d, "att_$n").takeIf { it.exists() }?.let { OutAttachment(name, mime, it.readBytes()) }
        }
        val images = File(d, "images.idx").takeIf { it.exists() }?.readLines().orEmpty().filter { it.isNotBlank() }.mapNotNull { line ->
            val (n, mime, cid) = line.split("\t", limit = 3).takeIf { it.size == 3 } ?: return@mapNotNull null
            File(d, "img_$n").takeIf { it.exists() }?.let { InlineImage(cid, mime, it.readBytes()) }
        }
        return Kept(attachments, images, File(d, EDITABLE).takeIf { it.exists() }?.readText())
    }

    /**
     * Notes that the server does not have this draft as it is on the phone, but an older copy ([before]) or none. It is
     * settled when its files here are deleted.
     */
    fun owe(id: Long, before: String?) {
        if (root != null) File(dir(id).apply { mkdirs() }, OWED).writeText(before.orEmpty())
    }

    fun owedInPlaceOf(id: Long): String? = if (owes(id)) File(dir(id), OWED).readText().ifEmpty { null } else null

    fun owes(id: Long): Boolean = root != null && File(dir(id), OWED).exists()

    fun delete(id: Long) {
        if (root != null) dir(id).deleteRecursively()
    }

    /** Files of messages that no longer exist (the app was closed between deleting the message and its files). */
    fun tidy(alive: Set<Long>, now: Long = System.currentTimeMillis()) {
        // Not the ones of the last hour: their message may have been saved after [alive] was looked up.
        root?.listFiles().orEmpty().filter { it.name.toLongOrNull() !in alive && now - it.lastModified() > 60L * 60 * 1000 }
            .forEach { it.deleteRecursively() }
    }

    private const val EDITABLE = "editable.json"
    private const val OWED = "owed"

    /** How long a message that cannot be sent is retried, from the first attempt, before it goes back to Drafts. */
    const val GIVE_UP_MILLIS = 30L * 60 * 1000

    /** Time between two attempts. */
    const val RETRY_MILLIS = 2L * 60 * 1000

    /** How long after a message left the server is asked whether it has it, if nothing was heard back. */
    const val ASK_AFTER_MILLIS = 60L * 1000
}
