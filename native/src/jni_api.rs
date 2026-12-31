//! JNI surface used by `com.vindroid.skipads.nativecore.NativeCore`.
//! Every entry point is wrapped in `catch_unwind`: a panic returns the empty value instead of
//! unwinding into the JVM, and the Kotlin side falls back to its own implementation.

use crate::dns::{build_udp_packet, process_packet, Blocklist, Outcome};
use crate::rules::{parse_line, RuleSet};
use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::sys::{jbyteArray, jint, jlong, jobjectArray, jstring};
use jni::JNIEnv;
use std::collections::HashMap;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

static NEXT: AtomicI64 = AtomicI64::new(1);

fn rule_sets() -> &'static Mutex<HashMap<i64, Arc<RuleSet>>> {
    static M: OnceLock<Mutex<HashMap<i64, Arc<RuleSet>>>> = OnceLock::new();
    M.get_or_init(|| Mutex::new(HashMap::new()))
}

fn blocklists() -> &'static Mutex<HashMap<i64, Arc<Blocklist>>> {
    static M: OnceLock<Mutex<HashMap<i64, Arc<Blocklist>>>> = OnceLock::new();
    M.get_or_init(|| Mutex::new(HashMap::new()))
}

// Handles are ids into a registry, never raw pointers: a call that races with a free finds
// nothing instead of touching freed memory.
fn get_set(h: i64) -> Option<Arc<RuleSet>> {
    rule_sets().lock().ok()?.get(&h).cloned()
}

fn get_blocklist(h: i64) -> Option<Arc<Blocklist>> {
    blocklists().lock().ok()?.get(&h).cloned()
}

fn guard<T>(default: T, f: impl FnOnce() -> Option<T>) -> T {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Some(v)) => v,
        _ => default,
    }
}

fn read_string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    env.get_string(s).ok().map(|j| j.into())
}

fn string_array(env: &mut JNIEnv, items: &[String]) -> Option<jobjectArray> {
    let cls = env.find_class("java/lang/String").ok()?;
    let arr = env.new_object_array(items.len() as i32, cls, jni::objects::JObject::null()).ok()?;
    for (i, s) in items.iter().enumerate() {
        let js = env.new_string(s).ok()?;
        env.set_object_array_element(&arr, i as i32, js).ok()?;
    }
    Some(arr.into_raw())
}

fn read_string_array(env: &mut JNIEnv, arr: &JObjectArray) -> Option<Vec<String>> {
    let len = env.get_array_length(arr).ok()?;
    let mut out = Vec::with_capacity(len as usize);
    for i in 0..len {
        let obj = env.get_object_array_element(arr, i).ok()?;
        out.push(read_string(env, &JString::from(obj))?);
    }
    Some(out)
}

fn bool_s(b: bool) -> String {
    if b { "1" } else { "0" }.to_string()
}

#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        env.new_string(concat!("skipads_core ", env!("CARGO_PKG_VERSION"))).ok().map(|s| s.into_raw())
    })
}

/// Returns [raw, type, pattern, packages(\n-joined), action, actionExplicit, caseSensitive,
/// important, error, networkAllow, dnsScope].
#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeParseLine(
    mut env: JNIEnv,
    _class: JClass,
    line: JString,
) -> jobjectArray {
    guard(std::ptr::null_mut(), || {
        let line = read_string(&mut env, &line)?;
        let r = parse_line(&line);
        let fields = vec![
            r.raw.clone(),
            r.kind.as_str().to_string(),
            r.pattern.clone(),
            r.packages.join("\n"),
            r.action.id().to_string(),
            bool_s(r.action_explicit),
            bool_s(r.case_sensitive),
            bool_s(r.important),
            r.error.clone().unwrap_or_default(),
            bool_s(r.network_allow),
            bool_s(r.dns_scope),
        ];
        string_array(&mut env, &fields)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeRulesCreate(
    mut env: JNIEnv,
    _class: JClass,
    lines: JObjectArray,
) -> jlong {
    guard(0, || {
        let lines = read_string_array(&mut env, &lines)?;
        let set = Arc::new(RuleSet::from_lines(&lines));
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        rule_sets().lock().ok()?.insert(id, set);
        Some(id)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeRulesFree(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    guard((), || {
        rule_sets().lock().ok()?.remove(&handle);
        Some(())
    })
}

/// Returns [matched, label, source, action, actionExplicit, blockedByException] or null.
#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeMatch(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    text: JString,
    package: JString,
) -> jobjectArray {
    guard(std::ptr::null_mut(), || {
        let set = get_set(handle)?;
        let text = read_string(&mut env, &text)?;
        let package = read_string(&mut env, &package)?;
        let m = set.match_text(&text, &package);
        if !m.matched && !m.blocked_by_exception {
            return None; // null = no match: avoids allocating strings for the common case
        }
        let fields = vec![
            bool_s(m.matched),
            m.label,
            m.source,
            m.action.id().to_string(),
            bool_s(m.action_explicit),
            bool_s(m.blocked_by_exception),
        ];
        string_array(&mut env, &fields)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeDnsCreate(
    _env: JNIEnv,
    _class: JClass,
    rules_handle: jlong,
) -> jlong {
    guard(0, || {
        let set = get_set(rules_handle)?;
        let bl = Arc::new(Blocklist::build(&set));
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        blocklists().lock().ok()?.insert(id, bl);
        Some(id)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeDnsRuleCount(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    guard(0, || get_blocklist(handle).map(|b| b.rule_count() as jint))
}

#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeDnsFree(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    guard((), || {
        blocklists().lock().ok()?.remove(&handle);
        Some(())
    })
}

/// Encoded result, or null to drop the packet:
///  [1][u16 hostLen][host][ip packet]            blocked: write the packet back
///  [2][srcIp x4][srcPort u16][dns query]        forward upstream
#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeDnsProcess(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    packet: JByteArray,
    length: jint,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let bl = get_blocklist(handle)?;
        let mut data = env.convert_byte_array(&packet).ok()?;
        data.truncate(length.max(0) as usize);
        let out = match process_packet(&bl, &data) {
            Outcome::Ignore => return None,
            Outcome::Blocked { host, packet } => {
                let hb = host.as_bytes();
                let mut v = Vec::with_capacity(3 + hb.len() + packet.len());
                v.push(1);
                v.extend_from_slice(&(hb.len() as u16).to_be_bytes());
                v.extend_from_slice(hb);
                v.extend_from_slice(&packet);
                v
            }
            Outcome::Forward { src_ip, src_port, dns } => {
                let mut v = Vec::with_capacity(7 + dns.len());
                v.push(2);
                v.extend_from_slice(&src_ip);
                v.extend_from_slice(&src_port.to_be_bytes());
                v.extend_from_slice(&dns);
                v
            }
        };
        env.byte_array_from_slice(&out).ok().map(|a| a.into_raw())
    })
}

/// Wraps an upstream DNS reply into an IPv4/UDP packet from the fake resolver to the client.
#[no_mangle]
pub extern "system" fn Java_com_vindroid_skipads_nativecore_NativeCore_nativeBuildReply(
    env: JNIEnv,
    _class: JClass,
    src_ip: JByteArray,
    src_port: jint,
    payload: JByteArray,
    length: jint,
) -> jbyteArray {
    guard(std::ptr::null_mut(), || {
        let ip = env.convert_byte_array(&src_ip).ok()?;
        if ip.len() != 4 {
            return None;
        }
        let mut data = env.convert_byte_array(&payload).ok()?;
        data.truncate(length.max(0) as usize);
        let pkt = build_udp_packet(
            crate::dns::VPN_DNS,
            [ip[0], ip[1], ip[2], ip[3]],
            53,
            src_port as u16,
            &data,
        );
        env.byte_array_from_slice(&pkt).ok().map(|a| a.into_raw())
    })
}
