package app.aetherdns.core

import java.net.IDN
import java.util.Locale

enum class ResolverSource {
    PRESET,
    CUSTOM,
}

/**
 * Local resolver model. It mirrors the engine config resolver fields and adds
 * display metadata (`name`) plus an origin marker (`source`).
 */
data class Resolver(
    val id: String,
    val name: String,
    val protocol: DnsProtocol,
    val host: String? = null,
    val port: Int? = null,
    val dohPath: String? = null,
    val addresses: List<String> = emptyList(),
    val localResolver: Boolean = false,
    val source: ResolverSource = ResolverSource.CUSTOM,
) {
    fun effectivePort(): Int = port ?: when (protocol) {
        DnsProtocol.PLAIN_UDP -> 53
        DnsProtocol.DOT -> 853
        DnsProtocol.DOH -> 443
    }

    fun toConfig(): ResolverConfig = ResolverConfig(
        id = id,
        protocol = protocol,
        host = host,
        port = port,
        dohPath = dohPath,
        addresses = addresses,
        localResolver = localResolver,
    )
}

object ValidationRules {
    const val MAX_RESOLVERS: Int = 64
    const val MAX_NAME_LEN: Int = 64
    const val MAX_FALLBACKS: Int = 4
    val ID_REGEX: Regex = Regex("^[a-z0-9._-]{1,64}$")
}

enum class ValidationCode {
    ID_INVALID,
    ID_DUPLICATE,
    NAME_REQUIRED,
    NAME_TOO_LONG,
    NAME_EMPTY,
    PORT_RANGE,
    PORT_NOT_NUMBER,
    HOST_REQUIRED,
    HOST_FORBIDDEN,
    HOST_INVALID,
    DOH_PATH_REQUIRED,
    DOH_PATH_FORBIDDEN,
    DOH_PATH_INVALID,
    ADDRESS_REQUIRED,
    ADDRESS_INVALID,
    ADDRESS_DISALLOWED,
    ADDRESS_PRIVATE_NEEDS_LOCAL,
    ADDRESS_TOO_MANY,
    IPV6_NEEDS_IPV4,
    SECRET_REDACTED,
    TOO_MANY_RESOLVERS,
}

data class FieldError(
    val field: String,
    val code: ValidationCode,
    val detail: String? = null,
)

data class ResolverValidation(
    val resolver: Resolver,
    val errors: List<FieldError>,
) {
    val isValid: Boolean get() = errors.isEmpty()
    fun errorFor(field: String): FieldError? = errors.firstOrNull { it.field == field }
}

object ResolverValidator {
    fun normalize(resolver: Resolver): Resolver = resolver.copy(
        id = resolver.id.trim(),
        name = resolver.name.trim(),
        host = normalizeHost(resolver.host),
        port = resolver.port,
        dohPath = resolver.dohPath,
        addresses = resolver.addresses.map { it.trim() },
    )

    fun normalizeHost(host: String?): String? {
        val trimmed = host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.contains(':')) return trimmed.lowercase(Locale.ROOT)
        val ipv4Candidate = trimmed.split('.').let { parts ->
            parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.all { it.isDigit() } }
        }
        if (ipv4Candidate) return trimmed
        return try {
            IDN.toASCII(trimmed, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        } catch (_: IllegalArgumentException) {
            trimmed
        }
    }

    fun validate(
        resolver: Resolver,
        ipv6Enabled: Boolean = true,
        existingIds: Set<String> = emptySet(),
        allowMissingDohPath: Boolean = false,
    ): ResolverValidation {
        val normalized = normalize(resolver)
        val errors = mutableListOf<FieldError>()

        when {
            normalized.name.isEmpty() -> errors += FieldError("name", ValidationCode.NAME_REQUIRED)
            normalized.name.length > ValidationRules.MAX_NAME_LEN ->
                errors += FieldError("name", ValidationCode.NAME_TOO_LONG)
        }

        val engineResolver = normalized.toConfig().let { config ->
            if (allowMissingDohPath && config.protocol == DnsProtocol.DOH && config.dohPath == null) {
                config.copy(dohPath = REDACTED_DOH_PATH_PLACEHOLDER)
            } else {
                config
            }
        }
        val engineError = EngineConfigCodec.validateResolverConfig(
            resolver = engineResolver,
            ipv6Enabled = ipv6Enabled,
            existingIds = existingIds,
        )
        if (engineError != null) {
            errors += engineError.toFieldError(allowMissingDohPath)
        }
        return ResolverValidation(normalized, errors)
    }

    private const val REDACTED_DOH_PATH_PLACEHOLDER = "/redacted"

    private fun ConfigValidationResult.Invalid.toFieldError(allowMissingDohPath: Boolean): FieldError {
        val field = path.removePrefix("primary.").substringBefore('[')
        val code = when {
            path == "primary.id" && message.startsWith("id must match") -> ValidationCode.ID_INVALID
            path == "primary.id" && message.startsWith("duplicate resolver id") -> ValidationCode.ID_DUPLICATE
            path == "primary.port" -> ValidationCode.PORT_RANGE
            path == "primary.host" && message.startsWith("host is required") -> ValidationCode.HOST_REQUIRED
            path == "primary.host" && message.startsWith("host is not allowed") -> ValidationCode.HOST_FORBIDDEN
            path == "primary.host" -> ValidationCode.HOST_INVALID
            path == "primary.dohPath" && message.startsWith("dohPath is required") ->
                ValidationCode.DOH_PATH_REQUIRED
            path == "primary.dohPath" && message.startsWith("dohPath is not allowed") ->
                ValidationCode.DOH_PATH_FORBIDDEN
            path == "primary.dohPath" -> ValidationCode.DOH_PATH_INVALID
            path == "primary.addresses" && message.startsWith("at least one address") ->
                ValidationCode.ADDRESS_REQUIRED
            path == "primary.addresses" && message.startsWith("at most") -> ValidationCode.ADDRESS_TOO_MANY
            path == "primary.addresses" && message.contains("IPv4") -> ValidationCode.IPV6_NEEDS_IPV4
            path.startsWith("primary.addresses") && message.startsWith("invalid IP") ->
                ValidationCode.ADDRESS_INVALID
            path.startsWith("primary.addresses") && message.contains("localResolver") ->
                ValidationCode.ADDRESS_PRIVATE_NEEDS_LOCAL
            path.startsWith("primary.addresses") -> ValidationCode.ADDRESS_DISALLOWED
            else -> ValidationCode.ADDRESS_INVALID
        }
        val detail = when (code) {
            ValidationCode.ID_DUPLICATE -> idFromMessage(message)
            ValidationCode.ADDRESS_INVALID -> addressFromMessage(message)
            else -> null
        }
        return FieldError(field, code, detail)
    }

    private fun idFromMessage(message: String): String? = message.substringAfter("duplicate resolver id:", "").trim().takeIf { it.isNotEmpty() }
    private fun addressFromMessage(message: String): String? = message.substringAfter("invalid IP address:", "").trim().takeIf { it.isNotEmpty() }

    fun validateAll(
        resolvers: List<Resolver>,
        ipv6Enabled: Boolean = true,
    ): Map<Int, List<FieldError>> {
        val seen = mutableSetOf<String>()
        val result = mutableMapOf<Int, List<FieldError>>()
        resolvers.forEachIndexed { index, resolver ->
            val validation = validate(resolver, ipv6Enabled, seen)
            if (validation.errors.isNotEmpty()) result[index] = validation.errors
            seen += validation.resolver.id
        }
        return result
    }

    fun toEngineConfig(
        ipv6Enabled: Boolean,
        active: Resolver,
        fallbacks: List<Resolver>,
    ): EngineConfig = EngineConfig(
        schema = 1,
        ipv6 = ipv6Enabled,
        primary = active.toConfig(),
        fallbacks = fallbacks.map { it.toConfig() },
    )
}
