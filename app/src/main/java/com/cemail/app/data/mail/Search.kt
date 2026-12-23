package com.cemail.app.data.mail

/**
 * Turns what the user typed into a full-text query (FTS4): every word must appear, and the last letters of a word are
 * optional ("fact" finds "factura"). Anything that is not a letter or a digit separates two words, as it does in the
 * index ("covid-19" and "ana@example.com" are kept there as "covid", "19", "ana"…); besides, the symbols of the query
 * language ( " * - : ) would break the search. Returns null when there is nothing to search for or the text uses
 * Gmail-style operators (`from:`, `is:unread`...), which the list filters by themselves.
 */
fun ftsQuery(raw: String): String? {
    if (OPERATOR.containsMatchIn(raw)) return null
    val words = raw.map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return null
    return words.joinToString(" ") { "$it*" }
}

/** "from:ana", "is:unread", "-in:inbox"; not "20:30" nor "Re: something". */
private val OPERATOR = Regex("""(^|\s)-?[a-z_]+:\S""", RegexOption.IGNORE_CASE)
