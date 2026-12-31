use crate::dns::{build_udp_packet, process_packet, Blocklist, Outcome};
use crate::rules::{parse_line, Action, Kind, RuleSet};

fn set(lines: &[&str]) -> RuleSet {
    RuleSet::from_lines(lines)
}

#[test]
fn comments_and_hosts() {
    assert_eq!(parse_line("! hi").kind, Kind::Comment);
    assert_eq!(parse_line("# hi").kind, Kind::Comment);
    assert_eq!(parse_line("").kind, Kind::Comment);
    let h = parse_line("0.0.0.0 Ads.Example.com");
    assert_eq!(h.kind, Kind::NetworkDomain);
    assert_eq!(h.pattern, "ads.example.com");
    assert_eq!(parse_line("127.0.0.1 localhost").kind, Kind::Comment);
}

#[test]
fn domain_rules_and_exceptions() {
    let r = parse_line("||doubleclick.net^");
    assert_eq!(r.kind, Kind::NetworkDomain);
    assert!(!r.network_allow);
    let a = parse_line("@@||ok.example.com^");
    assert!(a.network_allow);
    let bare = parse_line("ads.example.com");
    assert_eq!(bare.kind, Kind::NetworkDomain);
}

#[test]
fn regex_with_modifiers() {
    let r = parse_line(r"/^(patrocinado|publicidad|sponsored)$/i$app=com.facebook.katana|com.instagram.android,action=close");
    assert_eq!(r.kind, Kind::Regex);
    assert_eq!(r.action, Action::Close);
    assert!(r.action_explicit);
    assert_eq!(r.packages, vec!["com.facebook.katana", "com.instagram.android"]);
    let rs = set(&[r.raw.as_str()]);
    let m = rs.match_text("Publicidad", "com.facebook.katana");
    assert!(m.matched);
    assert_eq!(m.source, "Filtro Regex");
    assert_eq!(m.action, Action::Close);
    assert!(!rs.match_text("Registro de publicidad", "com.facebook.katana").matched);
    assert!(!rs.match_text("Publicidad", "com.other.app").matched);
}

#[test]
fn unsafe_regex_rejected() {
    assert_eq!(parse_line(r"/(a+)+$/").kind, Kind::Invalid);
    assert_eq!(parse_line(r"/(a)\1/").kind, Kind::Invalid);
    assert_eq!(parse_line("/[unclosed/").kind, Kind::Invalid);
    let long = format!("/{}/", "a".repeat(200));
    assert_eq!(parse_line(&long).kind, Kind::Invalid);
}

#[test]
fn lookahead_supported() {
    let rs = set(&[r"/^(?!skip intro).*omitir/i"]);
    assert!(rs.match_text("Omitir anuncio", "x").matched);
}

#[test]
fn exception_and_important() {
    let rs = set(&["/(skip|saltar)/i$action=click", "@@/(skip intro)/i"]);
    assert!(rs.match_text("Skip Ad", "x").matched);
    let blocked = rs.match_text("skip intro", "x");
    assert!(!blocked.matched && blocked.blocked_by_exception);
    let rs2 = set(&["/(skip|saltar)/i$important", "@@/(skip intro)/i"]);
    assert!(rs2.match_text("skip intro", "x").matched);
}

#[test]
fn text_rule_case() {
    let rs = set(&["Ocultar anuncio$app=com.facebook.katana"]);
    assert!(rs.match_text("ocultar ANUNCIO ahora", "com.facebook.katana").matched);
    let cs = set(&["Ocultar$match-case"]);
    assert!(!cs.match_text("ocultar", "x").matched);
}

#[test]
fn package_wildcard() {
    let rs = set(&["Foo$app=com.google.*"]);
    assert!(rs.match_text("foo", "com.google.android.youtube").matched);
    assert!(!rs.match_text("foo", "org.other").matched);
}

fn bl(lines: &[&str]) -> Blocklist {
    Blocklist::build(&set(lines))
}

#[test]
fn blocklist_rules() {
    let b = bl(&["||doubleclick.net^", "@@||good.doubleclick.net^", "||ads*.example.com^", r"/tracker\.[a-z]+$/$dns"]);
    assert!(b.block_rule("doubleclick.net").is_some());
    assert!(b.block_rule("x.y.DoubleClick.net.").is_some());
    assert!(b.block_rule("good.doubleclick.net").is_none());
    assert!(b.block_rule("sub.good.doubleclick.net").is_none());
    assert!(b.block_rule("ads12.example.com").is_some());
    assert!(b.block_rule("example.com").is_none());
    assert!(b.block_rule("tracker.biz").is_some());
    assert!(b.block_rule("wikipedia.org").is_none());
    assert_eq!(b.rule_count(), 3);
}

fn query_packet(name: &str, src_port: u16) -> Vec<u8> {
    let mut dns = vec![0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0];
    for label in name.split('.') {
        dns.push(label.len() as u8);
        dns.extend_from_slice(label.as_bytes());
    }
    dns.extend_from_slice(&[0, 0, 1, 0, 1]);
    build_udp_packet([10, 77, 0, 2], [10, 77, 0, 1], src_port, 53, &dns)
}

#[test]
fn packets_blocked_and_forwarded() {
    let b = bl(&["||ads.example.com^"]);
    match process_packet(&b, &query_packet("ads.example.com", 40000)) {
        Outcome::Blocked { host, packet } => {
            assert_eq!(host, "ads.example.com");
            assert_eq!(packet[0], 0x45);
            assert_eq!(&packet[12..16], &[10, 77, 0, 1]);
            assert_eq!(&packet[16..20], &[10, 77, 0, 2]);
            let dns = &packet[28..];
            assert_eq!(dns[2], 0x81);
            assert_eq!(dns[3], 0x83);
            assert_eq!(&dns[0..2], &[0x12, 0x34]);
        }
        _ => panic!("expected blocked"),
    }
    match process_packet(&b, &query_packet("wikipedia.org", 40001)) {
        Outcome::Forward { src_ip, src_port, dns } => {
            assert_eq!(src_ip, [10, 77, 0, 2]);
            assert_eq!(src_port, 40001);
            assert_eq!(&dns[0..2], &[0x12, 0x34]);
        }
        _ => panic!("expected forward"),
    }
    // wrong destination / not UDP / garbage
    let wrong = build_udp_packet([10, 77, 0, 2], [8, 8, 8, 8], 1, 53, &[0; 20]);
    assert!(matches!(process_packet(&b, &wrong), Outcome::Ignore));
    assert!(matches!(process_packet(&b, &[1, 2, 3]), Outcome::Ignore));
}

#[test]
fn ip_checksum_valid() {
    let p = build_udp_packet([10, 77, 0, 1], [10, 77, 0, 2], 53, 4000, &[1, 2, 3]);
    let mut sum: u32 = 0;
    for i in (0..20).step_by(2) {
        sum += ((p[i] as u32) << 8) | p[i + 1] as u32;
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    assert_eq!(sum as u16, 0xFFFF);
}
