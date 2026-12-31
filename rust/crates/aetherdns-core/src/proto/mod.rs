//! DNS wire codec module boundary (data-plane implementation lands in M2+).
//!
//! M0 freezes the message size limits and keeps this module pure (no I/O).

/// Maximum DNS message size carried over UDP.
pub const MAX_UDP_DNS_MESSAGE: usize = 4096;
/// DNS header size in bytes.
pub const DNS_HEADER_LEN: usize = 12;
/// EDNS0 UDP payload size advertised upstream.
pub const UPSTREAM_EDNS_PAYLOAD: u16 = 1232;
