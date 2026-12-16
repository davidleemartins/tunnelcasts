package com.jomurgel.pocketcasts.tunnel

import java.io.File
import java.nio.file.Files
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TunnelConfigStoreTest {
    // Keys made up for the test, generated fresh each run. Never a real config.
    private val privateKey = WgCrypto.generatePrivateKey()
    private val peerKey = WgCrypto.publicKey(WgCrypto.generatePrivateKey())
    private val psk = WgCrypto.randomBytes(32)
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

    private val conf = """
        [Interface]
        PrivateKey = ${b64(privateKey)}
        Address = 100.64.12.34/32
        DNS = 10.255.255.1

        [Peer]
        PublicKey = ${b64(peerKey)}
        PresharedKey = ${b64(psk)}
        AllowedIPs = 0.0.0.0/0
        Endpoint = server.example.net:443
    """.trimIndent()

    private val root: File = Files.createTempDirectory("tunnel-store").toFile()
    private val privateDir = File(root, "files/tunnel")
    private val uploadDir = File(root, "files/shared/tunnel-config").apply { mkdirs() }

    /** Stands in for the Android Keystore: a software AES key that can fail or be deleted. */
    private class FakeKey : ConfigKey {
        var key: SecretKey? = null
        var broken = false
        var deleted = 0

        override fun getOrCreate(): SecretKey {
            if (broken) throw IllegalStateException("key store unavailable")
            return key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        }

        override fun get(): SecretKey? {
            if (broken) throw IllegalStateException("key store unavailable")
            return key
        }

        override fun delete() {
            key = null
            deleted++
        }
    }

    private class DirUploads(private val dir: File) : UploadFolder {
        var refuseDelete = false
        override fun names() = dir.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()
        override fun read(name: String, limit: Int): ByteArray? {
            val f = File(dir, name)
            if (!f.isFile) return null
            return f.inputStream().use { it.readNBytes(limit + 1) }
        }
        override fun delete(name: String) = !refuseDelete && File(dir, name).delete()
    }

    private val key = FakeKey()
    private val uploads = DirUploads(uploadDir)
    private val store = TunnelConfigStore(privateDir, key, uploads, clock = { 1_765_000_000_000L })

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun upload(name: String, content: ByteArray) = File(uploadDir, name).writeBytes(content)

    /** Every way the private key or the preshared key could appear in stored bytes. */
    private fun containsKeyMaterial(bytes: ByteArray): Boolean {
        val text = String(bytes, Charsets.ISO_8859_1)
        return listOf(privateKey, psk).any { k ->
            text.contains(b64(k)) || text.contains(String(k, Charsets.ISO_8859_1))
        }
    }

    private fun everyFileUnder(dir: File) = dir.walkTopDown().filter { it.isFile }.toList()

    @Test
    fun importStoresEncryptedAndDeletesTheUpload() {
        upload("vpn.conf", conf.toByteArray())

        val result = store.importWaiting()

        val imported = assertIs<ImportResult.Imported>(result)
        assertEquals("server.example.net", imported.summary.endpointHost)
        assertEquals(1_765_000_000_000L, imported.summary.uploadedAtMillis)
        assertTrue(uploadDir.listFiles()!!.isEmpty(), "the upload must be gone")
        assertTrue(store.hasConfig())
        val stored = everyFileUnder(privateDir)
        assertEquals(listOf(TunnelConfigStore.FILE_NAME), stored.map { it.name })
        assertFalse(containsKeyMaterial(stored.single().readBytes()), "stored file holds a key in the clear")
        assertFalse(String(stored.single().readBytes(), Charsets.ISO_8859_1).contains("server.example.net"))
    }

    @Test
    fun storedConfigLoadsBackTheSame() {
        upload("a.conf", conf.toByteArray())
        store.importWaiting()

        val loaded = assertNotNull(store.load())
        assertEquals(privateKey.toList(), loaded.privateKey.toList())
        assertEquals(psk.toList(), loaded.presharedKey!!.toList())
        assertEquals(443, loaded.endpointPort)
        loaded.wipe()
        assertEquals(TunnelConfigSummary(1_765_000_000_000L, "server.example.net"), store.summary())
    }

    @Test
    fun aHalfWrittenTempFileIsLeftAlone() {
        // What a writer leaves while an upload is still landing. Reading or deleting it then
        // would break the upload, so the import waits for the finished file.
        upload(".vpn.conf.12345.tmp", conf.toByteArray().copyOf(40))

        assertEquals(ImportResult.NothingWaiting, store.importWaiting())
        assertFalse(store.hasWaitingUpload())
        assertTrue(File(uploadDir, ".vpn.conf.12345.tmp").isFile, "the writer's temp file must stay")
        assertFalse(store.hasConfig())

        upload("vpn.conf", conf.toByteArray())
        assertTrue(store.hasWaitingUpload())
        assertIs<ImportResult.Imported>(store.importWaiting())
        assertEquals(listOf(".vpn.conf.12345.tmp"), uploadDir.list()!!.toList())
    }

    @Test
    fun loadConfigAfterTheToolAlreadyLoadedTheUploadSaysItIsLoaded() {
        // The tool was open, so it loaded the upload the moment it landed. Pressing Load config
        // afterwards finds an empty folder, and must say the config is loaded, not that the
        // file is missing.
        upload("vpn.conf", conf.toByteArray())
        assertIs<ImportResult.Imported>(store.importWaiting())

        val second = store.importWaiting()
        assertEquals(ImportResult.NothingWaiting, second)
        val outcome = loadConfigOutcome(second, store.summary()?.let { "Dec 16, 2026, 11:00 AM" })
        assertTrue(outcome.succeeded)
        assertTrue(outcome.message.contains("already loaded"), outcome.message)
        assertTrue(outcome.message.contains("read your upload on Dec 16, 2026, 11:00 AM and deleted it"), outcome.message)
    }

    @Test
    fun loadConfigWithNothingUploadedAndNothingStoredFails() {
        val outcome = loadConfigOutcome(store.importWaiting(), store.summary()?.let { "a time" })
        assertFalse(outcome.succeeded)
        assertTrue(outcome.message.contains("no config is loaded"), outcome.message)
    }

    @Test
    fun loadConfigMessagesNeverCarryTheFile() {
        upload("vpn.conf", conf.toByteArray())
        val imported = store.importWaiting()
        val bad = conf.replace(b64(privateKey), b64(privateKey.copyOf(31)))
        upload("bad.conf", bad.toByteArray())
        val rejected = store.importWaiting()

        for (result in listOf(imported, rejected, ImportResult.NothingWaiting, ImportResult.KeyStoreFailed, ImportResult.UploadNotDeleted)) {
            for (loadedAt in listOf("Dec 16, 2026, 11:00 AM", null)) {
                val message = loadConfigOutcome(result, loadedAt).message
                assertFalse(message.contains("server.example.net"), message)
                assertFalse(message.contains(b64(privateKey)), message)
                assertFalse(message.contains(b64(privateKey.copyOf(31))), message)
                assertFalse(message.contains(b64(psk)), message)
            }
        }
        assertTrue(loadConfigOutcome(imported, "a time").succeeded)
        assertFalse(loadConfigOutcome(rejected, "a time").succeeded)
    }

    @Test
    fun aBadUploadIsDeletedAndNothingIsStored() {
        // Looks like a config but the key is the wrong length. The error mustn't echo it.
        val bad = conf.replace(b64(privateKey), b64(privateKey.copyOf(31)))
        upload("bad.conf", bad.toByteArray())

        val rejected = assertIs<ImportResult.Rejected>(store.importWaiting())
        assertFalse(rejected.reason.contains(b64(privateKey.copyOf(31))))
        assertFalse(rejected.reason.contains(b64(psk)))
        assertTrue(uploadDir.listFiles()!!.isEmpty())
        assertFalse(store.hasConfig())
        assertTrue(everyFileUnder(privateDir).isEmpty())
    }

    @Test
    fun binaryAndOversizedUploadsAreDeleted() {
        upload("photo.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        assertIs<ImportResult.Rejected>(store.importWaiting())
        upload("huge.conf", ByteArray(WgConfigParser.MAX_CONFIG_BYTES + 10) { 'a'.code.toByte() })
        assertIs<ImportResult.Rejected>(store.importWaiting())
        assertTrue(uploadDir.listFiles()!!.isEmpty())
        assertFalse(store.hasConfig())
    }

    @Test
    fun everyWaitingFileIsDeletedAndTheGoodOneWins() {
        upload("a-notes.txt", "hello".toByteArray())
        upload("b-vpn.conf", conf.toByteArray())
        upload("c-junk.conf", "[Interface]".toByteArray())

        assertIs<ImportResult.Imported>(store.importWaiting())
        assertTrue(uploadDir.listFiles()!!.isEmpty())
        assertNotNull(store.summary())
    }

    @Test
    fun nothingWaitingChangesNothing() {
        assertEquals(ImportResult.NothingWaiting, store.importWaiting())
        assertFalse(store.hasConfig())
        assertNull(store.summary())
    }

    @Test
    fun aBrokenKeyStoreStoresNothingAndStillDeletesTheUpload() {
        key.broken = true
        upload("a.conf", conf.toByteArray())

        assertEquals(ImportResult.KeyStoreFailed, store.importWaiting())
        assertTrue(uploadDir.listFiles()!!.isEmpty())
        assertTrue(everyFileUnder(privateDir).isEmpty(), "nothing may be stored without the key store")
    }

    @Test
    fun anUploadThatCantBeDeletedIsReported() {
        uploads.refuseDelete = true
        upload("a.conf", conf.toByteArray())
        assertEquals(ImportResult.UploadNotDeleted, store.importWaiting())
        assertFalse(store.hasConfig())
    }

    @Test
    fun removeLeavesNothingBehind() {
        upload("a.conf", conf.toByteArray())
        store.importWaiting()
        upload("left-over.conf", conf.toByteArray())

        store.remove()

        assertFalse(store.hasConfig())
        assertNull(store.summary())
        assertNull(store.load())
        assertNull(key.key, "the key must be deleted")
        assertEquals(1, key.deleted)
        assertTrue(everyFileUnder(privateDir).isEmpty())
        assertTrue(uploadDir.listFiles()!!.isEmpty())
    }

    @Test
    fun aTamperedFileIsNotUsed() {
        upload("a.conf", conf.toByteArray())
        store.importWaiting()
        val file = File(privateDir, TunnelConfigStore.FILE_NAME)
        val bytes = file.readBytes()
        bytes[bytes.size - 5] = (bytes[bytes.size - 5].toInt() xor 1).toByte()
        file.writeBytes(bytes)

        assertNull(store.summary())
        assertNull(store.load())
    }

    @Test
    fun aDeletedKeyMeansTheFileIsUseless() {
        upload("a.conf", conf.toByteArray())
        store.importWaiting()
        key.key = null

        assertNull(store.load())
    }

    @Test
    fun aNewUploadReplacesTheOldConfig() {
        upload("a.conf", conf.toByteArray())
        store.importWaiting()
        upload("b.conf", conf.replace("server.example.net", "other.example.net").toByteArray())
        store.importWaiting()

        assertEquals("other.example.net", store.summary()?.endpointHost)
        assertEquals(1, everyFileUnder(privateDir).size)
    }
}
