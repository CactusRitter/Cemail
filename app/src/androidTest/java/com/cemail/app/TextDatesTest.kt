package com.cemail.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cemail.app.data.mail.Appointments
import com.cemail.app.data.mail.TextDates
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The appointments of real-looking mails, with ML Kit itself (it needs its language models: network the first time). */
@RunWith(AndroidJUnit4::class)
class TextDatesTest {
    @Test
    fun bookingConfirmationInTwoLanguages() = runBlocking {
        val zone = ZoneId.systemDefault()
        val sent = ZonedDateTime.of(2026, 12, 9, 18, 39, 0, 0, zone).toInstant().toEpochMilli()
        val german = "Please scroll down for the english version!\n\nDer Termin für das Beratungsgespräch bei der Hilfe Steiermark ist gebucht:\n\n" +
            "Datum: 15. Januar 2027\nUhrzeit: 11:30–11:45\n\nFür die telefonische Beratung und den Test zu Hause:\n" +
            "Bitte zum vereinbarten Termin pünktlich bei uns anrufen unter 0316 12 34 56.\n\nFür die persönliche Beratung bei uns:\nBitte zum vereinbarten Termin kommen."
        val english = "\n\nThe appointment is booked:\n\nDate: 15 January 2027\nTime: 11:30–11:45\n\nPlease call us on time."
        // As booking systems do: the English half keeps the German date, and the message is taken for English.
        val mixed = german + english.replace("15 January", "15. Januar") +
            "\nFor the visit at our centre: please come on time, and let us know if you can not come to your appointment, so we can give it to someone else."
        val start = ZonedDateTime.of(2027, 1, 15, 11, 30, 0, 0, zone).toInstant().toEpochMilli()
        for (body in listOf(german, german + english, (german + english).replace('\n', ' '), german.replace("\nUhrzeit", "\n\nUhrzeit"), mixed)) {
            val text = Appointments.ownText(body)
            for (language in listOf("de", "en")) {
                val found = TextDates.find(text, language, sent)
                val events = Appointments.suggestions(text, "Terminbestätigung Hilfe Steiermark", sent, found, zone)
                assertEquals("$language: $found", listOf(start to start + 15 * 60_000), events.map { it.startMillis to it.endMillis })
            }
        }
    }
}
