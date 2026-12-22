package com.cemail.app

import com.cemail.app.data.gmail.AttachmentFinder
import com.cemail.app.data.gmail.AttachmentInfo
import com.cemail.app.data.gmail.numbered
import com.cemail.app.data.mail.FetchedImage
import com.cemail.app.data.mail.InlineCache
import com.cemail.app.data.mail.honestSender
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Messages made to do harm. */
class HostileMailTest {
    @get:Rule val folder = TemporaryFolder()

    private fun picture(cid: String, mime: String = "image/png") = FetchedImage(cid, mime, byteArrayOf(1, 2, 3))

    @Test fun aPictureCannotBringAnotherFileOfTheApp() {
        val secret = File(folder.root, "cemail.db").apply { writeText("SECRET") }
        val dir = File(folder.root, "inline/m1")
        val shown = InlineCache.load(dir) { listOf(picture("ok@x"), picture("evil\timage/png\t../../cemail.db"), picture("line\nevil\timage/png\t../../cemail.db")) }
        assertEquals(mapOf("ok@x" to "data:image/png;base64,AQID"), shown)
        assertTrue(secret.exists())
    }

    @Test fun norAnIndexWrittenByAnEarlierVersion() {
        val dir = File(folder.root, "inline/m2").apply { mkdirs() }
        File(folder.root, "cemail.db").writeText("SECRET")
        File(dir, "0").writeBytes(byteArrayOf(1, 2, 3))
        val index = File(dir, "index.v1")
        index.writeText(
            listOf(
                "evil\timage/png\t../../cemail.db\timage/png\t0", // as the old version wrote the name above
                "evil\timage/png\t../../cemail.db", "abs\timage/png\t" + File(folder.root, "cemail.db").absolutePath,
                "page\ttext/html\t0", "", "x", "good\timage/jpeg\t0",
            ).joinToString("\n"),
        )
        assertEquals(mapOf("good" to "data:image/jpeg;base64,AQID"), InlineCache.read(dir, index))
    }

    @Test fun anAppIsAnAppWhateverItSaysItIs() {
        val apk = File(folder.root, "Factura.pdf")
        ZipOutputStream(apk.outputStream()).use { it.putNextEntry(ZipEntry("AndroidManifest.xml")); it.write(1); it.closeEntry() }
        val zip = File(folder.root, "fotos.zip")
        ZipOutputStream(zip.outputStream()).use { it.putNextEntry(ZipEntry("a.jpg")); it.write(1); it.closeEntry() }
        assertTrue(AttachmentFinder.isApp("Factura.pdf", "application/pdf", apk))
        assertTrue(AttachmentFinder.isApp("x.APK", "application/pdf", null))
        assertTrue(AttachmentFinder.isApp("Factura.pdf", "application/vnd.android.package-archive", null))
        assertFalse(AttachmentFinder.isApp("fotos.zip", "application/zip", zip))
        assertFalse(AttachmentFinder.isApp("carta.docx", "application/octet-stream", File(folder.root, "none")))
    }

    @Test fun namesReadAsTheyAre() {
        val shown = listOf(AttachmentInfo("1", "Rechnung\u202Efdp.apk", "x", 1)).numbered().single()
        assertEquals("Rechnungfdp.apk", shown.filename)
        assertEquals("año_1 (2).pdf", AttachmentFinder.safeFileName("año/1 (2).pdf"))
        assertFalse('/' in AttachmentFinder.safeFileName("../../x"))
    }

    @Test fun aNameWithSomebodyElsesAddressIsNotBelieved() {
        assertEquals("evil@bad.example", honestSender("service@paypal.com", "evil@bad.example"))
        assertEquals("evil@bad.example", honestSender("PayPal <service@paypal.com>", "evil@bad.example"))
        assertEquals("Ana López", honestSender("Ana López", "ana@x.com"))
        assertEquals("Ana@X.com", honestSender("Ana@X.com", "ana@x.com"))
        assertEquals("Shop @ Home", honestSender("Shop @ Home", "a@b.com"))
        assertEquals("ana@x.com", honestSender("ana@x.com", ""))
    }
}
