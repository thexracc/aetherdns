package app.aetherdns.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

enum class ImportErrorKind {
    INVALID_JSON,
    UNKNOWN_FIELD,
    MISSING_FIELD,
    INVALID_TYPE,
    INVALID_VALUE,
    UNSUPPORTED_SCHEMA,
    TOO_MANY_RESOLVERS,
    TOO_LARGE,
    VALIDATION,
    STORAGE_FAILED,
    SECRET_STORAGE_FAILED,
}

data class ImportError(
    val path: String,
    val kind: ImportErrorKind,
    val arg: String? = null,
    val validation: FieldError? = null,
)

sealed interface ParseOutcome<out T> {
    data class Success<T>(val value: T) : ParseOutcome<T>
    data class Invalid(val errors: List<ImportError>) : ParseOutcome<Nothing>
}

data class ImportedBackup(
    val settings: AppSettings,
    val resolvers: List<Resolver>,
    val secretsRedacted: Boolean,
)

private object JsonStrict {
    const val MAX_JSON_DEPTH: Int = 16
    val pretty = Json { prettyPrint = true }
    val compact = Json { prettyPrint = false }

    fun tooDeep(input: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in input) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> {
                    depth += 1
                    if (depth > MAX_JSON_DEPTH) return true
                }
                '}', ']' -> depth -= 1
            }
        }
        return false
    }

    fun parseObject(
        input: String,
        path: String,
        maxBytes: Int,
        errors: MutableList<ImportError>,
    ): JsonObject? {
        if (input.toByteArray(Charsets.UTF_8).size > maxBytes) {
            errors += ImportError(path, ImportErrorKind.TOO_LARGE, maxBytes.toString())
            return null
        }
        if (tooDeep(input)) {
            errors += ImportError(path, ImportErrorKind.INVALID_JSON, "nesting")
            return null
        }
        val element = try {
            compact.parseToJsonElement(input)
        } catch (_: Exception) {
            errors += ImportError(path, ImportErrorKind.INVALID_JSON)
            return null
        }
        if (element !is JsonObject) {
            errors += ImportError(path, ImportErrorKind.INVALID_TYPE, "object")
            return null
        }
        return element
    }

    fun checkFields(
        obj: JsonObject,
        allowed: Set<String>,
        path: String,
        errors: MutableList<ImportError>,
    ) {
        for (key in obj.keys) {
            if (key !in allowed) {
                errors += ImportError(if (path.isEmpty()) key else "$path.$key", ImportErrorKind.UNKNOWN_FIELD, key)
            }
        }
    }

    fun requireField(obj: JsonObject, key: String, path: String, errors: MutableList<ImportError>): JsonElement? {
        val value = obj[key]
        if (value == null) {
            errors += ImportError(join(path, key), ImportErrorKind.MISSING_FIELD, key)
        }
        return value
    }

    fun string(obj: JsonObject, key: String, path: String, errors: MutableList<ImportError>): String? {
        val value = obj[key] ?: return null
        if (value !is JsonPrimitive || !value.isString) {
            errors += ImportError(join(path, key), ImportErrorKind.INVALID_TYPE, "string")
            return null
        }
        return value.content
    }

    fun optionalString(obj: JsonObject, key: String, path: String, errors: MutableList<ImportError>): String? {
        if (key !in obj) return null
        val value = obj[key]
        if (value is JsonNull) return null
        if (value !is JsonPrimitive || !value.isString) {
            errors += ImportError(join(path, key), ImportErrorKind.INVALID_TYPE, "string")
            return null
        }
        return value.content
    }

    fun bool(obj: JsonObject, key: String, path: String, default: Boolean?, errors: MutableList<ImportError>): Boolean? {
        if (key !in obj) return default
        val value = obj[key]
        if (value !is JsonPrimitive || value.isString) {
            errors += ImportError(join(path, key), ImportErrorKind.INVALID_TYPE, "boolean")
            return null
        }
        val content = value.content
        if (content != "true" && content != "false") {
            errors += ImportError(join(path, key), ImportErrorKind.INVALID_TYPE, "boolean")
            return null
        }
        return content == "true"
    }

    fun int(obj: JsonObject, key: String, path: String, errors: MutableList<ImportError>): Int? {
        val value = obj[key] ?: return null
        if (value !is JsonPrimitive || value.isString) {
            errors += ImportError(join(path, key), ImportErrorKind.INVALID_TYPE, "integer")
            return null
        }
        val parsed = value.intOrNull
        if (parsed == null) {
            errors += ImportError(join(path, key), ImportErrorKind.INVALID_TYPE, "integer")
        }
        return parsed
    }

    fun stringList(obj: JsonObject, key: String, path: String, errors: MutableList<ImportError>): List<String>? {
        val value = obj[key] ?: return null
        if (value !is JsonArray) {
            errors += ImportError(join(path, key), ImportErrorKind.INVALID_TYPE, "array")
            return null
        }
        val result = mutableListOf<String>()
        value.forEachIndexed { index, element ->
            val itemPath = "${join(path, key)}[$index]"
            if (element !is JsonPrimitive || !element.isString) {
                errors += ImportError(itemPath, ImportErrorKind.INVALID_TYPE, "string")
            } else {
                result += element.content
            }
        }
        return result
    }

    fun join(path: String, key: String): String = if (path.isEmpty()) key else "$path.$key"
}

object PresetsCodec {
    const val ASSET_SCHEMA_VERSION: Int = 1
    private const val MAX_BYTES = 128 * 1024
    private val RESOLVER_FIELDS = setOf("id", "name", "protocol", "host", "port", "dohPath", "addresses", "localResolver")

    fun parse(input: String): ParseOutcome<List<Resolver>> {
        val errors = mutableListOf<ImportError>()
        val root = JsonStrict.parseObject(input, "presets", MAX_BYTES, errors) ?: return ParseOutcome.Invalid(errors)
        JsonStrict.checkFields(root, setOf("schema_version", "presets"), "", errors)
        val schema = JsonStrict.int(root, "schema_version", "", errors)
        if (schema != null && schema != ASSET_SCHEMA_VERSION) {
            errors += ImportError("schema_version", ImportErrorKind.UNSUPPORTED_SCHEMA, schema.toString())
        } else if (root["schema_version"] == null) {
            errors += ImportError("schema_version", ImportErrorKind.MISSING_FIELD, "schema_version")
        }
        val array = root["presets"]
        if (array == null) {
            errors += ImportError("presets", ImportErrorKind.MISSING_FIELD, "presets")
            return ParseOutcome.Invalid(errors)
        }
        if (array !is JsonArray) {
            errors += ImportError("presets", ImportErrorKind.INVALID_TYPE, "array")
            return ParseOutcome.Invalid(errors)
        }
        if (array.size > ValidationRules.MAX_RESOLVERS) {
            errors += ImportError("presets", ImportErrorKind.TOO_MANY_RESOLVERS, ValidationRules.MAX_RESOLVERS.toString())
        }
        val resolvers = parseResolverArray(array, "presets", RESOLVER_FIELDS, ResolverSource.PRESET, true, true, emptySet(), errors)
        return if (errors.isEmpty()) ParseOutcome.Success(resolvers) else ParseOutcome.Invalid(errors)
    }

    internal fun parseResolverArray(
        array: JsonArray,
        path: String,
        allowedFields: Set<String>,
        source: ResolverSource,
        ipv6Enabled: Boolean,
        allowMissingDohPath: Boolean,
        reservedIds: Set<String>,
        errors: MutableList<ImportError>,
    ): List<Resolver> {
        val resolvers = mutableListOf<Resolver>()
        val seen = reservedIds.toMutableSet()
        array.forEachIndexed { index, element ->
            val itemPath = "$path[$index]"
            if (element !is JsonObject) {
                errors += ImportError(itemPath, ImportErrorKind.INVALID_TYPE, "object")
                return@forEachIndexed
            }
            JsonStrict.checkFields(element, allowedFields, itemPath, errors)
            val id = JsonStrict.string(element, "id", itemPath, errors)
            val name = JsonStrict.string(element, "name", itemPath, errors)
            val protocolName = JsonStrict.string(element, "protocol", itemPath, errors)
            val host = JsonStrict.optionalString(element, "host", itemPath, errors)
            val port = if ("port" in element && element["port"] !is JsonNull) {
                JsonStrict.int(element, "port", itemPath, errors)
            } else {
                null
            }
            val dohPath = if ("dohPath" in allowedFields) {
                JsonStrict.optionalString(element, "dohPath", itemPath, errors)
            } else {
                null
            }
            val addresses = JsonStrict.stringList(element, "addresses", itemPath, errors) ?: emptyList()
            val localResolver = JsonStrict.bool(element, "localResolver", itemPath, false, errors) ?: false
            val protocol = protocolName?.let { raw ->
                DnsProtocol.entries.firstOrNull { it.name == raw }.also {
                    if (it == null) errors += ImportError("$itemPath.protocol", ImportErrorKind.INVALID_VALUE, raw)
                }
            }
            if (id == null || name == null || protocol == null) return@forEachIndexed

            val candidate = Resolver(
                id = id,
                name = name,
                protocol = protocol,
                host = host,
                port = port,
                dohPath = dohPath,
                addresses = addresses,
                localResolver = localResolver,
                source = source,
            )
            val validation = ResolverValidator.validate(
                resolver = candidate,
                ipv6Enabled = ipv6Enabled,
                existingIds = seen,
                allowMissingDohPath = allowMissingDohPath && protocol == DnsProtocol.DOH,
            )
            validation.errors.forEach { issue ->
                errors += ImportError(
                    path = "$itemPath.${issue.field}",
                    kind = ImportErrorKind.VALIDATION,
                    arg = issue.detail,
                    validation = issue,
                )
            }
            seen += id
            resolvers += validation.resolver
        }
        return resolvers
    }
}

object CustomResolversCodec {
    const val SCHEMA_VERSION: Int = 1
    const val MAX_STORE_BYTES: Int = 256 * 1024
    private val STORED_FIELDS = setOf("id", "name", "protocol", "host", "port", "addresses", "localResolver")

    fun encode(resolvers: List<Resolver>): String {
        val root = buildJsonObject {
            put("schema_version", SCHEMA_VERSION)
            put("resolvers", buildJsonArray {
                resolvers.forEach { resolver ->
                    add(buildJsonObject {
                        put("id", resolver.id)
                        put("name", resolver.name)
                        put("protocol", resolver.protocol.name)
                        resolver.host?.let { put("host", it) }
                        resolver.port?.let { put("port", it) }
                        put("addresses", buildJsonArray {
                            resolver.addresses.forEach { add(JsonPrimitive(it)) }
                        })
                        put("localResolver", resolver.localResolver)
                    })
                }
            })
        }
        return JsonStrict.pretty.encodeToString(JsonElement.serializer(), root)
    }

    fun parse(input: String): ParseOutcome<List<Resolver>> {
        val errors = mutableListOf<ImportError>()
        val root = JsonStrict.parseObject(input, "resolvers", MAX_STORE_BYTES, errors) ?: return ParseOutcome.Invalid(errors)
        JsonStrict.checkFields(root, setOf("schema_version", "resolvers"), "", errors)
        val schema = JsonStrict.int(root, "schema_version", "", errors)
        if (root["schema_version"] == null) {
            errors += ImportError("schema_version", ImportErrorKind.MISSING_FIELD, "schema_version")
        } else if (schema != null && schema != SCHEMA_VERSION) {
            errors += ImportError("schema_version", ImportErrorKind.UNSUPPORTED_SCHEMA, schema.toString())
        }
        val array = root["resolvers"]
        if (array == null) {
            errors += ImportError("resolvers", ImportErrorKind.MISSING_FIELD, "resolvers")
            return ParseOutcome.Invalid(errors)
        }
        if (array !is JsonArray) {
            errors += ImportError("resolvers", ImportErrorKind.INVALID_TYPE, "array")
            return ParseOutcome.Invalid(errors)
        }
        if (array.size > ValidationRules.MAX_RESOLVERS) {
            errors += ImportError("resolvers", ImportErrorKind.TOO_MANY_RESOLVERS, ValidationRules.MAX_RESOLVERS.toString())
        }
        val resolvers = PresetsCodec.parseResolverArray(
            array = array,
            path = "resolvers",
            allowedFields = STORED_FIELDS,
            source = ResolverSource.CUSTOM,
            ipv6Enabled = true,
            allowMissingDohPath = true,
            reservedIds = emptySet(),
            errors = errors,
        )
        return if (errors.isEmpty()) ParseOutcome.Success(resolvers) else ParseOutcome.Invalid(errors)
    }
}

object BackupSelectionValidator {
    fun validate(settings: AppSettings, availableIds: Set<String>): List<ImportError> {
        val errors = mutableListOf<ImportError>()
        settings.activeResolverId?.let { active ->
            if (active !in availableIds) {
                errors += ImportError("settings.active_resolver_id", ImportErrorKind.INVALID_VALUE, active)
            }
        }
        settings.fallbackResolverIds.forEach { id ->
            if (id !in availableIds) {
                errors += ImportError("settings.fallback_resolver_ids", ImportErrorKind.INVALID_VALUE, id)
            }
        }
        return errors
    }
}

object BackupCodec {
    const val SCHEMA_VERSION: Int = 1
    const val MAX_IMPORT_BYTES: Int = 256 * 1024
    private val ROOT_FIELDS = setOf("schema_version", "secrets_redacted", "settings", "resolvers")
    private val SETTINGS_FIELDS = setOf(
        "theme",
        "language",
        "ipv6",
        "active_resolver_id",
        "fallback_resolver_ids",
        "auto_start_on_boot",
        "verbose_logging",
    )
    private val RESOLVER_FIELDS = setOf("id", "name", "protocol", "host", "port", "dohPath", "addresses", "localResolver")

    fun encode(settings: AppSettings, customResolvers: List<Resolver>, includeSecrets: Boolean): String {
        val sanitized = AppSettingsSanitizer.sanitize(settings)
        val root = buildJsonObject {
            put("schema_version", SCHEMA_VERSION)
            put("secrets_redacted", !includeSecrets)
            putJsonObject("settings") {
                put("theme", sanitized.theme.name)
                put("language", sanitized.language.name)
                put("ipv6", sanitized.ipv6)
                put("active_resolver_id", sanitized.activeResolverId?.let { JsonPrimitive(it) } ?: JsonNull)
                putJsonArray("fallback_resolver_ids") {
                    sanitized.fallbackResolverIds.forEach { add(JsonPrimitive(it)) }
                }
                put("auto_start_on_boot", sanitized.autoStartOnBoot)
                put("verbose_logging", sanitized.verboseLogging)
            }
            putJsonArray("resolvers") {
                customResolvers.forEach { resolver ->
                    add(buildJsonObject {
                        put("id", resolver.id)
                        put("name", resolver.name)
                        put("protocol", resolver.protocol.name)
                        resolver.host?.let { put("host", it) }
                        resolver.port?.let { put("port", it) }
                        if (includeSecrets) {
                            resolver.dohPath?.let { put("dohPath", it) }
                        }
                        put("addresses", buildJsonArray {
                            resolver.addresses.forEach { add(JsonPrimitive(it)) }
                        })
                        put("localResolver", resolver.localResolver)
                    })
                }
            }
        }
        return JsonStrict.pretty.encodeToString(JsonElement.serializer(), root)
    }

    fun parse(input: String, reservedIds: Set<String>): ParseOutcome<ImportedBackup> {
        val errors = mutableListOf<ImportError>()
        val root = JsonStrict.parseObject(input, "backup", MAX_IMPORT_BYTES, errors) ?: return ParseOutcome.Invalid(errors)
        JsonStrict.checkFields(root, ROOT_FIELDS, "", errors)
        val schema = JsonStrict.int(root, "schema_version", "", errors)
        if (root["schema_version"] == null) {
            errors += ImportError("schema_version", ImportErrorKind.MISSING_FIELD, "schema_version")
        } else if (schema != null && schema != SCHEMA_VERSION) {
            errors += ImportError("schema_version", ImportErrorKind.UNSUPPORTED_SCHEMA, schema.toString())
        }
        val secretsRedacted = JsonStrict.bool(root, "secrets_redacted", "", null, errors)
        if (root["secrets_redacted"] == null) {
            errors += ImportError("secrets_redacted", ImportErrorKind.MISSING_FIELD, "secrets_redacted")
        }

        var settings = AppSettings()
        val settingsElement = JsonStrict.requireField(root, "settings", "", errors)
        if (settingsElement != null) {
            if (settingsElement !is JsonObject) {
                errors += ImportError("settings", ImportErrorKind.INVALID_TYPE, "object")
            } else {
                settings = parseSettings(settingsElement, errors)
            }
        }

        var resolvers = emptyList<Resolver>()
        val resolversElement = JsonStrict.requireField(root, "resolvers", "", errors)
        if (resolversElement != null) {
            if (resolversElement !is JsonArray) {
                errors += ImportError("resolvers", ImportErrorKind.INVALID_TYPE, "array")
            } else {
                if (resolversElement.size > ValidationRules.MAX_RESOLVERS) {
                    errors += ImportError(
                        "resolvers",
                        ImportErrorKind.TOO_MANY_RESOLVERS,
                        ValidationRules.MAX_RESOLVERS.toString(),
                    )
                }
                resolvers = PresetsCodec.parseResolverArray(
                    array = resolversElement,
                    path = "resolvers",
                    allowedFields = RESOLVER_FIELDS,
                    source = ResolverSource.CUSTOM,
                    ipv6Enabled = settings.ipv6,
                    allowMissingDohPath = secretsRedacted == true,
                    reservedIds = reservedIds,
                    errors = errors,
                )
            }
        }
        return if (errors.isEmpty()) {
            ParseOutcome.Success(ImportedBackup(settings, resolvers, secretsRedacted ?: true))
        } else {
            ParseOutcome.Invalid(errors)
        }
    }

    private fun parseSettings(obj: JsonObject, errors: MutableList<ImportError>): AppSettings {
        JsonStrict.checkFields(obj, SETTINGS_FIELDS, "settings", errors)
        val themeRaw = JsonStrict.string(obj, "theme", "settings", errors)
        val theme = themeRaw?.let { raw ->
            ThemeMode.entries.firstOrNull { it.name == raw }.also {
                if (it == null) errors += ImportError("settings.theme", ImportErrorKind.INVALID_VALUE, raw)
            }
        } ?: ThemeMode.SYSTEM
        val languageRaw = JsonStrict.string(obj, "language", "settings", errors)
        val language = languageRaw?.let { raw ->
            AppLanguage.entries.firstOrNull { it.name == raw }.also {
                if (it == null) errors += ImportError("settings.language", ImportErrorKind.INVALID_VALUE, raw)
            }
        } ?: AppLanguage.ENGLISH
        val ipv6 = JsonStrict.bool(obj, "ipv6", "settings", true, errors) ?: true

        val activeElement = obj["active_resolver_id"]
        val active: String? = when {
            activeElement == null -> null
            activeElement is JsonNull -> null
            activeElement is JsonPrimitive && activeElement.isString -> {
                val id = activeElement.content
                if (!ValidationRules.ID_REGEX.matches(id)) {
                    errors += ImportError("settings.active_resolver_id", ImportErrorKind.INVALID_VALUE, id)
                    null
                } else {
                    id
                }
            }
            else -> {
                errors += ImportError("settings.active_resolver_id", ImportErrorKind.INVALID_TYPE, "string")
                null
            }
        }

        val fallbackRaw = JsonStrict.stringList(obj, "fallback_resolver_ids", "settings", errors)
        var fallbacks = fallbackRaw.orEmpty().filter { id ->
            val valid = ValidationRules.ID_REGEX.matches(id)
            if (!valid) errors += ImportError("settings.fallback_resolver_ids", ImportErrorKind.INVALID_VALUE, id)
            valid
        }
        if (fallbackRaw != null) {
            if (fallbacks.size > ValidationRules.MAX_FALLBACKS) {
                errors += ImportError(
                    "settings.fallback_resolver_ids",
                    ImportErrorKind.INVALID_VALUE,
                    ValidationRules.MAX_FALLBACKS.toString(),
                )
            }
            if (fallbacks.distinct().size != fallbacks.size) {
                errors += ImportError("settings.fallback_resolver_ids", ImportErrorKind.INVALID_VALUE, "duplicate")
            }
            if (active != null && active in fallbacks) {
                errors += ImportError("settings.fallback_resolver_ids", ImportErrorKind.INVALID_VALUE, "active")
            }
            fallbacks = fallbacks.distinct().take(ValidationRules.MAX_FALLBACKS)
        }

        val autoStart = JsonStrict.bool(obj, "auto_start_on_boot", "settings", false, errors) ?: false
        val verbose = JsonStrict.bool(obj, "verbose_logging", "settings", false, errors) ?: false
        return AppSettingsSanitizer.sanitize(
            AppSettings(
                theme = theme,
                language = language,
                ipv6 = ipv6,
                activeResolverId = active,
                fallbackResolverIds = fallbacks,
                autoStartOnBoot = autoStart,
                verboseLogging = verbose,
                onboardingCompleted = false,
            ),
        )
    }
}
