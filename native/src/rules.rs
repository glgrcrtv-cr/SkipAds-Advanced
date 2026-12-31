//! AdGuard / uBlock style filter parser and ReDoS-guarded matcher.
//! Behaviour mirrors the former Kotlin `AdGuardFilterParser`.

use fancy_regex::{Regex as FRegex, RegexBuilder};
use regex::Regex;
use std::sync::OnceLock;

pub const MAX_REGEX_LENGTH: usize = 180;
pub const MAX_RULES_LIMIT: usize = 2000;
pub const MAX_INPUT_SAMPLE_LENGTH: usize = 512;
const BACKTRACK_LIMIT: usize = 200_000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Text,
    Regex,
    Exception,
    NetworkDomain,
    Comment,
    Invalid,
}

impl Kind {
    pub fn as_str(self) -> &'static str {
        match self {
            Kind::Text => "TEXT",
            Kind::Regex => "REGEX",
            Kind::Exception => "EXCEPTION",
            Kind::NetworkDomain => "NETWORK_DOMAIN",
            Kind::Comment => "COMMENT",
            Kind::Invalid => "INVALID",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Action {
    Click,
    Back,
    Scroll,
    Close,
    Dismiss,
}

impl Action {
    pub fn from_id(value: &str) -> Action {
        match value.trim().to_lowercase().as_str() {
            "back" => Action::Back,
            "scroll" | "scroll_next" | "swipe" => Action::Scroll,
            "close" | "close_ad" | "sequence" => Action::Close,
            "dismiss" | "hide" => Action::Dismiss,
            _ => Action::Click,
        }
    }
    pub fn id(self) -> &'static str {
        match self {
            Action::Click => "click",
            Action::Back => "back",
            Action::Scroll => "scroll",
            Action::Close => "close",
            Action::Dismiss => "dismiss",
        }
    }
}

#[derive(Clone)]
pub struct ParsedRule {
    pub raw: String,
    pub kind: Kind,
    pub pattern: String,
    pub packages: Vec<String>,
    pub action: Action,
    pub action_explicit: bool,
    pub case_sensitive: bool,
    pub important: bool,
    pub error: Option<String>,
    pub regex: Option<FRegex>,
    pub network_allow: bool,
    pub dns_scope: bool,
}

impl ParsedRule {
    fn new(raw: &str, kind: Kind, pattern: &str) -> ParsedRule {
        ParsedRule {
            raw: raw.to_string(),
            kind,
            pattern: pattern.to_string(),
            packages: Vec::new(),
            action: Action::Click,
            action_explicit: false,
            case_sensitive: false,
            important: false,
            error: None,
            regex: None,
            network_allow: false,
            dns_scope: false,
        }
    }
}

struct Statics {
    nested_quantifier: Regex,
    backref: Regex,
    unbounded_alt: Regex,
    domain_rule: Regex,
    hosts_line: Regex,
    bare_domain: Regex,
}

fn statics() -> &'static Statics {
    static S: OnceLock<Statics> = OnceLock::new();
    S.get_or_init(|| Statics {
        nested_quantifier: Regex::new(
            r"\((?:[^()\\]|\\.)*(?:[+*]|\{\d+,\d*\})(?:[^()\\]|\\.)*\)\s*(?:[+*]|\{\d+,\d*\})",
        )
        .unwrap(),
        backref: Regex::new(r"\\[1-9]").unwrap(),
        unbounded_alt: Regex::new(r"\((?:[^()\\]|\\.)*\|(?:[^()\\]|\\.)*\)\s*(?:[+*]|\{\d{2,})").unwrap(),
        domain_rule: Regex::new(r"^\|\|([a-zA-Z0-9.*-]+)\^?$").unwrap(),
        hosts_line: Regex::new(
            r"^(?:0\.0\.0\.0|127\.0\.0\.1|::1?)\s+([A-Za-z0-9._-]+)(?:\s+#.*)?$",
        )
        .unwrap(),
        bare_domain: Regex::new(r"^[a-zA-Z0-9][a-zA-Z0-9-]*(?:\.[a-zA-Z0-9-]+)+$").unwrap(),
    })
}

const HOSTS_IGNORED: [&str; 7] = [
    "localhost",
    "localhost.localdomain",
    "local",
    "broadcasthost",
    "ip6-localhost",
    "ip6-loopback",
    "0.0.0.0",
];

#[derive(Default)]
struct Modifiers {
    packages: Vec<String>,
    action: Option<Action>,
    case_sensitive: bool,
    important: bool,
    dns: bool,
}

fn starts_with_ci(token: &str, prefix: &str) -> bool {
    token.len() >= prefix.len()
        && token.is_char_boundary(prefix.len())
        && token[..prefix.len()].eq_ignore_ascii_case(prefix)
}

fn parse_modifiers(mod_str: &str) -> Modifiers {
    let mut m = Modifiers::default();
    if mod_str.trim().is_empty() {
        return m;
    }
    for token in mod_str.split(',').map(str::trim).filter(|t| !t.is_empty()) {
        if starts_with_ci(token, "app=") || starts_with_ci(token, "domain=") {
            let value = token.split_once('=').map(|x| x.1).unwrap_or("");
            for p in value.split('|').map(|p| p.trim().to_lowercase()).filter(|p| !p.is_empty()) {
                if !m.packages.contains(&p) {
                    m.packages.push(p);
                }
            }
        } else if starts_with_ci(token, "action=") {
            let value = token.split_once('=').map(|x| x.1).unwrap_or("");
            m.action = Some(Action::from_id(value));
        } else if token.eq_ignore_ascii_case("match-case") || token.eq_ignore_ascii_case("case") {
            m.case_sensitive = true;
        } else if token.eq_ignore_ascii_case("important") {
            m.important = true;
        } else if token.eq_ignore_ascii_case("dns") {
            m.dns = true;
        }
    }
    m
}

/// Splits `body$modifiers` at the first unescaped `$` that is not inside a /regex/ literal.
fn split_modifiers(input: &str) -> (String, String) {
    let chars: Vec<char> = input.chars().collect();
    let mut inside_regex = false;
    let mut escaped = false;
    for i in 0..chars.len() {
        let ch = chars[i];
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if ch == '/' {
            if inside_regex {
                inside_regex = false;
            } else {
                let is_start = i == 0
                    || (i >= 2 && chars[i - 2] == '#' && chars[i - 1] == '#')
                    || (i >= 3 && chars[i - 3] == '#' && chars[i - 2] == '@' && chars[i - 1] == '#');
                if is_start {
                    inside_regex = true;
                }
            }
        } else if ch == '$' && !inside_regex {
            return (chars[..i].iter().collect(), chars[i + 1..].iter().collect());
        }
    }
    (input.to_string(), String::new())
}

fn parse_regex_literal(body: &str) -> Option<(String, bool)> {
    if !body.starts_with('/') || body.chars().count() < 2 {
        return None;
    }
    let len = body.chars().count();
    let ignore_case_suffix = body.ends_with("/i");
    let plain_suffix = body.ends_with('/') && !ignore_case_suffix;
    let chars: Vec<char> = body.chars().collect();
    if ignore_case_suffix && len > 3 {
        Some((chars[1..len - 2].iter().collect(), true))
    } else if plain_suffix && len > 2 {
        Some((chars[1..len - 1].iter().collect(), false))
    } else {
        None
    }
}

fn validate_regex_safety(pattern: &str) -> Option<String> {
    let s = statics();
    if pattern.is_empty() {
        return Some("Regex vacía".into());
    }
    if pattern.chars().count() > MAX_REGEX_LENGTH {
        return Some(format!("Regex demasiado larga (máx. {} caracteres)", MAX_REGEX_LENGTH));
    }
    if s.backref.is_match(pattern) {
        return Some("No se permiten backreferences (riesgo ReDoS)".into());
    }
    if s.nested_quantifier.is_match(pattern) {
        return Some("Cuantificadores anidados inseguros (riesgo ReDoS)".into());
    }
    if s.unbounded_alt.is_match(pattern) {
        return Some("Alternación con cuantificador riesgoso (riesgo ReDoS)".into());
    }
    None
}

fn csv_packages(prefix: &str, packages: &mut Vec<String>) {
    for p in prefix.split(',').map(|p| p.trim().to_lowercase()).filter(|p| !p.is_empty()) {
        if !packages.contains(&p) {
            packages.push(p);
        }
    }
}

pub fn parse_line(original: &str) -> ParsedRule {
    let s = statics();
    let trimmed = original.trim();
    if trimmed.is_empty()
        || trimmed.starts_with('!')
        || (trimmed.starts_with('#') && !trimmed.starts_with("##") && !trimmed.starts_with("#@#"))
    {
        return ParsedRule::new(trimmed, Kind::Comment, "");
    }

    // hosts-file entry: "0.0.0.0 ads.example.com"
    if let Some(c) = s.hosts_line.captures(trimmed) {
        let host = c[1].to_lowercase();
        if HOSTS_IGNORED.contains(&host.as_str()) || !s.bare_domain.is_match(&host) {
            return ParsedRule::new(trimmed, Kind::Comment, "");
        }
        return ParsedRule::new(trimmed, Kind::NetworkDomain, &host);
    }

    let mut working = trimmed.to_string();
    let mut is_exception = false;
    if let Some(rest) = working.strip_prefix("@@") {
        is_exception = true;
        working = rest.trim().to_string();
    }

    let (body_part, modifier_part) = split_modifiers(&working);
    let mods = parse_modifiers(&modifier_part);
    let action = mods.action.unwrap_or(Action::Click);
    let action_explicit = mods.action.is_some();

    let mut scoped = mods.packages.clone();
    let mut rule_body = body_part.trim().to_string();

    let cosm_exc = rule_body.find("#@#");
    let cosm = rule_body.find("##");
    if let Some(i) = cosm_exc {
        is_exception = true;
        csv_packages(rule_body[..i].trim(), &mut scoped);
        rule_body = rule_body[i + 3..].trim().to_string();
    } else if let Some(i) = cosm {
        csv_packages(rule_body[..i].trim(), &mut scoped);
        rule_body = rule_body[i + 2..].trim().to_string();
    }

    if rule_body.is_empty() {
        let mut r = ParsedRule::new(trimmed, Kind::Invalid, "");
        r.error = Some("Patrón vacío".into());
        return r;
    }

    // Network domain rule (||example.com^)
    if let Some(c) = s.domain_rule.captures(&rule_body) {
        let domain = c[1].to_lowercase();
        let mut r = ParsedRule::new(trimmed, Kind::NetworkDomain, &domain);
        r.packages = scoped;
        r.action = action;
        r.action_explicit = action_explicit;
        r.important = mods.important;
        r.network_allow = is_exception;
        return r;
    }

    // Bare host name is a DNS rule, not UI text.
    if scoped.is_empty() && s.bare_domain.is_match(&rule_body) {
        let mut r = ParsedRule::new(trimmed, Kind::NetworkDomain, &rule_body.to_lowercase());
        r.important = mods.important;
        r.network_allow = is_exception;
        return r;
    }

    // Regex rule: /pattern/ or /pattern/i
    if let Some((pattern_body, inline_ic)) = parse_regex_literal(&rule_body) {
        if let Some(err) = validate_regex_safety(&pattern_body) {
            let mut r = ParsedRule::new(trimmed, Kind::Invalid, &pattern_body);
            r.error = Some(err);
            return r;
        }
        let ignore_case = inline_ic || !mods.case_sensitive;
        let source = if ignore_case { format!("(?i){}", pattern_body) } else { pattern_body.clone() };
        return match RegexBuilder::new(&source).backtrack_limit(BACKTRACK_LIMIT).build()
        {
            Ok(compiled) => {
                let mut r = ParsedRule::new(
                    trimmed,
                    if is_exception { Kind::Exception } else { Kind::Regex },
                    &pattern_body,
                );
                r.packages = scoped;
                r.action = action;
                r.action_explicit = action_explicit;
                r.case_sensitive = mods.case_sensitive && !inline_ic;
                r.important = mods.important;
                r.regex = Some(compiled);
                r.dns_scope = mods.dns;
                r
            }
            Err(e) => {
                let mut r = ParsedRule::new(trimmed, Kind::Invalid, &pattern_body);
                r.error = Some(format!("Sintaxis regex inválida: {}", first_line(&e.to_string())));
                r
            }
        };
    }

    // Plain keyword / cosmetic text rule
    let mut r = ParsedRule::new(
        trimmed,
        if is_exception { Kind::Exception } else { Kind::Text },
        &rule_body,
    );
    r.packages = scoped;
    r.action = action;
    r.action_explicit = action_explicit;
    r.case_sensitive = mods.case_sensitive;
    r.important = mods.important;
    r
}

fn first_line(s: &str) -> String {
    s.lines().next().unwrap_or("error").to_string()
}

pub struct MatchOutcome {
    pub matched: bool,
    pub label: String,
    pub source: String,
    pub action: Action,
    pub action_explicit: bool,
    pub blocked_by_exception: bool,
}

impl MatchOutcome {
    fn none() -> MatchOutcome {
        MatchOutcome {
            matched: false,
            label: String::new(),
            source: String::new(),
            action: Action::Click,
            action_explicit: false,
            blocked_by_exception: false,
        }
    }
}

pub struct RuleSet {
    pub rules: Vec<ParsedRule>,
}

impl RuleSet {
    /// Parses every line, drops comments and keeps at most MAX_RULES_LIMIT lines.
    pub fn from_lines<S: AsRef<str>>(lines: &[S]) -> RuleSet {
        let rules = lines
            .iter()
            .take(MAX_RULES_LIMIT)
            .map(|l| parse_line(l.as_ref()))
            .filter(|r| r.kind != Kind::Comment)
            .collect();
        RuleSet { rules }
    }

    pub fn match_text(&self, candidate: &str, package: &str) -> MatchOutcome {
        if candidate.trim().is_empty() {
            return MatchOutcome::none();
        }
        let safe: String = if candidate.chars().count() > MAX_INPUT_SAMPLE_LENGTH {
            candidate.chars().take(MAX_INPUT_SAMPLE_LENGTH).collect()
        } else {
            candidate.to_string()
        };
        let pkg = package.trim().to_lowercase();

        let exception_hit = self
            .rules
            .iter()
            .find(|r| r.kind == Kind::Exception && matches_package(r, &pkg) && matches_pattern(r, &safe));

        let mut active: Vec<&ParsedRule> = self
            .rules
            .iter()
            .filter(|r| (r.kind == Kind::Regex || r.kind == Kind::Text) && matches_package(r, &pkg))
            .collect();
        active.sort_by_key(|r| std::cmp::Reverse(r.important)); // stable

        for rule in active {
            if matches_pattern(rule, &safe) {
                if let Some(ex) = exception_hit {
                    if !rule.important {
                        return MatchOutcome {
                            matched: false,
                            label: ex.raw.clone(),
                            source: "Excepción @@".into(),
                            action: Action::Click,
                            action_explicit: false,
                            blocked_by_exception: true,
                        };
                    }
                }
                return MatchOutcome {
                    matched: true,
                    label: rule.raw.clone(),
                    source: if rule.kind == Kind::Regex { "Filtro Regex" } else { "Filtro AdGuard" }.into(),
                    action: rule.action,
                    action_explicit: rule.action_explicit,
                    blocked_by_exception: false,
                };
            }
        }
        MatchOutcome::none()
    }
}

fn matches_package(rule: &ParsedRule, pkg: &str) -> bool {
    if rule.packages.is_empty() {
        return true;
    }
    if pkg.is_empty() {
        return false;
    }
    rule.packages.iter().any(|rp| {
        pkg == rp || (rp.ends_with(".*") && pkg.starts_with(&rp[..rp.len() - 1]))
    })
}

fn matches_pattern(rule: &ParsedRule, text: &str) -> bool {
    match &rule.regex {
        Some(re) => re.is_match(text).unwrap_or(false),
        None => {
            if rule.case_sensitive {
                text.contains(&rule.pattern)
            } else {
                text.to_lowercase().contains(&rule.pattern.to_lowercase())
            }
        }
    }
}
