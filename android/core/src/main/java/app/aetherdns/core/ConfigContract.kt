package app.aetherdns.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class DnsProtocol {
    PLAIN_UDP,
    DOT,
    DOH,
}

@Serializable
data class ResolverConfig(
    val id: String,
    val protocol: DnsProtocol,
    val host: String? = null,
    val port: Int? = null,
    val dohPath: String? = null,
    val addresses: List<String> = emptyList(),
    val localResolver: Boolean = false,
)

@Serializable
data class EngineConfig(
    val schema: Int,
    val ipv6: Boolean = true,
    val primary: ResolverConfig,
    val fallbacks: List<ResolverConfig> = emptyList(),
)

sealed interface ConfigValidationResult {
    data class Valid(val config: EngineConfig) : ConfigValidationResult
    data class Invalid(val path: String, val message: String) : ConfigValidationResult
}

object EngineConfigCodec {
    const val MAX_CONFIG_BYTES: Int = 64 * 1024
    const val MAX_FALLBACKS: Int = 4
    const val MAX_ADDRESSES: Int = 8
    const val MAX_DOH_PATH_LEN: Int = 2048

    private val json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        encodeDefaults = false
    }

    fun encode(config: EngineConfig): String = json.encodeToString(EngineConfig.serializer(), config)

    fun parse(input: String): ConfigValidationResult {
        if (input.toByteArray(Charsets.UTF_8).size > MAX_CONFIG_BYTES) {
            return ConfigValidationResult.Invalid("config", "config exceeds $MAX_CONFIG_BYTES bytes")
        }
        val config = try {
            json.decodeFromString(EngineConfig.serializer(), input)
        } catch (error: Exception) {
            return ConfigValidationResult.Invalid("config", "invalid JSON/schema: ${error.message ?: "parse error"}")
        }
        return validate(config)
    }

    /**
     * Validates one resolver using the same rules as the engine config schema.
     * [existingIds] are resolver IDs already used by other entries; a duplicate
     * yields an error on `primary.id`.
     */
    fun validateResolverConfig(
        resolver: ResolverConfig,
        ipv6Enabled: Boolean = true,
        existingIds: Set<String> = emptySet(),
    ): ConfigValidationResult.Invalid? {
        val ids = existingIds.toMutableSet()
        return validateResolver("primary", resolver, ipv6Enabled, ids)
    }

    fun validate(config: EngineConfig): ConfigValidationResult {
        if (config.schema != 1) {
            return ConfigValidationResult.Invalid("schema", "unsupported schema ${config.schema}; expected 1")
        }
        if (config.fallbacks.size > MAX_FALLBACKS) {
            return ConfigValidationResult.Invalid("fallbacks", "at most $MAX_FALLBACKS fallbacks are allowed")
        }
        val ids = mutableSetOf<String>()
        validateResolver("primary", config.primary, config.ipv6, ids)?.let { return it }
        config.fallbacks.forEachIndexed { index, fallback ->
            validateResolver("fallbacks[$index]", fallback, config.ipv6, ids)?.let { return it }
        }
        return ConfigValidationResult.Valid(config)
    }

    private fun validateResolver(
        path: String,
        resolver: ResolverConfig,
        ipv6Enabled: Boolean,
        ids: MutableSet<String>,
    ): ConfigValidationResult.Invalid? {
        if (!ID_REGEX.matches(resolver.id)) {
            return ConfigValidationResult.Invalid("$path.id", "id must match [a-z0-9._-]{1,64}")
        }
        if (!ids.add(resolver.id)) {
            return ConfigValidationResult.Invalid("$path.id", "duplicate resolver id: ${resolver.id}")
        }
        resolver.port?.let { port ->
            if (port !in 1..65535) {
                return ConfigValidationResult.Invalid("$path.port", "port must be 1..65535")
            }
        }
        when (resolver.protocol) {
            DnsProtocol.PLAIN_UDP -> {
                if (resolver.host != null) {
                    return ConfigValidationResult.Invalid("$path.host", "host is not allowed for PLAIN_UDP")
                }
                if (resolver.dohPath != null) {
                    return ConfigValidationResult.Invalid("$path.dohPath", "dohPath is not allowed for PLAIN_UDP")
                }
            }
            DnsProtocol.DOT -> {
                validateHost(path, resolver.host)?.let { return it }
                if (resolver.dohPath != null) {
                    return ConfigValidationResult.Invalid("$path.dohPath", "dohPath is not allowed for DOT")
                }
            }
            DnsProtocol.DOH -> {
                validateHost(path, resolver.host)?.let { return it }
                validateDohPath(path, resolver.dohPath)?.let { return it }
            }
        }

        val parsed = mutableListOf<IpAddress>()
        resolver.addresses.forEachIndexed { index, raw ->
            val address = parseIp(raw)
                ?: return ConfigValidationResult.Invalid(
                    "$path.addresses[$index]",
                    "invalid IP address: $raw",
                )
            parsed.add(address)
        }
        if (parsed.isEmpty() && resolver.protocol != DnsProtocol.PLAIN_UDP) {
            resolver.host?.let { host -> parseIp(host)?.let { parsed.add(it) } }
        }
        if (parsed.isEmpty()) {
            return ConfigValidationResult.Invalid("$path.addresses", "at least one address is required")
        }
        if (parsed.size > MAX_ADDRESSES) {
            return ConfigValidationResult.Invalid(
                "$path.addresses",
                "at most $MAX_ADDRESSES addresses are allowed",
            )
        }
        parsed.forEachIndexed { index, address ->
            validateAddress("$path.addresses[$index]", address, resolver.localResolver)
                ?.let { return it }
        }
        if (!ipv6Enabled && parsed.none { it is IpAddress.V4 }) {
            return ConfigValidationResult.Invalid(
                "$path.addresses",
                "at least one IPv4 address is required when ipv6=false",
            )
        }
        return null
    }

    private fun validateHost(path: String, host: String?): ConfigValidationResult.Invalid? {
        if (host == null) {
            return ConfigValidationResult.Invalid("$path.host", "host is required for DOT/DOH")
        }
        if (host.isEmpty() || host.length > 253) {
            return ConfigValidationResult.Invalid("$path.host", "host must be 1..253 characters")
        }
        if (parseIp(host) != null) {
            return null
        }
        if (host.startsWith('.') || host.endsWith('.')) {
            return ConfigValidationResult.Invalid("$path.host", "invalid hostname")
        }
        val labels = host.split('.')
        for (label in labels) {
            if (label.isEmpty() ||
                label.length > 63 ||
                label.startsWith('-') ||
                label.endsWith('-') ||
                !label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
            ) {
                return ConfigValidationResult.Invalid(
                    "$path.host",
                    "host must be an IP literal or ASCII/punycode hostname",
                )
            }
        }
        return null
    }

    private fun validateDohPath(path: String, dohPath: String?): ConfigValidationResult.Invalid? {
        if (dohPath == null) {
            return ConfigValidationResult.Invalid("$path.dohPath", "dohPath is required for DOH")
        }
        if (dohPath.isEmpty() || dohPath.length > MAX_DOH_PATH_LEN) {
            return ConfigValidationResult.Invalid(
                "$path.dohPath",
                "dohPath must be 1..$MAX_DOH_PATH_LEN characters",
            )
        }
        if (!dohPath.startsWith('/')) {
            return ConfigValidationResult.Invalid("$path.dohPath", "dohPath must start with '/'")
        }
        if (dohPath.contains('#') || dohPath.any { it.isWhitespace() }) {
            return ConfigValidationResult.Invalid(
                "$path.dohPath",
                "dohPath must not contain a fragment or whitespace",
            )
        }
        return null
    }

    private fun validateAddress(
        path: String,
        address: IpAddress,
        localResolver: Boolean,
    ): ConfigValidationResult.Invalid? {
        if (address.isUnspecified || address.isMulticast) {
            return ConfigValidationResult.Invalid(path, "address is not a unicast host address")
        }
        return when (address) {
            is IpAddress.V4 -> when {
                address.isLoopback || address.isLinkLocal || address.isBroadcast ->
                    ConfigValidationResult.Invalid(path, "disallowed IPv4 address")
                address.isPrivate && !localResolver ->
                    ConfigValidationResult.Invalid(path, "private IPv4 address requires localResolver=true")
                else -> null
            }
            is IpAddress.V6 -> when {
                address.isIpv4MappedOrCompatible ->
                    ConfigValidationResult.Invalid(
                        path,
                        "IPv4-mapped/compatible IPv6 addresses are not allowed",
                    )
                address.isLoopback || address.isLinkLocal ->
                    ConfigValidationResult.Invalid(path, "disallowed IPv6 address")
                address.isUniqueLocal && !localResolver ->
                    ConfigValidationResult.Invalid(path, "ULA IPv6 address requires localResolver=true")
                else -> null
            }
        }
    }

    private sealed interface IpAddress {
        val isUnspecified: Boolean
        val isMulticast: Boolean

        data class V4(
            val bytes: IntArray,
            override val isUnspecified: Boolean,
            override val isMulticast: Boolean,
            val isLoopback: Boolean,
            val isLinkLocal: Boolean,
            val isPrivate: Boolean,
            val isBroadcast: Boolean,
        ) : IpAddress

        data class V6(
            override val isUnspecified: Boolean,
            override val isMulticast: Boolean,
            val isLoopback: Boolean,
            val isLinkLocal: Boolean,
            val isUniqueLocal: Boolean,
            val isIpv4MappedOrCompatible: Boolean,
        ) : IpAddress
    }

    private fun parseIp(raw: String): IpAddress? {
        if (raw.isEmpty() || raw.length > 45) return null
        return if (raw.contains(':')) parseIpv6(raw) else parseIpv4(raw)
    }

    private fun parseIpv4(raw: String): IpAddress.V4? {
        val parts = raw.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (index in parts.indices) {
            val part = parts[index]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[index] = value
        }
        val a = octets[0]
        val b = octets[1]
        val c = octets[2]
        val d = octets[3]
        val unspecified = octets.all { it == 0 }
        val multicast = a in 224..239
        val loopback = a == 127
        val linkLocal = a == 169 && b == 254
        val private = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        val broadcast = octets.all { it == 255 }
        return IpAddress.V4(
            bytes = octets,
            isUnspecified = unspecified,
            isMulticast = multicast,
            isLoopback = loopback,
            isLinkLocal = linkLocal,
            isPrivate = private,
            isBroadcast = broadcast,
        )
    }

    private fun parseIpv6(raw: String): IpAddress.V6? {
        if (raw.contains('%')) return null
        val separator = raw.indexOf("::")
        if (separator != raw.lastIndexOf("::")) return null
        val hasCompression = separator >= 0
        val headPart = if (hasCompression) raw.substring(0, separator) else raw
        val tailPart = if (hasCompression) raw.substring(separator + 2) else ""
        val head = if (headPart.isEmpty()) emptyList() else headPart.split(':')
        val tail = if (tailPart.isEmpty()) emptyList() else tailPart.split(':')

        fun parseGroups(groups: List<String>, allowIpv4Tail: Boolean): List<Int>? {
            val result = mutableListOf<Int>()
            groups.forEachIndexed { index, group ->
                if (group.isEmpty()) return null
                if (group.contains('.')) {
                    if (!allowIpv4Tail || index != groups.lastIndex) return null
                    val v4 = parseIpv4(group) ?: return null
                    result.add((v4.bytes[0] shl 8) or v4.bytes[1])
                    result.add((v4.bytes[2] shl 8) or v4.bytes[3])
                } else {
                    if (group.length > 4 || !group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                        return null
                    }
                    result.add(group.toInt(16))
                }
            }
            return result
        }

        val headGroups = parseGroups(head, allowIpv4Tail = !hasCompression) ?: return null
        val tailGroups = if (hasCompression) parseGroups(tail, allowIpv4Tail = true) ?: return null else emptyList()
        val count = headGroups.size + tailGroups.size
        if (hasCompression) {
            if (count > 7) return null
        } else if (count != 8) {
            return null
        }
        val groups = IntArray(8)
        headGroups.forEachIndexed { index, value -> groups[index] = value }
        tailGroups.forEachIndexed { index, value -> groups[8 - tailGroups.size + index] = value }

        val unspecified = groups.all { it == 0 }
        val multicast = (groups[0] and 0xff00) == 0xff00
        val loopback = groups.take(7).all { it == 0 } && groups[7] == 1
        val linkLocal = (groups[0] and 0xffc0) == 0xfe80
        val uniqueLocal = (groups[0] and 0xfe00) == 0xfc00
        val ipv4MappedOrCompatible =
            groups[0] == 0 && groups[1] == 0 && groups[2] == 0 && groups[3] == 0 && groups[4] == 0 &&
                (groups[5] == 0 || groups[5] == 0xffff)
        return IpAddress.V6(
            isUnspecified = unspecified,
            isMulticast = multicast,
            isLoopback = loopback,
            isLinkLocal = linkLocal,
            isUniqueLocal = uniqueLocal,
            isIpv4MappedOrCompatible = ipv4MappedOrCompatible,
        )
    }

    private val ID_REGEX = Regex("^[a-z0-9._-]{1,64}$")
}
