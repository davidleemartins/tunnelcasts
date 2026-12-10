package com.jomurgel.pocketcasts.data.artwork

/** The four 1-bit fills a show without a cover can get. */
enum class CoverPattern { DOTS, HORIZONTAL, VERTICAL, DIAGONAL }

private val SKIPPED_WORDS = setOf("the", "and", "a", "an", "of")
private val NOT_WORDY = Regex("[^\\p{L}\\p{N} ]")

/**
 * Two letters for a show's placeholder: the first of each of the first two
 * words, or the first two of a single word. "The", "and" and the like don't
 * count, so "The Vergecast" is VE and "Dungeons and Daddies" is DD.
 */
fun coverInitials(title: String): String {
    val words = title.replace(NOT_WORDY, "").split(' ').filter { it.isNotEmpty() && it.lowercase() !in SKIPPED_WORDS }
    val initials = when {
        words.size >= 2 -> "${words[0].first()}${words[1].first()}"
        words.size == 1 -> words[0].take(2)
        else -> "?"
    }
    return initials.uppercase()
}

/**
 * The same show always gets the same pattern: a 31-based hash of the title,
 * as an unsigned 32-bit number, picks one of the four.
 */
fun coverPattern(title: String): CoverPattern {
    var hash = 0L
    title.forEach { hash = (hash * 31 + it.code) and 0xFFFF_FFFFL }
    return CoverPattern.entries[(hash % CoverPattern.entries.size).toInt()]
}
