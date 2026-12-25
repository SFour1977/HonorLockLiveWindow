//! HonorLockLiveWindow Rust 核心 · v1.7.0 特别版
//!
//! 通过 JNI 为 Kotlin/SystemUI 壳提供高频纯逻辑：
//! 1. 导航折叠胶囊文本解析（预编译正则，零重复编译开销）；
//! 2. 导航实况文本判定；
//! 3. 外部实况 feed 文件扫描 / JSON 解析 / TTL 过滤 / 800ms 缓存。
//!
//! 所有 JNI 入口都包裹 catch_unwind，任何 Rust 侧异常都只回退到 Kotlin 实现，不会拖垮 SystemUI。

use std::collections::HashMap;
use std::fs;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use regex::Regex;
use serde_json::{json, Value};

const PART_SEP: char = '\u{1f}';
const FIELD_SEP: char = '\u{1f}';

fn time_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^(?:剩余|还需|约)?\s*(?:[0-9]+\s*(?:小时|分钟|分|秒)\s*)+$").unwrap())
}

fn dist_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:剩余|还需|约)?\s*[0-9]+(?:\.[0-9]+)?\s*(?:公里|千米|km|米|m)$").unwrap()
    })
}

fn eta_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^(?:预计|约)?\s*([0-9]{1,2})[:：]([0-9]{2})\s*(?:到达|到)?$").unwrap())
}

fn numeric_only_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^[0-9\s.%:：]+$").unwrap())
}

fn feed_name_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^feed( \([0-9]+\))?\.json$").unwrap())
}

fn compact_ws(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        if !ch.is_whitespace() {
            out.push(ch);
        }
    }
    out
}

fn clean_app_prefix(raw: &str, app_name: &str) -> String {
    let mut t = raw.trim().to_string();
    if !app_name.is_empty() {
        let al = app_name.to_lowercase();
        for sep in [" · ", "·", " "] {
            let prefix = format!("{}{}", al, sep);
            if t.to_lowercase().starts_with(&prefix) {
                let plen = prefix.chars().count();
                t = t.chars().skip(plen).collect::<String>().trim().to_string();
                break;
            }
        }
    }
    t
}

fn kotlin_eq_ignore_case(a: &str, b: &str) -> bool {
    a.eq_ignore_ascii_case(b) || (a.to_lowercase() == b.to_lowercase())
}

fn label_words() -> &'static [&'static str] {
    &[
        "剩余时间", "剩余距离", "预计到达", "预计到达时间", "当前道路", "导航中",
        "实时更新", "打开导航", "剩余", "距离", "时间", "到达",
    ]
}

fn is_road_like(t: &str, title_trim: &str, app_name: &str) -> bool {
    if t.is_empty() || t == title_trim || kotlin_eq_ignore_case(t, app_name) || label_words().contains(&t) {
        return false;
    }
    if t.contains("地图") || t.contains("导航") || t.to_lowercase().contains("yoyo") {
        return false;
    }
    if t.contains("剩余") || t.contains("预计") || t.contains("到达") {
        return false;
    }
    let units = t.encode_utf16().count();
    if !(2..=24).contains(&units) || numeric_only_re().is_match(t) {
        return false;
    }
    let c = compact_ws(t);
    if time_re().is_match(&c) || dist_re().is_match(&c) || eta_re().is_match(&c) {
        return false;
    }
    true
}

fn strip_time_prefixes(s: &str) -> String {
    let mut t = s;
    if let Some(rest) = t.strip_prefix("剩余") {
        t = rest;
    }
    if let Some(rest) = t.strip_prefix("还需") {
        t = rest;
    }
    if let Some(rest) = t.strip_prefix("约") {
        t = rest;
    }
    t.to_string()
}

fn split_segments(raw: &str) -> Vec<String> {
    raw.split(|ch| matches!(ch, '·' | '•' | '|' | '，' | ',' | ';' | '；'))
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
        .collect()
}

fn add_segment(
    raw: &str,
    title_trim: &str,
    app_name: &str,
    times: &mut Vec<String>,
    dists: &mut Vec<String>,
    etas: &mut Vec<String>,
    roads: &mut Vec<String>,
) {
    let trimmed = raw
        .trim()
        .trim_matches(|ch| matches!(ch, '·' | '•' | '|' | '，' | ',' | ';' | '；' | ' ' | '\t'))
        .trim();
    if trimmed.is_empty() {
        return;
    }
    let t = clean_app_prefix(trimmed, app_name);
    if t.is_empty() || t == title_trim || kotlin_eq_ignore_case(&t, app_name) {
        return;
    }
    let compact = compact_ws(&t);
    if let Some(eta) = eta_re().captures(&compact) {
        let hh = eta.get(1).map(|m| m.as_str()).unwrap_or("").to_string();
        let mm = eta.get(2).map(|m| m.as_str()).unwrap_or("").to_string();
        let hh_pad = if hh.len() == 1 { format!("0{}", hh) } else { hh };
        let value = format!("{}:{}到达", hh_pad, mm);
        if !etas.contains(&value) {
            etas.push(value);
        }
        return;
    }
    if time_re().is_match(&compact) {
        let v = strip_time_prefixes(&compact);
        if !v.is_empty() && !times.contains(&v) {
            times.push(v);
        }
        return;
    }
    if dist_re().is_match(&compact) {
        let v = strip_time_prefixes(&compact);
        if !v.is_empty() && !dists.contains(&v) {
            dists.push(v);
        }
        return;
    }
    if is_road_like(&t, title_trim, app_name) && !roads.contains(&t) {
        roads.push(t);
    }
}

fn nav_parse(title: &str, app_name: &str, raw_parts: &[String], fallback_subtitle: &str) -> (String, String) {
    let title_trim = title.trim();
    let mut times: Vec<String> = Vec::new();
    let mut dists: Vec<String> = Vec::new();
    let mut etas: Vec<String> = Vec::new();
    let mut roads: Vec<String> = Vec::new();

    let mut all_texts: Vec<String> = raw_parts
        .iter()
        .filter(|s| !s.trim().is_empty())
        .cloned()
        .collect();
    if !fallback_subtitle.trim().is_empty() {
        all_texts.push(fallback_subtitle.to_string());
    }

    for raw in &all_texts {
        let segs = split_segments(raw);
        if segs.len() > 1 {
            for seg in &segs {
                add_segment(seg, title_trim, app_name, &mut times, &mut dists, &mut etas, &mut roads);
            }
        } else {
            add_segment(raw, title_trim, app_name, &mut times, &mut dists, &mut etas, &mut roads);
        }
    }

    let detail_parts: Vec<&String> = [times.first(), dists.first(), etas.first()]
        .into_iter()
        .flatten()
        .collect();
    let detail = detail_parts
        .iter()
        .map(|s| s.as_str())
        .collect::<Vec<_>>()
        .join(" · ");

    let mut road = String::new();
    let fallback_cleaned = clean_app_prefix(fallback_subtitle, app_name);
    let fallback_segs = split_segments(&fallback_cleaned);
    if fallback_segs.len() > 1 {
        road = fallback_segs
            .iter()
            .find(|s| is_road_like(s, title_trim, app_name))
            .cloned()
            .unwrap_or_default();
    } else if is_road_like(&fallback_cleaned, title_trim, app_name) {
        road = fallback_cleaned;
    }
    if road.is_empty() {
        road = roads
            .iter()
            .find(|r| r.as_str() != title_trim)
            .cloned()
            .unwrap_or_default();
    }
    if kotlin_eq_ignore_case(&road, app_name) || road == title_trim {
        road.clear();
    }
    (road, detail)
}

fn looks_like_nav_texts(raw_parts: &[String]) -> bool {
    let mut has_time = false;
    let mut has_dist = false;
    let mut has_eta = false;
    for raw in raw_parts {
        let mut segs = split_segments(raw);
        let rt = raw.trim();
        if !rt.is_empty() && !segs.iter().any(|s| s == rt) {
            segs.push(rt.to_string());
        } else if segs.is_empty() && !rt.is_empty() {
            segs.push(rt.to_string());
        }
        for seg in segs {
            if seg.is_empty() {
                continue;
            }
            let c = compact_ws(&seg);
            if eta_re().is_match(&c) {
                has_eta = true;
            } else if time_re().is_match(&c) {
                has_time = true;
            } else if dist_re().is_match(&c) {
                has_dist = true;
            }
        }
    }
    [has_time, has_dist, has_eta].into_iter().filter(|b| *b).count() >= 2
}

// ---------------- 外部实况 feed 读取 ----------------

struct CacheState {
    at: i64,
    ts: i64,
    ttl: i64,
    json: Option<String>,
}

static FEED_CACHE: Mutex<CacheState> = Mutex::new(CacheState {
    at: 0,
    ts: 0,
    ttl: 0,
    json: None,
});

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn json_str(v: &Value, key: &str, default: &str) -> String {
    match v.get(key) {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Null) | None => default.to_string(),
        Some(other) => other.to_string(),
    }
}

fn json_i64(v: &Value, key: &str, default: i64) -> i64 {
    match v.get(key) {
        Some(Value::Number(n)) => n.as_i64().unwrap_or(default),
        Some(Value::String(s)) => s.trim().parse::<i64>().unwrap_or(default),
        _ => default,
    }
}

fn json_f64(v: &Value, key: &str, default: f64) -> f64 {
    match v.get(key) {
        Some(Value::Number(n)) => n.as_f64().unwrap_or(default),
        Some(Value::String(s)) => s.trim().parse::<f64>().unwrap_or(default),
        _ => default,
    }
}

fn json_str_list(v: &Value, key: &str) -> Vec<String> {
    let Some(arr) = v.get(key).and_then(|x| x.as_array()) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for item in arr {
        let s = match item {
            Value::String(s) => s.trim().to_string(),
            Value::Number(n) => n.to_string(),
            Value::Bool(b) => b.to_string(),
            _ => String::new(),
        };
        if !s.is_empty() {
            out.push(s);
        }
    }
    out
}

fn parse_color(s: &str) -> i32 {
    if s.trim().is_empty() {
        return 0;
    }
    let v = s.trim().trim_start_matches('#');
    match v.len() {
        6 => match u32::from_str_radix(v, 16) {
            Ok(n) => (0xFF00_0000u32 | n) as i32,
            Err(_) => 0,
        },
        8 => match u32::from_str_radix(v, 16) {
            Ok(n) => n as i32,
            Err(_) => 0,
        },
        _ => 0,
    }
}

fn normalize_feed(v: &Value, ts_override: Option<i64>) -> Option<(Value, i64, i64)> {
    let obj = v.as_object()?;
    let mut id = obj.get("id").and_then(|x| x.as_str()).unwrap_or("feed").to_string();
    if id.trim().is_empty() {
        id = "feed".to_string();
    }
    let typ = obj
        .get("type")
        .and_then(|x| x.as_str())
        .unwrap_or("generic")
        .to_lowercase();
    let mut route_val = Value::Null;
    if let Some(arr) = obj.get("route").and_then(|x| x.as_array()) {
        let mut pts: Vec<Value> = Vec::new();
        for p in arr {
            if let Some(pair) = p.as_array() {
                if pair.len() >= 2 {
                    let x = pair[0].as_f64().or_else(|| pair[0].as_str().and_then(|s| s.parse().ok())).unwrap_or(0.0);
                    let y = pair[1].as_f64().or_else(|| pair[1].as_str().and_then(|s| s.parse().ok())).unwrap_or(0.0);
                    pts.push(json!([x, y]));
                }
            }
        }
        if pts.len() >= 2 {
            route_val = Value::Array(pts);
        }
    }
    let timestamp = json_i64(v, "timestamp", 0);
    let ts = ts_override.unwrap_or(if timestamp > 0 { timestamp } else { 0 });
    let ttl_ms = json_i64(v, "ttlMs", 60000);
    let accent_str = json_str(v, "accent", "");
    let arrow_str = {
        let a = json_str(v, "arrow", "straight");
        if a.is_empty() { "straight".to_string() } else { a }
    };
    let normalized = json!({
        "id": id,
        "type": typ,
        "pkg": json_str(v, "pkg", ""),
        "appName": json_str(v, "appName", ""),
        "title": json_str(v, "title", ""),
        "subtitle": json_str(v, "subtitle", ""),
        "badge": json_str(v, "badge", ""),
        "lines": json_str_list(v, "lines"),
        "steps": json_str_list(v, "steps"),
        "stepIndex": json_i64(v, "stepIndex", -1),
        "progress": json_i64(v, "progress", -1),
        "instruction": json_str(v, "instruction", ""),
        "road": json_str(v, "road", ""),
        "arrow": arrow_str,
        "lanes": json_str_list(v, "lanes"),
        "activeLane": json_i64(v, "activeLane", -1),
        "remainDistance": json_str(v, "remainDistance", ""),
        "remainTime": json_str(v, "remainTime", ""),
        "eta": json_str(v, "eta", ""),
        "speed": json_str(v, "speed", ""),
        "carProgress": json_f64(v, "carProgress", -1.0),
        "route": route_val,
        "accent": accent_str,
        "timestamp": ts,
        "ttlMs": ttl_ms,
    });
    Some((normalized, ts, ttl_ms))
}

fn read_active_feed(dir: &str, now: i64) -> Option<String> {
    if let Ok(mut cache) = FEED_CACHE.lock() {
        if cache.at != 0 && now >= cache.at && now - cache.at < 800 {
            if let Some(j) = &cache.json {
                let ttl = cache.ttl.clamp(1500, 86_400_000);
                if now - cache.ts <= ttl && cache.ts - now <= 60_000 {
                    return Some(j.clone());
                }
            } else {
                return None;
            }
        }
    }

    let mut best: Option<(i64, String)> = None;
    let path = Path::new(dir);
    if path.exists() {
        if let Ok(entries) = fs::read_dir(path) {
            for entry in entries.flatten() {
                let p = entry.path();
                if !p.is_file() {
                    continue;
                }
                let fname = match p.file_name().and_then(|s| s.to_str()) {
                    Some(n) => n,
                    None => continue,
                };
                if !feed_name_re().is_match(fname) {
                    continue;
                }
                let text = match fs::read_to_string(&p) {
                    Ok(t) => t,
                    Err(_) => continue,
                };
                let val: Value = match serde_json::from_str(&text) {
                    Ok(v) => v,
                    Err(_) => continue,
                };
                let mtime = entry
                    .metadata()
                    .ok()
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                    .map(|d| d.as_millis() as i64)
                    .unwrap_or(0);
                let raw_ts = json_i64(&val, "timestamp", 0);
                let ts = if raw_ts > 0 { raw_ts } else { mtime };
                let ttl_raw = json_i64(&val, "ttlMs", 60000);
                let ttl = ttl_raw.clamp(1500, 86_400_000);
                if now - ts > ttl || ts - now > 60_000 {
                    continue;
                }
                let Some((norm, nts, nttl)) = normalize_feed(&val, Some(ts)) else {
                    continue;
                };
                let nttl = nttl.clamp(1500, 86_400_000);
                if best.as_ref().map(|(bts, _)| ts >= *bts).unwrap_or(true) {
                    if let Ok(s) = serde_json::to_string(&norm) {
                        best = Some((ts, s));
                    }
                }
                let _ = nts;
                let _ = nttl;
            }
        }
    }

    let json_out = best.as_ref().map(|(_, s)| s.clone());
    let (best_ts, best_ttl) = if let Some((ts, s)) = &best {
        let v: Value = serde_json::from_str(s).unwrap_or(Value::Null);
        (json_i64(&v, "timestamp", *ts), json_i64(&v, "ttlMs", 60000))
    } else {
        (0, 0)
    };
    if let Ok(mut cache) = FEED_CACHE.lock() {
        cache.at = now;
        cache.ts = best_ts;
        cache.ttl = best_ttl;
        cache.json = json_out.clone();
    }
    json_out
}

fn map_rows(rows: Vec<Vec<String>>) -> Vec<HashMap<String, String>> {
    rows.into_iter()
        .map(|r| {
            let mut m = HashMap::new();
            m.insert("road".to_string(), r.get(0).cloned().unwrap_or_default());
            m.insert("detail".to_string(), r.get(1).cloned().unwrap_or_default());
            m
        })
        .collect()
}

fn get_string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s)
        .map(|js| js.into())
        .unwrap_or_default()
}

// ---------------- JNI 导出 ----------------

#[no_mangle]
pub extern "system" fn Java_com_doubao_honorlive_RustCore_nativeVersion<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    match env.new_string("rust-core 1.7.0") {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_doubao_honorlive_RustCore_nativeNavParse<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    title: JString<'local>,
    app_name: JString<'local>,
    raw_parts: JString<'local>,
    fallback_subtitle: JString<'local>,
) -> jstring {
    let res = catch_unwind(AssertUnwindSafe(|| {
        let title_s = get_string(&mut env, &title);
        let app_s = get_string(&mut env, &app_name);
        let parts_s = get_string(&mut env, &raw_parts);
        let fb_s = get_string(&mut env, &fallback_subtitle);
        let parts: Vec<String> = parts_s
            .split(PART_SEP)
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .collect();
        let (road, detail) = nav_parse(&title_s, &app_s, &parts, &fb_s);
        format!("{}{}{}", road, FIELD_SEP, detail)
    }));
    let out = match res {
        Ok(s) => s,
        Err(_) => return std::ptr::null_mut(),
    };
    match env.new_string(out) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_doubao_honorlive_RustCore_nativeLooksLikeNavTexts<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw_parts: JString<'local>,
) -> jni::sys::jboolean {
    let res = catch_unwind(AssertUnwindSafe(|| {
        let parts_s = get_string(&mut env, &raw_parts);
        let parts: Vec<String> = parts_s
            .split(PART_SEP)
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .collect();
        if looks_like_nav_texts(&parts) { 1u8 } else { 0u8 }
    }));
    res.unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_doubao_honorlive_RustCore_nativeReadActiveFeed<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    dir: JString<'local>,
    now: jni::sys::jlong,
) -> jstring {
    let res = catch_unwind(AssertUnwindSafe(|| {
        let dir_s = get_string(&mut env, &dir);
        let now_ms = if now > 0 { now } else { now_millis() };
        match read_active_feed(&dir_s, now_ms) {
            Some(json) => json,
            None => String::new(),
        }
    }));
    let out = match res {
        Ok(s) => s,
        Err(_) => return std::ptr::null_mut(),
    };
    match env.new_string(out) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

// 防止误删的辅助表，确保后续扩展可按行导出
#[allow(dead_code)]
fn _unused(rows: Vec<Vec<String>>) -> Vec<HashMap<String, String>> {
    map_rows(rows)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_nav_time_distance_road() {
        let parts = vec!["沿人民路直行".to_string(), "剩余12分钟".to_string(), "5.2公里".to_string(), "预计14:35到达".to_string()];
        let (road, detail) = nav_parse("导航中", "高德地图", &parts, "沿人民路直行");
        assert_eq!(road, "沿人民路直行");
        assert_eq!(detail, "12分钟 · 5.2公里 · 14:35到达");
    }

    #[test]
    fn detects_nav_texts() {
        assert!(looks_like_nav_texts(&vec!["剩余10分钟".into(), "3.1km".into()]));
        assert!(!looks_like_nav_texts(&vec!["剩余10分钟".into()]));
    }

    #[test]
    fn clamps_color() {
        assert_eq!(parse_color("#FF336699"), 0xFF336699u32 as i32);
        assert_eq!(parse_color("336699"), 0xFF336699u32 as i32);
        assert_eq!(parse_color("oops"), 0);
    }
}
