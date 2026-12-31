//! Engine configuration schema 1 (frozen M0 contract).

use std::collections::HashSet;
use std::net::{IpAddr, Ipv6Addr};

use serde::{Deserialize, Serialize};

/// Maximum accepted config JSON size (bytes).
pub const MAX_CONFIG_BYTES: usize = 64 * 1024;
/// Maximum number of fallback resolvers.
pub const MAX_FALLBACKS: usize = 4;
/// Maximum number of addresses per resolver.
pub const MAX_ADDRESSES_PER_RESOLVER: usize = 8;
/// Maximum DoH path length.
pub const MAX_DOH_PATH_LEN: usize = 2048;

/// Path-qualified config validation error. The message never contains secrets.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
#[error("{path}: {message}")]
pub struct ConfigError {
    /// Field path such as `primary.addresses[0]`.
    pub path: String,
    /// Human-readable reason.
    pub message: String,
}

impl ConfigError {
    fn new(path: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            path: path.into(),
            message: message.into(),
        }
    }
}

fn default_true() -> bool {
    true
}

/// Supported resolver protocols. DoQ/DoH3/GET are intentionally absent.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum DnsProtocol {
    /// Plain UDP DNS.
    PlainUdp,
    /// DNS over TLS.
    Dot,
    /// DNS over HTTPS (HTTP/2 POST only).
    Doh,
}

impl DnsProtocol {
    /// Default port for the protocol.
    pub const fn default_port(&self) -> u16 {
        match self {
            Self::PlainUdp => 53,
            Self::Dot => 853,
            Self::Doh => 443,
        }
    }

    /// Canonical wire name.
    pub const fn as_str(&self) -> &'static str {
        match self {
            Self::PlainUdp => "PLAIN_UDP",
            Self::Dot => "DOT",
            Self::Doh => "DOH",
        }
    }
}

/// Resolver entry in the engine config.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ResolverConfig {
    /// Resolver identifier `[a-z0-9._-]{1,64}`, unique within the config.
    pub id: String,
    /// Resolver protocol.
    pub protocol: DnsProtocol,
    /// Hostname or IP literal (required for DOT/DOH, absent for PLAIN_UDP).
    #[serde(default)]
    pub host: Option<String>,
    /// Port override; defaults to 53/853/443 by protocol.
    #[serde(default)]
    pub port: Option<u16>,
    /// DoH path (DOH only; starts with `/`, no fragment, <= 2048).
    #[serde(default)]
    pub doh_path: Option<String>,
    /// Upstream/bootstrap addresses (1..8 effective addresses).
    #[serde(default)]
    pub addresses: Vec<String>,
    /// Permit RFC1918/ULA addresses for protected upstream sockets only.
    #[serde(default)]
    pub local_resolver: bool,
}

/// Root engine configuration.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct EngineConfig {
    /// Schema version; must be 1.
    pub schema: u32,
    /// Enable IPv6 interception; defaults to true.
    #[serde(default = "default_true")]
    pub ipv6: bool,
    /// Primary resolver.
    pub primary: ResolverConfig,
    /// Ordered fallback resolvers (0..4).
    #[serde(default)]
    pub fallbacks: Vec<ResolverConfig>,
}

impl ResolverConfig {
    /// Effective port for this resolver (protocol default when omitted).
    pub fn effective_port(&self) -> u16 {
        self.port.unwrap_or_else(|| self.protocol.default_port())
    }

    /// Effective addresses, defaulting to an IP-literal host for DOT/DOH.
    pub fn effective_addresses(&self) -> Result<Vec<IpAddr>, ConfigError> {
        let mut parsed = Vec::with_capacity(self.addresses.len());
        for (index, raw) in self.addresses.iter().enumerate() {
            let addr = raw.parse::<IpAddr>().map_err(|_| {
                ConfigError::new(
                    format!("addresses[{index}]"),
                    format!("invalid IP address: {raw}"),
                )
            })?;
            parsed.push(addr);
        }
        if parsed.is_empty()
            && self.protocol != DnsProtocol::PlainUdp
            && let Some(host) = self.host.as_deref()
            && let Ok(host_ip) = host.parse::<IpAddr>()
        {
            parsed.push(host_ip);
        }
        Ok(parsed)
    }
}

impl EngineConfig {
    /// Parse JSON and validate all schema/semantic rules.
    pub fn parse(json: &str) -> Result<Self, ConfigError> {
        if json.len() > MAX_CONFIG_BYTES {
            return Err(ConfigError::new(
                "config",
                format!("config exceeds {MAX_CONFIG_BYTES} bytes"),
            ));
        }
        let config: Self = serde_json::from_str(json)
            .map_err(|err| ConfigError::new("config", format!("invalid JSON/schema: {err}")))?;
        config.validate()?;
        Ok(config)
    }

    /// Validate semantic rules on an already deserialized config.
    pub fn validate(&self) -> Result<(), ConfigError> {
        if self.schema != 1 {
            return Err(ConfigError::new(
                "schema",
                format!("unsupported schema {}; expected 1", self.schema),
            ));
        }
        if self.fallbacks.len() > MAX_FALLBACKS {
            return Err(ConfigError::new(
                "fallbacks",
                format!("at most {MAX_FALLBACKS} fallbacks are allowed"),
            ));
        }

        let mut ids = HashSet::with_capacity(self.fallbacks.len() + 1);
        validate_resolver("primary", &self.primary, self.ipv6, &mut ids)?;
        for (index, fallback) in self.fallbacks.iter().enumerate() {
            validate_resolver(
                &format!("fallbacks[{index}]"),
                fallback,
                self.ipv6,
                &mut ids,
            )?;
        }
        Ok(())
    }
}

fn validate_resolver(
    path: &str,
    resolver: &ResolverConfig,
    ipv6_enabled: bool,
    ids: &mut HashSet<String>,
) -> Result<(), ConfigError> {
    if resolver.id.is_empty() || resolver.id.len() > 64 {
        return Err(ConfigError::new(
            format!("{path}.id"),
            "id must be 1..64 characters",
        ));
    }
    if !resolver
        .id
        .bytes()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'.' | b'_' | b'-'))
    {
        return Err(ConfigError::new(
            format!("{path}.id"),
            "id must match [a-z0-9._-]{1,64}",
        ));
    }
    if !ids.insert(resolver.id.clone()) {
        return Err(ConfigError::new(
            format!("{path}.id"),
            format!("duplicate resolver id: {}", resolver.id),
        ));
    }

    if resolver.port == Some(0) {
        return Err(ConfigError::new(
            format!("{path}.port"),
            "port must be 1..65535",
        ));
    }

    match resolver.protocol {
        DnsProtocol::PlainUdp => {
            if resolver.host.is_some() {
                return Err(ConfigError::new(
                    format!("{path}.host"),
                    "host is not allowed for PLAIN_UDP",
                ));
            }
            if resolver.doh_path.is_some() {
                return Err(ConfigError::new(
                    format!("{path}.dohPath"),
                    "dohPath is not allowed for PLAIN_UDP",
                ));
            }
        }
        DnsProtocol::Dot => {
            validate_host(path, resolver.host.as_deref())?;
            if resolver.doh_path.is_some() {
                return Err(ConfigError::new(
                    format!("{path}.dohPath"),
                    "dohPath is not allowed for DOT",
                ));
            }
        }
        DnsProtocol::Doh => {
            validate_host(path, resolver.host.as_deref())?;
            validate_doh_path(path, resolver.doh_path.as_deref())?;
        }
    }

    let addresses = resolver
        .effective_addresses()
        .map_err(|err| ConfigError::new(format!("{path}.{}", err.path), err.message))?;
    if addresses.is_empty() {
        return Err(ConfigError::new(
            format!("{path}.addresses"),
            "at least one address is required",
        ));
    }
    if addresses.len() > MAX_ADDRESSES_PER_RESOLVER {
        return Err(ConfigError::new(
            format!("{path}.addresses"),
            format!("at most {MAX_ADDRESSES_PER_RESOLVER} addresses are allowed"),
        ));
    }

    for (index, address) in addresses.iter().enumerate() {
        validate_address(
            &format!("{path}.addresses[{index}]"),
            *address,
            resolver.local_resolver,
        )
        .map_err(|err| ConfigError::new(format!("{path}.{}", err.path), err.message))?;
    }

    if !ipv6_enabled && !addresses.iter().any(IpAddr::is_ipv4) {
        return Err(ConfigError::new(
            format!("{path}.addresses"),
            "at least one IPv4 address is required when ipv6=false",
        ));
    }

    Ok(())
}

fn validate_host(path: &str, host: Option<&str>) -> Result<(), ConfigError> {
    let Some(host) = host else {
        return Err(ConfigError::new(
            format!("{path}.host"),
            "host is required for DOT/DOH",
        ));
    };
    if host.is_empty() || host.len() > 253 {
        return Err(ConfigError::new(
            format!("{path}.host"),
            "host must be 1..253 characters",
        ));
    }
    if host.parse::<IpAddr>().is_ok() {
        return Ok(());
    }
    if host.starts_with('.') || host.ends_with('.') {
        return Err(ConfigError::new(format!("{path}.host"), "invalid hostname"));
    }
    for label in host.split('.') {
        if label.is_empty()
            || label.len() > 63
            || label.starts_with('-')
            || label.ends_with('-')
            || !label
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        {
            return Err(ConfigError::new(
                format!("{path}.host"),
                "host must be an IP literal or ASCII/punycode hostname",
            ));
        }
    }
    Ok(())
}

fn validate_doh_path(path: &str, doh_path: Option<&str>) -> Result<(), ConfigError> {
    let Some(doh_path) = doh_path else {
        return Err(ConfigError::new(
            format!("{path}.dohPath"),
            "dohPath is required for DOH",
        ));
    };
    if doh_path.is_empty() || doh_path.len() > MAX_DOH_PATH_LEN {
        return Err(ConfigError::new(
            format!("{path}.dohPath"),
            format!("dohPath must be 1..{MAX_DOH_PATH_LEN} characters"),
        ));
    }
    if !doh_path.starts_with('/') {
        return Err(ConfigError::new(
            format!("{path}.dohPath"),
            "dohPath must start with '/'",
        ));
    }
    if doh_path.contains('#') || doh_path.chars().any(char::is_whitespace) {
        return Err(ConfigError::new(
            format!("{path}.dohPath"),
            "dohPath must not contain a fragment or whitespace",
        ));
    }
    Ok(())
}

fn validate_address(path: &str, address: IpAddr, local_resolver: bool) -> Result<(), ConfigError> {
    if address.is_unspecified() || address.is_multicast() {
        return Err(ConfigError::new(
            path,
            "address is not a unicast host address",
        ));
    }
    match address {
        IpAddr::V4(v4) => {
            if v4.is_loopback() || v4.is_link_local() || v4.is_broadcast() {
                return Err(ConfigError::new(path, "disallowed IPv4 address"));
            }
            if v4.is_private() && !local_resolver {
                return Err(ConfigError::new(
                    path,
                    "private IPv4 address requires localResolver=true",
                ));
            }
        }
        IpAddr::V6(v6) => {
            if v6.to_ipv4().is_some() {
                return Err(ConfigError::new(
                    path,
                    "IPv4-mapped/compatible IPv6 addresses are not allowed",
                ));
            }
            if v6.is_loopback() || is_ipv6_link_local(v6) {
                return Err(ConfigError::new(path, "disallowed IPv6 address"));
            }
            if is_ipv6_unique_local(v6) && !local_resolver {
                return Err(ConfigError::new(
                    path,
                    "ULA IPv6 address requires localResolver=true",
                ));
            }
        }
    }
    Ok(())
}

fn is_ipv6_link_local(addr: Ipv6Addr) -> bool {
    (addr.segments()[0] & 0xffc0) == 0xfe80
}

fn is_ipv6_unique_local(addr: Ipv6Addr) -> bool {
    (addr.segments()[0] & 0xfe00) == 0xfc00
}

#[cfg(test)]
mod tests {
    use super::*;

    const VALID_DOH: &str = r#"{
      "schema": 1,
      "ipv6": true,
      "primary": {
        "id": "cloudflare-doh",
        "protocol": "DOH",
        "host": "cloudflare-dns.com",
        "port": 443,
        "dohPath": "/dns-query",
        "addresses": ["1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"]
      },
      "fallbacks": []
    }"#;

    #[test]
    fn accepts_documented_example_and_defaults() {
        let config = EngineConfig::parse(VALID_DOH).expect("valid example");
        assert_eq!(config.schema, 1);
        assert!(config.ipv6);
        assert_eq!(config.primary.effective_port(), 443);
        assert_eq!(config.fallbacks.len(), 0);
        assert_eq!(config.primary.effective_addresses().unwrap().len(), 3);
    }

    #[test]
    fn defaults_ipv6_and_fallbacks() {
        let json =
            r#"{"schema":1,"primary":{"id":"udp","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]}}"#;
        let config = EngineConfig::parse(json).expect("defaults");
        assert!(config.ipv6);
        assert!(config.fallbacks.is_empty());
        assert_eq!(config.primary.effective_port(), 53);
    }

    #[test]
    fn rejects_unknown_fields() {
        let json = r#"{"schema":1,"primary":{"id":"udp","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]},"routingMode":"STRICT"}"#;
        let err = EngineConfig::parse(json).unwrap_err();
        assert!(err.message.contains("unknown field"), "{}", err.message);
    }

    #[test]
    fn rejects_wrong_schema() {
        let json =
            r#"{"schema":2,"primary":{"id":"udp","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]}}"#;
        let err = EngineConfig::parse(json).unwrap_err();
        assert_eq!(err.path, "schema");
    }

    #[test]
    fn rejects_ipv6_only_when_ipv6_disabled() {
        let json = r#"{"schema":1,"ipv6":false,"primary":{"id":"v6","protocol":"PLAIN_UDP","addresses":["2606:4700:4700::1111"]}}"#;
        let err = EngineConfig::parse(json).unwrap_err();
        assert!(err.message.contains("IPv4"), "{}", err.message);
    }

    #[test]
    fn accepts_ipv4_alongside_ipv6_when_ipv6_disabled() {
        let json = r#"{"schema":1,"ipv6":false,"primary":{"id":"dual","protocol":"PLAIN_UDP","addresses":["1.1.1.1","2606:4700:4700::1111"]}}"#;
        EngineConfig::parse(json).expect("ipv4 present");
    }

    #[test]
    fn rejects_too_many_fallbacks_and_duplicate_ids() {
        let fallback = r#"{"id":"f","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]}"#;
        let json = format!(
            r#"{{"schema":1,"primary":{{"id":"p","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]}},"fallbacks":[{fallback},{fallback},{fallback},{fallback},{fallback}]}}"#
        );
        let err = EngineConfig::parse(&json).unwrap_err();
        assert_eq!(err.path, "fallbacks");

        let json = format!(
            r#"{{"schema":1,"primary":{{"id":"same","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]}},"fallbacks":[{{"id":"same","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]}}]}}"#
        );
        let err = EngineConfig::parse(&json).unwrap_err();
        assert!(err.message.contains("duplicate"), "{}", err.message);
    }

    #[test]
    fn address_count_and_policy() {
        let empty = r#"{"schema":1,"primary":{"id":"p","protocol":"PLAIN_UDP"}}"#;
        assert!(EngineConfig::parse(empty).is_err());

        let too_many = r#"{"schema":1,"primary":{"id":"p","protocol":"PLAIN_UDP","addresses":["1.1.1.1","1.1.1.1","1.1.1.1","1.1.1.1","1.1.1.1","1.1.1.1","1.1.1.1","1.1.1.1","1.1.1.1"]}}"#;
        assert!(EngineConfig::parse(too_many).is_err());

        let private = r#"{"schema":1,"primary":{"id":"p","protocol":"PLAIN_UDP","addresses":["192.168.1.1"]}}"#;
        assert!(EngineConfig::parse(private).is_err());

        let private_allowed = r#"{"schema":1,"primary":{"id":"p","protocol":"PLAIN_UDP","addresses":["192.168.1.53"],"localResolver":true}}"#;
        EngineConfig::parse(private_allowed).expect("local resolver allowed");

        for bad in [
            "127.0.0.1",
            "0.0.0.0",
            "169.254.1.1",
            "224.0.0.1",
            "255.255.255.255",
            "::1",
            "fe80::1",
            "fc00::1",
            "ff02::1",
            "::ffff:1.1.1.1",
            "::ffff:7f00:1",
        ] {
            let json = format!(
                r#"{{"schema":1,"primary":{{"id":"p","protocol":"PLAIN_UDP","addresses":["{bad}"]}}}}"#
            );
            assert!(EngineConfig::parse(&json).is_err(), "should reject {bad}");
        }

        let ula_local = r#"{"schema":1,"primary":{"id":"p","protocol":"PLAIN_UDP","addresses":["fd00::1"],"localResolver":true},"ipv6":true}"#;
        // fd00::1 is in the fd00::/8 ULA range; localResolver permits it.
        EngineConfig::parse(ula_local).expect("ULA allowed with localResolver");
    }

    #[test]
    fn protocol_specific_fields() {
        let udp_with_host = r#"{"schema":1,"primary":{"id":"p","protocol":"PLAIN_UDP","host":"example.com","addresses":["1.1.1.1"]}}"#;
        assert!(EngineConfig::parse(udp_with_host).is_err());

        let dot_without_host =
            r#"{"schema":1,"primary":{"id":"p","protocol":"DOT","addresses":["1.1.1.1"]}}"#;
        assert!(EngineConfig::parse(dot_without_host).is_err());

        let dot = r#"{"schema":1,"primary":{"id":"p","protocol":"DOT","host":"one.one.one.one","addresses":["1.1.1.1"]}}"#;
        let config = EngineConfig::parse(dot).expect("dot valid");
        assert_eq!(config.primary.effective_port(), 853);

        let dot_ip_literal =
            r#"{"schema":1,"primary":{"id":"p","protocol":"DOT","host":"1.1.1.1"}}"#;
        EngineConfig::parse(dot_ip_literal).expect("host IP literal supplies address");

        let doh_bad_path = r#"{"schema":1,"primary":{"id":"p","protocol":"DOH","host":"example.com","dohPath":"dns-query","addresses":["1.1.1.1"]}}"#;
        assert!(EngineConfig::parse(doh_bad_path).is_err());

        let doh_fragment = r#"{"schema":1,"primary":{"id":"p","protocol":"DOH","host":"example.com","dohPath":"/dns-query#x","addresses":["1.1.1.1"]}}"#;
        assert!(EngineConfig::parse(doh_fragment).is_err());
    }

    #[test]
    fn rejects_oversized_config() {
        let padding = " ".repeat(MAX_CONFIG_BYTES + 1);
        assert!(EngineConfig::parse(&padding).is_err());
    }
}
