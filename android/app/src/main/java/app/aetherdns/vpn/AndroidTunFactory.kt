package app.aetherdns.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import app.aetherdns.core.TunBuilderOps
import app.aetherdns.core.TunConfigPlanner

class TunEstablishException(message: String) : Exception(message)

/** Builds the virtual-DNS-only TUN via [TunConfigPlanner] and owns its PFD. */
class AndroidTunFactory(private val service: VpnService) : TunFactory {
    override fun establish(ipv6: Boolean): TunHandle {
        val builder = service.Builder().setSession("AetherDNS")
        TunConfigPlanner.apply(BuilderAdapter(builder), ipv6)
        val pfd = builder.establish()
            ?: throw TunEstablishException("VpnService.Builder.establish returned null")
        return AndroidTunHandle(pfd)
    }

    private class BuilderAdapter(private val builder: VpnService.Builder) : TunBuilderOps {
        override fun addAddress(address: String, prefixLength: Int) {
            builder.addAddress(address, prefixLength)
        }

        override fun addRoute(address: String, prefixLength: Int) {
            builder.addRoute(address, prefixLength)
        }

        override fun addDnsServer(address: String) {
            builder.addDnsServer(address)
        }

        override fun setMtu(mtu: Int) {
            builder.setMtu(mtu)
        }

        override fun allowFamily(family: Int) {
            builder.allowFamily(family)
        }

        override fun setBlocking(blocking: Boolean) {
            if (blocking) {
                throw IllegalStateException("blocking TUN descriptors are not allowed")
            }
            builder.setBlocking(false)
        }
    }
}

/** Owns the TUN descriptor; Rust only borrows its fd. */
class AndroidTunHandle(
    private val pfd: ParcelFileDescriptor,
) : TunHandle {
    override val fd: Int get() = pfd.fd

    override fun close() {
        try {
            pfd.close()
        } catch (_: Exception) {
            // Closing is best-effort during teardown.
        }
    }
}
