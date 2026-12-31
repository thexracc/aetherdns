package app.aetherdns.data.secrets

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Android Keystore AES-256-GCM implementation; key material never leaves the keystore. */
class AndroidKeystoreCrypto(
    private val alias: String = "aetherdns-secrets",
) : SecretCrypto {
    private val lock = Any()

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun getOrCreateKey(): SecretKey = synchronized(lock) {
        val store = keyStore()
        (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        generator.generateKey()
    }

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        val iv = cipher.iv
        if (iv.isEmpty() || iv.size > 255) {
            null
        } else {
            ByteArray(2 + iv.size + ciphertext.size).apply {
                this[0] = VERSION
                this[1] = iv.size.toByte()
                iv.copyInto(this, 2)
                ciphertext.copyInto(this, 2 + iv.size)
            }
        }
    } catch (_: Exception) {
        null
    }

    override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray? = try {
        if (blob.size < 3 || blob[0] != VERSION) {
            null
        } else {
            val ivSize = blob[1].toInt() and 0xff
            if (ivSize < 12 || blob.size <= 2 + ivSize) {
                null
            } else {
                val iv = blob.copyOfRange(2, 2 + ivSize)
                val ciphertext = blob.copyOfRange(2 + ivSize, blob.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
                cipher.updateAAD(aad)
                cipher.doFinal(ciphertext)
            }
        }
    } catch (_: Exception) {
        null
    }

    override fun deleteKey() = synchronized(lock) {
        val store = keyStore()
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val VERSION: Byte = 1
    }
}
