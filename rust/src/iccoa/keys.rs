// SPDX-License-Identifier: GPL-3.0-only
//! 车机按键。1000 以下是安卓按键码，81xx 是协议自己的。
use crate::proto::Reader;

const HOME: i32 = 3;
const BACK: i32 = 4;
const CALL: i32 = 5;
const DPAD_CENTER: i32 = 23;
const SEARCH: i32 = 84;
const MUSIC: i32 = 209;

/// 换成安卓按键码；没有合适对应的返回 None。音量键不转发，车机自己管音量。
pub fn to_android(code: i32) -> Option<i32> {
    Some(match code {
        HOME | BACK | CALL | 6 | 19..=23 | 79 | SEARCH | 85..=88 | 126 | 127 | MUSIC => code,
        231 | 8107 => SEARCH,
        8103 => HOME,
        8104 => CALL,
        8106 => MUSIC,
        8114 => 2, // 旋钮右转、左转
        8115 => 1,
        8116 => DPAD_CENTER,
        8117 => BACK,
        _ => return None,
    })
}

/// 控制通道的按键消息：动作和按键码。
pub fn custom_key(b: &[u8]) -> Option<(i32, i32)> {
    if !Reader::complete(b) { return None; }
    let r = Reader::parse(b);
    let (action, code) = (r.int(1).unwrap_or(0), r.int(2)?); // 按下是 0，proto3 会省略
    ((0..=1).contains(&action) && (0..=65535).contains(&code)).then_some((action, code))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::proto::Writer;

    #[test]
    fn keys_map_and_messages_parse() {
        for (from, to) in [(87, Some(87)), (8103, Some(3)), (8107, Some(84)), (8114, Some(2)), (8117, Some(4)), (24, None), (8113, None), (0, None)] { assert_eq!(to_android(from), to, "{from}"); }
        assert_eq!(custom_key(&Writer::new().varint(2, 8106).varint(4, 99).build()), Some((0, 8106)));
        assert_eq!(custom_key(&Writer::new().varint(1, 1).varint(2, 4).build()), Some((1, 4)));
        for bad in [Writer::new().varint(1, 1), Writer::new().varint(1, 2).varint(2, 4), Writer::new().varint(2, 70000)] { assert_eq!(custom_key(&bad.build()), None); }
        assert_eq!(custom_key(&[0x10, 0x80]), None);
    }
}
