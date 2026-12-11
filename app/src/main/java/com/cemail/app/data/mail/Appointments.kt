package com.cemail.app.data.mail

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * A date or time found in a text (by ML Kit), with where it was written. [endMillis] and [hourOnly] are set for a time
 * range read here ("de 16:00 a 17:30"): its end, and whether it came without a day.
 */
data class FoundDate(
    val from: Int,
    val to: Int,
    val millis: Long,
    val hasTime: Boolean,
    val endMillis: Long? = null,
    val hourOnly: Boolean = false,
)

/**
 * Decides which dates written in a message look like an appointment. Deliberately strict: a missed suggestion is
 * better than a wrong one. Rules: only what the sender wrote (no quoted mail, no signature); not before the message
 * and at most about a year after it; a word of meeting up near the date (or in the subject); nothing about bills,
 * offers or expiry; at most two.
 */
object Appointments {
    private const val MAX_TEXT = 3000
    private const val MAX_SUGGESTIONS = 2
    private const val MAX_AHEAD = 400L * 24 * 3_600_000
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR
    private const val NEAR = 140

    private fun regex(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

    /** A line from which on nothing was written for this message: an earlier mail or a signature. */
    private val END = listOf(
        regex("""^(On|El|Am)\s.{0,200}(wrote|escribi[oó]|schrieb.{0,100}):$"""),
        regex("""^.{0,200}(wrote|escribi[oó]):$"""),
        regex("""^-{2,}\s*(Original Message|Forwarded message|Mensaje original|Mensaje reenviado|Urspr[uü]ngliche Nachricht|Weitergeleitete Nachricht).*"""),
        regex("""^_{10,}$"""),
        regex("""^--\s?$"""),
        regex("""^(Sent from|Get Outlook|Enviado desde|Obtener Outlook|Gesendet von|Von meinem\s.{0,40}gesendet).*"""),
        regex(
            """^(Saludos|Un saludo|Un abrazo|Atentamente|Cordialmente|Best regards|Kind regards|Regards|Best wishes|Cheers|Sincerely|Viele Gr[uü](ß|ss)e|Liebe Gr[uü](ß|ss)e|Beste Gr[uü](ß|ss)e|Mit freundlichen Gr[uü](ß|ss)en|VG|LG)[\s,.!]*$""",
        ),
    )
    private val HEADER_FROM = regex("""^\*?(From|De|Von):\*?\s.+""")
    private val HEADER_DATE = regex("""^\*?(Sent|Date|Enviado|Fecha|Gesendet|Datum):.*""")
    private val WRAPPED_REPLY = regex("""^(On|El|Am)\s.+""")

    /** What the sender wrote in this message. */
    fun ownText(body: String): String {
        val lines = body.take(MAX_TEXT * 4).lines()
        val kept = ArrayList<String>()
        for ((n, raw) in lines.withIndex()) {
            val line = raw.trim()
            if (line.startsWith(">")) continue
            if (END.any { it.matches(line) }) {
                // "On Tue ... <a@b.c>" cut in two lines: the first half goes too.
                if (kept.isNotEmpty() && WRAPPED_REPLY.matches(kept.last().trim()) && !WRAPPED_REPLY.matches(line)) {
                    kept.removeAt(kept.lastIndex)
                }
                break
            }
            if (HEADER_FROM.matches(line) && lines.drop(n + 1).take(3).any { HEADER_DATE.matches(it.trim()) }) break
            kept += raw
        }
        return kept.joinToString("\n").take(MAX_TEXT)
    }

    private val CUE = regex(
        """(?<!\p{L})(""" +
            // español
            """reuni[oó]n|reuniones|reunirnos|cita|quedamos|quedar|quedada|nos vemos|vernos|verte|te espero|cena|cenamos|cenar|comida|comemos|comer|almuerzo|desayuno|caf[eé]|tomar algo|llamada|videollamada|te llamo|entrevista|consulta|vuelo|reserva|evento|fiesta|cumpleaños|clase|taller|visita|concierto|boda|partido|ensayo|presentaci[oó]n|""" +
            // English
            """meeting|meet|meet-up|meetup|appointment|call|dinner|lunch|breakfast|drinks|coffee|see you|interview|flight|reservation|booking|party|birthday|class|lesson|workshop|visit|concert|wedding|webinar|session|presentation|""" +
            // Deutsch
            """\p{L}*termin(?:e|s|en)?|(?:termin|buchungs|reservierungs)(?:best[aä]tigung|erinnerung|vereinbarung|buchung|anfrage|verschiebung)|\p{L}*besprechung|\p{L}*gespr[aä]ch|\p{L}*feier|treffen|treffe|trefft|abendessen|mittagessen|fr[uü]hst[uü]ck|essen gehen|anruf|telefonat|telefonieren|sehen wir uns|wir sehen uns|flug|reservierung|buchung|geburtstag|kurs|unterricht|besuch|konzert|hochzeit|verabredung|kaffee""" +
            """)(?!\p{L})""",
    )

    /** "Datum: … Uhrzeit: …", as booking confirmations write it: both labels together say it is an appointment. */
    private const val MARK = """(?<![\p{L}\d])"""
    private val DAY_LABEL = regex(MARK + """(datum|tag|wann|date|day|when|fecha|d[ií]a|cu[aá]ndo)[*_]*\s*:""")
    private val TIME_LABEL = regex(MARK + """(uhrzeit|zeit|beginn|time|start|hora|horario|inicio)[*_]*\s*:""")
    /** Only a label between a day and its hour: they belong together even with a blank line in between. */
    private val ONLY_TIME_LABEL = regex("""[\s*_,|•·-]*(uhrzeit|zeit|beginn|time|start|hora|horario|inicio)?[*_]*\s*:?[\s*_]*(um|at|a las?|von|from|de)?\s*""")
    private val NOT_AN_APPOINTMENT = regex(
        """%|(?<!\p{L})(factura|recibo|vence|vencimiento|caduca|oferta|descuento|rebajas|invoice|payment|due|expires?|offer|sale|discount|rechnung|zahlung|f[aä]llig|angebot|rabatt|g[uü]ltig)(?!\p{L})""",
    )
    private val PREFIX = regex("""^\s*((re|fwd?|rv|aw|wg|tr|antw)(\[\d+])?\s*:\s*)+""")

    /** The subject without "Re:", "Fwd:" and their relatives. */
    fun title(subject: String) = subject.replace(PREFIX, "").trim()

    /** The paragraph around a date, a bounded stretch of it. */
    private fun around(text: String, from: Int, to: Int): String {
        var start = maxOf(0, from - NEAR)
        var end = minOf(text.length, to + NEAR)
        val before = text.lastIndexOf("\n\n", from)
        if (before >= start) {
            // A paragraph that ends in ":" introduces this one ("Ihr Termin ist gebucht:").
            val introduced = text.substring(0, before).trimEnd(' ', '*', '_', '\n').endsWith(":")
            start = if (introduced) maxOf(start, text.lastIndexOf("\n\n", before - 1)) else before
        }
        val after = text.indexOf("\n\n", to)
        if (after in 0 until end) end = after
        return text.substring(start, end)
    }

    /** An hour written without its day: "10 Uhr", "a las 10:00", "at 8 pm". */
    private val TIME_ONLY = regex("""((um|at|a las|a la|sobre las|gegen|ab)\s+)?\d{1,2}([:.h]\d{2})?\s*(uhr|a\.?\s?m\.?|p\.?\s?m\.?|h|horas)?[.,]?""")
    private const val SAME_PHRASE = 80

    /** How a day and month without year are written in a language, and what must be around them to be a date. */
    private class DayMonth(val written: Regex, val before: Regex, val hourAfter: Regex)

    private val SLASH = regex("""(?<![\p{L}\d/.])(\d{1,2})/(\d{1,2})(?![\p{L}\d/]|[.,:]\d)""")

    /**
     * Only after a word like "on" or a weekday, or right before an hour, so that "24/7", "rated 5/10" or "Version 2.5"
     * are not days.
     */
    private val DAY_MONTHS = mapOf(
        "en" to DayMonth(
            SLASH,
            regex("""(?<!\p{L})(on( the)?|date:?|(mon|tues|wednes|thurs|fri|satur|sun)day,?( the)?)\s+$"""),
            regex("""^,?\s+((at|from)\s+\d|\d{1,2}(:\d{2}|\s?[ap]\.?m(?!\p{L})))"""),
        ),
        "es" to DayMonth(
            SLASH,
            regex("""(?<!\p{L})(el( d[ií]a)?|d[ií]a|fecha:?|(lunes|martes|mi[eé]rcoles|jueves|viernes|s[aá]bado|domingo),?( d[ií]a)?)\s+$"""),
            regex("""^,?\s+((a|de|desde|sobre|hacia) las?\s+\d|de\s+\d{1,2}[:h]\d{2}|\d{1,2}([:h]\d{2}|\s?h(?!\p{L})))"""),
        ),
        // "5.12.", "5.12" and "5/12".
        "de" to DayMonth(
            regex("""(?<![\p{L}\d/.,])(\d{1,2})[./](\d{1,2})\.?(?![\p{L}\d/]|[.,:]\d|\s?(uhr|€|%|(eur|euro|ghz|mm|cm|kg|mio)(?!\p{L})))"""),
            regex("""(?<!\p{L})(am|den|dem|zum|datum:?|(montag|dienstag|mittwoch|donnerstag|freitag|samstag|sonnabend|sonntag),?( den| dem)?)\s+$"""),
            regex("""^,?\s*((um|ab|von|gegen)\s+\d|\d{1,2}(:\d{2}|\s?uhr))"""),
        ),
    )
    private const val JUST_PAST = 60L
    private val SAME_DAY = regex("""^,?\s*((the|el( d[ií]a)?|d[ií]a|den|dem)\s+)?$""")

    /**
     * ML Kit reads "12/03" as December 2003 whatever the locale, and misses "5.12.", so those days are read here: day
     * first, and the next time that day comes after [sent] (one just gone by stays in the past, and is not suggested).
     */
    fun dayMonth(text: String, dates: List<FoundDate>, sent: Long, zone: ZoneId, language: String = "en"): List<FoundDate> {
        val rules = DAY_MONTHS[language] ?: DAY_MONTHS.getValue("en")
        val sentDay = Instant.ofEpochMilli(sent).atZone(zone).toLocalDate()
        var result = dates
        for (match in rules.written.findAll(text)) {
            val from = match.range.first
            val to = match.range.last + 1
            if (!rules.before.containsMatchIn(text.substring(maxOf(0, from - 20), from)) &&
                !rules.hourAfter.containsMatchIn(text.substring(to, minOf(text.length, to + 14)))
            ) {
                continue
            }
            val (day, month) = match.destructured
            fun inYear(year: Int) = runCatching { LocalDate.of(year, month.toInt(), day.toInt()) }.getOrNull()
            val date = inYear(sentDay.year)?.takeIf { !it.isBefore(sentDay.minusDays(JUST_PAST)) }
                ?: inYear(sentDay.year + 1) ?: continue
            result = withDay(text, result, from, to, date, zone)
        }
        return result
    }

    /** [dates] with the day [date], written at [from]..[to], in place of what was found there. */
    private fun withDay(text: String, dates: List<FoundDate>, from: Int, to: Int, date: LocalDate, zone: ZoneId): List<FoundDate> {
        // With them goes a weekday written just before: "on Friday 5/12" is one day, the numbered one.
        val overlapping = dates.filter {
            (it.from < to && it.to > from) || (!it.hasTime && it.to <= from && SAME_DAY.matches(text.substring(it.to, from)))
        }
        // An hour found together with the date is kept (not one that is the date itself misread as an hour).
        val timed = overlapping.firstOrNull { it.hasTime && (it.from < from || it.to > to) }
        val read = if (timed == null) {
            FoundDate(from, to, date.atStartOfDay(zone).toInstant().toEpochMilli(), false)
        } else {
            val time = Instant.ofEpochMilli(timed.millis).atZone(zone).toLocalTime()
            FoundDate(minOf(from, timed.from), maxOf(to, timed.to), date.atTime(time).atZone(zone).toInstant().toEpochMilli(), true)
        }
        return dates - overlapping.toSet() + read
    }

    /** The names of the months in the three languages, January first. */
    private val MONTHS = listOf(
        "januar|jänner|january|enero|jan|ene", "februar|feber|february|febrero|feb", "märz|maerz|march|marzo|mär|mar", "april|abril|apr|abr",
        "mai|may|mayo", "juni|june|junio|jun", "juli|july|julio|jul", "august|agosto|aug|ago",
        "september|septiembre|setiembre|sept|sep", "oktober|october|octubre|okt|oct", "november|noviembre|nov", "dezember|december|diciembre|dez|dec|dic",
    ).map { it.split('|') }
    private val MONTH = MONTHS.flatten().sortedByDescending { it.length }.joinToString("|", "(", ")") + """\.?"""
    private const val GAP = """[ \t\u00A0]"""
    private val DAY_FIRST = regex("""(?<![\p{L}\d.,:/-])(\d{1,2})(?:\.|º|st|nd|rd|th)?$GAP*(?:(?:de|of)$GAP+)?$MONTH,?$GAP+(?:del?$GAP+)?(\d{4})(?![\p{L}\d])""")
    private val MONTH_FIRST = regex("""(?<!\p{L})$MONTH$GAP+(\d{1,2})(?:st|nd|rd|th)?,?$GAP+(\d{4})(?![\p{L}\d])""")

    /**
     * Whole dates with the name of the month ("15. Januar 2027", "15 de enero de 2027", "January 15, 2027"), in the three
     * languages whatever that of the message is: ML Kit reads only one language at a time, and a message in two may be
     * taken for the other one.
     */
    fun namedMonths(text: String, dates: List<FoundDate>, zone: ZoneId): List<FoundDate> {
        fun month(name: String) = MONTHS.indexOfFirst { name.lowercase() in it } + 1
        val written = DAY_FIRST.findAll(text).map { it.range to listOf(it.groupValues[3].toInt(), month(it.groupValues[2]), it.groupValues[1].toInt()) } +
            MONTH_FIRST.findAll(text).map { it.range to listOf(it.groupValues[3].toInt(), month(it.groupValues[1]), it.groupValues[2].toInt()) }
        return written.fold(dates) { result, (range, ymd) ->
            val date = runCatching { LocalDate.of(ymd[0], ymd[1], ymd[2]) }.getOrNull()
            if (date == null) result else withDay(text, result, range.first, range.last + 1, date, zone)
        }
    }

    /** One side of a time range: hour, minutes, am/pm and unit. */
    private const val CLOCK = """(\d{1,2})(?:([:.h])(\d{2}))?(\s?[ap]\.?\s?m(?!\p{L})\.?)?(\s?(?:uhr|hrs|horas|h)(?!\p{L}))?"""

    /** "de 16:00 a 17:30", "16:00-17:30", "from 4pm to 5.30pm", "von 16 bis 17:30 Uhr". */
    private val RANGE = regex(
        """(?<![\p{L}\d/.,:$€-])(?:(from|between|von|zwischen|desde|de|entre)\s+)?(las?\s+)?""" + CLOCK +
            """(?:\s*[-–—]\s*|\s+(to|until|till|bis|hasta|a|and|und|y)\s+)(las?\s+)?""" + CLOCK +
            """(\s+(?:de la (?:mañana|tarde|noche)|in the (?:morning|afternoon|evening)))?(?![\p{L}\d/%€$]|[.,:-]\d)""",
    )

    private class Range(val from: Int, val to: Int, val start: LocalTime, val end: LocalTime)

    private fun range(match: MatchResult): Range? {
        val g = match.groupValues
        val prefix = g[1].lowercase()
        val ampm1 = g[6].trim().take(1).lowercase()
        val ampm2 = g[13].trim().take(1).lowercase()
        val units = listOf(g[7], g[14]).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val part = g[15].lowercase()
        // "and" joins a range only after "between".
        if (g[8].lowercase() in setOf("and", "und", "y") && prefix !in setOf("between", "zwischen", "entre")) return null
        var first = g[3].toInt()
        var second = g[10].toInt()
        // Something must say these are hours, and not versions, prices, ages or page numbers.
        val clear = g[4] == ":" || g[11] == ":" || ampm1.isNotEmpty() || ampm2.isNotEmpty() || "uhr" in units ||
            (units.isNotEmpty() && first >= 7) || (g[2].isNotEmpty() && g[9].isNotEmpty()) ||
            (prefix.isNotEmpty() && part.isNotEmpty())
        if (!clear) return null
        val minute1 = g[5].ifEmpty { "0" }.toInt()
        val minute2 = g[12].ifEmpty { "0" }.toInt()
        if (first > 23 || second > 23 || minute1 > 59 || minute2 > 59) return null
        fun pm(hour: Int) = hour % 12 + 12
        if (ampm1.isNotEmpty() || ampm2.isNotEmpty()) {
            if ((ampm1.isNotEmpty() && first > 12) || (ampm2.isNotEmpty() && second > 12)) return null
            val written = first
            if (ampm2 == "p") second = pm(second) else if (ampm2 == "a") second %= 12
            when {
                ampm1 == "p" -> first = pm(first)
                ampm1 == "a" -> first %= 12
                // "4-5pm" is all afternoon; "11-1pm" starts in the morning.
                ampm2 == "p" && written <= 12 && pm(written) <= second -> first = pm(written)
            }
            if (ampm1 == "p" && ampm2.isEmpty() && second <= 12) second = pm(second)
        } else if (listOf("tarde", "noche", "afternoon", "evening").any { it in part }) {
            if (first in 1..11) first += 12
            if (second in 1..11) second += 12
        }
        val start = LocalTime.of(first, minute1)
        val end = LocalTime.of(second, minute2)
        // Only an evening may run into the next day.
        if (!end.isAfter(start) && !(first >= 18 && second <= 6)) return null
        return Range(match.range.first, match.range.last + 1, start, end)
    }

    /** What may be around a range in a date found by ML Kit without naming a day. */
    private val NO_DAY = regex("""^[\s,;:.-]*((um|ab|gegen|von|from|at|de|a las|las|uhr|horas|h)[\s.,]*)?$""")

    /** The hours ML Kit found in each time range become one, with its start and its end. */
    private fun ranged(text: String, dates: List<FoundDate>, sent: Long, zone: ZoneId): List<FoundDate> {
        var result = dates
        for (range in RANGE.findAll(text).mapNotNull(::range)) {
            val overlapping = result.filter { it.from < range.to && it.to > range.from }
            fun namesDay(d: FoundDate) =
                !NO_DAY.matches(text.substring(d.from, maxOf(d.from, range.from))) ||
                    !NO_DAY.matches(text.substring(minOf(d.to, range.to), d.to))
            val withDay = overlapping.filter(::namesDay)
            // A day and an hour found as one ("el martes de 16:00") give the day; otherwise it is joined later.
            val timed = withDay.firstOrNull { it.hasTime }
            val day = Instant.ofEpochMilli(timed?.millis ?: sent).atZone(zone).toLocalDate()
            val endDay = if (range.end.isAfter(range.start)) day else day.plusDays(1)
            val read = FoundDate(
                from = minOf(timed?.from ?: range.from, range.from),
                to = maxOf(timed?.to ?: range.to, range.to),
                millis = day.atTime(range.start).atZone(zone).toInstant().toEpochMilli(),
                hasTime = true,
                endMillis = endDay.atTime(range.end).atZone(zone).toInstant().toEpochMilli(),
                hourOnly = timed == null,
            )
            // A day alone that reaches into the range stays, cut short, to be joined with it.
            val days = if (timed != null) {
                emptyList()
            } else {
                withDay.filter { it.from < range.from }.map { it.copy(to = minOf(it.to, range.from)) }
            }
            result = result - overlapping.toSet() + days + read
        }
        return result
    }

    private const val WEEKDAY = """(montag|dienstag|mittwoch|donnerstag|freitag|samstag|sonntag|mo|di|mi|do|fr|sa|so|""" +
        """monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|wed|thu|fri|sat|sun|""" +
        """lunes|martes|mi[eé]rcoles|jueves|viernes|s[aá]bados?|domingos?)"""

    /** A line about when a place is open, not about meeting up. */
    private val OPENING_HOURS = regex(
        """(?<!\p{L})(""" + WEEKDAY + """\.?(\s*[-–—]\s*|\s+(bis|to|through|a)\s+)""" + WEEKDAY + """(?!\p{L})|""" +
            """[oö]ffnungszeiten|ge[oö]ffnet|sprechzeiten|sprechstunden|b[uü]rozeiten|t[aä]glich|werktags|montags|""" +
            """opening (hours|times)|office hours|business hours|we(’|')?re open|we are open|""" +
            """horarios? de (atenci[oó]n|apertura|oficina)|abierto|abrimos|de lunes a)""",
    )

    private fun openingHours(text: String, from: Int, to: Int): Boolean {
        val start = text.lastIndexOf('\n', from) + 1
        val end = text.indexOf('\n', to).let { if (it < 0) text.length else it }
        // A heading on the line before counts too ("Öffnungszeiten:").
        val before = text.substring(0, maxOf(0, start - 1)).substringAfterLast('\n').trim()
        return OPENING_HOURS.containsMatchIn(text.substring(start, end)) ||
            (before.endsWith(":") && OPENING_HOURS.containsMatchIn(before))
    }

    /**
     * "am Dienstag um 10 Uhr" is often found as a day and an hour apart: they become one moment. An hour with no day
     * written near it is dropped, as which day it means would be a guess.
     */
    private fun joined(text: String, dates: List<FoundDate>, zone: ZoneId): List<FoundDate> {
        fun isDay(d: FoundDate) = !d.hasTime
        fun isHour(d: FoundDate) = d.hourOnly || d.hasTime && TIME_ONLY.matches(text.substring(d.from, d.to).trim())
        fun combined(day: FoundDate, hour: FoundDate): FoundDate {
            val at = Instant.ofEpochMilli(day.millis).atZone(zone).toLocalDate()
                .atTime(Instant.ofEpochMilli(hour.millis).atZone(zone).toLocalTime())
                .atZone(zone).toInstant().toEpochMilli()
            val end = hour.endMillis?.let { at + (it - hour.millis) }
            return FoundDate(minOf(day.from, hour.from), maxOf(day.to, hour.to), at, true, end)
        }
        val sorted = dates.sortedBy { it.from }
        val used = HashSet<FoundDate>()
        val moments = ArrayList<FoundDate>()
        for ((n, hour) in sorted.withIndex()) {
            if (!isHour(hour)) continue
            used += hour
            // The day said just before ("morgen ... um 19 Uhr"), or else right after ("um 10 Uhr am Dienstag").
            val before = sorted.take(n).lastOrNull(::isDay)
                ?.takeIf { hour.from - it.to in 0..SAME_PHRASE && text.substring(it.to, hour.from).let { gap -> "\n\n" !in gap || ONLY_TIME_LABEL.matches(gap) } }
            val day = before ?: sorted.getOrNull(n + 1)?.takeIf { isDay(it) && it.from - hour.to in 0..12 }
            if (day != null) {
                used += day
                moments += combined(day, hour)
            }
        }
        return (sorted.filter { it !in used } + moments).sortedBy { it.from }
    }

    private val EVENING = regex("""^[^.!?\n]{0,8}?(de la (tarde|noche)|in the (evening|afternoon)|at night|tonight|abends|nachmittags)""")
    private val DAY_AFTER = regex("""day after\s+$""")
    private val COMING = regex("""que viene|(?<!\p{L})(next|n[aä]chsten)(?!\p{L})""")

    /** What ML Kit was seen to miss: "9 de la noche", "the day after tomorrow", "el viernes que viene" said on a Friday. */
    private fun adjusted(text: String, date: FoundDate, sent: Long, zone: ZoneId): FoundDate {
        var at = Instant.ofEpochMilli(date.millis).atZone(zone)
        val after = text.substring(date.to, minOf(text.length, date.to + 32))
        if (date.hasTime && at.hour in 1..11 && EVENING.containsMatchIn(after)) at = at.plusHours(12)
        if (DAY_AFTER.containsMatchIn(text.substring(maxOf(0, date.from - 16), date.from))) at = at.plusDays(1)
        val sentDay = Instant.ofEpochMilli(sent).atZone(zone).toLocalDate()
        if (at.toLocalDate() == sentDay && COMING.containsMatchIn(text.substring(date.from, minOf(text.length, date.to + 12)))) {
            at = at.plusDays(7)
        }
        val millis = at.toInstant().toEpochMilli()
        return date.copy(millis = millis, endMillis = date.endMillis?.let { it + (millis - date.millis) })
    }

    /** The day and the hour of [date] are written as "Datum: …" and "Uhrzeit: …". */
    private fun labelled(text: String, date: FoundDate): Boolean {
        val stretch = text.substring(maxOf(0, date.from - 30), date.to)
        return date.hasTime && DAY_LABEL.containsMatchIn(stretch) && TIME_LABEL.containsMatchIn(stretch)
    }

    /** The events to propose for [dates] found in [text] (the [ownText] of a message sent at [sent]). */
    fun suggestions(text: String, subject: String, sent: Long, dates: List<FoundDate>, zone: ZoneId): List<IcsEvent> {
        val title = title(subject)
        val subjectCue = CUE.containsMatchIn(title)
        if (NOT_AN_APPOINTMENT.containsMatchIn(title)) return emptyList()
        val sentDay = Instant.ofEpochMilli(sent).atZone(zone).toLocalDate()
        val valid = dates.filter { it.from >= 0 && it.to <= text.length && it.from < it.to }
        val found = joined(text, ranged(text, valid, sent, zone), zone).map { adjusted(text, it, sent, zone) }.filter { date ->
            val near = around(text, date.from, date.to)
            val day = Instant.ofEpochMilli(date.millis).atZone(zone).toLocalDate()
            val future = if (date.hasTime) date.millis > sent else !day.isBefore(sentDay)
            future && date.millis - sent < MAX_AHEAD && !openingHours(text, date.from, date.to) &&
                (subjectCue || CUE.containsMatchIn(near) || labelled(text, date)) && !NOT_AN_APPOINTMENT.containsMatchIn(near)
        }
        fun day(date: FoundDate) = Instant.ofEpochMilli(date.millis).atZone(zone).toLocalDate()
        val timedDays = found.filter { it.hasTime }.map(::day).toSet()
        return found
            .filter { it.hasTime || day(it) !in timedDays }
            .distinctBy { if (it.hasTime) it.millis else day(it) }
            .take(MAX_SUGGESTIONS)
            .map { date ->
                // Whole days are stored as UTC days, like the ones of an .ics file.
                val start = if (date.hasTime) date.millis else day(date).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
                IcsEvent(
                    title = title, location = "", description = "", startMillis = start,
                    endMillis = date.endMillis ?: (start + if (date.hasTime) HOUR else DAY), allDay = !date.hasTime,
                    rrule = null, uid = null, recurrenceId = null, cancelled = false,
                )
            }
    }

    private val WORDS = mapOf(
        "es" to setOf("el", "la", "los", "las", "que", "de", "y", "por", "para", "con", "nos", "un", "una", "hola", "te", "del"),
        "en" to setOf("the", "and", "you", "to", "of", "is", "for", "on", "we", "hi", "hello", "see", "are", "with", "your", "at"),
        "de" to setOf("der", "die", "das", "und", "ist", "ich", "wir", "um", "mit", "für", "zu", "du", "hallo", "nicht", "uns", "dich"),
    )

    /** "es", "en" or "de" by the common words of [text]; [fallback] when it cannot be told. */
    fun language(text: String, fallback: String): String {
        val words = text.take(MAX_TEXT).lowercase().split(Regex("""[^\p{L}]+"""))
        val scores = WORDS.mapValues { (_, common) -> words.count { it in common } }
        val best = scores.maxByOrNull { it.value } ?: return "en"
        if (best.value > 0 && scores.values.count { it == best.value } == 1) return best.key
        return if (fallback in WORDS) fallback else "en"
    }
}
