//! DNS wire codec with strict M2 policy (queries, validation, shaping).
//!
//! This module is pure (no I/O). It implements the accepted DNS subset with
//! explicit bounds, bounded compression-pointer walking, and no panics on
//! untrusted input.

/// Maximum DNS message size carried over UDP/upstream receive buffer.
pub const MAX_UDP_DNS_MESSAGE: usize = 4096;
/// DNS header size in bytes.
pub const DNS_HEADER_LEN: usize = 12;
/// EDNS0 UDP payload size advertised upstream.
pub const UPSTREAM_EDNS_PAYLOAD: u16 = 1232;
/// Maximum DNS name length in wire form.
pub const MAX_NAME_LEN: usize = 255;
/// Maximum label length.
pub const MAX_LABEL_LEN: usize = 63;
/// Maximum compression pointers followed while parsing one name.
pub const MAX_COMPRESSION_POINTERS: usize = 64;

/// DNS resource record type: OPT pseudo-RR.
pub const TYPE_OPT: u16 = 41;
/// DNS resource record type: SIG (includes SIG(0)).
pub const TYPE_SIG: u16 = 24;
/// DNS resource record type: TKEY.
pub const TYPE_TKEY: u16 = 249;
/// DNS resource record type: TSIG.
pub const TYPE_TSIG: u16 = 250;

/// DNS response codes used by this module.
pub mod rcode {
    /// No error.
    pub const NOERROR: u8 = 0;
    /// Format error.
    pub const FORMERR: u8 = 1;
    /// Server failure.
    pub const SERVFAIL: u8 = 2;
    /// Name error.
    pub const NXDOMAIN: u8 = 3;
    /// Not implemented.
    pub const NOTIMP: u8 = 4;
    /// Query refused.
    pub const REFUSED: u8 = 5;
    /// Bad EDNS version (extended RCODE 16).
    pub const BADVERS: u16 = 16;
}

/// DNS question.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Question {
    /// Labels without the root terminator; label bytes preserve original case.
    pub labels: Vec<Vec<u8>>,
    /// Query type.
    pub qtype: u16,
    /// Query class.
    pub qclass: u16,
}

impl Question {
    /// Uncompressed wire length of the encoded name plus 4 bytes.
    pub fn wire_len(&self) -> usize {
        let name_len: usize = self
            .labels
            .iter()
            .map(|label| label.len() + 1)
            .sum::<usize>()
            + 1;
        name_len + 4
    }

    /// Encode the question without compression (preserves label case).
    pub fn encode(&self, out: &mut Vec<u8>) {
        for label in &self.labels {
            out.push(label.len() as u8);
            out.extend_from_slice(label);
        }
        out.push(0);
        out.extend_from_slice(&self.qtype.to_be_bytes());
        out.extend_from_slice(&self.qclass.to_be_bytes());
    }

    /// Case-insensitive name comparison (ASCII folding) plus exact type/class.
    pub fn matches_case_insensitive(&self, other: &Self) -> bool {
        if self.qtype != other.qtype || self.qclass != other.qclass {
            return false;
        }
        if self.labels.len() != other.labels.len() {
            return false;
        }
        self.labels
            .iter()
            .zip(other.labels.iter())
            .all(|(left, right)| eq_label_ignore_case(left, right))
    }

    /// Lowercased wire name useful for cache keys (labels remain length-prefixed).
    pub fn lowercase_name_bytes(&self) -> Vec<u8> {
        let mut out = Vec::new();
        for label in &self.labels {
            out.push(label.len() as u8);
            out.extend(label.iter().map(|b| b.to_ascii_lowercase()));
        }
        out.push(0);
        out
    }
}

fn eq_label_ignore_case(left: &[u8], right: &[u8]) -> bool {
    left.len() == right.len()
        && left
            .iter()
            .zip(right.iter())
            .all(|(a, b)| a.eq_ignore_ascii_case(b))
}

/// Parsed and policy-validated client query.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedQuery {
    /// Client query ID.
    pub id: u16,
    /// Original header flags.
    pub flags: u16,
    /// Validated single question.
    pub question: Question,
    /// Client EDNS advertised UDP size, or 512 when no OPT was sent.
    pub client_udp_size: u16,
    /// Whether the client sent an OPT record with the DO bit set.
    pub do_bit: bool,
    /// Whether the client sent an OPT record.
    pub has_opt: bool,
}

impl ParsedQuery {
    /// Preserve the CD bit from the client's query.
    pub fn checking_disabled(&self) -> bool {
        self.flags & 0x0010 != 0
    }

    /// Preserve the RD bit from the client's query.
    pub fn recursion_desired(&self) -> bool {
        self.flags & 0x0100 != 0
    }
}

/// Reason a client DNS message was rejected.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QueryRejectReason {
    /// Header shorter than 12 bytes (drop).
    Short,
    /// QR=1 in a client query (drop).
    Response,
    /// Unsupported opcode (NOTIMP).
    Opcode,
    /// QDCOUNT != 1 (FORMERR).
    QdCount,
    /// Malformed question/records (FORMERR).
    Malformed,
    /// EDNS version > 0 (BADVERS).
    EdnsVersion,
    /// TSIG/TKEY/SIG(0) present (NOTIMP).
    Tsig,
}

impl QueryRejectReason {
    /// Stable diagnostic event/counter label.
    pub const fn code(self) -> &'static str {
        match self {
            Self::Short => "drop_dns_short",
            Self::Response => "drop_dns_response",
            Self::Opcode => "drop_opcode",
            Self::QdCount => "drop_qdcount",
            Self::Malformed => "drop_dns_malformed",
            Self::EdnsVersion => "drop_edns_version",
            Self::Tsig => "drop_tsig",
        }
    }

    /// Whether the client should receive a synthesized DNS error response.
    pub const fn has_response(self) -> bool {
        matches!(
            self,
            Self::Opcode | Self::QdCount | Self::Malformed | Self::EdnsVersion | Self::Tsig
        )
    }
}

/// Outcome of parsing a client DNS message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QueryParseError {
    /// Rejection reason.
    pub reason: QueryRejectReason,
    /// Optional already-built error response to send back to the client.
    pub response: Option<Vec<u8>>,
}

/// Parse and validate a client DNS query according to the M2 policy.
pub fn parse_query(bytes: &[u8]) -> Result<ParsedQuery, QueryParseError> {
    if bytes.len() < DNS_HEADER_LEN {
        return Err(QueryParseError {
            reason: QueryRejectReason::Short,
            response: None,
        });
    }
    let id = read_u16(bytes, 0).unwrap_or(0);
    let flags = read_u16(bytes, 2).unwrap_or(0);
    let qdcount = read_u16(bytes, 4).unwrap_or(0);
    let ancount = read_u16(bytes, 6).unwrap_or(0) as usize;
    let nscount = read_u16(bytes, 8).unwrap_or(0) as usize;
    let arcount = read_u16(bytes, 10).unwrap_or(0) as usize;

    let qr = flags & 0x8000 != 0;
    if qr {
        return Err(QueryParseError {
            reason: QueryRejectReason::Response,
            response: None,
        });
    }
    let opcode = ((flags >> 11) & 0x0f) as u8;
    if opcode != 0 {
        let response =
            build_error_response_parts(id, flags, opcode, &[], rcode::NOTIMP as u16, None);
        return Err(QueryParseError {
            reason: QueryRejectReason::Opcode,
            response: Some(response),
        });
    }

    if qdcount != 1 {
        let response =
            build_error_response_parts(id, flags, opcode, &[], rcode::FORMERR as u16, None);
        return Err(QueryParseError {
            reason: QueryRejectReason::QdCount,
            response: Some(response),
        });
    }

    let (question, mut offset) = match parse_name_and_question(bytes, DNS_HEADER_LEN) {
        Ok(parsed) => parsed,
        Err(()) => {
            let response =
                build_error_response_parts(id, flags, opcode, &[], rcode::FORMERR as u16, None);
            return Err(QueryParseError {
                reason: QueryRejectReason::Malformed,
                response: Some(response),
            });
        }
    };
    let mut question_bytes = Vec::with_capacity(question.wire_len());
    question.encode(&mut question_bytes);

    let total_records = ancount.saturating_add(nscount).saturating_add(arcount);
    if total_records > 4096 {
        let response = build_error_response_parts(
            id,
            flags,
            opcode,
            &question_bytes,
            rcode::FORMERR as u16,
            None,
        );
        return Err(QueryParseError {
            reason: QueryRejectReason::Malformed,
            response: Some(response),
        });
    }

    let mut opt_seen: Option<(u16, u32)> = None; // (udp size, ttl)
    let mut tsig_seen = false;
    for index in 0..total_records {
        let (record, next) = match parse_record(bytes, offset) {
            Ok(parsed) => parsed,
            Err(()) => {
                let response = build_error_response_parts(
                    id,
                    flags,
                    opcode,
                    &question_bytes,
                    rcode::FORMERR as u16,
                    None,
                );
                return Err(QueryParseError {
                    reason: QueryRejectReason::Malformed,
                    response: Some(response),
                });
            }
        };
        offset = next;
        let in_additional = index >= ancount.saturating_add(nscount);
        if matches!(record.rtype, TYPE_TSIG | TYPE_TKEY | TYPE_SIG) {
            tsig_seen = true;
        }
        if in_additional && record.rtype == TYPE_OPT {
            if !record.name_is_root || opt_seen.is_some() {
                let response = build_error_response_parts(
                    id,
                    flags,
                    opcode,
                    &question_bytes,
                    rcode::FORMERR as u16,
                    None,
                );
                return Err(QueryParseError {
                    reason: QueryRejectReason::Malformed,
                    response: Some(response),
                });
            }
            opt_seen = Some((record.rclass, record.ttl));
        }
    }
    // Any bytes remaining beyond the declared sections make the query malformed.
    if offset != bytes.len() {
        let response = build_error_response_parts(
            id,
            flags,
            opcode,
            &question_bytes,
            rcode::FORMERR as u16,
            None,
        );
        return Err(QueryParseError {
            reason: QueryRejectReason::Malformed,
            response: Some(response),
        });
    }

    if tsig_seen {
        let response = build_error_response_parts(
            id,
            flags,
            opcode,
            &question_bytes,
            rcode::NOTIMP as u16,
            None,
        );
        return Err(QueryParseError {
            reason: QueryRejectReason::Tsig,
            response: Some(response),
        });
    }

    if let Some((udp_size, ttl)) = opt_seen {
        let version = ((ttl >> 16) & 0xff) as u8;
        let do_bit = ttl & 0x8000 != 0;
        if version != 0 {
            let response = build_error_response_parts(
                id,
                flags,
                opcode,
                &question_bytes,
                0,
                Some((1, do_bit, udp_size.max(512))),
            );
            return Err(QueryParseError {
                reason: QueryRejectReason::EdnsVersion,
                response: Some(response),
            });
        }
        return Ok(ParsedQuery {
            id,
            flags,
            question,
            client_udp_size: udp_size,
            do_bit,
            has_opt: true,
        });
    }

    Ok(ParsedQuery {
        id,
        flags,
        question,
        client_udp_size: 512,
        do_bit: false,
        has_opt: false,
    })
}

/// Build a fresh upstream query from validated fields. Never patches the
/// original client buffer.
pub fn build_upstream_query(query: &ParsedQuery, id: u16) -> Vec<u8> {
    let mut out = Vec::with_capacity(query.question.wire_len() + DNS_HEADER_LEN + 11);
    out.extend_from_slice(&id.to_be_bytes());
    let mut flags: u16 = 0x0100; // RD=1; AD=0, TC=0, AA=0, RA=0, Z=0
    if query.checking_disabled() {
        flags |= 0x0010;
    }
    out.extend_from_slice(&flags.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT
    out.extend_from_slice(&0u16.to_be_bytes()); // ANCOUNT
    out.extend_from_slice(&0u16.to_be_bytes()); // NSCOUNT
    out.extend_from_slice(&1u16.to_be_bytes()); // ARCOUNT (OPT)
    query.question.encode(&mut out);
    // OPT pseudo-RR: root, type 41, class 1232, TTL DO bit only, RDLEN 0.
    out.push(0);
    out.extend_from_slice(&TYPE_OPT.to_be_bytes());
    out.extend_from_slice(&UPSTREAM_EDNS_PAYLOAD.to_be_bytes());
    let ttl: u32 = if query.do_bit { 0x0000_8000 } else { 0 };
    out.extend_from_slice(&ttl.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    out
}

/// Reason a response was rejected.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResponseError {
    /// Message shorter than a header or malformed structure.
    Malformed,
    /// QR bit was not set.
    NotResponse,
    /// Opcode did not match QUERY.
    Opcode,
    /// Transaction ID did not match the outstanding query.
    IdMismatch,
    /// QDCOUNT was not exactly one.
    QdCount,
    /// Question name/type/class did not match.
    QuestionMismatch,
    /// Trailing bytes after the declared sections.
    TrailingBytes,
}

impl ResponseError {
    /// Stable diagnostic event label.
    pub const fn code(self) -> &'static str {
        match self {
            Self::Malformed | Self::TrailingBytes => "upstream_malformed",
            Self::NotResponse
            | Self::Opcode
            | Self::IdMismatch
            | Self::QdCount
            | Self::QuestionMismatch => "upstream_mismatch",
        }
    }
}

/// One parsed resource record span in a response message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RecordSpan {
    /// Start byte offset in the response message.
    pub start: usize,
    /// End byte offset (exclusive).
    pub end: usize,
    /// Section: 0 answer, 1 authority, 2 additional.
    pub section: u8,
    /// Record type.
    pub rtype: u16,
    /// Record class.
    pub rclass: u16,
    /// TTL field.
    pub ttl: u32,
    /// Whether the owner name was the root label.
    pub name_is_root: bool,
}

/// Parsed and validated upstream response borrowing the received buffer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidatedResponse<'a> {
    /// Raw upstream response bytes.
    pub bytes: &'a [u8],
    /// Upstream response ID (must equal the per-upstream ID).
    pub id: u16,
    /// Response header flags.
    pub flags: u16,
    /// Question parsed from the response.
    pub question: Question,
    /// End offset of the question section.
    pub question_end: usize,
    /// Record spans in message order.
    pub records: Vec<RecordSpan>,
    /// Extended RCODE from an OPT record if present.
    pub extended_rcode: u8,
}

impl<'a> ValidatedResponse<'a> {
    /// Header RCODE (low four bits).
    pub fn header_rcode(&self) -> u8 {
        (self.flags & 0x000f) as u8
    }

    /// Full RCODE combining the header RCODE and OPT extension.
    pub fn full_rcode(&self) -> u16 {
        ((self.extended_rcode as u16) << 4) | self.header_rcode() as u16
    }

    /// Whether the upstream set the TC bit.
    pub fn truncated(&self) -> bool {
        self.flags & 0x0200 != 0
    }
}

/// Validate an upstream response against the outstanding query.
pub fn validate_response<'a>(
    bytes: &'a [u8],
    expected_id: u16,
    expected_question: &Question,
) -> Result<ValidatedResponse<'a>, ResponseError> {
    if bytes.len() < DNS_HEADER_LEN || bytes.len() > MAX_UDP_DNS_MESSAGE {
        return Err(ResponseError::Malformed);
    }
    let id = read_u16(bytes, 0).ok_or(ResponseError::Malformed)?;
    let flags = read_u16(bytes, 2).ok_or(ResponseError::Malformed)?;
    let qdcount = read_u16(bytes, 4).ok_or(ResponseError::Malformed)?;
    let ancount = read_u16(bytes, 6).ok_or(ResponseError::Malformed)? as usize;
    let nscount = read_u16(bytes, 8).ok_or(ResponseError::Malformed)? as usize;
    let arcount = read_u16(bytes, 10).ok_or(ResponseError::Malformed)? as usize;

    if flags & 0x8000 == 0 {
        return Err(ResponseError::NotResponse);
    }
    if ((flags >> 11) & 0x0f) != 0 {
        return Err(ResponseError::Opcode);
    }
    if id != expected_id {
        return Err(ResponseError::IdMismatch);
    }
    if qdcount != 1 {
        return Err(ResponseError::QdCount);
    }
    let (question, question_end) =
        parse_name_and_question(bytes, DNS_HEADER_LEN).map_err(|()| ResponseError::Malformed)?;
    if !question.matches_case_insensitive(expected_question) {
        return Err(ResponseError::QuestionMismatch);
    }

    let total = ancount.saturating_add(nscount).saturating_add(arcount);
    if total > 4096 {
        return Err(ResponseError::Malformed);
    }
    let answer_end = ancount;
    let authority_end = answer_end.saturating_add(nscount);
    let mut records = Vec::with_capacity(total.min(64));
    let mut offset = question_end;
    let mut extended_rcode = 0u8;
    for index in 0..total {
        let (record, next) = parse_record(bytes, offset).map_err(|()| ResponseError::Malformed)?;
        offset = next;
        let section = if index < answer_end {
            0
        } else if index < authority_end {
            1
        } else {
            2
        };
        if section == 2 && record.rtype == TYPE_OPT {
            // Extended RCODE lives in the top byte of the OPT TTL.
            extended_rcode = ((record.ttl >> 24) & 0xff) as u8;
        }
        records.push(RecordSpan {
            start: record.start,
            end: next,
            section,
            rtype: record.rtype,
            rclass: record.rclass,
            ttl: record.ttl,
            name_is_root: record.name_is_root,
        });
    }
    if offset != bytes.len() {
        return Err(ResponseError::TrailingBytes);
    }

    Ok(ValidatedResponse {
        bytes,
        id,
        flags,
        question,
        question_end,
        records,
        extended_rcode,
    })
}

/// Options for client response shaping.
#[derive(Debug, Clone, Copy)]
pub struct ShapeOptions {
    /// IPv4 1472 or IPv6 1452.
    pub family_max: usize,
}

/// Shaped client response.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ShapedResponse {
    /// Wire response bytes ready for TCP/UDP payload.
    pub bytes: Vec<u8>,
    /// Whether records were dropped and TC=1 set.
    pub truncated: bool,
    /// Effective payload limit used.
    pub limit: usize,
}

/// Shape a validated upstream response for a client query.
pub fn shape_client_response(
    response: &ValidatedResponse<'_>,
    query: &ParsedQuery,
    options: ShapeOptions,
) -> ShapedResponse {
    let family_max = options.family_max.max(512);
    let client_limit = if query.has_opt {
        (query.client_udp_size as usize).clamp(512, family_max)
    } else {
        512.min(family_max)
    };

    let mut question_wire = Vec::with_capacity(query.question.wire_len());
    query.question.encode(&mut question_wire);
    let response_question_wire_len = response.question_end.saturating_sub(DNS_HEADER_LEN);

    // Header + question prefix; rewrite ID and, when safe (same length), restore
    // the client's original question case in place so compression offsets stay valid.
    let mut prefix = Vec::with_capacity(response.question_end);
    prefix.extend_from_slice(&response.bytes[..response.question_end]);
    if prefix.len() >= 2 {
        prefix[0..2].copy_from_slice(&query.id.to_be_bytes());
    }
    if response_question_wire_len == question_wire.len()
        && question_wire.len() == response.question_end - DNS_HEADER_LEN
    {
        prefix[DNS_HEADER_LEN..].copy_from_slice(&question_wire);
    }
    if prefix.len() >= 4 {
        // Clear the reserved Z bit (bit 6); preserve AA/TC/RD/RA/AD/CD/RCODE.
        prefix[2] &= !0x00;
        prefix[3] &= !0x40;
    }

    let include_client_opt = query.has_opt;
    let opt_len = 11usize;
    let opt_ext_rcode = response.extended_rcode;
    let opt_ttl: u32 = ((opt_ext_rcode as u32) << 24) | if query.do_bit { 0x0000_8000 } else { 0 };
    let opt_class = client_limit as u16;

    // Full response without upstream OPT pseudo-records.
    let mut full_records: Vec<&[u8]> = Vec::new();
    for record in &response.records {
        if record.section == 2 && record.rtype == TYPE_OPT {
            continue;
        }
        full_records.push(&response.bytes[record.start..record.end]);
    }
    let full_len: usize = prefix.len()
        + full_records
            .iter()
            .map(|record| record.len())
            .sum::<usize>()
        + if include_client_opt { opt_len } else { 0 };

    if full_len <= client_limit {
        let mut out = Vec::with_capacity(full_len);
        out.extend_from_slice(&prefix);
        // Counts: all non-OPT records retain their original section membership.
        write_counts(&mut out, &response.records, include_client_opt);
        for record in &full_records {
            out.extend_from_slice(record);
        }
        if include_client_opt {
            push_opt(&mut out, opt_class, opt_ttl);
        }
        return ShapedResponse {
            bytes: out,
            truncated: false,
            limit: client_limit,
        };
    }

    // Truncate at RR boundaries, preserving question and complete records.
    let with_opt = include_client_opt && prefix.len() + opt_len <= client_limit;
    let record_budget = client_limit - if with_opt { opt_len } else { 0 };
    let mut kept: Vec<&[u8]> = Vec::new();
    let mut kept_count = 0usize;
    let mut used = prefix.len();
    for record in &full_records {
        if used + record.len() > record_budget {
            break;
        }
        kept.push(*record);
        used += record.len();
        kept_count += 1;
    }
    let _ = kept_count;

    let mut out = Vec::with_capacity(client_limit);
    out.extend_from_slice(&prefix);
    // Set TC=1 in the header.
    out[2] |= 0x02;
    write_truncated_counts(&mut out, &response.records, &kept, with_opt);
    for record in &kept {
        out.extend_from_slice(record);
    }
    if with_opt {
        push_opt(&mut out, opt_class, opt_ttl);
    }
    ShapedResponse {
        bytes: out,
        truncated: true,
        limit: client_limit,
    }
}

fn write_counts(out: &mut [u8], records: &[RecordSpan], include_opt: bool) {
    let mut an = 0u16;
    let mut ns = 0u16;
    let mut ar = 0u16;
    for record in records {
        if record.section == 2 && record.rtype == TYPE_OPT {
            continue;
        }
        match record.section {
            0 => an = an.saturating_add(1),
            1 => ns = ns.saturating_add(1),
            _ => ar = ar.saturating_add(1),
        }
    }
    if include_opt {
        ar = ar.saturating_add(1);
    }
    if out.len() >= DNS_HEADER_LEN {
        out[4..6].copy_from_slice(&1u16.to_be_bytes());
        out[6..8].copy_from_slice(&an.to_be_bytes());
        out[8..10].copy_from_slice(&ns.to_be_bytes());
        out[10..12].copy_from_slice(&ar.to_be_bytes());
    }
}

fn write_truncated_counts(
    out: &mut [u8],
    records: &[RecordSpan],
    kept: &[&[u8]],
    include_opt: bool,
) {
    // Map kept record slices back to their sections in order.
    let mut kept_iter = kept.iter();
    let mut an = 0u16;
    let mut ns = 0u16;
    let mut ar = 0u16;
    for record in records {
        if record.section == 2 && record.rtype == TYPE_OPT {
            continue;
        }
        let length = record.end - record.start;
        let Some(next) = kept_iter.next() else {
            break;
        };
        if next.len() != length {
            break;
        }
        match record.section {
            0 => an = an.saturating_add(1),
            1 => ns = ns.saturating_add(1),
            _ => ar = ar.saturating_add(1),
        }
    }
    if include_opt {
        ar = ar.saturating_add(1);
    }
    if out.len() >= DNS_HEADER_LEN {
        out[4..6].copy_from_slice(&1u16.to_be_bytes());
        out[6..8].copy_from_slice(&an.to_be_bytes());
        out[8..10].copy_from_slice(&ns.to_be_bytes());
        out[10..12].copy_from_slice(&ar.to_be_bytes());
    }
}

fn push_opt(out: &mut Vec<u8>, udp_size: u16, ttl: u32) {
    out.push(0);
    out.extend_from_slice(&TYPE_OPT.to_be_bytes());
    out.extend_from_slice(&udp_size.to_be_bytes());
    out.extend_from_slice(&ttl.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
}

/// Build a synthesized DNS error response for a parsed client query.
pub fn build_error_response(query: &ParsedQuery, rcode: u16) -> Vec<u8> {
    let mut question_bytes = Vec::with_capacity(query.question.wire_len());
    query.question.encode(&mut question_bytes);
    let opt = if query.has_opt {
        let size = query.client_udp_size.max(512);
        Some(((rcode >> 4) as u8, query.do_bit, size))
    } else {
        None
    };
    build_error_response_parts(query.id, query.flags, 0, &question_bytes, rcode & 0x0f, opt)
}

fn build_error_response_parts(
    id: u16,
    request_flags: u16,
    opcode: u8,
    question_bytes: &[u8],
    rcode_low: u16,
    opt: Option<(u8, bool, u16)>,
) -> Vec<u8> {
    let mut out = Vec::with_capacity(DNS_HEADER_LEN + question_bytes.len() + 11);
    out.extend_from_slice(&id.to_be_bytes());
    let mut flags: u16 = 0x8000; // QR=1
    flags |= (u16::from(opcode & 0x0f)) << 11;
    // Preserve RD and CD; RA=1; AD=0; TC=0; Z=0.
    flags |= request_flags & 0x0100;
    flags |= request_flags & 0x0010;
    flags |= 0x0080;
    flags |= rcode_low & 0x000f;
    out.extend_from_slice(&flags.to_be_bytes());
    let qd: u16 = if question_bytes.is_empty() { 0 } else { 1 };
    out.extend_from_slice(&qd.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    let ar: u16 = if opt.is_some() { 1 } else { 0 };
    out.extend_from_slice(&ar.to_be_bytes());
    out.extend_from_slice(question_bytes);
    if let Some((ext_rcode, do_bit, udp_size)) = opt {
        let ttl: u32 = ((ext_rcode as u32) << 24) | if do_bit { 0x0000_8000 } else { 0 };
        push_opt(&mut out, udp_size.max(512), ttl);
    }
    out
}

#[derive(Debug, Clone, Copy)]
struct ParsedRecord {
    start: usize,
    rtype: u16,
    rclass: u16,
    ttl: u32,
    name_is_root: bool,
}

fn parse_record(bytes: &[u8], start: usize) -> Result<(ParsedRecord, usize), ()> {
    let (labels, name_end) = parse_name(bytes, start)?;
    if bytes.len().saturating_sub(name_end) < 10 {
        return Err(());
    }
    let rtype = read_u16(bytes, name_end).ok_or(())?;
    let rclass = read_u16(bytes, name_end + 2).ok_or(())?;
    let ttl = read_u32(bytes, name_end + 4).ok_or(())?;
    let rdlength = read_u16(bytes, name_end + 8).ok_or(())? as usize;
    let rdata_start = name_end + 10;
    let rdata_end = rdata_start.checked_add(rdlength).ok_or(())?;
    if rdata_end > bytes.len() {
        return Err(());
    }
    Ok((
        ParsedRecord {
            start,
            rtype,
            rclass,
            ttl,
            name_is_root: labels.is_empty(),
        },
        rdata_end,
    ))
}

fn parse_name_and_question(bytes: &[u8], start: usize) -> Result<(Question, usize), ()> {
    let (labels, next) = parse_name(bytes, start)?;
    if bytes.len().saturating_sub(next) < 4 {
        return Err(());
    }
    let qtype = read_u16(bytes, next).ok_or(())?;
    let qclass = read_u16(bytes, next + 2).ok_or(())?;
    Ok((
        Question {
            labels,
            qtype,
            qclass,
        },
        next + 4,
    ))
}

fn parse_name(bytes: &[u8], start: usize) -> Result<(Vec<Vec<u8>>, usize), ()> {
    if start >= bytes.len() {
        return Err(());
    }
    let mut labels = Vec::new();
    let mut offset = start;
    let mut next_offset: Option<usize> = None;
    let mut pointers = 0usize;
    let mut total_len = 1usize; // root terminator
    let mut visited_jumps = 0usize;
    loop {
        if offset >= bytes.len() {
            return Err(());
        }
        let length = bytes[offset];
        if length == 0 {
            offset += 1;
            let end = next_offset.unwrap_or(offset);
            return Ok((labels, end));
        }
        if length & 0xc0 == 0xc0 {
            if offset + 1 >= bytes.len() {
                return Err(());
            }
            let pointer = (((length & 0x3f) as usize) << 8) | bytes[offset + 1] as usize;
            // Pointers must target earlier bytes only (no forward pointers).
            if pointer >= offset {
                return Err(());
            }
            pointers += 1;
            if pointers > MAX_COMPRESSION_POINTERS {
                return Err(());
            }
            if next_offset.is_none() {
                next_offset = Some(offset + 2);
            }
            offset = pointer;
            visited_jumps += 1;
            if visited_jumps > MAX_COMPRESSION_POINTERS * 2 {
                return Err(());
            }
            continue;
        }
        if length & 0xc0 != 0 {
            return Err(());
        }
        let label_len = length as usize;
        if label_len == 0 || label_len > MAX_LABEL_LEN {
            return Err(());
        }
        let label_start = offset + 1;
        let label_end = label_start.checked_add(label_len).ok_or(())?;
        if label_end > bytes.len() {
            return Err(());
        }
        total_len = total_len.checked_add(label_len + 1).ok_or(())?;
        if total_len > MAX_NAME_LEN {
            return Err(());
        }
        labels.push(bytes[label_start..label_end].to_vec());
        offset = label_end;
    }
}

fn read_u16(bytes: &[u8], offset: usize) -> Option<u16> {
    let slice = bytes.get(offset..offset + 2)?;
    Some(u16::from_be_bytes([slice[0], slice[1]]))
}

fn read_u32(bytes: &[u8], offset: usize) -> Option<u32> {
    let slice = bytes.get(offset..offset + 4)?;
    Some(u32::from_be_bytes([slice[0], slice[1], slice[2], slice[3]]))
}

/// Build a minimal valid DNS query for tests/fixtures (not used on the data path).
pub fn build_simple_query(id: u16, labels: &[&str], qtype: u16, qclass: u16) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&id.to_be_bytes());
    out.extend_from_slice(&0x0100u16.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    for label in labels {
        let bytes = label.as_bytes();
        if bytes.len() <= MAX_LABEL_LEN {
            out.push(bytes.len() as u8);
            out.extend_from_slice(bytes);
        }
    }
    out.push(0);
    out.extend_from_slice(&qtype.to_be_bytes());
    out.extend_from_slice(&qclass.to_be_bytes());
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_minimal_query_and_builds_upstream_query() {
        let wire = build_simple_query(0x1234, &["Example", "test"], 1, 1);
        let query = parse_query(&wire).expect("valid query");
        assert_eq!(query.id, 0x1234);
        assert!(query.recursion_desired());
        assert_eq!(query.client_udp_size, 512);
        assert!(!query.has_opt);

        let upstream = build_upstream_query(&query, 0xabcd);
        assert_eq!(read_u16(&upstream, 0), Some(0xabcd));
        assert_eq!(read_u16(&upstream, 2), Some(0x0100));
        assert_eq!(read_u16(&upstream, 10), Some(1));
        // Question case preserved.
        assert!(upstream.windows(7).any(|window| window == b"Example"));
        // OPT present with payload 1232.
        let opt_start = upstream.len() - 11;
        assert_eq!(upstream[opt_start], 0);
        assert_eq!(read_u16(&upstream, opt_start + 1), Some(TYPE_OPT));
        assert_eq!(
            read_u16(&upstream, opt_start + 3),
            Some(UPSTREAM_EDNS_PAYLOAD)
        );
    }

    #[test]
    fn rejects_short_and_response_queries_silently() {
        let short = parse_query(&[0u8; 11]).unwrap_err();
        assert_eq!(short.reason, QueryRejectReason::Short);
        assert!(short.response.is_none());

        let mut wire = build_simple_query(1, &["a", "test"], 1, 1);
        wire[2] = 0x80;
        let response = parse_query(&wire).unwrap_err();
        assert_eq!(response.reason, QueryRejectReason::Response);
        assert!(response.response.is_none());
    }

    #[test]
    fn rejects_bad_qdcount_and_opcode_with_error_response() {
        let mut wire = build_simple_query(7, &["a", "test"], 1, 1);
        wire[5] = 0;
        let err = parse_query(&wire).unwrap_err();
        assert_eq!(err.reason, QueryRejectReason::QdCount);
        let response = err.response.expect("formerr response");
        assert_eq!(read_u16(&response, 0), Some(7));
        assert_eq!(
            read_u16(&response, 2).unwrap() & 0x000f,
            rcode::FORMERR as u16
        );

        let mut wire = build_simple_query(8, &["a", "test"], 1, 1);
        // Opcode NOTIFY = 4.
        let flags = 0x0100u16 | (4 << 11);
        wire[2..4].copy_from_slice(&flags.to_be_bytes());
        let err = parse_query(&wire).unwrap_err();
        assert_eq!(err.reason, QueryRejectReason::Opcode);
        let response = err.response.expect("notimp response");
        assert_eq!(
            read_u16(&response, 2).unwrap() & 0x000f,
            rcode::NOTIMP as u16
        );
    }

    #[test]
    fn strips_unknown_additional_and_accepts_single_opt() {
        // Query with one unknown additional A record (type 1) after the question.
        let mut wire = build_simple_query(9, &["a", "test"], 1, 1);
        wire[10..12].copy_from_slice(&1u16.to_be_bytes());
        // Owner root, A, IN, TTL 0, RDLEN 4, 1.2.3.4
        wire.push(0);
        wire.extend_from_slice(&1u16.to_be_bytes());
        wire.extend_from_slice(&1u16.to_be_bytes());
        wire.extend_from_slice(&0u32.to_be_bytes());
        wire.extend_from_slice(&4u16.to_be_bytes());
        wire.extend_from_slice(&[1, 2, 3, 4]);
        let query = parse_query(&wire).expect("unknown additional stripped");
        assert!(!query.has_opt);
        let upstream = build_upstream_query(&query, 5);
        assert_eq!(read_u16(&upstream, 10), Some(1));
    }

    #[test]
    fn edns_version_one_returns_badvers_with_opt() {
        let mut wire = build_simple_query(10, &["a", "test"], 1, 1);
        wire[10..12].copy_from_slice(&1u16.to_be_bytes());
        wire.push(0);
        wire.extend_from_slice(&TYPE_OPT.to_be_bytes());
        wire.extend_from_slice(&4096u16.to_be_bytes());
        let ttl = 0x0001_8000u32; // version 1, DO bit
        wire.extend_from_slice(&ttl.to_be_bytes());
        wire.extend_from_slice(&0u16.to_be_bytes());
        let err = parse_query(&wire).unwrap_err();
        assert_eq!(err.reason, QueryRejectReason::EdnsVersion);
        let response = err.response.expect("badvers");
        assert_eq!(read_u16(&response, 10), Some(1));
        let opt = response.len() - 11;
        assert_eq!(read_u16(&response, opt + 1), Some(TYPE_OPT));
        let opt_ttl = read_u32(&response, opt + 5).unwrap();
        assert_eq!((opt_ttl >> 24) & 0xff, 1);
        assert_eq!((opt_ttl >> 16) & 0xff, 0);
    }

    #[test]
    fn rejects_tsig_and_compression_loops() {
        let mut wire = build_simple_query(11, &["a", "test"], 1, 1);
        wire[10..12].copy_from_slice(&1u16.to_be_bytes());
        wire.push(0);
        wire.extend_from_slice(&TYPE_TSIG.to_be_bytes());
        wire.extend_from_slice(&255u16.to_be_bytes());
        wire.extend_from_slice(&0u32.to_be_bytes());
        wire.extend_from_slice(&0u16.to_be_bytes());
        let err = parse_query(&wire).unwrap_err();
        assert_eq!(err.reason, QueryRejectReason::Tsig);

        // Forward pointer in question name: offset 12 points to offset 20.
        let mut looped = vec![0u8; 12];
        looped[5] = 1;
        looped.extend_from_slice(&[0xc0, 0x14]);
        looped.extend_from_slice(&[0, 1, 0, 1]);
        looped.resize(32, 0);
        let err = parse_query(&looped).unwrap_err();
        assert_eq!(err.reason, QueryRejectReason::Malformed);
    }

    fn sample_response(id: u16, qname: &[u8], records: &[Vec<u8>], arcount: u16) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&id.to_be_bytes());
        out.extend_from_slice(&0x8180u16.to_be_bytes());
        out.extend_from_slice(&1u16.to_be_bytes());
        let ancount = if arcount == 0 {
            records.len() as u16
        } else {
            (records.len() as u16).saturating_sub(arcount)
        };
        out.extend_from_slice(&ancount.to_be_bytes());
        out.extend_from_slice(&0u16.to_be_bytes());
        out.extend_from_slice(&arcount.to_be_bytes());
        // Question: a.test A IN
        out.push(1);
        out.push(b'a');
        out.extend_from_slice(&[4, b't', b'e', b's', b't', 0]);
        let _ = qname;
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&1u16.to_be_bytes());
        for record in records {
            out.extend_from_slice(record);
        }
        out
    }

    fn a_record(ip: [u8; 4]) -> Vec<u8> {
        let mut r = vec![0xc0, 0x0c]; // pointer to question name
        r.extend_from_slice(&1u16.to_be_bytes());
        r.extend_from_slice(&1u16.to_be_bytes());
        r.extend_from_slice(&60u32.to_be_bytes());
        r.extend_from_slice(&4u16.to_be_bytes());
        r.extend_from_slice(&ip);
        r
    }

    #[test]
    fn validates_and_shapes_response_truncating_at_rr_boundary() {
        let query = parse_query(&build_simple_query(0x1111, &["a", "test"], 1, 1)).unwrap();
        let records = vec![a_record([1, 1, 1, 1]); 40];
        let response_bytes = sample_response(0x2222, b"a", &records, 0);
        let bad = validate_response(&response_bytes, 0x1111, &query.question).unwrap_err();
        assert_eq!(bad, ResponseError::IdMismatch);
        let validated = validate_response(&response_bytes, 0x2222, &query.question).unwrap();
        assert_eq!(validated.records.len(), 40);
        assert_eq!(validated.full_rcode(), 0);

        let shaped = shape_client_response(&validated, &query, ShapeOptions { family_max: 1472 });
        assert!(shaped.truncated);
        assert!(shaped.bytes.len() <= 512);
        assert_eq!(read_u16(&shaped.bytes, 0), Some(0x1111));
        assert_ne!(read_u16(&shaped.bytes, 2).unwrap() & 0x0200, 0);
        // Re-validate structurally through parse of first section counts.
        let an = read_u16(&shaped.bytes, 6).unwrap() as usize;
        assert!(an > 0 && an < 40);
    }

    #[test]
    fn full_response_without_client_opt_has_no_additional_count() {
        let query = parse_query(&build_simple_query(0x5555, &["a", "test"], 1, 1)).unwrap();
        assert!(!query.has_opt);
        let records = vec![a_record([1, 1, 1, 1])];
        let response_bytes = sample_response(0x6666, b"a", &records, 0);
        let validated = validate_response(&response_bytes, 0x6666, &query.question).unwrap();
        let shaped = shape_client_response(&validated, &query, ShapeOptions { family_max: 1472 });
        assert!(!shaped.truncated);
        assert_eq!(read_u16(&shaped.bytes, 6), Some(1)); // ANCOUNT
        assert_eq!(read_u16(&shaped.bytes, 10), Some(0)); // ARCOUNT: no phantom OPT
        // Response ends after the single answer record; no OPT pseudo-RR appended.
        let expected = DNS_HEADER_LEN + query.question.wire_len() + records[0].len();
        assert_eq!(shaped.bytes.len(), expected);
    }

    #[test]
    fn shaping_clamps_edns_4096_to_family_cap_and_adds_opt() {
        let mut query_bytes = build_simple_query(0x3333, &["a", "test"], 1, 1);
        query_bytes[10..12].copy_from_slice(&1u16.to_be_bytes());
        query_bytes.push(0);
        query_bytes.extend_from_slice(&TYPE_OPT.to_be_bytes());
        query_bytes.extend_from_slice(&4096u16.to_be_bytes());
        query_bytes.extend_from_slice(&0x0000_8000u32.to_be_bytes());
        query_bytes.extend_from_slice(&0u16.to_be_bytes());
        let query = parse_query(&query_bytes).unwrap();
        assert!(query.has_opt);
        assert_eq!(query.client_udp_size, 4096);

        let records = vec![a_record([1, 1, 1, 1]); 120];
        let response_bytes = sample_response(0x4444, b"a", &records, 0);
        let validated = validate_response(&response_bytes, 0x4444, &query.question).unwrap();
        let shaped_v4 =
            shape_client_response(&validated, &query, ShapeOptions { family_max: 1472 });
        assert!(shaped_v4.bytes.len() <= 1472);
        assert!(shaped_v4.truncated);
        let shaped_v6 =
            shape_client_response(&validated, &query, ShapeOptions { family_max: 1452 });
        assert!(shaped_v6.bytes.len() <= 1452);
        assert!(shaped_v6.bytes.len() > 1300);
        // OPT is present (last 11 bytes) with payload size clamped to v4 cap.
        let opt = &shaped_v4.bytes[shaped_v4.bytes.len() - 11..];
        assert_eq!(opt[0], 0);
        assert_eq!(read_u16(opt, 1), Some(TYPE_OPT));
        assert_eq!(read_u16(opt, 3), Some(1472));
    }

    #[test]
    fn response_compression_loop_is_rejected_in_bounded_steps() {
        let query = parse_query(&build_simple_query(1, &["a", "test"], 1, 1)).unwrap();
        let mut wire = vec![0u8; 12];
        wire[0..2].copy_from_slice(&2u16.to_be_bytes());
        wire[2..4].copy_from_slice(&0x8180u16.to_be_bytes());
        wire[5] = 1;
        // Point to itself (forward/self pointer).
        wire.extend_from_slice(&[0xc0, 0x0c, 0, 1, 0, 1]);
        let err = validate_response(&wire, 2, &query.question).unwrap_err();
        assert_eq!(err, ResponseError::Malformed);
    }
}
