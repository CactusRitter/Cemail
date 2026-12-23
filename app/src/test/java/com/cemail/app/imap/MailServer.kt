package com.cemail.app.imap

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.cemail.app.data.db.CemailDatabase
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.imap.ImapClient
import com.cemail.app.data.imap.ImapConfig
import com.cemail.app.data.imap.ImapMailRepository
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.Outbox
import com.cemail.app.data.mail.SendProblem
import com.cemail.app.data.mail.SyncMarks
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import com.sun.mail.imap.IMAPFolder
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Session
import javax.mail.internet.MimeMessage
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/** The certificate of the mail server of the tests, for "localhost", signed by an authority this process trusts. */
private object TestCertificate {
    private val authority = HeldCertificate.Builder().certificateAuthority(0).commonName("Test authority").build()
    private val server = HeldCertificate.Builder().signedBy(authority).commonName("localhost").addSubjectAlternativeName("localhost").build()
    private const val PASSWORD = "test"

    /** GreenMail reads its certificate from a file; the mail library uses the process' own list of authorities. */
    fun install() {
        val file = File.createTempFile("greenmail", ".p12").apply { deleteOnExit() }
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry("server", server.keyPair.private, PASSWORD.toCharArray(), arrayOf(server.certificate, authority.certificate))
        file.outputStream().use { store.store(it, PASSWORD.toCharArray()) }
        System.setProperty("greenmail.tls.keystore.file", file.path)
        System.setProperty("greenmail.tls.keystore.password", PASSWORD)
        trust(true)
    }

    fun server(): SSLContext = HandshakeCertificates.Builder().heldCertificate(server, authority.certificate).build().sslContext()

    fun trust(ours: Boolean) = SSLContext.setDefault(
        HandshakeCertificates.Builder().addPlatformTrustedCertificates()
            .apply { if (ours) addTrustedCertificate(authority.certificate) }.build().sslContext(),
    )
}

/**
 * A mail server on this computer (IMAP and SMTP, both over TLS) with an account in it, and an IMAP account of Cemail on it with
 * the real database. What other mail apps do to the mailbox is done with [web].
 */
class MailServer(vararg folders: String = arrayOf("Sent", "Drafts", "Trash", "Archive", "Junk")) : Closeable {
    private val green = GreenMail(
        arrayOf(ServerSetup(0, "localhost", ServerSetup.PROTOCOL_IMAPS), ServerSetup(0, "localhost", ServerSetup.PROTOCOL_SMTPS)),
    )
    val config: ImapConfig
    val web: ImapClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val context: Context = ApplicationProvider.getApplicationContext()
    val database: CemailDatabase = Room.inMemoryDatabaseBuilder(context, CemailDatabase::class.java).build()
    val dao = database.messages()
    val files: File = Files.createTempDirectory("cemail").toFile()
    val marks = SyncMarks.InMemory()

    /** What the user was told: the new messages of each notification, the messages that could not be sent, the rejected passwords. */
    val announced = CopyOnWriteArrayList<List<Mail>>()
    val problems = CopyOnWriteArrayList<Pair<Mail, SendProblem>>()
    val rejected = CopyOnWriteArrayList<Boolean>()
    var window = 0

    init {
        installCertificate
        green.start()
        green.setUser(ADDRESS, "ana", "secret")
        green.setUser(OTHER, "leo", "secret")
        config = ImapConfig(
            email = ADDRESS, username = "ana", password = "secret", imapHost = "localhost", imapPort = green.imaps.port,
            smtpHost = "localhost", smtpPort = green.smtps.port, displayName = "Ana",
        )
        web = ImapClient(config)
        for (f in folders) create(f)
        Outbox.init(File(files, "outbox"))
    }

    /** The account as the app has it. [as] changes its settings; another call is another run of the app. */
    fun account(client: ImapClient = ImapClient(config)) = ImapMailRepository(
        ACCOUNT, client, dao, scope, File(files, "downloads"), selfEmail = { ADDRESS },
        onNewMail = { _, mails -> announced += mails }, marks = marks, windowSize = { window },
        onSendProblem = { _, mail, problem -> problems += mail to problem }, onSignIn = { _, no -> rejected += no }, copyPause = 1,
    )

    // --- what happens on the server ---

    fun create(path: String) = web.withStore { it.getFolder(path).create(Folder.HOLDS_MESSAGES) }

    /** Puts a message in a folder, as it is. */
    fun put(raw: String, path: String = "INBOX", seen: Boolean = false) = putBytes(raw.trimIndent().replace("\n", "\r\n").toByteArray(), path, seen)

    fun putBytes(raw: ByteArray, path: String = "INBOX", seen: Boolean = false) = web.withStore { store ->
        val message = MimeMessage(null as Session?, ByteArrayInputStream(raw))
        if (seen) message.setFlag(Flags.Flag.SEEN, true)
        (store.getFolder(path) as IMAPFolder).appendMessages(arrayOf(message))
    }

    /** A plain message with [subject]. */
    fun mail(subject: String, path: String = "INBOX", seen: Boolean = false, body: String = "Hello") = put(
        "From: Leo <$OTHER>\nTo: $ADDRESS\nSubject: $subject\nMessage-ID: <$subject@example.com>\nMIME-Version: 1.0\n" +
            "Content-Type: text/plain; charset=UTF-8\n\n$body\n",
        path, seen,
    )

    fun <T> at(path: String, block: (IMAPFolder) -> T): T = web.withStore { store -> web.inFolder(store, path) { block(it) } }

    /** The subjects in a folder of the server, oldest first. */
    fun subjects(path: String): List<String> = at(path) { f -> f.messages.map { it.subject } }

    fun flag(path: String, subject: String, flag: Flags.Flag, on: Boolean = true) =
        at(path) { f -> f.messages.single { it.subject == subject }.setFlag(flag, on) }

    fun has(path: String, subject: String, flag: Flags.Flag): Boolean = at(path) { f -> f.messages.single { it.subject == subject }.isSet(flag) }

    fun erase(path: String, subject: String) = at(path) { f ->
        f.messages.single { it.subject == subject }.setFlag(Flags.Flag.DELETED, true)
        f.expunge()
    }

    // --- what is on the phone ---

    fun rows(): List<MessageEntity> = runBlocking { dao.remoteOnes(ACCOUNT) }
    fun row(subject: String): MessageEntity = rows().single { it.subject == subject }
    fun on(folder: com.cemail.app.data.mail.Folder): List<String> = rows().filter { it.folder == folder.name }.map { it.subject }.sorted()

    override fun close() {
        scope.cancel()
        green.stop()
        database.close()
        files.deleteRecursively()
    }

    companion object {
        const val ACCOUNT = "imap:ana@example.com"
        const val ADDRESS = "ana@example.com"
        const val OTHER = "leo@example.com"
        private val installCertificate by lazy { TestCertificate.install() }
        fun serverContext() = TestCertificate.server()
        fun trustUs(ours: Boolean) = TestCertificate.trust(ours)
    }
}

/** Waits until it is so (what the app does on its own takes a moment). */
suspend fun until(what: String, check: suspend () -> Boolean) = try {
    withTimeout(15_000) { while (!check()) delay(20) }
} catch (e: kotlinx.coroutines.TimeoutCancellationException) {
    throw AssertionError("never happened: $what", e)
}
