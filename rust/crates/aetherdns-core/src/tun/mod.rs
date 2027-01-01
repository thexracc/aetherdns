//! TUN packet codec (IPv4/IPv6 + UDP), reply builder, and poll-based reader /
//! writer threads operating over the safe [`PacketIo`] abstraction.
//!
//! Only the synthetic virtual DNS addresses are accepted; every other
//! destination, protocol, port, fragment, or malformed packet is dropped with
//! an explicit reason. This module contains no `unsafe`; the raw-fd poll/read/
//! write adapter lives in `aetherdns-ffi`.

use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use tokio::sync::mpsc;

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
/// Virtual DNS IPv4 string.
pub const VIRTUAL_DNS_IPV4_STR: &str = "10.111.222.3";
/// Local TUN IPv6 string.
pub const LOCAL_IPV6_STR: &str = "fd00::2";
/// Virtual DNS IPv6 string.
pub const VIRTUAL_DNS_IPV6_STR: &str = "fd00::3";
/// Virtual DNS IPv4 route string.
pub const ROUTE_IPV4_STR: &str = "10.111.222.3/32";
/// Virtual DNS IPv6 route string.
pub const ROUTE_IPV6_STR: &str = "fd00::3/128";

/// Maximum number of IPv6 extension headers accepted before UDP.
pub const MAX_IPV6_EXT_HEADERS: usize = 8;
/// Maximum TUN packet size read in one syscall (64 KiB read buffer).
pub const MAX_TUN_PACKET_SIZE: usize = 65_535;
/// Bounded queue depth for TUN inbound and outbound queues.
pub const TUN_QUEUE_CAPACITY: usize = 2048;

/// IP family of a client datagram.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IpFamily {
    /// IPv4.
    V4,
    /// IPv6.
    V6,
}

/// Why a TUN packet was dropped (maps to drop counters).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TunDrop {
    /// Malformed IP/UDP headers, mismatched lengths, invalid checksum, or
    /// invalid source port.
    IpMalformed,
    /// IPv4 fragment or IPv6 Fragment header.
    IpFragment,
    /// Non-UDP protocol to the virtual DNS destination.
    NonUdp {
        /// Whether the dropped packet looks like client TCP/53.
        client_tcp_53: bool,
    },
    /// UDP to the virtual DNS destination but not port 53.
    NonDns,
    /// Destination was not the enabled synthetic virtual DNS address.
    UnexpectedDestination,
    /// IPv6 packet while `ipv6=false`.
    IpFamilyDisabled,
    /// UDP payload exceeds the family/actual-header MTU limit.
    OversizeUdp,
}

impl TunDrop {
    /// Stable diagnostic event code.
    pub const fn code(self) -> &'static str {
        match self {
            Self::IpMalformed => "drop_ip_malformed",
            Self::IpFragment => "drop_ip_fragment",
            Self::NonUdp { .. } => "drop_non_udp",
            Self::NonDns => "drop_non_dns",
            Self::UnexpectedDestination => "drop_unexpected_destination",
            Self::IpFamilyDisabled => "drop_ip_family_disabled",
            Self::OversizeUdp => "drop_oversize_udp",
        }
    }
}

/// Validated client datagram to be answered by the resolver engine.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClientDatagram {
    /// Client address family.
    pub family: IpFamily,
    /// Client source address (becomes reply destination).
    pub client_ip: IpAddr,
    /// Virtual DNS destination address (becomes reply source).
    pub local_ip: IpAddr,
    /// Client UDP source port (becomes reply destination port).
    pub client_port: u16,
    /// Virtual DNS UDP destination port (becomes reply source port).
    pub local_port: u16,
    /// DNS payload bytes.
    pub payload: Vec<u8>,
    /// IPv4 actual header length (including options) or IPv6 base + ext length.
    pub ip_header_len: usize,
    /// IPv6 traffic class (0 for IPv4).
    pub ipv6_traffic_class: u8,
    /// IPv6 flow label (0 for IPv4).
    pub ipv6_flow_label: u32,
}

impl ClientDatagram {
    /// Maximum reply DNS payload for this datagram family.
    pub const fn family_max_payload(&self) -> usize {
        match self.family {
            IpFamily::V4 => CLIENT_IPV4_MAX_REPLY_PAYLOAD,
            IpFamily::V6 => CLIENT_IPV6_MAX_REPLY_PAYLOAD,
        }
    }
}

/// Internet checksum (RFC 1071) over arbitrary bytes.
pub fn ones_complement_checksum(data: &[u8]) -> u16 {
    let mut sum: u32 = 0;
    let (chunks, remainder) = data.as_chunks::<2>();
    for chunk in chunks {
        sum += u32::from(u16::from_be_bytes(*chunk));
    }
    if let Some(&last) = remainder.first() {
        sum += u32::from(last) << 8;
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

fn udp_checksum_v4(src: Ipv4Addr, dst: Ipv4Addr, udp: &[u8]) -> u16 {
    let mut buf = Vec::with_capacity(12 + udp.len());
    buf.extend_from_slice(&src.octets());
    buf.extend_from_slice(&dst.octets());
    buf.push(0);
    buf.push(17);
    buf.extend_from_slice(&(udp.len() as u16).to_be_bytes());
    buf.extend_from_slice(udp);
    // Zero the checksum field while computing.
    let checksum_offset = 12 + 6;
    if buf.len() > checksum_offset + 1 {
        buf[checksum_offset] = 0;
        buf[checksum_offset + 1] = 0;
    }
    let value = ones_complement_checksum(&buf);
    if value == 0 { 0xffff } else { value }
}

fn udp_checksum_v6(src: Ipv6Addr, dst: Ipv6Addr, udp: &[u8]) -> u16 {
    let mut buf = Vec::with_capacity(40 + udp.len());
    buf.extend_from_slice(&src.octets());
    buf.extend_from_slice(&dst.octets());
    buf.extend_from_slice(&(udp.len() as u32).to_be_bytes());
    buf.extend_from_slice(&[0, 0, 0, 17]);
    buf.extend_from_slice(udp);
    let checksum_offset = 40 + 6;
    if buf.len() > checksum_offset + 1 {
        buf[checksum_offset] = 0;
        buf[checksum_offset + 1] = 0;
    }
    let value = ones_complement_checksum(&buf);
    if value == 0 { 0xffff } else { value }
}

struct TransportMeta {
    header_len: usize,
    total_len: usize,
    ipv6_traffic_class: u8,
    ipv6_flow_label: u32,
}

fn parse_udp_transport(
    family: IpFamily,
    src_ip: IpAddr,
    dst_ip: IpAddr,
    transport: &[u8],
    meta: TransportMeta,
) -> Result<ClientDatagram, TunDrop> {
    let TransportMeta {
        header_len,
        total_len,
        ipv6_traffic_class,
        ipv6_flow_label,
    } = meta;
    if transport.len() < 8 {
        return Err(TunDrop::IpMalformed);
    }
    let src_port = u16::from_be_bytes([transport[0], transport[1]]);
    let dst_port = u16::from_be_bytes([transport[2], transport[3]]);
    let udp_len = u16::from_be_bytes([transport[4], transport[5]]) as usize;
    let checksum = u16::from_be_bytes([transport[6], transport[7]]);
    if udp_len < 8 || udp_len > transport.len() {
        return Err(TunDrop::IpMalformed);
    }
    if dst_port != DNS_PORT {
        return Err(TunDrop::NonDns);
    }
    if src_port == 0 {
        return Err(TunDrop::IpMalformed);
    }
    let payload_len = udp_len - 8;
    let max_payload = usize::from(MTU).saturating_sub(header_len + 8);
    if payload_len > max_payload {
        return Err(TunDrop::OversizeUdp);
    }
    let udp = &transport[..udp_len];
    match family {
        IpFamily::V4 => {
            if checksum != 0 {
                let IpAddr::V4(src) = src_ip else {
                    return Err(TunDrop::IpMalformed);
                };
                let IpAddr::V4(dst) = dst_ip else {
                    return Err(TunDrop::IpMalformed);
                };
                let zeroed = zero_udp_checksum(udp);
                if udp_checksum_v4(src, dst, &zeroed) != checksum {
                    return Err(TunDrop::IpMalformed);
                }
            }
        }
        IpFamily::V6 => {
            if checksum == 0 {
                return Err(TunDrop::IpMalformed);
            }
            let IpAddr::V6(src) = src_ip else {
                return Err(TunDrop::IpMalformed);
            };
            let IpAddr::V6(dst) = dst_ip else {
                return Err(TunDrop::IpMalformed);
            };
            let zeroed = zero_udp_checksum(udp);
            if udp_checksum_v6(src, dst, &zeroed) != checksum {
                return Err(TunDrop::IpMalformed);
            }
        }
    }
    let _ = total_len;
    Ok(ClientDatagram {
        family,
        client_ip: src_ip,
        local_ip: dst_ip,
        client_port: src_port,
        local_port: dst_port,
        payload: transport[8..udp_len].to_vec(),
        ip_header_len: header_len,
        ipv6_traffic_class,
        ipv6_flow_label,
    })
}

fn zero_udp_checksum(udp: &[u8]) -> Vec<u8> {
    let mut out = udp.to_vec();
    if out.len() >= 8 {
        out[6] = 0;
        out[7] = 0;
    }
    out
}

/// Parse and validate one TUN packet against the fixed virtual-DNS-only policy.
pub fn parse_packet(bytes: &[u8], ipv6_enabled: bool) -> Result<ClientDatagram, TunDrop> {
    let Some(&first) = bytes.first() else {
        return Err(TunDrop::IpMalformed);
    };
    match first >> 4 {
        4 => parse_ipv4(bytes),
        6 => {
            if !ipv6_enabled {
                return Err(TunDrop::IpFamilyDisabled);
            }
            if bytes.len() < 40 {
                return Err(TunDrop::IpMalformed);
            }
            parse_ipv6(bytes)
        }
        _ => Err(TunDrop::IpMalformed),
    }
}

fn parse_ipv4(bytes: &[u8]) -> Result<ClientDatagram, TunDrop> {
    if bytes.len() < 20 || bytes[0] >> 4 != 4 {
        return Err(TunDrop::IpMalformed);
    }
    let ihl = usize::from(bytes[0] & 0x0f);
    if ihl < 5 {
        return Err(TunDrop::IpMalformed);
    }
    let header_len = ihl * 4;
    if header_len > bytes.len() {
        return Err(TunDrop::IpMalformed);
    }
    let total_len = u16::from_be_bytes([bytes[2], bytes[3]]) as usize;
    if total_len < header_len || total_len > bytes.len() {
        return Err(TunDrop::IpMalformed);
    }
    let dst = Ipv4Addr::new(bytes[16], bytes[17], bytes[18], bytes[19]);
    if dst != VIRTUAL_DNS_IPV4 {
        return Err(TunDrop::UnexpectedDestination);
    }
    let flags_frag = u16::from_be_bytes([bytes[6], bytes[7]]);
    if flags_frag & 0x2000 != 0 || flags_frag & 0x1fff != 0 {
        return Err(TunDrop::IpFragment);
    }
    let protocol = bytes[9];
    if protocol != 17 {
        let client_tcp_53 = protocol == 6
            && total_len >= header_len + 4
            && u16::from_be_bytes([bytes[header_len + 2], bytes[header_len + 3]]) == DNS_PORT;
        return Err(TunDrop::NonUdp { client_tcp_53 });
    }
    if total_len > usize::from(MTU) {
        return Err(TunDrop::OversizeUdp);
    }
    let src = Ipv4Addr::new(bytes[12], bytes[13], bytes[14], bytes[15]);
    parse_udp_transport(
        IpFamily::V4,
        IpAddr::V4(src),
        IpAddr::V4(dst),
        &bytes[header_len..total_len],
        TransportMeta {
            header_len,
            total_len,
            ipv6_traffic_class: 0,
            ipv6_flow_label: 0,
        },
    )
}

fn parse_ipv6(bytes: &[u8]) -> Result<ClientDatagram, TunDrop> {
    if bytes.len() < 40 || bytes[0] >> 4 != 6 {
        return Err(TunDrop::IpMalformed);
    }
    let payload_len = u16::from_be_bytes([bytes[4], bytes[5]]) as usize;
    let total_len = 40usize.saturating_add(payload_len);
    if total_len != bytes.len() {
        return Err(TunDrop::IpMalformed);
    }
    let mut dst_octets = [0u8; 16];
    dst_octets.copy_from_slice(&bytes[24..40]);
    let dst = Ipv6Addr::from(dst_octets);
    if dst != VIRTUAL_DNS_IPV6 {
        return Err(TunDrop::UnexpectedDestination);
    }
    let mut src_octets = [0u8; 16];
    src_octets.copy_from_slice(&bytes[8..24]);
    let src = Ipv6Addr::from(src_octets);
    let traffic_class = ((bytes[0] & 0x0f) << 4) | (bytes[1] >> 4);
    let flow_label =
        ((u32::from(bytes[1] & 0x0f)) << 16) | (u32::from(bytes[2]) << 8) | u32::from(bytes[3]);

    let mut next_header = bytes[6];
    let mut offset = 40usize;
    let mut ext_count = 0usize;
    loop {
        match next_header {
            17 => break,
            44 => return Err(TunDrop::IpFragment),
            0 | 43 | 60 => {
                if ext_count >= MAX_IPV6_EXT_HEADERS {
                    return Err(TunDrop::IpMalformed);
                }
                if offset + 2 > total_len {
                    return Err(TunDrop::IpMalformed);
                }
                let next = bytes[offset];
                let ext_len = (usize::from(bytes[offset + 1]) + 1) * 8;
                let end = offset.checked_add(ext_len).ok_or(TunDrop::IpMalformed)?;
                if end > total_len {
                    return Err(TunDrop::IpMalformed);
                }
                next_header = next;
                offset = end;
                ext_count += 1;
            }
            // AH and ESP are rejected.
            50 | 51 => return Err(TunDrop::IpMalformed),
            _ => {
                let client_tcp_53 = next_header == 6
                    && offset + 4 <= total_len
                    && u16::from_be_bytes([bytes[offset + 2], bytes[offset + 3]]) == DNS_PORT;
                return Err(TunDrop::NonUdp { client_tcp_53 });
            }
        }
    }
    if total_len > usize::from(MTU) {
        return Err(TunDrop::OversizeUdp);
    }
    parse_udp_transport(
        IpFamily::V6,
        IpAddr::V6(src),
        IpAddr::V6(dst),
        &bytes[offset..total_len],
        TransportMeta {
            header_len: offset,
            total_len,
            ipv6_traffic_class: traffic_class,
            ipv6_flow_label: flow_label,
        },
    )
}

/// Why a reply could not be built.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReplyError {
    /// DNS payload exceeds the family MTU-derived cap or 1500-byte packet cap.
    TooLarge,
    /// Client datagram addresses/ports were inconsistent with its family.
    InvalidClient,
}

impl std::fmt::Display for ReplyError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::TooLarge => write!(f, "DNS payload exceeds MTU-derived reply limit"),
            Self::InvalidClient => write!(f, "client datagram family/address mismatch"),
        }
    }
}

impl std::error::Error for ReplyError {}

/// Build an unfragmented IPv4/IPv6 UDP reply to the client, swapping the
/// 5-tuple and computing checksums. IPv4 replies set DF and carry no options;
/// IPv6 replies preserve traffic class/flow label and carry no extension
/// headers. Total packet length is never above [`MTU`].
pub fn build_reply(client: &ClientDatagram, dns_payload: &[u8]) -> Result<Vec<u8>, ReplyError> {
    if dns_payload.len() > client.family_max_payload() {
        return Err(ReplyError::TooLarge);
    }
    let udp_len = 8usize
        .checked_add(dns_payload.len())
        .ok_or(ReplyError::TooLarge)?;
    match client.family {
        IpFamily::V4 => {
            let (IpAddr::V4(client_v4), IpAddr::V4(local_v4)) = (client.client_ip, client.local_ip)
            else {
                return Err(ReplyError::InvalidClient);
            };
            if local_v4 != VIRTUAL_DNS_IPV4 {
                return Err(ReplyError::InvalidClient);
            }
            if 20 + udp_len > usize::from(MTU) {
                return Err(ReplyError::TooLarge);
            }
            let total_len = 20 + udp_len;
            let mut packet = vec![0u8; total_len];
            packet[0] = 0x45; // IPv4, IHL 5
            packet[1] = 0;
            packet[2..4].copy_from_slice(&(total_len as u16).to_be_bytes());
            packet[4..6].copy_from_slice(&0u16.to_be_bytes()); // ID
            packet[6..8].copy_from_slice(&0x4000u16.to_be_bytes()); // DF
            packet[8] = 64; // TTL
            packet[9] = 17;
            packet[12..16].copy_from_slice(&local_v4.octets());
            packet[16..20].copy_from_slice(&client_v4.octets());
            let header_checksum = ones_complement_checksum(&packet[..20]);
            packet[10..12].copy_from_slice(&header_checksum.to_be_bytes());

            let udp_start = 20;
            let mut udp = vec![0u8; udp_len];
            udp[0..2].copy_from_slice(&client.local_port.to_be_bytes());
            udp[2..4].copy_from_slice(&client.client_port.to_be_bytes());
            udp[4..6].copy_from_slice(&(udp_len as u16).to_be_bytes());
            udp[8..].copy_from_slice(dns_payload);
            let checksum = udp_checksum_v4(local_v4, client_v4, &udp);
            udp[6..8].copy_from_slice(&checksum.to_be_bytes());
            packet[udp_start..].copy_from_slice(&udp);
            Ok(packet)
        }
        IpFamily::V6 => {
            let (IpAddr::V6(client_v6), IpAddr::V6(local_v6)) = (client.client_ip, client.local_ip)
            else {
                return Err(ReplyError::InvalidClient);
            };
            if local_v6 != VIRTUAL_DNS_IPV6 {
                return Err(ReplyError::InvalidClient);
            }
            if 40 + udp_len > usize::from(MTU) {
                return Err(ReplyError::TooLarge);
            }
            let total_len = 40 + udp_len;
            let mut packet = vec![0u8; total_len];
            let vtf = (6u32 << 28)
                | (u32::from(client.ipv6_traffic_class) << 20)
                | (client.ipv6_flow_label & 0x000f_ffff);
            // Build the first 4 bytes directly to preserve the traffic class
            // upper nibble in byte 0.
            packet[0] = (vtf >> 24) as u8;
            packet[1] = (vtf >> 16) as u8;
            packet[2] = (vtf >> 8) as u8;
            packet[3] = vtf as u8;
            packet[4..6].copy_from_slice(&(udp_len as u16).to_be_bytes());
            packet[6] = 17;
            packet[7] = 64; // hop limit
            packet[8..24].copy_from_slice(&local_v6.octets());
            packet[24..40].copy_from_slice(&client_v6.octets());

            let udp_start = 40;
            let mut udp = vec![0u8; udp_len];
            udp[0..2].copy_from_slice(&client.local_port.to_be_bytes());
            udp[2..4].copy_from_slice(&client.client_port.to_be_bytes());
            udp[4..6].copy_from_slice(&(udp_len as u16).to_be_bytes());
            udp[8..].copy_from_slice(dns_payload);
            let checksum = udp_checksum_v6(local_v6, client_v6, &udp);
            udp[6..8].copy_from_slice(&checksum.to_be_bytes());
            packet[udp_start..].copy_from_slice(&udp);
            Ok(packet)
        }
    }
}

/// Per-engine TUN counters (atomics; readable from any thread).
#[derive(Debug, Default)]
pub struct TunCounters {
    /// Packets read from the TUN.
    pub packets_read: AtomicU64,
    /// Replies written to the TUN.
    pub packets_written: AtomicU64,
    /// Malformed IP/UDP headers.
    pub ip_malformed: AtomicU64,
    /// Fragmented packets.
    pub ip_fragment: AtomicU64,
    /// Non-UDP packets to virtual DNS.
    pub non_udp: AtomicU64,
    /// Non-53 UDP packets to virtual DNS.
    pub non_dns: AtomicU64,
    /// Unexpected destination packets.
    pub unexpected_destination: AtomicU64,
    /// IPv6 packets while IPv6 is disabled.
    pub ip_family_disabled: AtomicU64,
    /// Oversized UDP DNS payloads.
    pub oversize_udp: AtomicU64,
    /// Client TCP/53 attempts observed.
    pub client_tcp_unsupported: AtomicU64,
    /// Inbound/outbound queue backpressure drops.
    pub backpressure: AtomicU64,
    /// Non-fatal TUN read/write errors.
    pub tun_io_errors: AtomicU64,
}

impl TunCounters {
    /// Record a packet parse drop.
    pub fn record_drop(&self, drop: TunDrop) {
        match drop {
            TunDrop::IpMalformed => &self.ip_malformed,
            TunDrop::IpFragment => &self.ip_fragment,
            TunDrop::NonUdp { client_tcp_53 } => {
                if client_tcp_53 {
                    self.client_tcp_unsupported.fetch_add(1, Ordering::Relaxed);
                }
                &self.non_udp
            }
            TunDrop::NonDns => &self.non_dns,
            TunDrop::UnexpectedDestination => &self.unexpected_destination,
            TunDrop::IpFamilyDisabled => &self.ip_family_disabled,
            TunDrop::OversizeUdp => &self.oversize_udp,
        }
        .fetch_add(1, Ordering::Relaxed);
    }

    /// Snapshot values for stats.
    pub fn snapshot(&self) -> TunCountersSnapshot {
        TunCountersSnapshot {
            packets_read: self.packets_read.load(Ordering::Relaxed),
            packets_written: self.packets_written.load(Ordering::Relaxed),
            ip_malformed: self.ip_malformed.load(Ordering::Relaxed),
            ip_fragment: self.ip_fragment.load(Ordering::Relaxed),
            non_udp: self.non_udp.load(Ordering::Relaxed),
            non_dns: self.non_dns.load(Ordering::Relaxed),
            unexpected_destination: self.unexpected_destination.load(Ordering::Relaxed),
            ip_family_disabled: self.ip_family_disabled.load(Ordering::Relaxed),
            oversize_udp: self.oversize_udp.load(Ordering::Relaxed),
            client_tcp_unsupported: self.client_tcp_unsupported.load(Ordering::Relaxed),
            backpressure: self.backpressure.load(Ordering::Relaxed),
            tun_io_errors: self.tun_io_errors.load(Ordering::Relaxed),
        }
    }
}

/// Snapshot of TUN counters.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct TunCountersSnapshot {
    /// Packets read.
    pub packets_read: u64,
    /// Replies written.
    pub packets_written: u64,
    /// Malformed IP/UDP packets.
    pub ip_malformed: u64,
    /// Fragmented packets.
    pub ip_fragment: u64,
    /// Non-UDP packets.
    pub non_udp: u64,
    /// Non-53 UDP packets.
    pub non_dns: u64,
    /// Unexpected destination packets.
    pub unexpected_destination: u64,
    /// IPv6 packets while disabled.
    pub ip_family_disabled: u64,
    /// Oversized UDP packets.
    pub oversize_udp: u64,
    /// Client TCP/53 attempts.
    pub client_tcp_unsupported: u64,
    /// Queue backpressure drops.
    pub backpressure: u64,
    /// Non-fatal I/O errors.
    pub tun_io_errors: u64,
}

/// Result of waiting for TUN readability/writability plus the stop eventfd.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WaitOutcome {
    /// The TUN fd is ready for the requested direction.
    Ready,
    /// The stop eventfd was signaled.
    Woken,
    /// The poll timeout elapsed.
    Timeout,
}

/// Outcome of a single non-blocking TUN read.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReadPacket {
    /// Bytes read into the buffer.
    Packet(usize),
    /// `EAGAIN`/`EWOULDBLOCK`/interrupted; wait for readiness again.
    WouldBlock,
}

/// Outcome of a single non-blocking TUN write.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WritePacket {
    /// Bytes written.
    Written(usize),
    /// `EAGAIN`/`EWOULDBLOCK`/interrupted; wait writable and retry.
    WouldBlock,
}

/// TUN I/O error; `fatal` is true for `EBADF`/`ENODEV`-class failures.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TunIoError {
    /// Whether the engine must transition to Fatal.
    pub fatal: bool,
    /// Human-readable (redacted) error description.
    pub message: String,
}

impl TunIoError {
    /// Construct a fatal error.
    pub fn fatal(message: impl Into<String>) -> Self {
        Self {
            fatal: true,
            message: message.into(),
        }
    }

    /// Construct a transient error.
    pub fn transient(message: impl Into<String>) -> Self {
        Self {
            fatal: false,
            message: message.into(),
        }
    }
}

impl std::fmt::Display for TunIoError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.message)
    }
}

impl std::error::Error for TunIoError {}

/// Safe abstraction over the borrowed non-blocking TUN fd and stop eventfd.
///
/// Implemented in `aetherdns-ffi` with `poll`/`read`/`write` on raw fds and in
/// tests with in-memory queues. The borrowed TUN fd is never closed here.
pub trait PacketIo: Send + Sync {
    /// Poll for TUN readability or stop wakeup, with optional timeout.
    fn wait_readable(&self, timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError>;
    /// Poll for TUN writability or stop wakeup, with optional timeout.
    fn wait_writable(&self, timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError>;
    /// Non-blocking read of one packet.
    fn read_packet(&self, buf: &mut [u8]) -> Result<ReadPacket, TunIoError>;
    /// Non-blocking write of one packet.
    fn write_packet(&self, packet: &[u8]) -> Result<WritePacket, TunIoError>;
    /// Signal the stop eventfd to wake any poll.
    fn wake(&self);
    /// Clear the stop eventfd after wakeup.
    fn clear_wake(&self);
}

/// Wait helper used by the reader loop.
fn reader_loop(
    io: &dyn PacketIo,
    stop: &AtomicBool,
    counters: &TunCounters,
    inbound: &mpsc::Sender<ClientDatagram>,
    ipv6_enabled: bool,
    fatal: Option<&std::sync::mpsc::Sender<String>>,
) {
    let mut buf = vec![0u8; MAX_TUN_PACKET_SIZE];
    while !stop.load(Ordering::Relaxed) {
        match io.wait_readable(Some(Duration::from_millis(200))) {
            Ok(WaitOutcome::Woken) => {
                io.clear_wake();
                if stop.load(Ordering::Relaxed) {
                    break;
                }
            }
            Ok(WaitOutcome::Timeout) => {}
            Ok(WaitOutcome::Ready) => match io.read_packet(&mut buf) {
                Ok(ReadPacket::Packet(len)) => {
                    counters.packets_read.fetch_add(1, Ordering::Relaxed);
                    match parse_packet(&buf[..len], ipv6_enabled) {
                        Ok(datagram) => match inbound.try_send(datagram) {
                            Ok(()) => {}
                            Err(mpsc::error::TrySendError::Full(_)) => {
                                counters.backpressure.fetch_add(1, Ordering::Relaxed);
                            }
                            Err(mpsc::error::TrySendError::Closed(_)) => break,
                        },
                        Err(drop) => counters.record_drop(drop),
                    }
                }
                Ok(ReadPacket::WouldBlock) => {}
                Err(err) => {
                    counters.tun_io_errors.fetch_add(1, Ordering::Relaxed);
                    if err.fatal {
                        if let Some(sender) = fatal {
                            let _ = sender.send(format!("TUN_IO: {}", err.message));
                        }
                        break;
                    }
                }
            },
            Err(err) => {
                counters.tun_io_errors.fetch_add(1, Ordering::Relaxed);
                if err.fatal {
                    if let Some(sender) = fatal {
                        let _ = sender.send(format!("TUN_IO: {}", err.message));
                    }
                    break;
                }
            }
        }
    }
}

/// Spawn the dedicated reader thread. Uses `poll` on the TUN fd + stop
/// eventfd, never a blocking `read()`. Parse drops are counted; inbound queue
/// overflow increments `backpressure` and drops the new packet.
pub fn spawn_tun_reader(
    io: Arc<dyn PacketIo>,
    stop: Arc<AtomicBool>,
    counters: Arc<TunCounters>,
    inbound: mpsc::Sender<ClientDatagram>,
    ipv6_enabled: bool,
    fatal: Option<std::sync::mpsc::Sender<String>>,
    started: Option<Arc<AtomicBool>>,
) -> std::thread::JoinHandle<()> {
    std::thread::Builder::new()
        .name("aetherdns-tun-reader".to_string())
        .spawn(move || {
            if let Some(flag) = &started {
                flag.store(true, Ordering::Release);
            }
            reader_loop(
                io.as_ref(),
                stop.as_ref(),
                counters.as_ref(),
                &inbound,
                ipv6_enabled,
                fatal.as_ref(),
            );
        })
        .unwrap_or_else(|_| {
            // Thread spawn failure is reported via a thread that exits
            // immediately; the FFI layer verifies liveness and fails start.
            std::thread::spawn(|| {})
        })
}

fn writer_loop(
    io: &dyn PacketIo,
    stop: &AtomicBool,
    counters: &TunCounters,
    mut outbound: mpsc::Receiver<Vec<u8>>,
    fatal: Option<&std::sync::mpsc::Sender<String>>,
) {
    loop {
        if stop.load(Ordering::Relaxed) {
            break;
        }
        let packet = match outbound.try_recv() {
            Ok(packet) => packet,
            Err(mpsc::error::TryRecvError::Empty) => {
                std::thread::sleep(Duration::from_millis(10));
                continue;
            }
            Err(mpsc::error::TryRecvError::Disconnected) => break,
        };
        let mut written = false;
        loop {
            if stop.load(Ordering::Relaxed) {
                break;
            }
            match io.write_packet(&packet) {
                Ok(WritePacket::Written(n)) => {
                    if n == packet.len() {
                        counters.packets_written.fetch_add(1, Ordering::Relaxed);
                    } else {
                        counters.tun_io_errors.fetch_add(1, Ordering::Relaxed);
                    }
                    written = true;
                    break;
                }
                Ok(WritePacket::WouldBlock) => {
                    match io.wait_writable(Some(Duration::from_millis(200))) {
                        Ok(WaitOutcome::Ready) => {}
                        Ok(WaitOutcome::Woken) => {
                            io.clear_wake();
                            if stop.load(Ordering::Relaxed) {
                                break;
                            }
                        }
                        Ok(WaitOutcome::Timeout) => {}
                        Err(err) => {
                            counters.tun_io_errors.fetch_add(1, Ordering::Relaxed);
                            if err.fatal
                                && let Some(sender) = fatal
                            {
                                let _ = sender.send(format!("TUN_IO: {}", err.message));
                            }
                            break;
                        }
                    }
                }
                Err(err) => {
                    counters.tun_io_errors.fetch_add(1, Ordering::Relaxed);
                    if err.fatal {
                        if let Some(sender) = fatal {
                            let _ = sender.send(format!("TUN_IO: {}", err.message));
                        }
                        break;
                    }
                    break;
                }
            }
        }
        if !written && stop.load(Ordering::Relaxed) {
            break;
        }
    }
}

/// Spawn the dedicated writer thread draining the bounded outbound queue.
pub fn spawn_tun_writer(
    io: Arc<dyn PacketIo>,
    stop: Arc<AtomicBool>,
    counters: Arc<TunCounters>,
    outbound: mpsc::Receiver<Vec<u8>>,
    fatal: Option<std::sync::mpsc::Sender<String>>,
    started: Option<Arc<AtomicBool>>,
) -> std::thread::JoinHandle<()> {
    std::thread::Builder::new()
        .name("aetherdns-tun-writer".to_string())
        .spawn(move || {
            if let Some(flag) = &started {
                flag.store(true, Ordering::Release);
            }
            writer_loop(
                io.as_ref(),
                stop.as_ref(),
                counters.as_ref(),
                outbound,
                fatal.as_ref(),
            );
        })
        .unwrap_or_else(|_| std::thread::spawn(|| {}))
}

/// Build a simple IPv4 UDP packet for tests/fixtures.
pub fn build_test_ipv4_packet(
    src: Ipv4Addr,
    src_port: u16,
    dst: Ipv4Addr,
    dst_port: u16,
    payload: &[u8],
) -> Vec<u8> {
    let mut udp = Vec::with_capacity(8 + payload.len());
    udp.extend_from_slice(&src_port.to_be_bytes());
    udp.extend_from_slice(&dst_port.to_be_bytes());
    udp.extend_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
    udp.extend_from_slice(&[0, 0]);
    udp.extend_from_slice(payload);
    let total_len = 20 + udp.len();
    let mut packet = vec![0u8; total_len];
    packet[0] = 0x45;
    packet[2..4].copy_from_slice(&(total_len as u16).to_be_bytes());
    packet[6..8].copy_from_slice(&0x4000u16.to_be_bytes());
    packet[8] = 64;
    packet[9] = 17;
    packet[12..16].copy_from_slice(&src.octets());
    packet[16..20].copy_from_slice(&dst.octets());
    let checksum = ones_complement_checksum(&packet[..20]);
    packet[10..12].copy_from_slice(&checksum.to_be_bytes());
    let udp_checksum = udp_checksum_v4(src, dst, &udp);
    udp[6..8].copy_from_slice(&udp_checksum.to_be_bytes());
    packet[20..].copy_from_slice(&udp);
    packet
}

/// Build a simple IPv6 UDP packet for tests/fixtures.
pub fn build_test_ipv6_packet(
    src: Ipv6Addr,
    src_port: u16,
    dst: Ipv6Addr,
    dst_port: u16,
    payload: &[u8],
) -> Vec<u8> {
    let mut udp = Vec::with_capacity(8 + payload.len());
    udp.extend_from_slice(&src_port.to_be_bytes());
    udp.extend_from_slice(&dst_port.to_be_bytes());
    udp.extend_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
    udp.extend_from_slice(&[0, 0]);
    udp.extend_from_slice(payload);
    let mut packet = vec![0u8; 40 + udp.len()];
    packet[0] = 0x60;
    packet[4..6].copy_from_slice(&(udp.len() as u16).to_be_bytes());
    packet[6] = 17;
    packet[7] = 64;
    packet[8..24].copy_from_slice(&src.octets());
    packet[24..40].copy_from_slice(&dst.octets());
    let checksum = udp_checksum_v6(src, dst, &udp);
    udp[6..8].copy_from_slice(&checksum.to_be_bytes());
    packet[40..].copy_from_slice(&udp);
    packet
}

/// Compute the expected IPv4 UDP checksum for tests.
pub fn expected_udp_checksum_v4(src: Ipv4Addr, dst: Ipv4Addr, udp: &[u8]) -> u16 {
    let zeroed = zero_udp_checksum(udp);
    udp_checksum_v4(src, dst, &zeroed)
}

/// Compute the expected IPv6 UDP checksum for tests.
pub fn expected_udp_checksum_v6(src: Ipv6Addr, dst: Ipv6Addr, udp: &[u8]) -> u16 {
    let zeroed = zero_udp_checksum(udp);
    udp_checksum_v6(src, dst, &zeroed)
}

/// Convenience for tests: turn an `io::Error` into a `TunIoError`.
pub fn tun_io_error_from_io(err: &io::Error, fatal: bool) -> TunIoError {
    TunIoError {
        fatal,
        message: format!("{:?}", err.kind()),
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used, clippy::expect_used)]

    use super::*;
    use std::sync::atomic::AtomicBool;

    const CLIENT_V4: Ipv4Addr = Ipv4Addr::new(10, 111, 222, 1);

    fn v4_packet(payload: &[u8]) -> Vec<u8> {
        build_test_ipv4_packet(CLIENT_V4, 50000, VIRTUAL_DNS_IPV4, 53, payload)
    }

    fn v6_packet(payload: &[u8]) -> Vec<u8> {
        build_test_ipv6_packet(
            Ipv6Addr::new(0xfd00, 0, 0, 0, 0, 0, 0, 2),
            50000,
            VIRTUAL_DNS_IPV6,
            53,
            payload,
        )
    }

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

    #[test]
    fn ipv4_valid_packet_and_reply_roundtrip() {
        let payload = b"\x12\x34query";
        let packet = v4_packet(payload);
        let datagram = parse_packet(&packet, true).unwrap();
        assert_eq!(datagram.family, IpFamily::V4);
        assert_eq!(datagram.client_ip, IpAddr::V4(CLIENT_V4));
        assert_eq!(datagram.local_ip, IpAddr::V4(VIRTUAL_DNS_IPV4));
        assert_eq!(datagram.client_port, 50000);
        assert_eq!(datagram.local_port, 53);
        assert_eq!(datagram.payload, payload);

        let reply = build_reply(&datagram, b"answer").unwrap();
        assert_eq!(reply.len(), 20 + 8 + 6);
        assert_eq!(reply[0], 0x45);
        assert_eq!(reply[9], 17);
        assert_eq!(&reply[12..16], &VIRTUAL_DNS_IPV4.octets());
        assert_eq!(&reply[16..20], &CLIENT_V4.octets());
        assert_eq!(u16::from_be_bytes([reply[6], reply[7]]), 0x4000);
        // Header checksum verified over full header.
        assert_eq!(ones_complement_checksum(&reply[..20]), 0);
        // UDP checksum non-zero and verifies.
        let udp = &reply[20..];
        assert_ne!(u16::from_be_bytes([udp[6], udp[7]]), 0);
        assert_eq!(
            expected_udp_checksum_v4(VIRTUAL_DNS_IPV4, CLIENT_V4, udp),
            u16::from_be_bytes([udp[6], udp[7]])
        );
        assert_eq!(u16::from_be_bytes([udp[0], udp[1]]), 53);
        assert_eq!(u16::from_be_bytes([udp[2], udp[3]]), 50000);
        assert_eq!(&udp[8..], b"answer");
    }

    #[test]
    fn ipv4_options_accepted_and_reply_has_none() {
        let payload = b"data";
        // Rebuild with 24-byte header (IHL=6), 4 option bytes.
        let mut extended = vec![0u8; 24 + 8 + payload.len()];
        extended[0] = 0x46;
        extended[1] = 0;
        let total = extended.len() as u16;
        extended[2..4].copy_from_slice(&total.to_be_bytes());
        extended[6..8].copy_from_slice(&0x4000u16.to_be_bytes());
        extended[8] = 64;
        extended[9] = 17;
        extended[12..16].copy_from_slice(&CLIENT_V4.octets());
        extended[16..20].copy_from_slice(&VIRTUAL_DNS_IPV4.octets());
        // Options: NOP,NOP,NOP,NOP at 20..24.
        let hc = ones_complement_checksum(&extended[..24]);
        extended[10..12].copy_from_slice(&hc.to_be_bytes());
        extended[24..26].copy_from_slice(&50000u16.to_be_bytes());
        extended[26..28].copy_from_slice(&53u16.to_be_bytes());
        extended[28..30].copy_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
        extended[32..].copy_from_slice(payload);
        let checksum = udp_checksum_v4(
            CLIENT_V4,
            VIRTUAL_DNS_IPV4,
            &zero_udp_checksum(&extended[24..]),
        );
        extended[30..32].copy_from_slice(&checksum.to_be_bytes());
        let dg = parse_packet(&extended, true).unwrap();
        assert_eq!(dg.payload, payload);
        assert_eq!(dg.ip_header_len, 24);
        let reply = build_reply(&dg, b"ok").unwrap();
        assert_eq!(reply[0], 0x45);
    }

    #[test]
    fn ipv4_drops_malformed_fragment_destination_and_protocols() {
        // Short packet.
        assert_eq!(
            parse_packet(&[0x45], true).unwrap_err(),
            TunDrop::IpMalformed
        );
        // Wrong version.
        let mut bad = v4_packet(b"x");
        bad[0] = 0x55;
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
        // IHL < 5.
        let mut bad = v4_packet(b"x");
        bad[0] = 0x44;
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
        // Total length > captured.
        let mut bad = v4_packet(b"x");
        bad[2..4].copy_from_slice(&999u16.to_be_bytes());
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
        // Wrong destination.
        let mut bad = v4_packet(b"x");
        bad[16..20].copy_from_slice(&[8, 8, 8, 8]);
        assert_eq!(
            parse_packet(&bad, true).unwrap_err(),
            TunDrop::UnexpectedDestination
        );
        // Fragmented (MF=1).
        let mut bad = v4_packet(b"x");
        bad[6..8].copy_from_slice(&0x2000u16.to_be_bytes());
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpFragment);
        // Fragment offset != 0.
        let mut bad = v4_packet(b"x");
        bad[6..8].copy_from_slice(&0x0001u16.to_be_bytes());
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpFragment);
        // Non-UDP TCP/53.
        let mut bad = v4_packet(b"\x00\x35\x00\x00\x00\x00\x00\x00");
        bad[9] = 6;
        assert_eq!(
            parse_packet(&bad, true).unwrap_err(),
            TunDrop::NonUdp {
                client_tcp_53: true
            }
        );
        // Non-53 UDP.
        let mut bad = v4_packet(b"x");
        bad[22..24].copy_from_slice(&5353u16.to_be_bytes());
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::NonDns);
        // Source port zero.
        let mut bad = v4_packet(b"x");
        bad[20..22].copy_from_slice(&0u16.to_be_bytes());
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
    }

    #[test]
    fn ipv4_udp_checksum_zero_accepted_and_bad_checksum_rejected() {
        let mut packet = v4_packet(b"abc");
        packet[26] = 0;
        packet[27] = 0;
        let dg = parse_packet(&packet, true).unwrap();
        assert_eq!(dg.payload, b"abc");

        let mut packet = v4_packet(b"abc");
        packet[27] ^= 0xff;
        assert_eq!(
            parse_packet(&packet, true).unwrap_err(),
            TunDrop::IpMalformed
        );
    }

    #[test]
    fn ipv4_mtu_payload_boundaries_1472_accepted_1473_rejected() {
        let max = v4_packet(&vec![0u8; 1472]);
        assert_eq!(max.len(), 1500);
        assert_eq!(parse_packet(&max, true).unwrap().payload.len(), 1472);

        let too_big = v4_packet(&vec![0u8; 1473]);
        assert_eq!(too_big.len(), 1501);
        assert_eq!(
            parse_packet(&too_big, true).unwrap_err(),
            TunDrop::OversizeUdp
        );

        // With options the available payload shrinks.
        let dg = parse_packet(&v4_packet(&vec![0u8; 1472]), true).unwrap();
        let _ = dg;
    }

    #[test]
    fn ipv6_valid_packet_and_reply() {
        let payload = b"v6query";
        let packet = v6_packet(payload);
        let dg = parse_packet(&packet, true).unwrap();
        assert_eq!(dg.family, IpFamily::V6);
        assert_eq!(dg.payload, payload);
        let reply = build_reply(&dg, b"v6answer").unwrap();
        assert_eq!(reply.len(), 40 + 8 + 8);
        assert_eq!(reply[0] >> 4, 6);
        assert_eq!(reply[6], 17);
        assert_eq!(&reply[8..24], &VIRTUAL_DNS_IPV6.octets());
        assert_eq!(
            &reply[24..40],
            &Ipv6Addr::new(0xfd00, 0, 0, 0, 0, 0, 0, 2).octets()
        );
        let udp = &reply[40..];
        assert_ne!(u16::from_be_bytes([udp[6], udp[7]]), 0);
        assert_eq!(
            expected_udp_checksum_v6(
                VIRTUAL_DNS_IPV6,
                Ipv6Addr::new(0xfd00, 0, 0, 0, 0, 0, 0, 2),
                udp
            ),
            u16::from_be_bytes([udp[6], udp[7]])
        );
        assert_eq!(&udp[8..], b"v6answer");
    }

    #[test]
    fn ipv6_preserves_traffic_class_and_flow_label() {
        let mut packet = v6_packet(b"q");
        // version 6, traffic class 0xab, flow label 0x12345.
        let vtf: u32 = (6 << 28) | (0xab << 20) | 0x12345;
        packet[0..4].copy_from_slice(&vtf.to_be_bytes());
        let dg = parse_packet(&packet, true).unwrap();
        assert_eq!(dg.ipv6_traffic_class, 0xab);
        assert_eq!(dg.ipv6_flow_label, 0x12345);
        let reply = build_reply(&dg, b"a").unwrap();
        let reply_vtf = u32::from_be_bytes([reply[0], reply[1], reply[2], reply[3]]);
        assert_eq!(reply_vtf & 0x0fff_ffff, (0xab << 20) | 0x12345);
    }

    #[test]
    fn ipv6_disabled_drops_with_family_counter_and_ipv4_still_works() {
        let packet = v6_packet(b"q");
        assert_eq!(
            parse_packet(&packet, false).unwrap_err(),
            TunDrop::IpFamilyDisabled
        );
        assert!(parse_packet(&v4_packet(b"q"), false).is_ok());
    }

    #[test]
    fn ipv6_errors_and_fragments() {
        // Payload length mismatch.
        let mut bad = v6_packet(b"q");
        bad[5] = bad[5].wrapping_add(1);
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
        // Destination mismatch.
        let mut bad = v6_packet(b"q");
        bad[39] = 9;
        assert_eq!(
            parse_packet(&bad, true).unwrap_err(),
            TunDrop::UnexpectedDestination
        );
        // Fragment header.
        let mut bad = v6_packet(b"q");
        bad[6] = 44;
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpFragment);
        // AH header.
        let mut bad = v6_packet(b"q");
        bad[6] = 51;
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
        // ESP header.
        let mut bad = v6_packet(b"q");
        bad[6] = 50;
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
        // UDP checksum zero is illegal.
        let mut bad = v6_packet(b"q");
        bad[46] = 0;
        bad[47] = 0;
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
        // Bad checksum.
        let mut bad = v6_packet(b"q");
        bad[47] ^= 0xff;
        assert_eq!(parse_packet(&bad, true).unwrap_err(), TunDrop::IpMalformed);
    }

    fn ipv6_with_extensions(payload: &[u8], ext_headers: &[u8]) -> Vec<u8> {
        let client = Ipv6Addr::new(0xfd00, 0, 0, 0, 0, 0, 0, 2);
        let src_port = 50000u16;
        let mut udp = Vec::new();
        udp.extend_from_slice(&src_port.to_be_bytes());
        udp.extend_from_slice(&53u16.to_be_bytes());
        udp.extend_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
        udp.extend_from_slice(&[0, 0]);
        udp.extend_from_slice(payload);
        let checksum = udp_checksum_v6(client, VIRTUAL_DNS_IPV6, &zero_udp_checksum(&udp));
        udp[6..8].copy_from_slice(&checksum.to_be_bytes());

        let ext_len = ext_headers.len() * 8;
        let payload_len = ext_len + udp.len();
        let mut packet = vec![0u8; 40 + payload_len];
        packet[0] = 0x60;
        packet[4..6].copy_from_slice(&(payload_len as u16).to_be_bytes());
        packet[6] = if ext_headers.is_empty() {
            17
        } else {
            ext_headers[0]
        };
        packet[7] = 64;
        packet[8..24].copy_from_slice(&client.octets());
        packet[24..40].copy_from_slice(&VIRTUAL_DNS_IPV6.octets());
        for (i, kind) in ext_headers.iter().enumerate() {
            let base = 40 + i * 8;
            packet[base] = if i + 1 < ext_headers.len() {
                ext_headers[i + 1]
            } else {
                17
            };
            packet[base + 1] = 0; // 8-byte ext header
            packet[base + 2..base + 8].copy_from_slice(&[0; 6]);
            let _ = kind;
        }
        packet[40 + ext_len..].copy_from_slice(&udp);
        packet
    }

    #[test]
    fn ipv6_extension_chain_accepted_and_reduces_available_payload() {
        // One Hop-by-Hop + one Destination Options header.
        let packet = ipv6_with_extensions(b"hello", &[0, 60]);
        let dg = parse_packet(&packet, true).unwrap();
        assert_eq!(dg.payload, b"hello");
        assert_eq!(dg.ip_header_len, 56);
        // 1500 - 56 - 8 = 1436.
        let max = ipv6_with_extensions(&vec![0u8; 1436], &[0, 60]);
        assert!(parse_packet(&max, true).is_ok());
        let too_big = ipv6_with_extensions(&vec![0u8; 1437], &[0, 60]);
        assert_eq!(
            parse_packet(&too_big, true).unwrap_err(),
            TunDrop::OversizeUdp
        );
        // Nine extension headers exceeds the hard limit.
        let too_many = ipv6_with_extensions(b"x", &[60; 9]);
        assert_eq!(
            parse_packet(&too_many, true).unwrap_err(),
            TunDrop::IpMalformed
        );
    }

    #[test]
    fn ipv6_mtu_boundaries_1452_accepted_1453_rejected() {
        let max = v6_packet(&vec![0u8; 1452]);
        assert_eq!(max.len(), 1500);
        assert_eq!(parse_packet(&max, true).unwrap().payload.len(), 1452);
        let too_big = v6_packet(&vec![0u8; 1453]);
        assert_eq!(too_big.len(), 1501);
        assert_eq!(
            parse_packet(&too_big, true).unwrap_err(),
            TunDrop::OversizeUdp
        );
    }

    #[test]
    fn reply_rejects_oversize_payloads_and_total_packets_above_mtu() {
        let dg = parse_packet(&v4_packet(b"q"), true).unwrap();
        assert!(build_reply(&dg, &vec![0u8; 1472]).is_ok());
        assert_eq!(
            build_reply(&dg, &vec![0u8; 1473]).unwrap_err(),
            ReplyError::TooLarge
        );
        let dg6 = parse_packet(&v6_packet(b"q"), true).unwrap();
        assert!(build_reply(&dg6, &vec![0u8; 1452]).is_ok());
        assert_eq!(
            build_reply(&dg6, &vec![0u8; 1453]).unwrap_err(),
            ReplyError::TooLarge
        );
    }

    #[test]
    fn counters_record_each_drop_reason() {
        let counters = TunCounters::default();
        counters.record_drop(TunDrop::IpMalformed);
        counters.record_drop(TunDrop::IpFragment);
        counters.record_drop(TunDrop::NonUdp {
            client_tcp_53: true,
        });
        counters.record_drop(TunDrop::NonUdp {
            client_tcp_53: false,
        });
        counters.record_drop(TunDrop::NonDns);
        counters.record_drop(TunDrop::UnexpectedDestination);
        counters.record_drop(TunDrop::IpFamilyDisabled);
        counters.record_drop(TunDrop::OversizeUdp);
        let snap = counters.snapshot();
        assert_eq!(snap.ip_malformed, 1);
        assert_eq!(snap.ip_fragment, 1);
        assert_eq!(snap.non_udp, 2);
        assert_eq!(snap.client_tcp_unsupported, 1);
        assert_eq!(snap.non_dns, 1);
        assert_eq!(snap.unexpected_destination, 1);
        assert_eq!(snap.ip_family_disabled, 1);
        assert_eq!(snap.oversize_udp, 1);
    }

    struct FakeIo {
        stop: Arc<AtomicBool>,
    }

    impl PacketIo for FakeIo {
        fn wait_readable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
            if self.stop.load(Ordering::Relaxed) {
                Ok(WaitOutcome::Woken)
            } else {
                Ok(WaitOutcome::Timeout)
            }
        }
        fn wait_writable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
            Ok(WaitOutcome::Ready)
        }
        fn read_packet(&self, _buf: &mut [u8]) -> Result<ReadPacket, TunIoError> {
            Ok(ReadPacket::WouldBlock)
        }
        fn write_packet(&self, packet: &[u8]) -> Result<WritePacket, TunIoError> {
            Ok(WritePacket::Written(packet.len()))
        }
        fn wake(&self) {
            self.stop.store(true, Ordering::Relaxed);
        }
        fn clear_wake(&self) {}
    }

    #[test]
    fn reader_exits_promptly_on_stop_flag() {
        let stop = Arc::new(AtomicBool::new(false));
        let io: Arc<dyn PacketIo> = Arc::new(FakeIo { stop: stop.clone() });
        let counters = Arc::new(TunCounters::default());
        let (tx, _rx) = mpsc::channel(4);
        stop.store(true, Ordering::Relaxed);
        let start = std::time::Instant::now();
        let handle = spawn_tun_reader(io, stop, counters, tx, true, None, None);
        handle.join().unwrap();
        assert!(start.elapsed() < Duration::from_secs(2));
    }

    struct QueueIo {
        packets: std::sync::Mutex<std::collections::VecDeque<Vec<u8>>>,
        stop: Arc<AtomicBool>,
    }

    impl PacketIo for QueueIo {
        fn wait_readable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
            let empty = self
                .packets
                .lock()
                .map(|guard| guard.is_empty())
                .unwrap_or(true);
            if empty {
                self.stop.store(true, Ordering::SeqCst);
                Ok(WaitOutcome::Woken)
            } else {
                Ok(WaitOutcome::Ready)
            }
        }
        fn wait_writable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
            Ok(WaitOutcome::Ready)
        }
        fn read_packet(&self, buf: &mut [u8]) -> Result<ReadPacket, TunIoError> {
            let next = self
                .packets
                .lock()
                .ok()
                .and_then(|mut guard| guard.pop_front());
            if let Some(packet) = next {
                let len = packet.len().min(buf.len());
                buf[..len].copy_from_slice(&packet[..len]);
                Ok(ReadPacket::Packet(len))
            } else {
                Ok(ReadPacket::WouldBlock)
            }
        }
        fn write_packet(&self, packet: &[u8]) -> Result<WritePacket, TunIoError> {
            Ok(WritePacket::Written(packet.len()))
        }
        fn wake(&self) {
            self.stop.store(true, Ordering::SeqCst);
        }
        fn clear_wake(&self) {}
    }

    #[test]
    fn reader_counts_backpressure_when_inbound_queue_is_full() {
        let stop = Arc::new(AtomicBool::new(false));
        let mut packets = std::collections::VecDeque::new();
        for i in 0..8u8 {
            packets.push_back(v4_packet(&[i, 1, 2, 3]));
        }
        let io: Arc<dyn PacketIo> = Arc::new(QueueIo {
            packets: std::sync::Mutex::new(packets),
            stop: stop.clone(),
        });
        let counters = Arc::new(TunCounters::default());
        let (tx, mut rx) = mpsc::channel(1);
        let handle = spawn_tun_reader(io, stop, counters.clone(), tx, true, None, None);
        handle.join().unwrap();
        let snap = counters.snapshot();
        assert_eq!(snap.packets_read, 8);
        assert_eq!(snap.backpressure, 7);
        assert_eq!(snap.ip_malformed, 0);
        assert!(rx.try_recv().is_ok());
        assert!(rx.try_recv().is_err());
    }

    struct WouldBlockWakeIo {
        stop: Arc<AtomicBool>,
        first: AtomicBool,
    }

    impl PacketIo for WouldBlockWakeIo {
        fn wait_readable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
            if self.stop.load(Ordering::Acquire) {
                return Ok(WaitOutcome::Woken);
            }
            if !self.first.swap(true, Ordering::AcqRel) {
                return Ok(WaitOutcome::Ready);
            }
            std::thread::sleep(Duration::from_millis(5));
            Ok(WaitOutcome::Timeout)
        }
        fn wait_writable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
            Ok(WaitOutcome::Woken)
        }
        fn read_packet(&self, _buf: &mut [u8]) -> Result<ReadPacket, TunIoError> {
            Ok(ReadPacket::WouldBlock)
        }
        fn write_packet(&self, packet: &[u8]) -> Result<WritePacket, TunIoError> {
            Ok(WritePacket::Written(packet.len()))
        }
        fn wake(&self) {
            self.stop.store(true, Ordering::SeqCst);
        }
        fn clear_wake(&self) {}
    }

    #[test]
    fn reader_handles_eagain_and_wakes_on_stop_within_budget() {
        let stop = Arc::new(AtomicBool::new(false));
        let io: Arc<dyn PacketIo> = Arc::new(WouldBlockWakeIo {
            stop: stop.clone(),
            first: AtomicBool::new(false),
        });
        let counters = Arc::new(TunCounters::default());
        let (tx, _rx) = mpsc::channel(4);
        let start = std::time::Instant::now();
        let handle = spawn_tun_reader(io, stop.clone(), counters.clone(), tx, true, None, None);
        std::thread::sleep(Duration::from_millis(30));
        stop.store(true, Ordering::SeqCst);
        handle.join().unwrap();
        assert!(start.elapsed() < Duration::from_secs(2));
        let snap = counters.snapshot();
        assert_eq!(snap.packets_read, 0);
        assert_eq!(snap.ip_malformed, 0);
    }

    struct WriterIo {
        packets: std::sync::Mutex<Vec<Vec<u8>>>,
        stop: Arc<AtomicBool>,
    }

    impl PacketIo for WriterIo {
        fn wait_readable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
            Ok(WaitOutcome::Timeout)
        }
        fn wait_writable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
            Ok(WaitOutcome::Ready)
        }
        fn read_packet(&self, _buf: &mut [u8]) -> Result<ReadPacket, TunIoError> {
            Ok(ReadPacket::WouldBlock)
        }
        fn write_packet(&self, packet: &[u8]) -> Result<WritePacket, TunIoError> {
            if let Ok(mut guard) = self.packets.lock() {
                guard.push(packet.to_vec());
            }
            Ok(WritePacket::Written(packet.len()))
        }
        fn wake(&self) {
            self.stop.store(true, Ordering::SeqCst);
        }
        fn clear_wake(&self) {}
    }

    #[test]
    fn writer_drains_bounded_queue_and_stops_promptly() {
        let stop = Arc::new(AtomicBool::new(false));
        let io: Arc<dyn PacketIo> = Arc::new(WriterIo {
            packets: std::sync::Mutex::new(Vec::new()),
            stop: stop.clone(),
        });
        let counters = Arc::new(TunCounters::default());
        let (tx, rx) = mpsc::channel(8);
        tx.try_send(vec![1, 2, 3]).unwrap();
        tx.try_send(vec![4, 5]).unwrap();
        drop(tx);
        let handle = spawn_tun_writer(io.clone(), stop, counters.clone(), rx, None, None);
        handle.join().unwrap();
        assert_eq!(counters.packets_written.load(Ordering::Relaxed), 2);
        let io_ref = io.as_ref() as *const dyn PacketIo;
        let _ = io_ref;
        // Stop flag is not required for writer exit when the channel disconnects.
        assert!(counters.snapshot().tun_io_errors == 0);
    }
}
