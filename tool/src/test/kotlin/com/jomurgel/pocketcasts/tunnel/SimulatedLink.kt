package com.jomurgel.pocketcasts.tunnel

import java.util.PriorityQueue
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

/**
 * A one-way packet channel that loses, duplicates, delays, reorders and
 * corrupts packets on purpose, from a seeded random source so a failing run
 * can be repeated.
 */
internal class SimulatedLink(
    seed: Long,
    private val loss: Double = 0.0,
    private val duplicate: Double = 0.0,
    private val corrupt: Double = 0.0,
    private val delayMillis: Long = 2,
    private val jitterMillis: Long = 0,
    private val deliverTo: (ByteArray) -> Unit,
) : PacketLink {
    private val random = Random(seed)
    private val order = AtomicLong()
    private val queue = PriorityQueue<Pending>(compareBy<Pending>({ it.at }, { it.order }))
    private val lock = Object()
    @Volatile private var closed = false
    val sent = AtomicLong()
    val dropped = AtomicLong()

    private class Pending(val at: Long, val order: Long, val packet: ByteArray)

    private val worker = Thread({
        while (!closed) {
            val next: ByteArray? = synchronized(lock) {
                val head = queue.peek()
                val now = System.nanoTime()
                if (head == null) {
                    lock.wait(50)
                    null
                } else if (head.at > now) {
                    val waitMs = (head.at - now) / 1_000_000
                    if (waitMs > 0) lock.wait(waitMs) else lock.wait(0, ((head.at - now) % 1_000_000).toInt().coerceAtLeast(1))
                    null
                } else {
                    queue.poll().packet
                }
            }
            if (next != null) deliverTo(next)
        }
    }, "simulated-link").apply {
        isDaemon = true
        start()
    }

    override fun send(packet: ByteArray) {
        if (closed) return
        sent.incrementAndGet()
        val copies = synchronized(lock) {
            if (random.nextDouble() < loss) {
                dropped.incrementAndGet()
                return
            }
            if (random.nextDouble() < duplicate) 2 else 1
        }
        repeat(copies) {
            val p = packet.copyOf()
            synchronized(lock) {
                if (random.nextDouble() < corrupt) {
                    val i = random.nextInt(p.size)
                    p[i] = (p[i].toInt() xor (1 shl random.nextInt(8))).toByte()
                }
                val delay = delayMillis + if (jitterMillis > 0) random.nextLong(jitterMillis + 1) else 0
                queue.add(Pending(System.nanoTime() + delay * 1_000_000, order.incrementAndGet(), p))
                lock.notifyAll()
            }
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) { lock.notifyAll() }
    }
}
