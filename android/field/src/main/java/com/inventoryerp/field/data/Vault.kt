package com.inventoryerp.field.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The saved work cannot be opened: its key is gone. Nothing is deleted and nothing is opened without encryption. */
class KeyLostException(cause: Throwable? = null) : Exception("The key of the saved measurements cannot be read", cause)

/** Locks the random key of this phone. On a phone: the Android Keystore. */
interface KeyWrap {
    fun wrap(raw: ByteArray): ByteArray
    fun unwrap(blob: ByteArray): ByteArray
    fun destroy()
}

class KeystoreWrap(private val alias: String = "field-key") : KeyWrap {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(): SecretKey = (store.getKey(alias, null) as? SecretKey) ?: throw KeyLostException()

    override fun wrap(raw: ByteArray): ByteArray {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build(),
        )
        return Aes.seal(gen.generateKey(), raw)
    }

    override fun unwrap(blob: ByteArray): ByteArray = Aes.open(key(), blob)

    override fun destroy() = store.deleteEntry(alias)
}

object Aes {
    private const val IV = 12

    /** AES-GCM; the cipher makes its own nonce, which goes in front. */
    fun seal(key: SecretKey, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        check(c.iv.size == IV)
        return c.iv + c.doFinal(plain)
    }

    fun open(key: SecretKey, blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, IV))
        return c.doFinal(blob, IV, blob.size - IV)
    }
}

/**
 * The phone's secret: 32 random bytes, on disk only as the Keystore wrapped them. The database and the photos use keys made
 * from it, so without the Keystore neither can be opened.
 */
class Vault(private val keyFile: File, private val photoDir: File, private val wrap: KeyWrap) {
    private lateinit var master: ByteArray

    /** [saved]: there is a database already, so a missing key means loss, not a fresh install. */
    fun open(saved: Boolean): ByteArray {
        if (!keyFile.exists()) {
            if (saved) throw KeyLostException()
            val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val tmp = File(keyFile.path + ".tmp")
            FileOutputStream(tmp).use { it.write(wrap.wrap(raw)); it.fd.sync() }
            check(tmp.renameTo(keyFile)) { "The key could not be saved" }
        }
        master = try {
            wrap.unwrap(keyFile.readBytes())
        } catch (e: Exception) {
            throw e as? KeyLostException ?: KeyLostException(e)
        }
        return derived("database")
    }

    private fun derived(use: String): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(master, "HmacSHA256")); doFinal(use.toByteArray()) }

    private fun photoKey() = SecretKeySpec(derived("photos"), "AES")
    private fun photo(id: String) = File(photoDir, "$id.enc")

    fun savePhoto(id: String, jpeg: ByteArray) {
        photoDir.mkdirs()
        FileOutputStream(photo(id)).use { it.write(Aes.seal(photoKey(), jpeg)); it.fd.sync() }
    }

    fun readPhoto(id: String): ByteArray = Aes.open(photoKey(), photo(id).readBytes())
    fun deletePhoto(id: String) { photo(id).delete() }

    fun wipe() {
        photoDir.deleteRecursively()
        wrap.destroy()
        keyFile.delete()
    }
}
