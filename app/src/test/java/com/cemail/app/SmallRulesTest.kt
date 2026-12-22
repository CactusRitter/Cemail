package com.cemail.app

import com.cemail.app.data.auth.SignInState
import com.cemail.app.data.auth.after
import com.cemail.app.data.auth.signInRejected
import com.cemail.app.data.db.TABLES_12
import com.cemail.app.data.gmail.GmailHttpException
import com.cemail.app.data.gmail.GmailMessage
import com.cemail.app.data.gmail.GmailParser
import com.cemail.app.data.gmail.Header
import com.cemail.app.data.gmail.HtmlSanitizer
import com.cemail.app.data.gmail.MessagePart
import com.cemail.app.data.gmail.draftRecipients
import com.cemail.app.data.mail.Folder
import com.cemail.app.data.mail.Mail
import com.cemail.app.data.mail.QuoteMark
import com.cemail.app.data.push.renewalDue
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmallRulesTest {
    private val hour = 60L * 60 * 1000

    @Test
    fun aQuoteIsFoundByWhatItIsAndNeverByNumber() {
        val original = Mail(12, "Ana", "ana@example.com", "Plan", "b", 1_700_000, accountId = "a")
        val mark = QuoteMark.of(original)
        assertFalse(mark, "ana" in mark || "Plan" in mark)
        // On another phone the same message has another number, and number 12 is another message.
        val elsewhere = listOf(original.copy(id = 12, subject = "Nóminas", timeMillis = 5), original.copy(id = 40, senderName = "Ana López"))
        assertEquals(40L, QuoteMark.find(mark, elsewhere)?.id)
        assertNull("marks of 3.3.0 and before", QuoteMark.find("12", elsewhere))
        assertNull(QuoteMark.find(mark, elsewhere.take(1)))
        assertNull("another account's", QuoteMark.find(mark, listOf(original.copy(accountId = "b"))))
        assertNull("two that cannot be told apart", QuoteMark.find(mark, listOf(original, original.copy(id = 13))))
        assertNull(QuoteMark.find(mark, listOf(original.copy(folder = Folder.DRAFTS))))
    }

    @Test
    fun aDraftOfTheServerKeepsItsRecipients() {
        val headers = listOf(
            Header("From", "César <me@example.com>"), Header("To", "Ana López <ana@example.com>, \"B, C\" <bc@example.com>"),
            Header("Cc", "x@example.com"), Header("In-Reply-To", "<1@example.com>"),
        )
        val parsed = GmailParser.parse(GmailMessage("m", labelIds = listOf("DRAFT"), payload = MessagePart("text/plain", headers = headers)))
        assertEquals("ana@example.com, bc@example.com", draftRecipients(parsed.to))
        assertEquals("x@example.com", draftRecipients(parsed.cc))
        assertEquals("", draftRecipients(parsed.bcc))
        assertEquals("<1@example.com>\n", parsed.replyRefs)
        assertEquals("half written stays", "ana", draftRecipients(" ana "))
    }

    @Test
    fun theUserIsToldOnceToSignInAgain() {
        var state = SignInState()
        val told = mutableListOf<Int>()
        for (check in 0 until 4 * 24 * 4) { // every quarter of an hour for four days
            val (next, tell) = state.after(rejected = true, now = 1 + check * hour / 4)
            state = next
            if (tell) told += check
        }
        assertEquals("the second failure, and a reminder three days later", listOf(1, 1 + 3 * 24 * 4 + 1), told)
        assertEquals(SignInState() to false, state.after(rejected = false, now = 0))
        assertTrue(signInRejected(GmailHttpException(401, "x")) && signInRejected(javax.mail.AuthenticationFailedException("x")))
        assertFalse(signInRejected(java.net.UnknownHostException("x")))
    }

    @Test
    fun thePushIsRenewedOnlyWhenItIsDue() {
        assertTrue("never", renewalDue("on", null, 0, 100 * hour))
        assertFalse("another start of the app", renewalDue("on", "on", 100 * hour, 101 * hour))
        assertTrue("a day later", renewalDue("on", "on", 100 * hour, 121 * hour))
        assertTrue("something changed", renewalDue("off", "on", 100 * hour, 101 * hour))
        assertTrue("the clock went back", renewalDue("on", "on", 100 * hour, 99 * hour))
    }

    @Test
    fun noStyleSheetOrFontOfTheSenderIsLeft() {
        fun styles(css: String) = HtmlSanitizer.styles("<html><head><style>$css</style></head></html>").lowercase()
        val imports = listOf(
            "@import url(https://t.example/a.css);", "@im@import;port url(https://t.example/a.css);",
            "@im@im@import;port;port 'https://t.example/a.css';", "@IMPORT/**/'https://t.example/a.css';",
        )
        for (css in imports) assertFalse(css, "@import" in styles(css))
        val fonts = listOf(
            "@font-face{src:url(https://t.example/f)}", "@font-face/**/{src:url(https://t.example/f)}", "@font-face /*a*/ {src:url(https://t.example/f)}",
        )
        for (css in fonts) assertFalse(css, "t.example" in styles(css))
        assertTrue("color:red" in styles("p{color:red}/* note */"))
    }

    /** The migration must leave exactly the tables Room expects, or the app does not open after the update. */
    @Test
    fun theMigrationCreatesTheTablesRoomExpects() {
        fun entities(version: Int): List<JSONObject> {
            val list: JSONArray = JSONObject(File("schemas/com.cemail.app.data.db.CemailDatabase/$version.json").readText())
                .getJSONObject("database").getJSONArray("entities")
            return (0 until list.length()).map { list.getJSONObject(it) }
        }
        fun sql(entity: JSONObject) = entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName"))
        val before = entities(11).map(::sql).toSet()
        val after = entities(12).map(::sql).toSet()
        assertEquals("only these two are new", TABLES_12.toSet(), after - before)
        assertTrue("nothing else changed", after.containsAll(before))
    }
}
