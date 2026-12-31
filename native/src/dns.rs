//! Host-name blocklist and DNS-over-UDP packet handling for the local VPN DNS filter.
//! Mirrors the former Kotlin `DnsBlocklist` and `DnsFilterVpnService` packet code.

use crate::rules::{Kind, RuleSet};
use fancy_regex::Regex as FRegex;
use regex::Regex;
use std::collections::{HashMap, HashSet};

const MAX_HOST_LENGTH: usize = 253;
pub const VPN_DNS: [u8; 4] = [10, 77, 0, 1];

pub struct Blocklist {
    block_exact: HashMap<String, String>,
    allow_exact: HashSet<String>,
    block_wild: Vec<(String, Regex)>,
    allow_wild: Vec<Regex>,
    regex_rules: Vec<(String, FRegex)>,
}

impl Blocklist {
    pub fn build(set: &RuleSet) -> Blocklist {
        let mut bl = Blocklist {
            block_exact: HashMap::new(),
            allow_exact: HashSet::new(),
            block_wild: Vec::new(),
            allow_wild: Vec::new(),
            regex_rules: Vec::new(),
        };
        for rule in &set.rules {
            match rule.kind {
                Kind::NetworkDomain => {
                    let domain = rule.pattern.to_lowercase();
                    let domain = domain.trim_matches('.');
                    if domain.is_empty() {
                        continue;
                    }
                    if domain.contains('*') {
                        let body = domain
                            .split('*')
                            .map(regex::escape)
                            .collect::<Vec<_>>()
                            .join("[a-z0-9.-]*");
                        if let Ok(re) = Regex::new(&format!("(^|\\.){}$", body)) {
                            if rule.network_allow {
                                bl.allow_wild.push(re);
                            } else {
                                bl.block_wild.push((rule.raw.clone(), re));
                            }
                        }
                    } else if rule.network_allow {
                        bl.allow_exact.insert(domain.to_string());
                    } else {
                        bl.block_exact.entry(domain.to_string()).or_insert_with(|| rule.raw.clone());
                    }
                }
                Kind::Regex => {
                    let Some(re) = &rule.regex else { continue };
                    if !rule.packages.is_empty() {
                        continue;
                    }
                    if rule.dns_scope || rule.pattern.contains("\\.") {
                        bl.regex_rules.push((rule.raw.clone(), re.clone()));
                    }
                }
                _ => {}
            }
        }
        bl
    }

    pub fn rule_count(&self) -> usize {
        self.block_exact.len() + self.block_wild.len() + self.regex_rules.len()
    }

    /// Raw rule that blocks `raw_host`, or None when the host must resolve normally.
    pub fn block_rule(&self, raw_host: &str) -> Option<String> {
        let host = raw_host.trim().trim_end_matches('.').to_lowercase();
        if host.is_empty() || host.len() > MAX_HOST_LENGTH {
            return None;
        }
        // Allow-list first.
        let mut suffix: &str = &host;
        loop {
            if self.allow_exact.contains(suffix) {
                return None;
            }
            match suffix.find('.') {
                Some(d) => suffix = &suffix[d + 1..],
                None => break,
            }
        }
        if self.allow_wild.iter().any(|re| re.is_match(&host)) {
            return None;
        }

        suffix = &host;
        loop {
            if let Some(rule) = self.block_exact.get(suffix) {
                return Some(rule.clone());
            }
            match suffix.find('.') {
                Some(d) => suffix = &suffix[d + 1..],
                None => break,
            }
        }
        if let Some((raw, _)) = self.block_wild.iter().find(|(_, re)| re.is_match(&host)) {
            return Some(raw.clone());
        }
        if let Some((raw, _)) = self.regex_rules.iter().find(|(_, re)| re.is_match(&host).unwrap_or(false)) {
            return Some(raw.clone());
        }
        None
    }
}

fn u16_at(d: &[u8], o: usize) -> usize {
    ((d[o] as usize) << 8) | d[o + 1] as usize
}

/// Result of handling one packet read from the TUN device.
pub enum Outcome {
    /// Not a DNS query for the fake resolver: drop it.
    Ignore,
    /// Query is blocked: `packet` is a complete IPv4/UDP NXDOMAIN reply to write back.
    Blocked { host: String, packet: Vec<u8> },
    /// Query must be forwarded upstream; the reply is wrapped with `build_udp_packet`.
    Forward { src_ip: [u8; 4], src_port: u16, dns: Vec<u8> },
}

struct Question {
    name: String,
    question_end: usize,
}

fn parse_question(dns: &[u8]) -> Option<Question> {
    let mut pos = 12;
    let mut name = String::new();
    loop {
        if pos >= dns.len() {
            return None;
        }
        let len = dns[pos] as usize;
        if len == 0 {
            pos += 1;
            break;
        }
        if len & 0xC0 != 0 || pos + 1 + len > dns.len() {
            return None;
        }
        if !name.is_empty() {
            name.push('.');
        }
        for i in 1..=len {
            name.push(dns[pos + i] as char);
        }
        pos += len + 1;
    }
    if pos + 4 > dns.len() {
        return None;
    }
    Some(Question { name, question_end: pos + 4 })
}

fn build_nxdomain(query: &[u8], question_end: usize) -> Vec<u8> {
    let mut reply = query[..question_end].to_vec();
    reply[2] = 0x81; // QR=1, RD=1
    reply[3] = 0x83; // RA=1, RCODE=3 (NXDOMAIN)
    reply[4] = 0;
    reply[5] = 1; // QDCOUNT
    for b in reply.iter_mut().take(12).skip(6) {
        *b = 0; // AN/NS/AR counts
    }
    reply
}

fn ip_checksum(data: &[u8]) -> u16 {
    let mut sum: u32 = 0;
    let mut i = 0;
    while i + 1 < data.len() {
        sum += ((data[i] as u32) << 8) | data[i + 1] as u32;
        i += 2;
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    !(sum as u16)
}

pub fn build_udp_packet(src_ip: [u8; 4], dst_ip: [u8; 4], src_port: u16, dst_port: u16, payload: &[u8]) -> Vec<u8> {
    let total = 20 + 8 + payload.len();
    let mut p = Vec::with_capacity(total);
    p.push(0x45);
    p.push(0);
    p.extend_from_slice(&(total as u16).to_be_bytes());
    p.extend_from_slice(&[0, 0]);
    p.extend_from_slice(&[0x40, 0x00]);
    p.push(64);
    p.push(17);
    p.extend_from_slice(&[0, 0]);
    p.extend_from_slice(&src_ip);
    p.extend_from_slice(&dst_ip);
    let sum = ip_checksum(&p[..20]);
    p[10] = (sum >> 8) as u8;
    p[11] = sum as u8;
    p.extend_from_slice(&src_port.to_be_bytes());
    p.extend_from_slice(&dst_port.to_be_bytes());
    p.extend_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
    p.extend_from_slice(&[0, 0]); // UDP checksum optional over IPv4
    p.extend_from_slice(payload);
    p
}

pub fn process_packet(bl: &Blocklist, pkt: &[u8]) -> Outcome {
    if pkt.len() < 28 || (pkt[0] >> 4) != 4 {
        return Outcome::Ignore;
    }
    let ihl = ((pkt[0] & 0x0F) as usize) * 4;
    if ihl < 20 || pkt.len() < ihl + 8 {
        return Outcome::Ignore;
    }
    if pkt[9] != 17 || pkt[16..20] != VPN_DNS {
        return Outcome::Ignore; // UDP to the fake resolver only
    }
    let src_port = u16_at(pkt, ihl);
    let dst_port = u16_at(pkt, ihl + 2);
    if dst_port != 53 {
        return Outcome::Ignore;
    }
    let udp_length = u16_at(pkt, ihl + 4);
    let dns_start = ihl + 8;
    let dns_end = pkt.len().min(ihl + udp_length);
    if dns_end < dns_start || dns_end - dns_start < 17 {
        return Outcome::Ignore;
    }
    let dns = &pkt[dns_start..dns_end];
    let flags = u16_at(dns, 2);
    let questions = u16_at(dns, 4);
    if flags & 0x8000 != 0 || questions < 1 {
        return Outcome::Ignore;
    }
    let Some(q) = parse_question(dns) else { return Outcome::Ignore };
    let src_ip = [pkt[12], pkt[13], pkt[14], pkt[15]];

    if bl.block_rule(&q.name).is_some() {
        let reply = build_nxdomain(dns, q.question_end);
        let packet = build_udp_packet(VPN_DNS, src_ip, 53, src_port as u16, &reply);
        Outcome::Blocked { host: q.name, packet }
    } else {
        Outcome::Forward { src_ip, src_port: src_port as u16, dns: dns.to_vec() }
    }
}
