package app.aetherdns.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class DropCounters(
    val ipMalformed: Long = 0,
    val ipFragment: Long = 0,
    val nonUdp: Long = 0,
    val nonDns: Long = 0,
    val backpressure: Long = 0,
    val dnsMalformed: Long = 0,
    val unexpectedDestination: Long = 0,
    val ipFamilyDisabled: Long = 0,
    val oversizeUdp: Long = 0,
    val clientTcpUnsupported: Long = 0,
)

@Serializable
data class CacheStats(
    val entries: Long = 0,
    val bytes: Long = 0,
)

@Serializable
data class QueueStats(
    val `in`: Long = 0,
    val out: Long = 0,
)

@Serializable
data class ResolverStats(
    val id: String = "",
    val protocol: String = "",
    val latencyMsP50: Long? = null,
    val failures: Long = 0,
    val lastError: String? = null,
)

@Serializable
data class EngineStats(
    val schema: Int,
    val engineVersion: String,
    val state: String,
    val uptimeMs: Long = 0,
    val queries: Long = 0,
    val cacheHits: Long = 0,
    val cacheMisses: Long = 0,
    val coalesced: Long = 0,
    val upstreamAttempts: Long = 0,
    val timeouts: Long = 0,
    val upstreamErrors: Long = 0,
    val tlsFailures: Long = 0,
    val protectFailures: Long = 0,
    val resourceExhausted: Long = 0,
    val truncatedClient: Long = 0,
    val drops: DropCounters = DropCounters(),
    val cache: CacheStats = CacheStats(),
    val queue: QueueStats = QueueStats(),
    val resolvers: List<ResolverStats> = emptyList(),
    val rcode: Map<String, Long> = emptyMap(),
) {
    fun engineStateOrNull(): EngineState? = EngineState.fromWireName(state)
}

object EngineStatsCodec {
    const val MAX_STATS_BYTES: Int = 16 * 1024

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    fun parse(input: String): Result<EngineStats> {
        if (input.toByteArray(Charsets.UTF_8).size > MAX_STATS_BYTES) {
            return Result.failure(IllegalArgumentException("stats exceed $MAX_STATS_BYTES bytes"))
        }
        val stats = try {
            json.decodeFromString(EngineStats.serializer(), input)
        } catch (error: Exception) {
            return Result.failure(IllegalArgumentException("invalid stats JSON: ${error.message}", error))
        }
        if (stats.schema != 1) {
            return Result.failure(IllegalArgumentException("unsupported stats schema ${stats.schema}"))
        }
        if (stats.engineStateOrNull() == null) {
            return Result.failure(IllegalArgumentException("unknown engine state ${stats.state}"))
        }
        if (stats.engineVersion.isBlank()) {
            return Result.failure(IllegalArgumentException("missing engineVersion"))
        }
        return Result.success(stats)
    }
}
