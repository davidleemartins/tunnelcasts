package com.jomurgel.pocketcasts.tunnel

/** A growable ring buffer of bytes. Not thread-safe; callers lock. */
internal class ByteQueue(initialCapacity: Int = 16 * 1024) {
    private var buf = ByteArray(initialCapacity)
    private var head = 0
    var size = 0
        private set

    fun append(src: ByteArray, off: Int = 0, len: Int = src.size - off) {
        ensureCapacity(size + len)
        var tail = (head + size) % buf.size
        var remaining = len
        var from = off
        while (remaining > 0) {
            val chunk = minOf(remaining, buf.size - tail)
            System.arraycopy(src, from, buf, tail, chunk)
            tail = (tail + chunk) % buf.size
            from += chunk
            remaining -= chunk
        }
        size += len
    }

    /** Copies up to [len] bytes starting [skip] bytes in, without removing them. */
    fun peek(skip: Int, dst: ByteArray, off: Int, len: Int): Int {
        val n = minOf(len, size - skip)
        if (n <= 0) return 0
        var pos = (head + skip) % buf.size
        var copied = 0
        while (copied < n) {
            val chunk = minOf(n - copied, buf.size - pos)
            System.arraycopy(buf, pos, dst, off + copied, chunk)
            pos = (pos + chunk) % buf.size
            copied += chunk
        }
        return n
    }

    fun read(dst: ByteArray, off: Int, len: Int): Int {
        val n = peek(0, dst, off, len)
        discard(n)
        return n
    }

    fun discard(count: Int) {
        val n = minOf(count, size)
        head = (head + n) % buf.size
        size -= n
        if (size == 0) head = 0
    }

    fun clear() {
        buf.fill(0)
        head = 0
        size = 0
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= buf.size) return
        var cap = buf.size
        while (cap < needed) cap *= 2
        val next = ByteArray(cap)
        peek(0, next, 0, size)
        buf.fill(0)
        buf = next
        head = 0
    }
}
