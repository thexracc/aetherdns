package app.aetherdns.core

/** Immutable in-memory engine configuration snapshot for one VPN session. */
data class VpnConfigSnapshot(
    val config: EngineConfig,
    val configJson: String,
    val configHash: String,
    val activeResolverId: String,
    val fallbackResolverIds: List<String>,
    val activeResolverName: String,
    val ipv6: Boolean,
) {
    fun toConnectSpec(): VpnConnectSpec = VpnConnectSpec(
        activeResolverId = activeResolverId,
        fallbackResolverIds = fallbackResolverIds,
        configHash = configHash,
    )
}

sealed interface ConfigSnapshotResult {
    data class Ready(val snapshot: VpnConfigSnapshot) : ConfigSnapshotResult
    data class Invalid(val error: AetherError) : ConfigSnapshotResult
}

/**
 * Builds the strict schema-1 engine configuration from validated resolver
 * selection. No fallback is ever invented when selection or config is invalid.
 */
object ConfigSnapshotBuilder {
    fun build(settings: AppSettings, resolvers: List<Resolver>): ConfigSnapshotResult =
        buildSelection(
            ipv6Enabled = settings.ipv6,
            activeResolverId = settings.activeResolverId,
            fallbackResolverIds = settings.fallbackResolverIds,
            resolvers = resolvers,
        )

    /**
     * Restores the exact persisted selection and rejects a snapshot whose
     * fingerprint no longer matches the persisted one.
     */
    fun buildForDesired(
        settings: AppSettings,
        resolvers: List<Resolver>,
        desired: DesiredVpnState,
    ): ConfigSnapshotResult {
        if (!desired.desired) {
            return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }
        val activeId = desired.activeResolverId
            ?: return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        val result = buildSelection(
            ipv6Enabled = settings.ipv6,
            activeResolverId = activeId,
            fallbackResolverIds = desired.fallbackResolverIds,
            resolvers = resolvers,
        )
        return when (result) {
            is ConfigSnapshotResult.Invalid -> result
            is ConfigSnapshotResult.Ready -> {
                val expected = desired.configHash
                if (expected == null || expected != result.snapshot.configHash) {
                    ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
                } else {
                    result
                }
            }
        }
    }

    private fun buildSelection(
        ipv6Enabled: Boolean,
        activeResolverId: String?,
        fallbackResolverIds: List<String>,
        resolvers: List<Resolver>,
    ): ConfigSnapshotResult {
        if (activeResolverId == null) {
            return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }
        if (fallbackResolverIds.size > ValidationRules.MAX_FALLBACKS) {
            return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }
        if (fallbackResolverIds.any { it == activeResolverId }) {
            return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }
        if (fallbackResolverIds.toSet().size != fallbackResolverIds.size) {
            return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }
        val byId = resolvers.associateBy { it.id }
        val active = byId[activeResolverId]
            ?: return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        val fallbacks = fallbackResolverIds.map { id ->
            byId[id] ?: return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }

        val seenIds = mutableSetOf<String>()
        val ordered = listOf(active) + fallbacks
        ordered.forEachIndexed { index, resolver ->
            val validation = ResolverValidator.validate(
                resolver = resolver,
                ipv6Enabled = ipv6Enabled,
                existingIds = seenIds,
            )
            if (!validation.isValid) {
                val first = validation.errors.first()
                val field = if (index == 0) "primary" else "fallbacks[${index - 1}]"
                val detail = ErrorMapper.sanitizeDetail("$field.${first.field}: ${first.code.name}")
                return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID, detail))
            }
            seenIds += validation.resolver.id
        }

        val normalizedActive = ResolverValidator.normalize(active)
        val normalizedFallbacks = fallbacks.map { ResolverValidator.normalize(it) }
        val config = ResolverValidator.toEngineConfig(
            ipv6Enabled = ipv6Enabled,
            active = normalizedActive,
            fallbacks = normalizedFallbacks,
        )
        if (EngineConfigCodec.validate(config) !is ConfigValidationResult.Valid) {
            return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }
        val configJson = EngineConfigCodec.encode(config)
        val hash = ConfigFingerprint.sha256Hex(configJson)
        return ConfigSnapshotResult.Ready(
            VpnConfigSnapshot(
                config = config,
                configJson = configJson,
                configHash = hash,
                activeResolverId = normalizedActive.id,
                fallbackResolverIds = normalizedFallbacks.map { it.id },
                activeResolverName = normalizedActive.name,
                ipv6 = ipv6Enabled,
            ),
        )
    }
}
