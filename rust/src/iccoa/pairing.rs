// SPDX-License-Identifier: GPL-3.0-only
//! 蓝牙交换的内容：手机信息、车机给出的 Wi-Fi 直连参数，以及选哪个本机地址去连。
use serde_json::{json, Value};
use std::net::Ipv4Addr;

/// 系统不给应用真实地址时返回的占位值。
const HIDDEN: &str = "02:00:00:00:00:00";

fn unicast(mac: &str) -> bool {
    let parts: Vec<_> = mac.split(':').collect();
    let bytes: Option<Vec<u8>> = parts.iter().map(|p| (p.len() == 2 && p.bytes().all(|b| b.is_ascii_hexdigit())).then(|| u8::from_str_radix(p, 16).ok()).flatten()).collect();
    bytes.is_some_and(|b| b.len() == 6 && b[0] & 1 == 0 && b.iter().any(|x| *x != 0) && b != [2, 0, 0, 0, 0, 0])
}

/// 写给车机的手机信息；内容不合规时返回 None。
pub fn client_info(id: &str, model: &str, pin: &str, mac: &str, five_ghz: bool) -> Option<Vec<u8>> {
    let ok = id.len() == 6 && id.bytes().all(|b| b.is_ascii_alphanumeric()) && !model.trim().is_empty() && model.len() <= 64
        && pin.len() == 6 && pin.bytes().all(|b| b.is_ascii_digit()) && (mac == HIDDEN || unicast(mac));
    let info = json!({ "id": id, "model": model, "name": "HamzaCarLink", "pinCodeOrAuthentication": pin, "band": five_ghz as i32, "mac": mac, "type": 1001 });
    ok.then(|| info.to_string().into_bytes()).filter(|b| b.len() <= 512)
}

#[derive(Debug, PartialEq)]
pub struct Network { pub ssid: String, pub passphrase: String, pub mac: String, pub frequency: i64, pub hotspot: bool }

/// 错误只说明是哪一项不对，内容里有 Wi-Fi 密码，不能带出来。
pub fn server_info(b: &[u8]) -> Result<Network, &'static str> {
    if b.is_empty() || b.len() > 4096 { return Err("SIZE"); }
    let text = std::str::from_utf8(b).map_err(|_| "UTF8")?;
    let v: Value = serde_json::from_str(text.trim_end_matches(['\0', ' ', '\r', '\n'])).map_err(|_| "JSON")?;
    let v = v.as_object().ok_or("JSON")?;
    let int = |k: &str| v.get(k).and_then(|n| n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)).or_else(|| n.as_str()?.trim().parse().ok()));
    let hotspot = match int("type").unwrap_or(1001) { 1001 => false, 1002 => true, _ => return Err("MODE") };
    if ["ssid", "psk", "mac", "freq"].iter().any(|k| v.get(*k).map_or(true, Value::is_null)) { return Err("REQUIRED_FIELDS"); }
    let string = |k: &str, fault| v[k].as_str().map(str::to_string).ok_or(fault);
    let (ssid, passphrase, mac) = (string("ssid", "SSID")?, string("psk", "PSK")?, string("mac", "MAC")?);
    let frequency = int("freq").ok_or("FREQUENCY")?;
    if !(1..=32).contains(&ssid.len()) || ssid.contains('\0') || !hotspot && !(ssid.starts_with("DIRECT-") && ssid.len() >= 9) { return Err("SSID"); }
    if !(8..=63).contains(&passphrase.len()) || !passphrase.bytes().all(|c| (32..=126).contains(&c)) { return Err("PSK"); }
    if !unicast(&mac) { return Err("MAC"); }
    if !matches!(frequency, 2412..=2484 | 5000..=5900) && !(hotspot && frequency == 0) { return Err("FREQUENCY"); }
    Ok(Network { ssid, passphrase, mac, frequency, hotspot })
}

/// 和车机在同一网段的本机地址；不止一个时不猜。
pub fn source(owner: Ipv4Addr, candidates: &[(Ipv4Addr, u8)]) -> Option<Ipv4Addr> {
    let usable = |a: Ipv4Addr| !(a.is_unspecified() || a.is_loopback() || a.is_multicast());
    let mut found: Vec<_> = candidates.iter().filter(|(a, n)| {
        (16..=30).contains(n) && usable(owner) && usable(*a) && *a != owner && (u32::from(*a) ^ u32::from(owner)) >> (32 - n) == 0
    }).map(|c| c.0).collect();
    found.dedup();
    (found.len() == 1).then(|| found[0])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn phone_details() {
        let ok = |id, model, pin, mac| client_info(id, model, pin, mac, true);
        let v: Value = serde_json::from_slice(&ok("A1B2C3", "Test \"model\"", "123456", "02:11:22:33:44:66").unwrap()).unwrap();
        assert_eq!((v["name"].as_str(), v["model"].as_str(), v["band"].as_i64(), v["type"].as_i64(), v["pinCodeOrAuthentication"].as_str()),
            (Some("HamzaCarLink"), Some("Test \"model\""), Some(1), Some(1001), Some("123456")));
        assert!(ok("A1B2C3", "x", "123456", HIDDEN).is_some());
        for (id, model, pin, mac) in [("short", "x", "123456", HIDDEN), ("A1B2C3", " ", "123456", HIDDEN), ("A1B2C3", "x", "12345x", HIDDEN), ("A1B2C3", "x", "123456", ""),
            ("A1B2C3", "x", "123456", "00:00:00:00:00:00"), ("A1B2C3", "x", "123456", "ff:ff:ff:ff:ff:ff"), ("A1B2C3", "x", "123456", "02:11:22:33:44:+6")] {
            assert!(ok(id, model, pin, mac).is_none(), "{id} {model} {pin} {mac}");
        }
    }

    #[test]
    fn car_network() {
        let base = json!({"ssid": "DIRECT-ab-test", "psk": "test-only-passphrase", "mac": "02:11:22:33:44:66", "freq": 5180, "port": "57209"});
        let with = |k: &str, v: Value| { let mut b = base.clone(); b[k] = v; server_info(b.to_string().as_bytes()) };
        let n = server_info(base.to_string().as_bytes()).unwrap();
        assert_eq!((n.ssid.as_str(), n.frequency, n.hotspot), ("DIRECT-ab-test", 5180, false));
        assert_eq!(with("freq", json!("2412")).unwrap().frequency, 2412);
        assert!(with("port", json!(0)).is_ok(), "组网用不到端口");
        for (k, v, fault) in [("ssid", json!("other-network"), "SSID"), ("ssid", json!(5), "SSID"), ("psk", json!("short"), "PSK"), ("psk", Value::Null, "REQUIRED_FIELDS"),
            ("mac", json!("01:11:22:33:44:55"), "MAC"), ("freq", json!(0), "FREQUENCY"), ("freq", json!("x"), "FREQUENCY"), ("type", json!(9999), "MODE")] {
            assert_eq!(with(k, v), Err(fault), "{k}");
        }
        assert!(server_info(br#"{"ssid":"car-ap","psk":"test-only-passphrase","mac":"02:11:22:33:44:66","freq":0,"type":1002}"#).unwrap().hotspot);
        for (b, fault) in [(&[0xc3u8, 0x28][..], "UTF8"), (&[0; 4097], "SIZE"), (b"not JSON", "JSON"), (b"[]", "JSON"), (b"", "SIZE")] { assert_eq!(server_info(b), Err(fault)); }
    }

    #[test]
    fn local_address() {
        let ip = |s: &str| s.parse::<Ipv4Addr>().unwrap();
        let pick = |owner: &str, c: &[(&str, u8)]| source(ip(owner), &c.iter().map(|(a, n)| (ip(a), *n)).collect::<Vec<_>>());
        assert_eq!(pick("192.0.2.1", &[("192.0.2.4", 24), ("198.51.100.7", 24)]), Some(ip("192.0.2.4")));
        for c in [&[("198.51.100.7", 24)][..], &[("192.0.2.4", 24), ("192.0.2.5", 24)], &[("192.0.2.1", 24)], &[("192.0.2.2", 0)], &[("192.0.2.2", 8)], &[("192.0.2.2", 32)], &[]] {
            assert_eq!(pick("192.0.2.1", c), None, "{c:?}");
        }
        assert_eq!(pick("127.0.0.1", &[("127.0.0.2", 24)]), None);
    }
}
