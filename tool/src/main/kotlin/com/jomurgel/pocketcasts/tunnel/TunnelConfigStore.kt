package com.jomurgel.pocketcasts.tunnel

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Where the AES key that encrypts the stored config lives. On the phone, the Android Keystore. */
internal interface ConfigKey {
    /** The key, made on first use. Throws if the key store doesn't work. */
    fun getOrCreate(): SecretKey

    /** The key if it exists, without making one. */
    fun get(): SecretKey?

    /** Deletes the key. After this the stored config can never be decrypted. */
    fun delete()
}

/** The tool's upload folder, as Tool Manager writes to it. */
internal interface UploadFolder {
    fun names(): List<String>

    /** The file's bytes, or null if it's gone. Never reads more than [limit] + 1 bytes. */
    fun read(name: String, limit: Int): ByteArray?

    fun delete(name: String): Boolean
}

/** What the Tunnel screen may show about the stored config. Never a key. */
data class TunnelConfigSummary(val uploadedAtMillis: Long, val endpointHost: String)

sealed interface ImportResult {
    /** No upload was waiting. */
    data object NothingWaiting : ImportResult

    data class Imported(val summary: TunnelConfigSummary) : ImportResult

    /** The upload wasn't a config we can use. It has been deleted anyway. [reason] never holds key material. */
    data class Rejected(val reason: String) : ImportResult

    /** The key store didn't work, so nothing was stored. The upload has been deleted. */
    data object KeyStoreFailed : ImportResult

    /** An uploaded file couldn't be deleted. Whatever else happened, this needs attention. */
    data object UploadNotDeleted : ImportResult
}

/**
 * Takes a WireGuard config from the upload folder, checks it, stores it
 * encrypted with a key from [key] in [dir] (the tool's private storage, which
 * Tool Manager and Light's backups can't see), and deletes the upload. The
 * upload is deleted whatever happens, so the config never sits in the shared
 * folder for longer than it takes to read it.
 *
 * Stored file: "TCC1", the 12-byte GCM IV, then AES-256-GCM over the upload
 * time, the endpoint host and the config text.
 */
class TunnelConfigStore internal constructor(
    private val dir: File,
    private val key: ConfigKey,
    private val uploads: UploadFolder,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val file get() = File(dir, FILE_NAME)

    fun hasConfig(): Boolean = file.isFile

    fun hasWaitingUpload(): Boolean = runCatching { waitingNames().isNotEmpty() }.getOrDefault(false)

    /**
     * The uploads to read, leaving out a writer's half-finished temp file (".name.123.tmp", the
     * SDK's own pattern), so an import that runs while an upload is still landing can't read
     * part of it or delete it from under the writer.
     */
    private fun waitingNames(): List<String> =
        uploads.names().filterNot { it.startsWith(".") && it.endsWith(".tmp") }

    @Synchronized
    fun importWaiting(): ImportResult {
        val names = waitingNames()
        if (names.isEmpty()) return ImportResult.NothingWaiting

        // Every waiting file is read and deleted. If one of them is a good config it's the
        // one stored (the last good one, if there are several).
        var imported: ImportResult? = null
        var problem: ImportResult = ImportResult.Rejected("The upload was empty.")
        for (name in names) {
            val bytes = try {
                uploads.read(name, WgConfigParser.MAX_CONFIG_BYTES)
            } catch (_: IOException) {
                null
            }
            if (!uploads.delete(name)) {
                bytes?.fill(0)
                return ImportResult.UploadNotDeleted
            }
            if (bytes == null) continue
            val result = try {
                importBytes(bytes)
            } finally {
                bytes.fill(0)
            }
            if (result is ImportResult.Imported) imported = result else if (problem !is ImportResult.KeyStoreFailed) problem = result
        }
        return imported ?: problem
    }

    private fun importBytes(bytes: ByteArray): ImportResult {
        if (bytes.size > WgConfigParser.MAX_CONFIG_BYTES) {
            return ImportResult.Rejected("The file is too big to be a WireGuard config.")
        }
        val text = decodeUtf8(bytes) ?: return ImportResult.Rejected("The file isn't text.")
        val config = try {
            WgConfigParser.parse(text)
        } catch (e: WgConfigException) {
            return ImportResult.Rejected(e.message ?: "The file isn't a WireGuard config I can use.")
        }
        val summary = TunnelConfigSummary(clock(), config.endpointHost)
        config.wipe()

        val secretKey = try {
            key.getOrCreate()
        } catch (_: Exception) {
            return ImportResult.KeyStoreFailed
        }
        val plain = encode(summary, bytes)
        try {
            val sealed = try {
                seal(secretKey, plain)
            } catch (_: Exception) {
                return ImportResult.KeyStoreFailed
            }
            writeAtomically(sealed)
        } finally {
            plain.fill(0)
        }
        return ImportResult.Imported(summary)
    }

    /** What the screen shows. Null if no config is stored or it can't be read any more. */
    @Synchronized
    fun summary(): TunnelConfigSummary? = open { summary, _ -> summary }

    /** The stored config, decrypted and parsed. The caller wipes it when done. */
    @Synchronized
    fun load(): WgConfig? = open { _, text -> WgConfigParser.parse(text) }

    /** Deletes the stored config and its key. Also clears anything left in the upload folder. */
    @Synchronized
    fun remove() {
        file.delete()
        File(dir, "$FILE_NAME.tmp").delete()
        try {
            key.delete()
        } catch (_: Exception) {
            // Nothing more we can do; the file is gone either way.
        }
        runCatching { uploads.names().forEach { uploads.delete(it) } }
    }

    private fun <T> open(block: (TunnelConfigSummary, String) -> T): T? {
        val f = file
        if (!f.isFile) return null
        val secretKey = try {
            key.get()
        } catch (_: Exception) {
            null
        } ?: return null
        val plain = try {
            unseal(secretKey, f.readBytes())
        } catch (_: Exception) {
            return null
        }
        try {
            val input = DataInputStream(plain.inputStream())
            if (input.readInt() != PLAIN_VERSION) return null
            val uploadedAt = input.readLong()
            val host = input.readUTF()
            val length = input.readInt()
            if (length < 0 || length > WgConfigParser.MAX_CONFIG_BYTES) return null
            val configBytes = ByteArray(length)
            input.readFully(configBytes)
            val text = decodeUtf8(configBytes)
            configBytes.fill(0)
            return text?.let { block(TunnelConfigSummary(uploadedAt, host), it) }
        } catch (_: Exception) {
            return null
        } finally {
            plain.fill(0)
        }
    }

    private fun encode(summary: TunnelConfigSummary, configBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(configBytes.size + 128)
        DataOutputStream(out).apply {
            writeInt(PLAIN_VERSION)
            writeLong(summary.uploadedAtMillis)
            writeUTF(summary.endpointHost)
            writeInt(configBytes.size)
            write(configBytes)
            flush()
        }
        return out.toByteArray()
    }

    private fun seal(secretKey: SecretKey, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The key store makes the IV (keys are made with randomized encryption required).
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        cipher.updateAAD(AAD)
        val body = cipher.doFinal(plain)
        val iv = cipher.iv
        check(iv.size == IV_BYTES)
        return ByteBuffer.allocate(MAGIC.size + IV_BYTES + body.size).put(MAGIC).put(iv).put(body).array()
    }

    private fun unseal(secretKey: SecretKey, stored: ByteArray): ByteArray {
        require(stored.size > MAGIC.size + IV_BYTES && stored.copyOfRange(0, MAGIC.size).contentEquals(MAGIC))
        val iv = stored.copyOfRange(MAGIC.size, MAGIC.size + IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        cipher.updateAAD(AAD)
        return cipher.doFinal(stored, MAGIC.size + IV_BYTES, stored.size - MAGIC.size - IV_BYTES)
    }

    private fun writeAtomically(bytes: ByteArray) {
        dir.mkdirs()
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("Couldn't store the tunnel config")
        }
    }

    private fun decodeUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    companion object {
        /** The folder Tool Manager shows, under the tool's files/shared. */
        const val UPLOAD_FOLDER = "tunnel-config"
        const val FILE_NAME = "config.tcc"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val PLAIN_VERSION = 1
        private val MAGIC = "TCC1".toByteArray(Charsets.US_ASCII)
        private val AAD = "Tunnelcasts tunnel config v1".toByteArray(Charsets.US_ASCII)
    }
}
