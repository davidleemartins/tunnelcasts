package com.jomurgel.pocketcasts.data

/**
 * How a show's cover is turned into something the phone's screen shows well.
 * AUTO guesses from the cover; the other two fix covers it guesses wrong.
 */
enum class ArtworkMode(val label: String) {
    AUTO("AUTO"),
    BLACK_WHITE("BLACK & WHITE"),
    GRAYSCALE("GRAYSCALE"),
    ;

    fun next(): ArtworkMode = entries[(ordinal + 1) % entries.size]
}
