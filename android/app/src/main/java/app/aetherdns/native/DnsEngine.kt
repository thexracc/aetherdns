package app.aetherdns.native

import java.io.Closeable

/** Testable engine surface; [NativeEngine] is the production implementation. */
interface DnsEngine : Closeable {
    fun start(tunFd: Int): Int
    fun stop()
    fun statsJson(): String?
    fun lastError(): String
    fun onNetworkChanged()
    override fun close()
}

/** Creates an engine instance for the VPN service. Tests inject a fake factory. */
fun interface EngineFactory {
    fun create(configJson: String, callbacks: NativeCallbacks): DnsEngine
}

object NativeEngineFactory : EngineFactory {
    override fun create(configJson: String, callbacks: NativeCallbacks): DnsEngine =
        NativeEngine.create(configJson, callbacks)
}
