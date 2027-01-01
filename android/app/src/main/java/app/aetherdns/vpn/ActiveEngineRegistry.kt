package app.aetherdns.vpn

import app.aetherdns.core.EngineStats
import app.aetherdns.core.EngineStatsCodec
import app.aetherdns.native.DnsEngine

/**
 * Process-wide pointer to the currently active engine so UI polling touches
 * the native handle only while a screen is visible. Stats parsing failures are
 * reported as `null`, never as fabricated values.
 */
class ActiveEngineRegistry {
    private val lock = Any()
    private var engine: DnsEngine? = null

    fun set(engine: DnsEngine?) {
        synchronized(lock) {
            this.engine = engine
        }
    }

    fun poll(): EngineStats? {
        val current = synchronized(lock) { engine } ?: return null
        val json = try {
            current.statsJson()
        } catch (_: Exception) {
            return null
        } ?: return null
        return EngineStatsCodec.parse(json).getOrNull()
    }
}
