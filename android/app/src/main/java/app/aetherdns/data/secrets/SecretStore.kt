package app.aetherdns.data.secrets

import app.aetherdns.data.AtomicFile
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

interface SecretCrypto {
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray?
    fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray?
    fun deleteKey()
}

interface SecretStore {
    suspend fun put(key: String, value: String): Boolean
    suspend fun get(key: String): String?
    suspend fun remove(key: String)
    suspend fun clear()
}

/**
 * Encrypted key/value blob stored in app-private storage. Every value is
 * encrypted by [SecretCrypto] with AAD derived from the schema version and key.
 * Corrupt or tampered entries decrypt to null (prompting re-entry), never crash.
 */
class FileSecretStore(
    private val file: File,
    private val crypto: SecretCrypto,
) : SecretStore {
    private val mutex = Mutex()
    private val json = Json { prettyPrint = false }

    private fun aad(key: String): ByteArray = "aetherdns-secrets:v1:$key".toByteArray(StandardCharsets.UTF_8)

    private fun readRawEntries(): Map<String, String> {
        if (!file.isFile) return emptyMap()
        return try {
            val root = json.parseToJsonElement(file.readText(StandardCharsets.UTF_8)).jsonObject
            val version = root["version"]?.jsonPrimitive?.content?.toIntOrNull()
            if (version != SCHEMA_VERSION) return emptyMap()
            val entries = root["entries"] as? JsonObject ?: return emptyMap()
            entries.mapNotNull { (key, value) ->
                val encoded = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
                key to encoded
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun writeRawEntries(entries: Map<String, String>) {
        val root = buildJsonObject {
            put("version", SCHEMA_VERSION)
            put("entries", buildJsonObject {
                entries.toSortedMap().forEach { (key, value) -> put(key, JsonPrimitive(value)) }
            })
        }
        val text = json.encodeToString(JsonElement.serializer(), root)
        AtomicFile.write(file, text.toByteArray(StandardCharsets.UTF_8))
    }

    override suspend fun put(key: String, value: String): Boolean = mutex.withLock {
        val encrypted = crypto.encrypt(value.toByteArray(StandardCharsets.UTF_8), aad(key)) ?: return@withLock false
        return try {
            val entries = readRawEntries().toMutableMap()
            entries[key] = Base64.getEncoder().encodeToString(encrypted)
            writeRawEntries(entries)
            true
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun get(key: String): String? = mutex.withLock {
        val encoded = readRawEntries()[key] ?: return@withLock null
        return try {
            val blob = Base64.getDecoder().decode(encoded)
            val plain = crypto.decrypt(blob, aad(key)) ?: return@withLock null
            String(plain, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun remove(key: String) = mutex.withLock {
        val entries = readRawEntries()
        if (key !in entries) return@withLock
        try {
            val updated = entries.toMutableMap().apply { remove(key) }
            writeRawEntries(updated)
        } catch (_: Exception) {
            // Removing a missing/failed secret is best-effort; caller still deletes metadata.
        }
    }

    override suspend fun clear() = mutex.withLock {
        try {
            if (file.exists()) file.delete()
        } catch (_: Exception) {
            // Best effort; keystore key deletion below invalidates old blobs.
        }
        try {
            crypto.deleteKey()
        } catch (_: Exception) {
            // Best effort.
        }
    }

    companion object {
        const val SCHEMA_VERSION: Int = 1
    }
}
