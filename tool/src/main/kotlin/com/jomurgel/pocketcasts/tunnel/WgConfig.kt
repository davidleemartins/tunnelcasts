package com.jomurgel.pocketcasts.tunnel

import java.util.Base64

/**
 * A parsed WireGuard config: the subset of wg-quick's format that a typical
 * VPN provider's config uses. Key material is held in byte arrays so [wipe] can zero it.
 * [toString] never prints keys.
 */
class WgConfig internal constructor(
    internal val privateKey: ByteArray,
    /** The tunnel's own IPv4 address, from Address. */
    val address: Ipv4,
    /** DNS servers from the [Interface] DNS line, IPv4 only. */
    val dns: List<Ipv4>,
    internal val peerPublicKey: ByteArray,
    internal val presharedKey: ByteArray?,
    val allowedIps: List<Ipv4Prefix>,
    val endpointHost: String,
    val endpointPort: Int,
    val mtu: Int,
) {
    val hasPresharedKey: Boolean get() = presharedKey != null

    /** Zeroes the key bytes. The config can't be used afterwards. */
    fun wipe() {
        privateKey.fill(0)
        peerPublicKey.fill(0)
        presharedKey?.fill(0)
    }

    /** A copy whose key bytes are independent of this one, so wiping either leaves the other usable. */
    fun copy(): WgConfig = WgConfig(
        privateKey.copyOf(), address, dns, peerPublicKey.copyOf(), presharedKey?.copyOf(),
        allowedIps, endpointHost, endpointPort, mtu,
    )

    internal fun allows(source: Ipv4): Boolean = allowedIps.any { it.contains(source) }

    override fun toString(): String =
        "WgConfig(address=$address, dns=$dns, endpoint=$endpointHost:$endpointPort, keys=<redacted>)"
}

/** Thrown for a config that can't be used. The message names the problem, never the value. */
class WgConfigException(message: String) : Exception(message)

object WgConfigParser {
    const val DEFAULT_MTU = 1420

    /** Configs are a few hundred bytes; anything far bigger isn't one. */
    const val MAX_CONFIG_BYTES = 16 * 1024

    fun parse(text: String): WgConfig {
        if (text.length > MAX_CONFIG_BYTES) throw WgConfigException("The file is too big to be a WireGuard config.")
        var section: String? = null
        var sawInterface = false
        var peerCount = 0
        val iface = HashMap<String, String>()
        val peer = HashMap<String, String>()

        text.removePrefix("\uFEFF").lines().forEachIndexed { index, raw ->
            val lineNo = index + 1
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEachIndexed
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim().lowercase()
                when (section) {
                    "interface" -> {
                        if (sawInterface) throw WgConfigException("Line $lineNo: a second [Interface] section.")
                        sawInterface = true
                    }
                    "peer" -> {
                        peerCount++
                        if (peerCount > 1) throw WgConfigException("Line $lineNo: more than one [Peer]. Only one is supported.")
                    }
                    else -> throw WgConfigException("Line $lineNo: unknown section.")
                }
                return@forEachIndexed
            }
            val eq = line.indexOf('=')
            if (eq <= 0) throw WgConfigException("Line $lineNo: expected 'Key = value'.")
            val key = line.substring(0, eq).trim().lowercase()
            val value = line.substring(eq + 1).trim()
            val target = when (section) {
                "interface" -> iface
                "peer" -> peer
                else -> throw WgConfigException("Line $lineNo: setting outside a section.")
            }
            if (key in target) throw WgConfigException("Line $lineNo: '${displayKey(key)}' appears twice.")
            target[key] = value
        }

        if (!sawInterface) throw WgConfigException("No [Interface] section.")
        if (peerCount == 0) throw WgConfigException("No [Peer] section.")

        val keys = ArrayList<ByteArray>(3)
        try {
            val privateKey = key32(iface["privatekey"], "PrivateKey").also { keys += it }
            val peerPublicKey = key32(peer["publickey"], "PublicKey").also { keys += it }
            val presharedKey = peer["presharedkey"]?.let { key32(it, "PresharedKey") }?.also { keys += it }
            return parseRest(iface, peer, privateKey, peerPublicKey, presharedKey)
        } catch (e: WgConfigException) {
            // Don't leave decoded keys lying around in memory when the file is rejected.
            keys.forEach { it.fill(0) }
            throw e
        }
    }

    private fun parseRest(
        iface: Map<String, String>,
        peer: Map<String, String>,
        privateKey: ByteArray,
        peerPublicKey: ByteArray,
        presharedKey: ByteArray?,
    ): WgConfig {

        val addressLine = iface["address"] ?: throw WgConfigException("[Interface] has no Address.")
        val address = addressLine.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .firstNotNullOfOrNull { entry -> Ipv4.parseOrNull(entry.substringBefore('/')) }
            ?: throw WgConfigException("Address has no IPv4 address.")

        val dns = iface["dns"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.mapNotNull { Ipv4.parseOrNull(it) }.orEmpty()
        if (dns.isEmpty()) throw WgConfigException("[Interface] needs a DNS line with an IPv4 server.")

        val allowed = (peer["allowedips"] ?: throw WgConfigException("[Peer] has no AllowedIPs."))
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .mapNotNull { if (':' in it) null else Ipv4Prefix.parse(it) ?: throw WgConfigException("AllowedIPs has an entry that isn't an IP range.") }
        if (allowed.isEmpty()) throw WgConfigException("AllowedIPs has no IPv4 range.")

        val endpoint = peer["endpoint"] ?: throw WgConfigException("[Peer] has no Endpoint.")
        val (host, port) = parseEndpoint(endpoint)

        val mtu = iface["mtu"]?.let { value ->
            value.toIntOrNull()?.takeIf { it in 576..1500 } ?: throw WgConfigException("MTU must be a number from 576 to 1500.")
        } ?: DEFAULT_MTU

        return WgConfig(privateKey, address, dns, peerPublicKey, presharedKey, allowed, host, port, mtu)
    }

    private fun displayKey(key: String) = when (key) {
        "privatekey" -> "PrivateKey"
        "publickey" -> "PublicKey"
        "presharedkey" -> "PresharedKey"
        "allowedips" -> "AllowedIPs"
        "address" -> "Address"
        "endpoint" -> "Endpoint"
        "dns" -> "DNS"
        "mtu" -> "MTU"
        else -> "that setting"
    }

    private fun key32(value: String?, name: String): ByteArray {
        if (value == null) throw WgConfigException("$name is missing.")
        val bytes = try {
            Base64.getDecoder().decode(value)
        } catch (e: IllegalArgumentException) {
            throw WgConfigException("$name isn't valid base64.")
        }
        if (bytes.size != 32) {
            bytes.fill(0)
            throw WgConfigException("$name must be 32 bytes.")
        }
        return bytes
    }

    private fun parseEndpoint(value: String): Pair<String, Int> {
        val host: String
        val portText: String
        if (value.startsWith("[")) {
            val close = value.indexOf(']')
            if (close < 0 || close + 1 >= value.length || value[close + 1] != ':') {
                throw WgConfigException("Endpoint must look like host:port.")
            }
            host = value.substring(1, close)
            portText = value.substring(close + 2)
        } else {
            val colon = value.lastIndexOf(':')
            if (colon <= 0) throw WgConfigException("Endpoint must look like host:port.")
            host = value.substring(0, colon)
            portText = value.substring(colon + 1)
        }
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: throw WgConfigException("Endpoint port must be a number from 1 to 65535.")
        if (host.isEmpty() || host.any { it.isWhitespace() }) throw WgConfigException("Endpoint host is empty or invalid.")
        return host to port
    }
}

/** An IPv4 address as a 32-bit int. */
@JvmInline
value class Ipv4(val bits: Int) {
    fun toBytes(): ByteArray = ByteArray(4).also { writeIntBe(it, 0, bits) }

    override fun toString(): String =
        "${(bits ushr 24) and 0xff}.${(bits ushr 16) and 0xff}.${(bits ushr 8) and 0xff}.${bits and 0xff}"

    companion object {
        fun parseOrNull(text: String): Ipv4? {
            val parts = text.trim().split('.')
            if (parts.size != 4) return null
            var bits = 0
            for (part in parts) {
                if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
                val n = part.toInt()
                if (n > 255) return null
                bits = (bits shl 8) or n
            }
            return Ipv4(bits)
        }

        fun fromBytes(b: ByteArray, off: Int = 0) = Ipv4(readIntBe(b, off))
    }
}

data class Ipv4Prefix(val network: Ipv4, val length: Int) {
    private val mask: Int get() = if (length == 0) 0 else (-1 shl (32 - length))

    fun contains(address: Ipv4): Boolean = (address.bits and mask) == (network.bits and mask)

    override fun toString() = "$network/$length"

    companion object {
        fun parse(text: String): Ipv4Prefix? {
            val slash = text.indexOf('/')
            val ip = Ipv4.parseOrNull(if (slash < 0) text else text.substring(0, slash)) ?: return null
            val len = if (slash < 0) 32 else text.substring(slash + 1).toIntOrNull() ?: return null
            if (len !in 0..32) return null
            return Ipv4Prefix(ip, len)
        }
    }
}
