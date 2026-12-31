package app.aetherdns.core

/**
 * Minimal builder surface used by [TunConfigPlanner]. The Android VpnService
 * adapter implements this in M2; unit tests use a recording fake to enforce
 * the virtual-DNS-only routing contract.
 */
interface TunBuilderOps {
    fun addAddress(address: String, prefixLength: Int)
    fun addRoute(address: String, prefixLength: Int)
    fun addDnsServer(address: String)
    fun setMtu(mtu: Int)
    fun allowFamily(family: Int)
    fun setBlocking(blocking: Boolean)
}

data class TunPlan(
    val addresses: List<Pair<String, Int>>,
    val routes: List<Pair<String, Int>>,
    val dnsServers: List<String>,
    val mtu: Int,
    val allowIpv6Family: Boolean,
)

object TunConfigPlanner {
    const val ADDRESS_FAMILY_INET6: Int = 10

    fun plan(ipv6Enabled: Boolean): TunPlan = TunPlan(
        addresses = buildList {
            add(TunConstants.LOCAL_IPV4 to TunConstants.IPV4_PREFIX_LENGTH)
            if (ipv6Enabled) add(TunConstants.LOCAL_IPV6 to TunConstants.IPV6_PREFIX_LENGTH)
        },
        routes = buildList {
            add(TunConstants.VIRTUAL_DNS_IPV4 to TunConstants.IPV4_PREFIX_LENGTH)
            if (ipv6Enabled) add(TunConstants.VIRTUAL_DNS_IPV6 to TunConstants.IPV6_PREFIX_LENGTH)
        },
        dnsServers = buildList {
            add(TunConstants.VIRTUAL_DNS_IPV4)
            if (ipv6Enabled) add(TunConstants.VIRTUAL_DNS_IPV6)
        },
        mtu = TunConstants.MTU,
        allowIpv6Family = !ipv6Enabled,
    )

    fun apply(builder: TunBuilderOps, ipv6Enabled: Boolean): TunPlan {
        val plan = plan(ipv6Enabled)
        plan.addresses.forEach { (address, prefix) -> builder.addAddress(address, prefix) }
        plan.routes.forEach { (address, prefix) -> builder.addRoute(address, prefix) }
        plan.dnsServers.forEach { server -> builder.addDnsServer(server) }
        builder.setMtu(plan.mtu)
        if (plan.allowIpv6Family) {
            builder.allowFamily(ADDRESS_FAMILY_INET6)
        }
        return plan
    }
}
