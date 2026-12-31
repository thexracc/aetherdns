package app.aetherdns.core

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TunConstantsTest {
    @Test
    fun constantsMatchSharedContractJson() {
        val file = File("../../contracts/tun-constants.json")
        assertTrue(file.isFile, "missing shared contract: ${file.absolutePath}")
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals(1, root.getValue("schemaVersion").jsonPrimitive.int)
        assertEquals(TunConstants.LOCAL_IPV4, root.getValue("localIpv4").jsonPrimitive.content)
        assertEquals(TunConstants.VIRTUAL_DNS_IPV4, root.getValue("virtualDnsIpv4").jsonPrimitive.content)
        assertEquals(TunConstants.ROUTE_IPV4, root.getValue("routeIpv4").jsonPrimitive.content)
        assertEquals(TunConstants.LOCAL_IPV6, root.getValue("localIpv6").jsonPrimitive.content)
        assertEquals(TunConstants.VIRTUAL_DNS_IPV6, root.getValue("virtualDnsIpv6").jsonPrimitive.content)
        assertEquals(TunConstants.ROUTE_IPV6, root.getValue("routeIpv6").jsonPrimitive.content)
        assertEquals(TunConstants.MTU, root.getValue("mtu").jsonPrimitive.int)
        assertEquals(
            TunConstants.CLIENT_IPV4_MAX_REPLY_PAYLOAD_BYTES,
            root.getValue("clientIpv4MaxReplyPayloadBytes").jsonPrimitive.int,
        )
        assertEquals(
            TunConstants.CLIENT_IPV6_MAX_REPLY_PAYLOAD_BYTES,
            root.getValue("clientIpv6MaxReplyPayloadBytes").jsonPrimitive.int,
        )
        assertEquals(TunConstants.DNS_PORT, root.getValue("dnsPort").jsonPrimitive.int)
    }

    @Test
    fun routingIsVirtualDnsHostRoutesOnly() {
        assertEquals("10.111.222.1", TunConstants.LOCAL_IPV4)
        assertEquals("10.111.222.3", TunConstants.VIRTUAL_DNS_IPV4)
        assertEquals("10.111.222.3/32", TunConstants.ROUTE_IPV4)
        assertEquals("fd00::2", TunConstants.LOCAL_IPV6)
        assertEquals("fd00::3", TunConstants.VIRTUAL_DNS_IPV6)
        assertEquals("fd00::3/128", TunConstants.ROUTE_IPV6)
        assertTrue(TunConstants.LOCAL_IPV4 != TunConstants.VIRTUAL_DNS_IPV4)
        assertTrue(TunConstants.LOCAL_IPV6 != TunConstants.VIRTUAL_DNS_IPV6)
        assertEquals(32, TunConstants.IPV4_PREFIX_LENGTH)
        assertEquals(128, TunConstants.IPV6_PREFIX_LENGTH)
    }
}
