package com.cemail.app.imap

import com.cemail.app.data.imap.ImapClient
import com.cemail.app.data.imap.ImapConfig
import com.cemail.app.data.imap.Security
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** With STARTTLS the connection starts in the open: if the server does not protect it, the password must not be said. */
class StartTlsTest {
    private val heard = CopyOnWriteArrayList<String>()

    /** A server that never offers STARTTLS (or somebody in the middle who hides it). */
    private fun open(greeting: String, answer: (String) -> String): ServerSocket = ServerSocket(0).also { socket ->
        thread(isDaemon = true) {
            runCatching {
                while (true) socket.accept().use { client ->
                    val lines = client.inputStream.bufferedReader()
                    fun say(text: String) = client.outputStream.run { write("$text\r\n".toByteArray()); flush() }
                    say(greeting)
                    while (true) { val line = lines.readLine() ?: break; heard += line; say(answer(line)) }
                }
            }
        }
    }

    @Test
    fun thePasswordIsNotSaidInTheOpen() {
        val imap = open("* OK ready") { line ->
            val tag = line.substringBefore(' ')
            if (line.contains("CAPABILITY")) "* CAPABILITY IMAP4rev1 AUTH=PLAIN\r\n$tag OK done" else if (line.contains("STARTTLS")) "$tag BAD unknown" else "$tag OK done"
        }
        val smtp = open("220 ready") { line -> if (line.startsWith("EHLO")) "250-test\r\n250 AUTH PLAIN LOGIN" else if (line.startsWith("STARTTLS")) "502 no" else "235 ok" }
        val client = ImapClient(ImapConfig(
            email = "ana@example.com", username = "ana", password = "secret", imapHost = "localhost", imapPort = imap.localPort, imapSecurity = Security.STARTTLS,
            smtpHost = "localhost", smtpPort = smtp.localPort, smtpSecurity = Security.STARTTLS,
        ))
        assertThrows(Exception::class.java) { client.check() }
        assertThrows(Exception::class.java) { client.send("To: leo@example.com\r\nSubject: x\r\n\r\nx".toByteArray()) }
        imap.close()
        smtp.close()
        assertTrue("$heard", heard.none { it.contains("LOGIN") || it.contains("AUTH") || it.contains("secret") || it.contains("MAIL") })
        assertTrue(heard.any { it.startsWith("EHLO") } && heard.any { it.contains("CAPABILITY") || it.contains("STARTTLS") })
    }
}
