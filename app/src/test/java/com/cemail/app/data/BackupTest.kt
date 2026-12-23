package com.cemail.app.data

import com.ce.kit.auth.SignInResult
import com.ce.kit.auth.TokenStore
import com.ce.kit.auth.Tokens
import com.cemail.app.Phone
import com.cemail.app.data.auth.AccountRepository
import com.cemail.app.data.backup.Backup
import com.cemail.app.data.db.KeptMessage
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.db.MutedThread
import com.cemail.app.data.db.PendingChange
import com.cemail.app.data.imap.ImapConfig
import com.cemail.app.data.imap.Security
import com.cemail.app.until
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The backup file from one phone to another, and what is left of an account that is removed. */
@RunWith(RobolectricTestRunner::class)
class BackupTest {
    private val phone = Phone("g1")
    private lateinit var settings: SettingsRepository
    private lateinit var tokens: TokenStore
    private lateinit var accounts: AccountRepository
    private lateinit var backup: Backup

    @Before
    fun start() {
        FakeKeystore.install()
        settings = SettingsRepository(phone.context)
        tokens = TokenStore(phone.context, "test", "tokens")
        accounts = AccountRepository(phone.database.accounts(), phone.dao, tokens, File(phone.files, "inline"))
        backup = newBackup()
    }

    private fun newBackup() = Backup(phone.context, settings, accounts, phone.dao, phone.scope)

    @After fun close() = phone.close()

    private suspend fun google(id: String, email: String) = accounts.add(SignInResult(id, email, "Ana", Tokens("refresh-secret", "access-secret", 1)))
    private suspend fun row(account: String, remote: String, pinned: Boolean = false, snoozed: Long? = null) = phone.dao.insert(
        MessageEntity(
            accountId = account, remoteId = remote, folder = "INBOX", senderName = "Leo", senderEmail = "leo@example.com", subject = remote, body = "private text", timeMillis = 1,
            read = false, starred = false, pinned = pinned, snoozedUntil = snoozed, hasAttachment = false,
        ),
    )
    private suspend fun exported() = ByteArrayOutputStream().also { backup.export(it) }.toByteArray()
    private fun texts(zip: ByteArray): Map<String, String> = ZipInputStream(ByteArrayInputStream(zip)).use { z ->
        generateSequence { z.nextEntry }.associate { it.name to z.readBytes().decodeToString() }
    }

    private suspend fun fill() {
        google("g1", "ana@example.com")
        accounts.addImap(ImapConfig("ana@work.example", "ana", "imap-password", "imap.work.example", 143, Security.STARTTLS, "smtp.work.example", 587, Security.STARTTLS, "Ana"))
        settings.setSignature("ana@example.com", "Saludos")
        settings.setSignatureHtml("ana@example.com", "<b>Ana</b>")
        settings.setNotifications(false)
        settings.setCustomHue(123f)
        phone.dao.mute(MutedThread("g1", "thread"))
        row("g1", "pinned", pinned = true)
        row("g1", "snoozed", snoozed = 5_000)
        row("g1", "normal")
    }

    /** Everything as it was before anything was done: another phone. */
    private suspend fun anotherPhone() {
        withContext(Dispatchers.IO) { phone.database.clearAllTables() }
        phone.context.getSharedPreferences("settings", 0).edit().clear().commit()
        File(phone.context.filesDir, "signatures").deleteRecursively()
        settings = SettingsRepository(phone.context)
        backup = newBackup()
    }

    @Test
    fun everythingComesBackOnAnotherPhone() = runBlocking {
        fill()
        val file = exported()
        anotherPhone()
        assertTrue(settings.state.value.notifications)
        val read = backup.read(ByteArrayInputStream(file))
        assertNotNull(read)
        assertTrue("reading it changes nothing", settings.state.value.notifications)
        backup.restore(read!!)
        assertFalse(settings.state.value.notifications)
        assertEquals(123f, settings.state.value.customHue)
        assertEquals("Saludos", settings.signature("ana@example.com"))
        assertTrue(settings.signatureHtml("ana@example.com")!!.contains("Ana"))
        assertEquals(listOf("g1" to "thread"), phone.dao.allMuted().map { it.accountId to it.threadId })
        val toAdd = backup.accountsToAdd.first()
        assertEquals(setOf("ana@example.com", "ana@work.example"), toAdd.map { it.email }.toSet())
        val imap = toAdd.single { it.provider == "IMAP" }.imap!!
        assertEquals(listOf<Any>("ana", "imap.work.example", 143, Security.STARTTLS, "smtp.work.example", 587, Security.STARTTLS),
            listOf(imap.username, imap.imapHost, imap.imapPort, imap.imapSecurity, imap.smtpHost, imap.smtpPort, imap.smtpSecurity))
        // The marks wait for their messages, also if the app is closed in between.
        backup = newBackup().also { it.watch() }
        google("g1", "ana@example.com")
        assertEquals(listOf("ana@work.example"), backup.accountsToAdd.first().map { it.email })
        val pinned = row("g1", "pinned")
        val snoozed = row("g1", "snoozed")
        until("the marks are back") { phone.dao.light(pinned)!!.pinned && phone.dao.light(snoozed)!!.snoozedUntil == 5_000L }
        backup.forgetAccountsToAdd()
        until("nothing waits") { backup.accountsToAdd.first().isEmpty() && !File(phone.context.filesDir, "restore.json").exists() }
    }

    @Test
    fun noPasswordNorMessageIsInIt() = runBlocking {
        fill()
        val all = texts(exported())
        assertEquals(setOf("manifest.json", "settings.json"), all.keys)
        val text = all.values.joinToString()
        for (secret in listOf("imap-password", "refresh-secret", "access-secret", "private text", "leo@example.com")) assertFalse(secret, text.contains(secret))
    }

    @Test
    fun whatIsNotACemailBackupIsRefused() = runBlocking {
        fill()
        val good = texts(exported())
        fun zip(entries: Map<String, String>) = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z -> entries.forEach { (name, text) -> z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() } }
        }.toByteArray()
        suspend fun read(bytes: ByteArray) = backup.read(ByteArrayInputStream(bytes))
        assertNotNull(read(zip(good)))
        assertNull("not a zip", read("hello".toByteArray()))
        assertNull("empty", read(ByteArray(0)))
        assertNull("cut (the screen tells of an error the same way)", runCatching { read(exported().copyOf(200)) }.getOrNull())
        assertNull("another app's", read(zip(good + ("manifest.json" to good.getValue("manifest.json").replace("\"cemail\"", "\"cenotes\"")))))
        assertNull("no manifest", read(zip(good - "manifest.json")))
        assertNull("no settings", read(zip(good - "settings.json")))
        assertNull("a path that leaves the folder", read(zip(good + ("../x" to "x"))))
        assertNull(read(zip(good + ("settings.json" to "not json"))))
    }

    /** One without some of its parts (or with a part that makes no sense) leaves what is on the phone alone. */
    @Test
    fun aPartThatIsMissingErasesNothing() = runBlocking {
        fill()
        val before = settings.backupValues()
        for (text in listOf("{}", """{"settings":{}}""", """{"settings":[],"accounts":{},"muted":3,"messages":"x"}""")) {
            backup.restore(kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject)
        }
        // Settings of a type that they cannot have would leave Cemail unable to open: refused as a whole.
        val broken = """{"settings":{"notifications":{"i":3},"accent":{"b":true},"custom_hue":{"s":"x"}}}"""
        assertTrue(runCatching { backup.restore(kotlinx.serialization.json.Json.parseToJsonElement(broken) as kotlinx.serialization.json.JsonObject) }.isFailure)
        SettingsRepository(phone.context) // it can still be read
        assertEquals(before, settings.backupValues())
        assertEquals("Saludos", settings.signature("ana@example.com"))
        assertEquals(1, phone.dao.allMuted().size)
        assertEquals(2, accounts.accounts.first().size)
    }

    @Test
    fun anAccountThatIsRemovedLeavesNothing() = runBlocking {
        fill()
        google("g2", "eva@example.com")
        row("g2", "other")
        phone.dao.keep(listOf(KeptMessage("g1", "normal"), KeptMessage("g2", "other")))
        phone.dao.enqueue(PendingChange("g1", "normal", removeLabels = "UNREAD", changedAt = 1))
        File(phone.files, "inline/g1/m").mkdirs()
        accounts.remove("g1")
        assertEquals(listOf("other"), phone.database.messages().localIdOf("g2", "other")?.let { listOf(phone.dao.light(it)!!.subject) })
        assertEquals(0, phone.dao.remoteOnes("g1").size)
        assertEquals(0, phone.dao.pendingCount())
        assertEquals(listOf("other"), phone.dao.keptIds("g2"))
        assertTrue(phone.dao.keptIds("g1").isEmpty())
        assertNull(tokens.load("g1"))
        assertNotNull(tokens.load("g2"))
        assertFalse(File(phone.files, "inline/g1").exists())
        assertEquals("imap-password", accounts.imapConfig("imap:ana@work.example")!!.password)
        accounts.remove("imap:ana@work.example")
        assertNull(accounts.imapConfig("imap:ana@work.example"))
        // Signing in again without a new permission keeps the old one.
        accounts.add(SignInResult("g2", "eva@example.com", "Eva", Tokens(null, "new", 2)))
        assertEquals("refresh-secret", tokens.load("g2")!!.refreshToken)
    }
}
