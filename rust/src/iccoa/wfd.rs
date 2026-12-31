// SPDX-License-Identifier: GPL-3.0-only
//! Wi-Fi Display 的能力协商：画面、声音、端口和车机自己的屏幕尺寸。

#[derive(Debug, PartialEq, Clone, Copy)]
pub struct Mode { pub index: u32, pub width: i32, pub height: i32, pub fps: i32, pub profile: u32, pub level: u32 }

impl Mode {
    pub fn answer(&self) -> String { format!("{:02x} 00 {:02x} {:02x} {:08x} 00000000 00000000 00 0000 0000 00 none none", self.index << 3, self.profile, self.level, 1u32 << self.index) }
}

fn present(v: Option<&str>) -> Option<&str> { v.map(str::trim).filter(|v| !v.is_empty() && !v.eq_ignore_ascii_case("none")) }
fn hex(s: &str) -> Option<u32> { u32::from_str_radix(s, 16).ok() }

/// 依次选 720p30、720p60、480p60；车机没有能解析的 H.264 格式就返回 None。
pub fn video(sink: Option<&str>) -> Option<Mode> {
    let mut words = present(sink)?.splitn(3, char::is_whitespace);
    let codecs: Vec<Vec<&str>> = words.nth(2)?.split(',').map(|c| c.split_whitespace().collect()).filter(|c: &Vec<_>| c.len() >= 5).collect();
    [(5, 1280, 720, 30), (6, 1280, 720, 60), (0, 640, 480, 60)].into_iter().find_map(|(index, width, height, fps)| codecs.iter().find_map(|c| {
        let (profile, level, mask) = (hex(c[0])?, hex(c[1])?, hex(c[2])?);
        // 取最低的一档规格（基线最通用）和最高的一档等级。
        (mask >> index & 1 != 0 && profile != 0 && level != 0).then(|| Mode { index, width, height, fps, profile: profile & profile.wrapping_neg(), level: 1 << (31 - level.leading_zeros()) })
    }))
}

pub const AAC: &str = "AAC 00000001 00";

/// 优先 AAC；只支持 LPCM 时照样声明，但不送声音。
pub fn audio(sink: Option<&str>) -> Option<&'static str> {
    let has = |v: &str, name: &str, bit: u32| v.split(',').map(|e| e.split_whitespace().collect::<Vec<_>>()).any(|e| e.len() >= 2 && e[0] == name && hex(e[1]).is_some_and(|m| m & bit != 0));
    let v = present(sink)?;
    if has(v, "AAC", 1) { Some(AAC) } else if has(v, "LPCM", 2) { Some("LPCM 00000002 00") } else { None }
}

pub const UIBC: &str = "input_category_list=GENERIC,HIDC;generic_cap_list=SingleTouch, MultiTouch;hidc_cap_list=Keyboard/USB, Keyboard/BT;port=4321";
pub fn touch(sink: Option<&str>) -> bool { present(sink).is_some() }

/// 车机收画面的端口，以及是否走 TCP。
pub fn rtp(sink: Option<&str>) -> Option<(u16, bool)> {
    let mut w = sink?.split_whitespace();
    let tcp = match w.next()? { "RTP/AVP/UDP;unicast" => false, "RTP/AVP/TCP;unicast" => true, _ => return None };
    w.next()?.parse().ok().filter(|p| *p != 0).map(|p| (p, tcp))
}

/// 车机屏幕，形如 “mode=0;display=1920:960;dpi=160;fps=30”，顺序不定。返回宽、高、帧率。
pub fn screen(sink: Option<&str>) -> Option<(i32, i32, i32)> {
    let v = sink?;
    let get = |name: &str| v.split(';').filter_map(|p| p.split_once('=')).find(|(k, _)| k.trim() == name).map(|(_, v)| v.trim());
    let (w, h) = get("display")?.split_once(':')?;
    let (w, h) = (w.trim().parse().ok()?, h.split(':').next()?.trim().parse().ok()?);
    let fps = get("fps").and_then(|f| f.parse().ok()).filter(|f| (10..=60).contains(f)).unwrap_or(30);
    ((320..=3840).contains(&w) && (240..=2160).contains(&h)).then_some((w, h, fps))
}

/// 写进日志的一小段，只留可见字符。
pub fn excerpt(v: Option<&str>) -> String { v.map_or("-".into(), |v| v.chars().filter(|c| (' '..='~').contains(c)).take(160).collect()) }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_prefers_720p30_baseline() {
        let m = video(Some("00 00 03 10 000101ff 00000000 00000000 00 0000 0000 00 none none")).unwrap();
        assert_eq!((m.width, m.height, m.fps, m.answer().as_str()), (1280, 720, 30, "28 00 01 10 00000020 00000000 00000000 00 0000 0000 00 none none"));
        assert_eq!(video(Some("00 00 01 01 00000001 00000000 00000000 00 0000 0000 00 none none")).unwrap().index, 0);
        assert_eq!(video(Some("28 00 01 01 ffffffff ffffffff ffffffff 00 0000 0000 00 none none")).unwrap().index, 5);
        for bad in [None, Some("none"), Some(""), Some("00 00"), Some("00 00 zz 01 00000001 0 0")] { assert!(video(bad).is_none(), "{bad:?}"); }
    }

    #[test]
    fn audio_ports_touch_and_screen() {
        assert_eq!(audio(Some("LPCM 00000003 00, AAC 0000000f 00")), Some(AAC));
        assert_eq!(audio(Some("LPCM 00000003 00")), Some("LPCM 00000002 00"));
        assert_eq!(audio(Some("none")), None);
        assert!(touch(Some("input_category_list=GENERIC")) && !touch(Some("none")) && !touch(None));
        assert_eq!(rtp(Some("RTP/AVP/UDP;unicast 19000 0 mode=play")), Some((19000, false)));
        assert_eq!(rtp(Some("RTP/AVP/TCP;unicast 19000 0 mode=play")), Some((19000, true)));
        for bad in [None, Some("RTP/AVP/TCP;interleaved mode=play"), Some("RTP/AVP/TCP;unicast 70000 0"), Some("RTP/AVP/UDP;unicast 0 0")] { assert!(rtp(bad).is_none(), "{bad:?}"); }
        assert_eq!(screen(Some("mode=0;display=1920:960;dpi=160;fps=30")), Some((1920, 960, 30)));
        assert_eq!(screen(Some("display=1280:480")), Some((1280, 480, 30)));
        for bad in [None, Some("synthetic"), Some("display=99999:960"), Some("mode=0;display=1920;dpi=160")] { assert!(screen(bad).is_none(), "{bad:?}"); }
        assert_eq!(excerpt(Some("1920x720\0")), "1920x720");
    }
}
