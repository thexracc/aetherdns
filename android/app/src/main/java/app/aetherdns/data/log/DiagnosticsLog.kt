package app.aetherdns.data.log

import app.aetherdns.core.ErrorMapper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LogEntry(
    val timestampMs: Long,
    val level: Int,
    val eventCode: String,
    val message: String,
)

/** In-memory diagnostics ring; never persisted, capped at 1000 events. */
class DiagnosticsLog(
    private val maxEntries: Int = 1000,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    fun add(level: Int, eventCode: String, message: String = "") {
        val entry = LogEntry(
            timestampMs = clock(),
            level = level,
            eventCode = eventCode.take(48),
            message = ErrorMapper.sanitizeDetail(message).orEmpty().take(512),
        )
        synchronized(lock) {
            _entries.value = (_entries.value + entry).takeLast(maxEntries.coerceAtLeast(1))
        }
    }

    fun clear() {
        synchronized(lock) {
            _entries.value = emptyList()
        }
    }

    companion object {
        const val LEVEL_DEBUG = 0
        const val LEVEL_INFO = 1
        const val LEVEL_WARN = 2
        const val LEVEL_ERROR = 3
    }
}
