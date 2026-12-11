package com.jomurgel.pocketcasts.data

import java.security.MessageDigest

/**
 * Pocket Casts ids are uuids: ASCII letters, digits and dashes. Anything else
 * came from somewhere it shouldn't have, and must not reach a file name.
 */
internal fun String.isSafeId(): Boolean =
    length in 1..64 && all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }

/** A file name stem for [this] id: the id itself, or a hash of it when it isn't a plain id. */
internal fun String.fileStem(): String {
    if (isSafeId()) return this
    val digest = MessageDigest.getInstance("SHA-256").digest(toByteArray())
    return "id-" + digest.take(16).joinToString("") { "%02x".format(it) }
}
