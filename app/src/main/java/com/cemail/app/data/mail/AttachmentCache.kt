package com.cemail.app.data.mail

import com.ce.kit.log.AppLog
import com.cemail.app.data.gmail.AttachmentFinder
import com.cemail.app.data.gmail.AttachmentInfo
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The attachments and pictures downloaded from the messages, in the app's cache: one folder per account, then one per message. */
object AttachmentCache {
    private const val KEEP_MILLIS = 30L * 24 * 60 * 60 * 1000

    /** The name of an account's folder. */
    fun folderOf(accountId: String): String = accountId.filter { it.isLetterOrDigit() }

    /**
     * Where an attachment is kept inside its message's folder [dir]: in a folder with its place in the message, because two
     * files of a message can have the same name ("image.png" twice) and one was opened, or sent, instead of the other.
     */
    fun place(dir: File, attachment: AttachmentInfo) = File(dir, "${attachment.position}/${AttachmentFinder.safeFileName(attachment.filename)}")

    /** The file of an attachment, downloaded with [fetch] unless it already was; null if it is no longer there. */
    suspend fun file(dir: File, attachment: AttachmentInfo, fetch: suspend () -> ByteArray?): File? {
        val file = place(dir, attachment)
        if (file.exists() && file.length() > 0) return file
        val bytes = fetch() ?: return null
        file.parentFile?.mkdirs()
        // Under another name until it is whole: a download cut in the middle is never taken for the file.
        val part = File(file.path + ".part")
        part.writeBytes(bytes)
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        AppLog.i("attach", "downloaded one file (${file.length()} bytes)")
        return file
    }

    /**
     * Clears what nobody needs: everything of accounts that are gone and what was downloaded over a month ago (it is
     * downloaded again if it is opened). The files of a folder go together: a picture's list without its picture would
     * leave a hole in the message.
     */
    fun tidy(root: File, accounts: Set<String>, now: Long = System.currentTimeMillis()) {
        val folders = accounts.map(::folderOf).toSet()
        var removed = 0
        for (account in root.listFiles().orEmpty().filter { it.isDirectory }) {
            if (account.name !in folders) {
                if (account.deleteRecursively()) removed++
                continue
            }
            for (dir in account.walkBottomUp().filter { it.isDirectory && it != account }.toList()) {
                val inside = dir.listFiles().orEmpty()
                val old = { file: File -> now - file.lastModified() > KEEP_MILLIS }
                when {
                    inside.isEmpty() -> if (old(dir)) dir.delete()
                    dir.name == "eml" -> inside.filter(old).forEach { if (it.delete()) removed++ } // unrelated files, one per message
                    inside.none { it.isDirectory } && inside.all(old) -> if (dir.deleteRecursively()) removed++
                }
            }
        }
        if (removed > 0) AppLog.i("storage", "$removed old download(s) cleared")
    }
}
