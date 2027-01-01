package app.aetherdns.vpn

import java.io.Closeable

/** Owned Android TUN descriptor. Rust borrows [fd] but never closes it. */
interface TunHandle : Closeable {
    val fd: Int
    override fun close()
}
