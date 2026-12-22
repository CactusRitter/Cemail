package com.cemail.app.data.mail

import com.cemail.app.data.db.MessageEntity

/** Marked by the user on this phone only (the server knows nothing of it): losing the message would lose the mark. */
internal val MessageEntity.marked: Boolean get() = pinned || snoozedUntil != null

/** The messages of the phone that are not in what the server listed. */
internal class Unlisted(
    /** They left the synced window (or the server): they go. */
    val gone: List<MessageEntity>,
    /** They stay although they are older than the window; only asking for them one by one tells if they still exist. */
    val toCheck: List<MessageEntity>,
)

/**
 * Sorts out the [cached] messages that the server did not list. The ones the user marked always stay: a snoozed message
 * that had left the window used to go away here, and never came back. [stays] says which others are kept.
 */
internal fun unlisted(cached: Collection<MessageEntity>, listed: Set<String>, stays: (MessageEntity) -> Boolean): Unlisted {
    val (toCheck, gone) = cached.filter { it.remoteId !in listed }.partition { it.marked || stays(it) }
    return Unlisted(gone, toCheck)
}

/** The next [size] of [ids] after the last one looked at ([after]), starting over at the end: in time, all of them. */
internal fun nextBatch(ids: Collection<String>, after: String?, size: Int): List<String> {
    val sorted = ids.sorted()
    if (sorted.size <= size) return sorted
    val start = sorted.indexOfFirst { after != null && it > after }.coerceAtLeast(0)
    return (sorted.drop(start) + sorted.take(start)).take(size)
}
