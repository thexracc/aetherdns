package app.aetherdns.native

import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.EngineStatsCodec

/**
 * M0 on-device smoke for the frozen JNI surface:
 * nativeCreate -> nativeGetStats (engineVersion) -> nativeDestroy without a TUN
 * fd, plus bad-config rejection mapped to `INVALID_CONFIG`.
 */
object NativeSmoke {
    private const val VALID_CONFIG =
        """{"schema":1,"primary":{"id":"smoke","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]}}"""
    private const val BAD_CONFIG = """{"schema":1}"""

    private val noopCallbacks = object : NativeCallbacks {
        override fun protectSocket(fd: Int): Boolean = false
        override fun onState(state: Int) = Unit
        override fun onLog(level: Int, eventCode: String, message: String) = Unit
    }

    data class Result(
        val engineVersion: String,
        val invalidConfigRejected: Boolean,
    )

    fun run(): Result {
        val engine = NativeEngine.create(VALID_CONFIG, noopCallbacks)
        try {
            val statsJson = engine.statsJson() ?: error("nativeGetStats returned empty JSON")
            val stats = EngineStatsCodec.parse(statsJson).getOrThrow()
            return Result(
                engineVersion = stats.engineVersion,
                invalidConfigRejected = rejectsInvalidConfig(),
            )
        } finally {
            engine.close()
        }
    }

    private fun rejectsInvalidConfig(): Boolean {
        return try {
            val engine = NativeEngine.create(BAD_CONFIG, noopCallbacks)
            engine.close()
            false
        } catch (error: NativeEngineException) {
            error.code == AetherErrorCode.CONFIG_INVALID
        }
    }
}
