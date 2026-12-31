package app.aetherdns

import android.app.Application
import app.aetherdns.data.log.DiagnosticsLog

class AetherApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Local redacted record only; nothing is uploaded (no telemetry).
            container.log.add(
                DiagnosticsLog.LEVEL_ERROR,
                "UNCAUGHT_EXCEPTION",
                error.javaClass.simpleName,
            )
            previous?.uncaughtException(thread, error)
        }
    }
}
