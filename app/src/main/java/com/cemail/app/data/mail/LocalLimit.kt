package com.cemail.app.data.mail

import com.ce.kit.log.AppLog
import com.cemail.app.data.db.MessageDao
import java.io.File

/**
 * Keeps the copy of the mail on the phone from growing for ever. The sync keeps to its own window, but what the user
 * brings by hand (Load more, the Archive, a label, a search on the server) stayed for good. Only the copy on the phone
 * goes: the messages are still on the server, and Load more or a search bring them back.
 */
object LocalLimit {
    /** Messages kept per account and folder, the newest ones; the marked ones (starred, pinned, snoozed) always stay. */
    const val PER_FOLDER = 1000

    /** Pictures are saved a moment before their message: a folder this new may still be waiting for it. */
    private const val FRESH_MILLIS = 24L * 60 * 60 * 1000

    /**
     * Run when the process starts, before anything is on screen: a message never vanishes while it is being read, and
     * what was brought by hand stays at least until Cemail starts again. [inlineRoot] holds one folder per account with one
     * folder of embedded pictures per message.
     */
    suspend fun apply(dao: MessageDao, inlineRoot: File, perFolder: Int = PER_FOLDER, now: Long = System.currentTimeMillis()) {
        var removed = 0
        for (crowded in dao.crowdedFolders(perFolder)) {
            val old = dao.beyondNewest(crowded.accountId, crowded.folder, perFolder)
            old.chunked(500).forEach { dao.deleteAll(crowded.accountId, it) }
            removed += old.size
        }
        val forgotten = dao.forgetKeptWithoutMessage()
        var pictures = 0
        for (account in inlineRoot.listFiles().orEmpty().filter { it.isDirectory }) {
            val here = dao.remoteIds(account.name).toHashSet()
            for (dir in account.listFiles().orEmpty()) {
                if (dir.name in here || now - dir.lastModified() < FRESH_MILLIS) continue
                if (dir.deleteRecursively()) pictures++
            }
        }
        if (removed + forgotten + pictures > 0) {
            AppLog.i("storage", "local copy trimmed: $removed old message(s), $forgotten kept mark(s), pictures of $pictures message(s)")
        }
    }
}
