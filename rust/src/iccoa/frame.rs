// SPDX-License-Identifier: GPL-3.0-only
//! 20 字节帧头：长度、序号、时间、标志、类别、方法、保留、CRC16/ARC，全部大端。
pub const HEADER: usize = 20;
pub const RAW: u8 = 0;
pub const PB3: u8 = 1;
pub const SEND: u8 = 0;
pub const REQ: u8 = 1;
pub const RES: u8 = 2;
pub const SEND_SYNC: u8 = 3;
pub const CONTROL: u8 = 1;
pub const AUTH: u8 = 3;
pub const ACK: u8 = 7;

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Header { pub total: usize, pub sequence: u32, pub from_phone: bool, pub format: u8, pub kind: u8, pub category: u8, pub method: u16, pub unknown: u8 }

pub fn flags(format: u8, kind: u8) -> u8 { 1 | format << 1 | kind << 3 }

pub fn crc16(b: &[u8]) -> u16 {
    b.iter().fold(0, |c, x| (0..8).fold(c ^ *x as u16, |c, _| if c & 1 != 0 { c >> 1 ^ 0xA001 } else { c >> 1 }))
}

pub fn header(b: &[u8; HEADER], limit: usize) -> Option<Header> {
    let word = |i: usize| u32::from_be_bytes([b[i], b[i + 1], b[i + 2], b[i + 3]]);
    let total = word(0) as usize;
    if !(HEADER..=limit).contains(&total) || crc16(&b[..18]) != u16::from_be_bytes([b[18], b[19]]) { return None; }
    Some(Header {
        total, sequence: word(4), from_phone: b[12] & 1 != 0, format: b[12] >> 1 & 3, kind: b[12] >> 3 & 3, unknown: b[12] & 0xE0,
        category: b[13], method: u16::from_be_bytes([b[14], b[15]]),
    })
}

pub fn frame(flags: u8, category: u8, method: u16, body: &[u8], sequence: u32) -> Vec<u8> {
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs() as u32);
    let mut out = Vec::with_capacity(HEADER + body.len());
    out.extend(((HEADER + body.len()) as u32).to_be_bytes());
    out.extend(sequence.to_be_bytes());
    out.extend(now.to_be_bytes());
    out.extend([flags, category]);
    out.extend(method.to_be_bytes());
    out.extend([0, 0]);
    out.extend(crc16(&out).to_be_bytes());
    out.extend_from_slice(body);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crc_and_header_round_trip() {
        assert_eq!(crc16(b"123456789"), 0xBB3D); // CRC-16/ARC 的标准校验值
        let f = frame(flags(PB3, REQ), CONTROL, 24, b"abc", 77);
        let head: [u8; HEADER] = f[..HEADER].try_into().unwrap();
        let h = header(&head, 4096).unwrap();
        assert_eq!((h.total, h.sequence, h.from_phone, h.format, h.kind, h.category, h.method, h.unknown), (23, 77, true, PB3, REQ, CONTROL, 24, 0));
        assert!(header(&head, 22).is_none(), "超过上限");
        for i in 0..18 { let mut bad = head; bad[i] ^= 1; assert!(header(&bad, 1 << 20).is_none(), "第 {i} 字节损坏没有发现"); }
    }
}
