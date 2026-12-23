package com.cemail.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.cemail.app.data.db.CemailDatabase
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.Outbox
import com.cemail.app.data.mail.SendProblem
import com.cemail.app.data.mail.SyncMarks
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The phone's side of an account: the real database, the files and what the user is told. */
open class Phone(val account: String) : Closeable {
    val context: Context = ApplicationProvider.getApplicationContext()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val database: CemailDatabase = Room.inMemoryDatabaseBuilder(context, CemailDatabase::class.java).build()
    val dao = database.messages()
    val files: File = Files.createTempDirectory("cemail").toFile()
    val marks = SyncMarks.InMemory()

    /** The new messages of each notification, the messages that could not be sent and whether the sign-in was rejected. */
    val announced = CopyOnWriteArrayList<List<Mail>>()
    val problems = CopyOnWriteArrayList<Pair<Mail, SendProblem>>()
    val rejected = CopyOnWriteArrayList<Boolean>()
    var window = 0

    init {
        Outbox.init(File(files, "outbox"))
    }

    fun rows(): List<MessageEntity> = runBlocking { dao.remoteOnes(account) }
    fun row(subject: String): MessageEntity = rows().single { it.subject == subject }
    fun on(folder: Folder): List<String> = rows().filter { it.folder == folder.name }.map { it.subject }.sorted()
    fun pending(): Int = runBlocking { dao.pendingCount() }

    override fun close() {
        scope.cancel()
        database.close()
        files.deleteRecursively()
    }
}

/** Waits until it is so (what the app does on its own takes a moment). */
suspend fun until(what: String, check: suspend () -> Boolean) = try {
    withTimeout(15_000) { while (!check()) delay(20) }
} catch (e: kotlinx.coroutines.TimeoutCancellationException) {
    throw AssertionError("never happened: $what", e)
}
