package com.jomurgel.pocketcasts.tunnel

import java.io.Closeable

/** Something that carries whole IPv4 packets: the WireGuard session, or a test link. */
internal interface PacketLink : Closeable {
    fun send(packet: ByteArray)
}
