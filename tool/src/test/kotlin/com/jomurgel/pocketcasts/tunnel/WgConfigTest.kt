package com.jomurgel.pocketcasts.tunnel

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WgConfigTest {
    // Keys made up for the test, generated fresh each run. Never a real config.
    private val privateKey = WgCrypto.generatePrivateKey()
    private val peerKey = WgCrypto.publicKey(WgCrypto.generatePrivateKey())
    private val psk = WgCrypto.randomBytes(32)
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

    private fun conf(
        extraInterface: String = "",
        extraPeer: String = "",
        address: String = "100.64.12.34/32",
        dns: String = "10.255.255.1",
        allowed: String = "0.0.0.0/0",
        endpoint: String = "server.example.net:443",
    ) = """
        [Interface]
        PrivateKey = ${b64(privateKey)}
        Address = $address
        DNS = $dns
        $extraInterface

        [Peer]
        PublicKey = ${b64(peerKey)}
        PresharedKey = ${b64(psk)}
        AllowedIPs = $allowed
        Endpoint = $endpoint
        $extraPeer
    """.trimIndent()

    @Test
    fun parsesATypicalConfig() {
        val c = WgConfigParser.parse(conf())
        assertEquals(privateKey.toList(), c.privateKey.toList())
        assertEquals(peerKey.toList(), c.peerPublicKey.toList())
        assertEquals(psk.toList(), c.presharedKey!!.toList())
        assertEquals("100.64.12.34", c.address.toString())
        assertEquals(listOf("10.255.255.1"), c.dns.map { it.toString() })
        assertEquals("server.example.net", c.endpointHost)
        assertEquals(443, c.endpointPort)
        assertEquals(WgConfigParser.DEFAULT_MTU, c.mtu)
        assertTrue(c.allows(Ipv4.parseOrNull("1.2.3.4")!!))
    }

    @Test
    fun handlesCommentsCaseCrlfBomAndIpv6Entries() {
        val text = "﻿" + conf(
            address = "100.64.1.2/32, fd00::2/128",
            dns = "fd00::53, 10.0.0.53",
            allowed = "0.0.0.0/0, ::/0",
            extraInterface = "mtu = 1280 # smaller",
        ).replace("PrivateKey", "privatekey").replace("\n", "\r\n")
        val c = WgConfigParser.parse(text)
        assertEquals("100.64.1.2", c.address.toString())
        assertEquals(listOf("10.0.0.53"), c.dns.map { it.toString() })
        assertEquals(1, c.allowedIps.size)
        assertEquals(1280, c.mtu)
    }

    @Test
    fun presharedKeyIsOptional() {
        val c = WgConfigParser.parse(conf().lines().filterNot { it.startsWith("PresharedKey") }.joinToString("\n"))
        assertNull(c.presharedKey)
        assertFalse(c.hasPresharedKey)
    }

    @Test
    fun ipv6Endpoint() {
        val c = WgConfigParser.parse(conf(endpoint = "[2001:db8::1]:51820"))
        assertEquals("2001:db8::1", c.endpointHost)
        assertEquals(51820, c.endpointPort)
    }

    @Test
    fun allowedIpsLimitsSources() {
        val c = WgConfigParser.parse(conf(allowed = "10.0.0.0/8"))
        assertTrue(c.allows(Ipv4.parseOrNull("10.200.0.1")!!))
        assertFalse(c.allows(Ipv4.parseOrNull("11.0.0.1")!!))
    }

    @Test
    fun errorsNeverContainKeyMaterial() {
        val badKey = b64(ByteArray(31) { 0x41 })
        val secretLooking = b64(privateKey)
        val cases = listOf(
            conf().replace(b64(privateKey), badKey),
            conf().replace(b64(peerKey), "not base64 at all!!"),
            conf() + "\nPublicKey = " + b64(peerKey),
            conf().replace("[Interface]", "[Interface]\nPrivateKey = $secretLooking"),
            conf(endpoint = "nohostport"),
            conf(endpoint = "host:99999"),
            conf(dns = ""),
            conf(allowed = "garbage"),
            conf(extraInterface = "MTU = 9000"),
            conf().replace("[Peer]", "[Peer]\n[Peer]"),
            "PrivateKey = $secretLooking",
            "",
        )
        for (text in cases) {
            val e = assertFailsWith<WgConfigException> { WgConfigParser.parse(text) }
            val msg = e.message.orEmpty()
            for (secret in listOf(b64(privateKey), b64(peerKey), b64(psk), badKey)) {
                assertFalse(secret in msg, "error message leaked a key: $msg")
            }
        }
    }

    @Test
    fun rejectsHugeFiles() {
        assertFailsWith<WgConfigException> { WgConfigParser.parse("#".repeat(WgConfigParser.MAX_CONFIG_BYTES + 1)) }
    }

    @Test
    fun toStringIsRedacted() {
        val c = WgConfigParser.parse(conf())
        val s = c.toString()
        assertFalse(b64(privateKey) in s)
        assertFalse(b64(peerKey) in s)
        assertFalse(b64(psk) in s)
        assertTrue("redacted" in s)
    }

    @Test
    fun wipeZeroesKeysButCopiesAreIndependent() {
        val c = WgConfigParser.parse(conf())
        val copy = c.copy()
        c.wipe()
        assertTrue(c.privateKey.all { it.toInt() == 0 })
        assertTrue(c.presharedKey!!.all { it.toInt() == 0 })
        assertEquals(privateKey.toList(), copy.privateKey.toList())
    }

    @Test
    fun ipv4Parsing() {
        assertEquals("192.168.1.255", Ipv4.parseOrNull("192.168.1.255").toString())
        assertNull(Ipv4.parseOrNull("256.1.1.1"))
        assertNull(Ipv4.parseOrNull("1.2.3"))
        assertNull(Ipv4.parseOrNull("example.com"))
        assertEquals(Ipv4Prefix(Ipv4.parseOrNull("10.0.0.0")!!, 8), Ipv4Prefix.parse("10.0.0.0/8"))
        assertNull(Ipv4Prefix.parse("10.0.0.0/33"))
    }
}
