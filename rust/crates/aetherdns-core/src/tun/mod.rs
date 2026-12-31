//! TUN routing constants shared with Kotlin.
//!
//! Only the synthetic virtual DNS addresses are routed; the local TUN
//! addresses are distinct from the virtual DNS addresses. No resolver,
//! curated, or default routes exist.

use std::net::{Ipv4Addr, Ipv6Addr};

/// Local TUN IPv4 address (`10.111.222.1/32`).
pub const LOCAL_IPV4: Ipv4Addr = Ipv4Addr::new(10, 111, 222, 1);
/// Synthetic virtual DNS IPv4 address (`10.111.222.3`).
pub const VIRTUAL_DNS_IPV4: Ipv4Addr = Ipv4Addr::new(10, 111, 222, 3);
/// Local TUN IPv6 address (`fd00::2/128`).
pub const LOCAL_IPV6: Ipv6Addr = Ipv6Addr::new(0xfd00, 0, 0, 0, 0, 0, 0, 2);
/// Synthetic virtual DNS IPv6 address (`fd00::3`).
pub const VIRTUAL_DNS_IPV6: Ipv6Addr = Ipv6Addr::new(0xfd00, 0, 0, 0, 0, 0, 0, 3);

/// The only IPv4 route installed on the TUN: the virtual DNS host route.
pub const ROUTE_IPV4_PREFIX_LEN: u8 = 32;
/// The only optional IPv6 route installed on the TUN: the virtual DNS host route.
pub const ROUTE_IPV6_PREFIX_LEN: u8 = 128;

/// TUN MTU.
pub const MTU: u16 = 1500;
/// Maximum unfragmented IPv4 UDP DNS payload (1500 - 20 IPv4 - 8 UDP).
pub const CLIENT_IPV4_MAX_REPLY_PAYLOAD: usize = 1472;
/// Maximum unfragmented IPv6 UDP DNS payload (1500 - 40 IPv6 - 8 UDP).
pub const CLIENT_IPV6_MAX_REPLY_PAYLOAD: usize = 1452;
/// DNS port (UDP and TCP).
pub const DNS_PORT: u16 = 53;

/// Canonical string forms used by contracts/docs and cross-language checks.
pub const LOCAL_IPV4_STR: &str = "10.111.222.1";
pub const VIRTUAL_DNS_IPV4_STR: &str = "10.111.222.3";
pub const LOCAL_IPV6_STR: &str = "fd00::2";
pub const VIRTUAL_DNS_IPV6_STR: &str = "fd00::3";
pub const ROUTE_IPV4_STR: &str = "10.111.222.3/32";
pub const ROUTE_IPV6_STR: &str = "fd00::3/128";

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tun_constants_match_frozen_contract() {
        assert_eq!(LOCAL_IPV4.to_string(), "10.111.222.1");
        assert_eq!(VIRTUAL_DNS_IPV4.to_string(), "10.111.222.3");
        assert_eq!(LOCAL_IPV6.to_string(), "fd00::2");
        assert_eq!(VIRTUAL_DNS_IPV6.to_string(), "fd00::3");
        assert_eq!(ROUTE_IPV4_STR, "10.111.222.3/32");
        assert_eq!(ROUTE_IPV6_STR, "fd00::3/128");
        assert_eq!(ROUTE_IPV4_PREFIX_LEN, 32);
        assert_eq!(ROUTE_IPV6_PREFIX_LEN, 128);
        assert_eq!(MTU, 1500);
        assert_eq!(CLIENT_IPV4_MAX_REPLY_PAYLOAD, 1472);
        assert_eq!(CLIENT_IPV6_MAX_REPLY_PAYLOAD, 1452);
        assert_eq!(DNS_PORT, 53);
        assert_ne!(LOCAL_IPV4, VIRTUAL_DNS_IPV4);
        assert_ne!(LOCAL_IPV6, VIRTUAL_DNS_IPV6);
    }
}
