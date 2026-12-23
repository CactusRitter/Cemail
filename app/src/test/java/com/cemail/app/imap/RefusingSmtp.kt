package com.cemail.app.imap

import com.cemail.app.data.imap.Security
import java.io.Closeable
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/** An SMTP server that takes no address or, with [cutAfterData], hangs up as soon as it has the whole message. */
class RefusingSmtp(private val cutAfterData: Boolean = false) : Closeable {
    val security = Security.SSL
    @Volatile var messages = 0
    private val socket = (serverContext().serverSocketFactory as SSLServerSocketFactory).createServerSocket(0) as SSLServerSocket
    val port: Int get() = socket.localPort

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                runCatching {
                    client.use {
                        val lines = client.inputStream.bufferedReader()
                        fun say(text: String) = client.outputStream.run { write("$text\r\n".toByteArray()); flush() }
                        say("220 test")
                        while (true) {
                            val line = lines.readLine() ?: break
                            when {
                                line.startsWith("EHLO") -> { say("250-test"); say("250 AUTH PLAIN LOGIN") }
                                line.startsWith("AUTH") -> say("235 ok")
                                line.startsWith("RCPT") && !cutAfterData -> say("550 5.1.1 no such user")
                                line.startsWith("DATA") -> {
                                    say("354 go on")
                                    while (lines.readLine() != ".") Unit
                                    messages++
                                    return@use
                                }
                                line.startsWith("QUIT") -> { say("221 bye"); return@use }
                                else -> say("250 ok")
                            }
                        }
                    }
                }
            }
        }
    }

    override fun close() = socket.close()

    private fun serverContext(): SSLContext = MailServer.serverContext()
}
