package com.cemail.app.imap

import com.cemail.app.data.imap.ImapClient
import com.cemail.app.data.imap.Role
import com.cemail.app.data.imap.mainFolders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which folder of a server is which: what the server says goes first, then what the name looks like. */
class ImapFoldersTest {
    private val client = ImapClient { error("no server here") }
    private fun role(path: String, vararg attrs: String) = client.folderOf(path, attrs.toList()).role

    @Test
    fun theFoldersOfTheUsualProvidersAreKnown() {
        assertEquals(Role.INBOX, role("Inbox"))
        // Apple, that does not say what they are for.
        assertEquals(listOf(Role.SENT, Role.TRASH, Role.DRAFTS, Role.JUNK, Role.ARCHIVE), listOf("Sent Messages", "Deleted Messages", "Drafts", "Junk", "Archive").map { role(it) })
        // GMX and WEB.DE.
        assertEquals(listOf(Role.SENT, Role.DRAFTS, Role.TRASH, Role.JUNK), listOf("Gesendet", "Entwürfe", "Papierkorb", "Spamverdacht").map { role(it) })
        // Folders inside the Inbox.
        assertEquals(listOf(Role.SENT, Role.TRASH), listOf("INBOX.Sent", "INBOX/Papelera").map { role(it) })
        assertEquals(Role.OTHER, role("Invoices"))
        assertEquals("said by the server, whatever its name", Role.TRASH, role("Cubo", "\\hasnochildren", "\\trash"))
    }

    @Test
    fun ofSeveralAlikeTheOneTheServerNamesWins() {
        val folders = listOf(
            client.folderOf("Projects/Sent", emptyList()), client.folderOf("Sent", emptyList()), client.folderOf("Sent Items", listOf("\\sent")),
            client.folderOf("Old/Trash", emptyList()), client.folderOf("Trash", emptyList()),
        )
        assertEquals("Sent Items", mainFolders(folders)[Role.SENT])
        assertEquals("Trash", mainFolders(folders)[Role.TRASH])
        assertNull(mainFolders(folders)[Role.ARCHIVE])
    }
}
