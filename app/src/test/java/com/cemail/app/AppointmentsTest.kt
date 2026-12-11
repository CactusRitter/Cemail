package com.cemail.app

import com.cemail.app.data.mail.Appointments
import com.cemail.app.data.mail.FoundDate
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppointmentsTest {
    private val madrid = ZoneId.of("Europe/Madrid")
    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()
    private val sent = at("2026-11-27T08:00:00Z")
    private val tuesday = at("2026-12-01T09:00:00Z")

    private fun found(text: String, part: String, millis: Long = tuesday, time: Boolean = true) =
        FoundDate(text.indexOf(part), text.indexOf(part) + part.length, millis, time)

    private fun suggest(text: String, vararg dates: FoundDate, subject: String = "Hola") =
        Appointments.suggestions(text, subject, sent, dates.toList(), madrid)

    @Test
    fun appointmentsInThreeLanguages() {
        for ((text, part) in listOf(
            "Tenemos reunión el martes a las 10:00." to "el martes a las 10:00",
            "Our meeting is on Tuesday at 10." to "on Tuesday at 10",
            "Der Zahnarzttermin ist am Dienstag um 10 Uhr." to "am Dienstag um 10 Uhr",
        )) {
            val event = suggest(text, found(text, part)).single()
            assertEquals(tuesday, event.startMillis)
            assertEquals(tuesday + 3_600_000, event.endMillis)
        }
    }

    @Test
    fun dateOnlyIsAWholeDayAndTheTitleLosesPrefixes() {
        val text = "La fiesta es el 5 de diciembre."
        val date = found(text, "el 5 de diciembre", at("2026-12-04T23:00:00Z"), time = false)
        val event = suggest(text, date, subject = "RE: Fwd: AW: Plan").single()
        assertTrue(event.allDay)
        assertEquals(at("2026-12-05T00:00:00Z"), event.startMillis)
        assertEquals(at("2026-12-06T00:00:00Z"), event.endMillis)
        assertEquals("Plan", event.title)
    }

    @Test
    fun rejected() {
        val noCue = "El informe se envió el martes a las 10:00."
        assertTrue(suggest(noCue, found(noCue, "el martes a las 10:00")).isEmpty())
        // The subject can be what says it is a meeting.
        assertEquals(1, suggest(noCue, found(noCue, "el martes a las 10:00"), subject = "Reunión").size)
        val bill = "Your invoice for the dinner is due on Tuesday."
        assertTrue(suggest(bill, found(bill, "on Tuesday")).isEmpty())
        val offer = "Book your flight: 20% off until Tuesday"
        assertTrue(suggest(offer, found(offer, "Tuesday")).isEmpty())
        val past = "What a great dinner on Monday."
        assertTrue(suggest(past, found(past, "on Monday", at("2026-11-23T18:00:00Z"))).isEmpty())
        val far = "Meeting in 2030."
        assertTrue(suggest(far, found(far, "2030", at("2030-01-01T10:00:00Z"))).isEmpty())
        val elsewhere = "Dinner was lovely.\n\nThe report is from Tuesday."
        assertTrue(suggest(elsewhere, found(elsewhere, "Tuesday")).isEmpty())
    }

    @Test
    fun joinsDayAndTimeAndKeepsAtMostTwo() {
        val text = "Quedamos el martes, a las 10:00."
        val day = found(text, "el martes", at("2026-12-01T11:00:00Z"), time = false)
        val time = found(text, "a las 10:00", at("2026-11-27T09:00:00Z"))
        assertEquals(tuesday, suggest(text, day, time).single().startMillis)
        val many = "meeting A, meeting B, meeting C"
        val dates = listOf("A", "B", "C").mapIndexed { n, p -> found(many, p, tuesday + n * 86_400_000L) }
        assertEquals(2, suggest(many, *dates.toTypedArray()).size)
    }

    @Test
    fun anHourTakesTheDaySaidBeforeItOrIsDropped() {
        val text = "Hast du morgen Zeit? Wir sehen uns um 19 Uhr zum Abendessen."
        val day = found(text, "morgen", at("2026-11-27T23:00:00Z"), time = false)
        val hour = found(text, "um 19 Uhr", at("2026-11-27T18:00:00Z"))
        assertEquals(at("2026-11-28T18:00:00Z"), suggest(text, day, hour).single().startMillis)
        assertTrue(suggest(text, hour).isEmpty())
    }

    @Test
    fun correctionsOfWhatWasReadWrong() {
        fun start(text: String, part: String, millis: Long, time: Boolean) =
            suggest(text, found(text, part, millis, time)).single().startMillis
        val night = "Quedamos el sábado a las 9 de la noche."
        assertEquals(at("2026-11-28T20:00:00Z"), start(night, "sábado a las 9", at("2026-11-28T08:00:00Z"), true))
        val after = "Can we meet the day after tomorrow?"
        assertEquals(at("2026-11-29T00:00:00Z"), start(after, "tomorrow", at("2026-11-27T23:00:00Z"), false))
        // Sent on a Friday.
        val coming = "¿Nos vemos el viernes que viene?"
        assertEquals(at("2026-12-04T00:00:00Z"), start(coming, "viernes", at("2026-11-26T23:00:00Z"), false))
    }

    @Test
    fun quotedTextAndSignaturesAreNotRead() {
        fun own(body: String) = Appointments.ownText(body).trim()
        assertEquals("Hi", own("Hi\n> dinner on Friday"))
        assertEquals("Vale", own("Vale\n\nEl mar, 1 dic 2026, Ana <a@b.c> escribió:\nquedamos el lunes"))
        assertEquals("Ok", own("Ok\nOn Tue, 1 Dec 2026 at 10:00, Ana Example\n<a@b.c> wrote:\n> x"))
        assertEquals("Ja", own("Ja\nAm 01.12.26 schrieb Ana <a@b.c>:\nTreffen am Montag"))
        assertEquals("Ok", own("Ok\nFrom: Ana\nSent: Monday\nSubject: x\nmeeting Friday"))
        assertEquals("Ok", own("Ok\n-- \nOffice hours: meeting on Mondays"))
        assertEquals("Hallo", own("Hallo\nViele Grüße\nAna, Termine Montag 10 Uhr"))
        assertEquals("Mira", own("Mira\n---------- Forwarded message ---------\ncena el viernes"))
    }

    @Test
    fun englishNumericDatesAreDayThenMonth() {
        // As ML Kit leaves them: only the hour, which on its own would be dropped.
        fun starts(text: String, hour: String, hourUtc: String): List<Long> {
            val time = found(text, hour, at("2026-11-27T${hourUtc}:00Z"))
            val dates = Appointments.dayMonth(text, listOf(time), sent, madrid)
            return suggest(text, *dates.toTypedArray()).map { it.startMillis }
        }
        assertEquals(listOf(at("2027-03-12T09:00:00Z")), starts("meeting on 12/03 at 10:00", "10:00", "09:00"))
        assertEquals(listOf(at("2026-12-05T17:00:00Z")), starts("meeting on 5/12 at 18:00", "18:00", "17:00"))
        assertEquals(listOf(at("2026-12-05T17:00:00Z")), starts("Our meeting is 5/12, 18:00.", "18:00", "17:00"))
        // Just gone by, no such day, and fractions.
        assertTrue(starts("meeting on 5/11 at 18:00", "18:00", "17:00").isEmpty())
        assertTrue(starts("meeting on 3/25 at 10:00", "10:00", "09:00").isEmpty())
        for (text in listOf("support 24/7 for the meeting", "the class was rated 5/10", "call 1/2/3", "see /a/on 1/2.5")) {
            assertEquals(text, emptyList<FoundDate>(), Appointments.dayMonth(text, emptyList(), sent, madrid))
        }
        val weekday = "We meet on Friday 5/12."
        val friday = found(weekday, "Friday", at("2026-11-26T23:00:00Z"), time = false)
        assertEquals(at("2026-12-04T23:00:00Z"), Appointments.dayMonth(weekday, listOf(friday), sent, madrid).single().millis)
        // A date ML Kit already read with its hour keeps the hour; the day alone is replaced.
        val text = "meeting on 12/03 at 10:00"
        val wrong = found(text, "12/03 at 10:00", at("2026-12-03T09:00:00Z"))
        assertEquals(at("2027-03-12T09:00:00Z"), Appointments.dayMonth(text, listOf(wrong), sent, madrid).single().millis)
    }

    /** Dates as dayMonth reads them, with the hour ML Kit would find. */
    private fun numeric(language: String, text: String, hour: String): List<Long> {
        val time = found(text, hour, at("2026-11-27T17:00:00Z"))
        val dates = Appointments.dayMonth(text, listOf(time), sent, madrid, language)
        return suggest(text, *dates.toTypedArray()).map { it.startMillis }
    }

    @Test
    fun spanishAndGermanNumericDatesWithoutYear() {
        val march = at("2027-03-12T17:00:00Z")
        val december = at("2026-12-05T17:00:00Z")
        assertEquals(listOf(march), numeric("es", "Reunión el 12/03 a las 18:00.", "a las 18:00"))
        assertEquals(listOf(december), numeric("es", "Quedamos el sábado 5/12, a las 18:00.", "a las 18:00"))
        assertEquals(listOf(december), numeric("es", "Cena: 5/12 a las 18:00", "a las 18:00"))
        for (text in listOf("Treffen am 5.12. um 18:00", "Treffen am 5.12 um 18:00", "Treffen am 5/12 um 18:00", "Treffen 5.12., um 18:00")) {
            assertEquals(text, listOf(december), numeric("de", text, "um 18:00"))
        }
        // The date alone is a whole day.
        val day = Appointments.dayMonth("Die Feier ist am 5.12.", emptyList(), sent, madrid, "de").single()
        assertEquals(at("2026-12-04T23:00:00Z"), day.millis)
        for ((language, text) in listOf(
            "es" to "reunión: soporte 24/7", "es" to "la clase tiene un 5/10", "es" to "versión 2.5 para la reunión",
            "de" to "Termin: Version 2.5 ist da", "de" to "Kurs für 3.50 Euro", "de" to "am 3.5 GHz Treffen",
            "de" to "Treffen um 9.12 Uhr", "de" to "siehe Punkt 3.2. im Termin", "de" to "Termin am 5.12.2026",
        )) {
            assertEquals(text, emptyList<FoundDate>(), Appointments.dayMonth(text, emptyList(), sent, madrid, language))
        }
    }

    private fun spans(text: String, vararg dates: FoundDate) = suggest(text, *dates).map { it.startMillis to it.endMillis }

    private fun dayOn(text: String, part: String) = found(text, part, at("2026-11-30T23:00:00Z"), time = false)

    @Test
    fun timeRangesGiveStartAndEnd() {
        val expected = listOf(at("2026-12-01T15:00:00Z") to at("2026-12-01T16:30:00Z"))
        for ((text, day) in listOf(
            "Reunión el martes de 16:00 a 17:30." to "el martes",
            "Reunión el martes de las 16 a las 17:30." to "el martes",
            "Reunión el martes, 16:00-17:30." to "el martes",
            "Reunión el martes de 4 a 5:30 de la tarde." to "el martes",
            "Meeting on Tuesday from 4pm to 5.30pm." to "on Tuesday",
            "Meeting on Tuesday 4:00 - 5:30pm." to "on Tuesday",
            "Meeting on Tuesday between 4 and 5.30pm." to "on Tuesday",
            "Treffen am Dienstag von 16 bis 17:30 Uhr." to "am Dienstag",
            "Treffen am Dienstag, 16.00–17.30 Uhr." to "am Dienstag",
            "Treffen von 16 bis 17:30 Uhr am Dienstag." to "am Dienstag",
        )) {
            assertEquals(text, expected, spans(text, dayOn(text, day)))
        }
        // Whatever ML Kit makes of the hours: apart, together, or with the day.
        val text = "Reunión el martes de 16:00 a 17:30."
        val day = dayOn(text, "el martes")
        val start = found(text, "16:00", at("2026-11-27T15:00:00Z"))
        val end = found(text, "a 17:30", at("2026-11-27T16:30:00Z"))
        assertEquals(expected, spans(text, day, start, end))
        assertEquals(expected, spans(text, day, found(text, "de 16:00 a 17:30", at("2026-11-27T15:00:00Z"))))
        assertEquals(expected, spans(text, found(text, "el martes de 16:00", at("2026-12-01T15:00:00Z"))))
        // A numeric date with a range.
        val numbered = "Reunión el 1/12 de 16:00 a 17:30."
        val dates = Appointments.dayMonth(numbered, emptyList(), sent, madrid, "es")
        assertEquals(expected, spans(numbered, *dates.toTypedArray()))
        val afternoon = "Reunión el martes de 4 a 5 de la tarde."
        assertEquals(
            listOf(at("2026-12-01T15:00:00Z") to at("2026-12-01T16:00:00Z")),
            spans(afternoon, dayOn(afternoon, "el martes")),
        )
        // Without a day the range is dropped.
        assertTrue(spans("Reunión de 16:00 a 17:30.").isEmpty())
    }

    @Test
    fun whatIsNotARangeSetsNoEnd() {
        for ((text, day) in listOf(
            "Reunión el martes, de 3 a 5 personas" to "el martes",
            "Meeting on Tuesday about versions 1.2-1.5" to "on Tuesday",
            "Meeting on Tuesday, pages 16-17" to "on Tuesday",
            "Kurs am Dienstag, 16.00-17.50 Euro" to "am Dienstag",
            "Clase el martes, dura de 2 a 3 horas" to "el martes",
        )) {
            assertTrue(text, suggest(text, dayOn(text, day)).single().allDay)
        }
        val text = "Reunión el martes a las 10:00."
        assertEquals(tuesday + 3_600_000, suggest(text, found(text, "el martes a las 10:00")).single().endMillis)
    }

    @Test
    fun openingHoursAreNotSuggested() {
        for ((text, part) in listOf(
            "Besuch uns: Montag bis Freitag von 9 bis 18 Uhr." to "Freitag",
            "Termine nach Absprache, Mo.-Fr. 9-18 Uhr" to "Fr",
            "Öffnungszeiten:\nDienstag 9-18 Uhr, kommt zu Besuch" to "Dienstag",
            "Visit us, opening hours on Tuesday 9am-6pm" to "on Tuesday",
            "Te esperamos de lunes a viernes de 9:00 a 18:00" to "viernes",
        )) {
            assertTrue(text, suggest(text, dayOn(text, part)).isEmpty())
        }
    }

    @Test
    fun language() {
        assertEquals("es", Appointments.language("Hola, nos vemos el martes para la cena", "en"))
        assertEquals("de", Appointments.language("Hallo, wir treffen uns und essen", "en"))
        assertEquals("en", Appointments.language("See you on Friday at the office", "es"))
        assertEquals("de", Appointments.language("12345", "de"))
        assertEquals("en", Appointments.language("12345", "fr"))
    }

    @Test
    fun bookingConfirmationsWithLabels() {
        fun read(text: String, day: String, hour: String, subject: String) = suggest(
            text, found(text, day, at("2027-01-14T23:00:00Z"), time = false), found(text, hour, at("2026-11-27T10:30:00Z")), subject = subject,
        ).map { it.startMillis to it.endMillis }
        val expected = listOf(at("2027-01-15T10:30:00Z") to at("2027-01-15T10:45:00Z"))
        val intro = "Please scroll down for the english version!\n\nDer Termin für das Beratungsgespräch ist gebucht:\n\n"
        assertEquals(expected, read("${intro}Datum: 15. Januar 2027\nUhrzeit: 11:30–11:45\n\nBitte anrufen.", "15. Januar 2027", "11:30", "Terminbestätigung AIDS-Hilfe"))
        // Labels alone are enough, also with marks and a blank line in between, or all in one line.
        assertEquals(expected, read("*Datum:* 15. Januar 2027\n\n*Uhrzeit:* 11:30–11:45", "15. Januar 2027", "11:30", "Hallo"))
        assertEquals(expected, read("Date: 15 January 2027 Time: 11:30-11:45 Please call", "15 January 2027", "11:30", "Hello"))
        // The paragraph that introduces the date says what it is.
        assertEquals(expected, read("${intro}15. Januar 2027, 11:30–11:45", "15. Januar 2027", "11:30", "Hallo"))
        // Without labels or any such word, still nothing.
        assertTrue(read("Das Update kommt am 15. Januar 2027, 11:30–11:45", "15. Januar 2027", "11:30", "Hallo").isEmpty())
        val ended = "El proceso ha terminado el martes a las 10:00."
        assertTrue(suggest(ended, found(ended, "el martes a las 10:00")).isEmpty())
    }

    @Test
    fun monthsByNameInAnyLanguage() {
        fun days(text: String) = Appointments.namedMonths(text, emptyList(), madrid).map { Instant.ofEpochMilli(it.millis).atZone(madrid).toLocalDate().toString() }
        for (text in listOf(
            "Date: 15. Januar 2027", "am 15. Jänner 2027 um", "el 15 de enero de 2027", "on 15 January 2027", "15th of January, 2027", "January 15, 2027", "15 ene. 2027",
        )) {
            assertEquals(text, listOf("2027-01-15"), days(text))
        }
        assertEquals(listOf("2027-03-01"), days("am 1. März 2027"))
        for (text in listOf("31 February 2027", "Januar 2027", "version 1.15 January 2027", "15 Januarys 2027", "15\nJanuar 2027")) {
            assertEquals(text, emptyList<String>(), days(text))
        }
        // A booking in two languages taken for English: ML Kit leaves the hours only, and the day has its German name.
        val text = "Your appointment is booked:\n \nDate: 15. Januar 2027\n Time: 11:30–11:45\n\nPlease call us."
        val hour = found(text, "11:30", at("2026-11-27T10:30:00Z"))
        val event = suggest(text, *Appointments.namedMonths(text, listOf(hour), madrid).toTypedArray()).single()
        assertEquals(at("2027-01-15T10:30:00Z") to at("2027-01-15T10:45:00Z"), event.startMillis to event.endMillis)
    }
}
