package com.jomurgel.pocketcasts.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.jomurgel.pocketcasts.tunnel.ConfigKey
import com.jomurgel.pocketcasts.tunnel.TunnelConfigStore
import com.jomurgel.pocketcasts.tunnel.UploadFolder
import com.thelightphone.sdk.LightFileShare
import com.thelightphone.sdk.SealedLightContext
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The AES key for the stored tunnel config, kept in the Android Keystore. It's made inside the
 * key store and can't be read out of it, so the encrypted file is useless anywhere but this
 * phone, and useless here once the key is deleted. It needs no screen lock, because downloads
 * run in the background.
 */
internal object AndroidKeystoreConfigKey : ConfigKey {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "tunnelcasts-tunnel-config"

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun get(): SecretKey? = keyStore().getKey(ALIAS, null) as? SecretKey

    @Synchronized
    override fun getOrCreate(): SecretKey {
        get()?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            .apply { init(spec) }
            .generateKey()
    }

    override fun delete() {
        val store = keyStore()
        if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
    }
}

/** The tool's Tool Manager upload folder, files/shared/[TunnelConfigStore.UPLOAD_FOLDER]. */
internal class SharedUploadFolder(private val share: LightFileShare) : UploadFolder {
    private val folder = TunnelConfigStore.UPLOAD_FOLDER

    override fun names(): List<String> =
        share.list(folder).filter { it.isFile }.map { it.name }

    override fun read(name: String, limit: Int): ByteArray? = share.readStream("$folder/$name") { input ->
        val buffer = ByteArray(limit + 1)
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n == -1) break
            total += n
        }
        val bytes = buffer.copyOf(total)
        buffer.fill(0)
        bytes
    }

    override fun delete(name: String): Boolean = share.delete("$folder/$name") || !share.exists("$folder/$name")
}

/** The store as the tool uses it: private files dir, Keystore key, Tool Manager upload folder. */
internal fun buildTunnelConfigStore(context: SealedLightContext): TunnelConfigStore =
    TunnelConfigStore(
        dir = File(context.filesDir, "tunnel"),
        key = AndroidKeystoreConfigKey,
        uploads = SharedUploadFolder(context.fileShare),
    )
