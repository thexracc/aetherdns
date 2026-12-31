package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class TunConfigPlannerTest {
    private class RecordingBuilder : TunBuilderOps {
        val calls = mutableListOf<String>()
        override fun addAddress(address: String, prefixLength: Int) { calls += "address:$address/$prefixLength" }
        override fun addRoute(address: String, prefixLength: Int) { calls += "route:$address/$prefixLength" }
        override fun addDnsServer(address: String) { calls += "dns:$address" }
        override fun setMtu(mtu: Int) { calls += "mtu:$mtu" }
        override fun allowFamily(family: Int) { calls += "allowFamily:$family" }
        override fun setBlocking(blocking: Boolean) { calls += "blocking:$blocking" }
    }

    @Test
    fun ipv6EnabledUsesOnlyVirtualDnsRoutesAndAddresses() {
        val builder = RecordingBuilder()
        val plan = TunConfigPlanner.apply(builder, ipv6Enabled = true)
        assertEquals(
            listOf(
                "address:10.111.222.1/32",
                "address:fd00::2/128",
                "route:10.111.222.3/32",
                "route:fd00::3/128",
                "dns:10.111.222.3",
                "dns:fd00::3",
                "mtu:1500",
            ),
            builder.calls,
        )
        assertFalse(builder.calls.any { it.startsWith("allowFamily") })
        assertFalse(builder.calls.any { it.startsWith("blocking") })
        assertEquals(2, plan.routes.size)
        assertEquals(TunConstants.ROUTE_IPV4, "${plan.routes[0].first}/${plan.routes[0].second}")
        assertEquals(TunConstants.ROUTE_IPV6, "${plan.routes[1].first}/${plan.routes[1].second}")
    }

    @Test
    fun ipv6DisabledOmitsIpv6AndAllowsIpv6Family() {
        val builder = RecordingBuilder()
        val plan = TunConfigPlanner.apply(builder, ipv6Enabled = false)
        assertEquals(
            listOf(
                "address:10.111.222.1/32",
                "route:10.111.222.3/32",
                "dns:10.111.222.3",
                "mtu:1500",
                "allowFamily:10",
            ),
            builder.calls,
        )
        assertFalse(builder.calls.any { it.contains("fd00:") })
        assertFalse(builder.calls.any { it.startsWith("blocking") })
        assertNotNull(plan)
        assertEquals(10, TunConfigPlanner.ADDRESS_FAMILY_INET6)
    }

    @Test
    fun plannerNeverEmitsResolverOrDefaultRoutes() {
        for (ipv6 in listOf(true, false)) {
            val builder = RecordingBuilder()
            TunConfigPlanner.apply(builder, ipv6)
            val routes = builder.calls.filter { it.startsWith("route:") }
            assertEquals(
                if (ipv6) listOf("route:10.111.222.3/32", "route:fd00::3/128") else listOf("route:10.111.222.3/32"),
                routes,
            )
            assertFalse(routes.any { it.contains("0.0.0.0/0") || it.contains("::/0") })
            assertFalse(routes.any { it.contains("1.1.1.1") || it.contains("8.8.8.8") || it.contains("9.9.9.9") })
            val dns = builder.calls.filter { it.startsWith("dns:") }
            assertEquals(
                if (ipv6) listOf("dns:10.111.222.3", "dns:fd00::3") else listOf("dns:10.111.222.3"),
                dns,
            )
        }
    }
}
