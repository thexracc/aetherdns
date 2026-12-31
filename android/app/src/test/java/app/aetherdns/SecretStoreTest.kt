package app.aetherdns

import app.aetherdns.data.secrets.FileSecretStore
import app.aetherdns.data.secrets.SecretCrypto
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecretStoreTest {
    private class TestCrypto : SecretCrypto {
        private var key: SecretKey? = null
        private val random = SecureRandom()

        private fun key(): SecretKey = key ?: KeyGenerator.getInstance("AES").apply {
            init(256)
        }.generateKey().also { key = it }

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val iv = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            val ciphertext = cipher.doFinal(plaintext)
            return iv + ciphertext
        }

        override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray? {
            return try {
                if (blob.size < 12 + 16) return null
                val iv = blob.copyOfRange(0, 12)
                val ciphertext = blob.copyOfRange(12, blob.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                cipher.updateAAD(aad)
                cipher.doFinal(ciphertext)
            } catch (_: Exception) {
                null
            }
        }

        override fun deleteKey() {
            key = null
        }
    }

    private fun tempDir(): File = Files.createTempDirectory("aetherdns-secrets").toFile()

    @Test
    fun encryptsStoresAndRoundTripsWithoutPlaintext() = runBlocking {
        val dir = tempDir()
        try {
            val file = File(dir, "secrets.bin")
            val crypto = TestCrypto()
            val store = FileSecretStore(file, crypto)
            val token = "/dns-query?token=SUPER_SECRET_TOKEN"
            assertTrue(store.put("dohPath:home", token))
            assertFalse(file.readText().contains("SUPER_SECRET_TOKEN"))
            assertEquals(token, store.get("dohPath:home"))

            val reopenedWithSameKey = FileSecretStore(file, crypto)
            assertEquals(token, reopenedWithSameKey.get("dohPath:home"))

            val differentKey = FileSecretStore(file, TestCrypto())
            assertNull(differentKey.get("dohPath:home"))

            reopenedWithSameKey.remove("dohPath:home")
            assertNull(reopenedWithSameKey.get("dohPath:home"))
            assertFalse(file.readText().contains("SUPER_SECRET_TOKEN"))

            assertTrue(reopenedWithSameKey.put("dohPath:other", "/dns-query?token=OTHER"))
            reopenedWithSameKey.clear()
            assertFalse(file.exists())
            assertNull(reopenedWithSameKey.get("dohPath:other"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tamperingAndAadMismatchReturnNullWithoutCrash() = runBlocking {
        val dir = tempDir()
        try {
            val file = File(dir, "secrets.bin")
            val crypto = TestCrypto()
            val store = FileSecretStore(file, crypto)
            assertTrue(store.put("dohPath:a", "/dns-query?token=SECRET_A"))
            val original = file.readText()

            // Rename the JSON entry key: AES-GCM AAD no longer matches.
            val renamed = original.replace("\"dohPath:a\"", "\"dohPath:b\"")
            assertTrue(renamed != original)
            file.writeText(renamed)
            assertNull(FileSecretStore(file, crypto).get("dohPath:b"))

            // Flip one ciphertext bit in the stored base64 blob.
            val match = Regex("\"dohPath:a\":\"([^\"]+)\"").find(original)
            assertNotNull(match)
            val encoded = match.groupValues[1]
            val decoded = Base64.getDecoder().decode(encoded)
            decoded[decoded.size - 1] = (decoded[decoded.size - 1].toInt() xor 1).toByte()
            val tampered = original.replace(encoded, Base64.getEncoder().encodeToString(decoded))
            assertTrue(tampered != original)
            file.writeText(tampered)
            assertNull(FileSecretStore(file, crypto).get("dohPath:a"))

            // Corrupt document returns null and a later put recovers.
            file.writeText("{not json")
            assertNull(FileSecretStore(file, crypto).get("dohPath:a"))
            val recovered = FileSecretStore(file, crypto)
            assertTrue(recovered.put("dohPath:c", "/x"))
            assertEquals("/x", recovered.get("dohPath:c"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
