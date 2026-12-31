package app.aetherdns.core

/**
 * Frozen TUN routing constants shared with the Rust core.
 *
 * Only the synthetic virtual DNS addresses are routed; the local TUN addresses
 * are distinct from the virtual DNS addresses. No resolver, curated, or
 * default routes exist.
 */
object TunConstants {
    const val LOCAL_IPV4: String = "10.111.222.1"
    const val VIRTUAL_DNS_IPV4: String = "10.111.222.3"
    const val ROUTE_IPV4: String = "10.111.222.3/32"
    const val LOCAL_IPV6: String = "fd00::2"
    const val VIRTUAL_DNS_IPV6: String = "fd00::3"
    const val ROUTE_IPV6: String = "fd00::3/128"

    const val IPV4_PREFIX_LENGTH: Int = 32
    const val IPV6_PREFIX_LENGTH: Int = 128
    const val MTU: Int = 1500
    const val CLIENT_IPV4_MAX_REPLY_PAYLOAD_BYTES: Int = 1472
    const val CLIENT_IPV6_MAX_REPLY_PAYLOAD_BYTES: Int = 1452
    const val DNS_PORT: Int = 53
}
