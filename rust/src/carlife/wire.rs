// SPDX-License-Identifier: GPL-3.0-only
use aes::cipher::{generic_array::GenericArray, BlockDecrypt, BlockEncrypt, KeyInit};
use std::io::{self, Read};

/// 0x0001_8xxx 是车机发给手机，0x0001_0xxx 是手机发给车机。
pub mod msg {
    pub const HU_PROTOCOL_VERSION: u32 = 0x18001;
    pub const VERSION_MATCH_STATUS: u32 = 0x10002;
    pub const HU_INFO: u32 = 0x18003;
    pub const MD_INFO: u32 = 0x10004;
    pub const VIDEO_ENCODER_INIT: u32 = 0x18007;
    pub const VIDEO_ENCODER_INIT_DONE: u32 = 0x10008;
    pub const VIDEO_ENCODER_START: u32 = 0x18009;
    pub const VIDEO_ENCODER_RESET: u32 = 0x1800B;
    pub const SCREEN_ON: u32 = 0x10018;
    pub const FOREGROUND: u32 = 0x1001B;
    pub const GO_TO_DESKTOP: u32 = 0x10021;
    /// 旧版明文协议里，手机确认收到功能列表。
    pub const MD_FEATURE_ACK: u32 = 0x10022;
    /// 手机上报各模块（导航、音乐、语音等）是否开启。
    pub const MODULE_STATUS: u32 = 0x10026;
    pub const MODULE_CONTROL: u32 = 0x18028;
    pub const HU_GO_TO_FOREGROUND: u32 = 0x18025;
    pub const HU_STATISTIC_INFO: u32 = 0x18027;
    pub const HU_AUTH_REQUEST: u32 = 0x18048;
    pub const MD_AUTH_RESPONSE: u32 = 0x10049;
    pub const HU_AUTH_RESULT: u32 = 0x1804A;
    pub const MD_AUTH_RESULT: u32 = 0x1004B;
    pub const HU_AUTH_RESULT_ACK: u32 = 0x1804C;
    pub const MD_FEATURE_REQUEST: u32 = 0x10051;
    pub const HU_FEATURE_RESPONSE: u32 = 0x18052;
    pub const MD_EXIT: u32 = 0x10059;
    pub const MD_RSA_KEY_REQUEST: u32 = 0x1006A;
    pub const HU_RSA_PUBLIC_KEY: u32 = 0x1806B;
    pub const MD_AES_SEED: u32 = 0x1006C;
    pub const HU_AES_ACK: u32 = 0x1806D;
    pub const MD_ENCRYPT_READY: u32 = 0x1006E;

    pub const VIDEO_DATA: u32 = 0x20001;
    pub const VIDEO_HEARTBEAT: u32 = 0x20002;

    pub const MEDIA_INIT: u32 = 0x30001;
    pub const MEDIA_STOP: u32 = 0x30002;
    pub const MEDIA_PAUSE: u32 = 0x30003;
    pub const MEDIA_RESUME: u32 = 0x30004;
    pub const MEDIA_DATA: u32 = 0x30006;
    pub const TTS_INIT: u32 = 0x40001;
    pub const TTS_STOP: u32 = 0x40002;
    pub const TTS_DATA: u32 = 0x40003;
    pub const VR_INIT: u32 = 0x50002;
    pub const VR_DATA: u32 = 0x50003;
    pub const VR_STOP: u32 = 0x50004;

    pub const TOUCH_COMPOUND: u32 = 0x68001;
    pub const TOUCH_DOWN: u32 = 0x68002;
    pub const TOUCH_UP: u32 = 0x68003;
    pub const TOUCH_MOVE: u32 = 0x68004;
    pub const HARD_KEY: u32 = 0x68008;
}

#[derive(Debug, Clone, PartialEq)]
pub struct Frame { pub kind: u32, pub body: Vec<u8> }

impl Frame {
    pub fn new(kind: u32, body: Vec<u8>) -> Self { Frame { kind, body } }
    pub fn empty(kind: u32) -> Self { Frame { kind, body: Vec::new() } }
}

const MAX_MEDIA_BODY: u32 = 32 * 1024 * 1024;

/// CMD/CTRL/DATA 用 8 字节头，视频和三路音频用 12 字节头，全部大端。
pub fn cmd(kind: u32, body: &[u8]) -> io::Result<Vec<u8>> {
    let len = u16::try_from(body.len()).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "CMD body too large"))?;
    let mut b = Vec::with_capacity(8 + body.len());
    b.extend_from_slice(&len.to_be_bytes());
    b.extend_from_slice(&[0, 0]);
    b.extend_from_slice(&kind.to_be_bytes());
    b.extend_from_slice(body);
    Ok(b)
}

pub fn media(kind: u32, body: &[u8], timestamp: u32) -> Vec<u8> {
    let mut b = Vec::with_capacity(12 + body.len());
    b.extend_from_slice(&(body.len() as u32).to_be_bytes());
    b.extend_from_slice(&timestamp.to_be_bytes());
    b.extend_from_slice(&kind.to_be_bytes());
    b.extend_from_slice(body);
    b
}

fn u32_at(b: &[u8], i: usize) -> u32 { u32::from_be_bytes([b[i], b[i + 1], b[i + 2], b[i + 3]]) }

pub fn read_cmd(r: &mut impl Read) -> io::Result<Frame> {
    let mut h = [0; 8];
    r.read_exact(&mut h)?;
    let mut body = vec![0; u16::from_be_bytes([h[0], h[1]]) as usize];
    r.read_exact(&mut body)?;
    Ok(Frame::new(u32_at(&h, 4), body))
}

/// 正文读进 `body`，反复使用同一块内存。返回消息号。
pub fn read_media(r: &mut impl Read, body: &mut Vec<u8>) -> io::Result<u32> {
    let mut h = [0; 12];
    r.read_exact(&mut h)?;
    let len = u32_at(&h, 0);
    if len > MAX_MEDIA_BODY { return Err(io::Error::new(io::ErrorKind::InvalidData, format!("bad media length {len}"))); }
    body.clear();
    body.resize(len as usize, 0);
    r.read_exact(body)?;
    Ok(u32_at(&h, 8))
}

enum Key { K128(aes::Aes128), K192(aes::Aes192), K256(aes::Aes256) }

/// 握手完成后的正文加密。算法由对端协议规定（AES/ECB/PKCS7），空正文保持为空。
pub struct BodyCipher(Key);

impl BodyCipher {
    pub fn new(seed: &[u8]) -> Result<Self, String> {
        Ok(BodyCipher(match seed.len() {
            16 => Key::K128(aes::Aes128::new(GenericArray::from_slice(seed))),
            24 => Key::K192(aes::Aes192::new(GenericArray::from_slice(seed))),
            32 => Key::K256(aes::Aes256::new(GenericArray::from_slice(seed))),
            n => return Err(format!("AES 种子长度不对（{n}）")),
        }))
    }

    pub fn encrypt(&self, b: &[u8]) -> Vec<u8> {
        if b.is_empty() { return Vec::new(); }
        let pad = 16 - b.len() % 16;
        let mut out = Vec::with_capacity(b.len() + pad);
        out.extend_from_slice(b);
        out.resize(b.len() + pad, pad as u8);
        let blocks = as_blocks(&mut out);
        match &self.0 { Key::K128(k) => k.encrypt_blocks(blocks), Key::K192(k) => k.encrypt_blocks(blocks), Key::K256(k) => k.encrypt_blocks(blocks) }
        out
    }

    /// 就地解密，去掉填充。
    pub fn decrypt(&self, b: &mut Vec<u8>) -> io::Result<()> {
        if b.is_empty() { return Ok(()); }
        let bad = || io::Error::new(io::ErrorKind::InvalidData, "密文损坏");
        if b.len() % 16 != 0 { return Err(bad()); }
        let blocks = as_blocks(b);
        match &self.0 { Key::K128(k) => k.decrypt_blocks(blocks), Key::K192(k) => k.decrypt_blocks(blocks), Key::K256(k) => k.decrypt_blocks(blocks) }
        let pad = b[b.len() - 1] as usize;
        if pad == 0 || pad > 16 || b[b.len() - pad..].iter().any(|v| *v as usize != pad) { return Err(bad()); }
        b.truncate(b.len() - pad);
        Ok(())
    }
}

fn as_blocks(b: &mut [u8]) -> &mut [aes::Block] {
    // aes::Block 就是 [u8; 16]，对齐为 1；长度已保证是 16 的倍数。
    unsafe { std::slice::from_raw_parts_mut(b.as_mut_ptr().cast(), b.len() / 16) }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn headers_are_big_endian() {
        assert_eq!(cmd(msg::HU_PROTOCOL_VERSION, &[9, 8]).unwrap(), [0, 2, 0, 0, 0, 1, 0x80, 1, 9, 8]);
        assert_eq!(media(msg::VIDEO_HEARTBEAT, &[], 0x01020304), [0, 0, 0, 0, 1, 2, 3, 4, 0, 2, 0, 2]);
        assert!(cmd(1, &vec![0; 70_000]).is_err());
        let mut body = vec![7; 50];
        assert_eq!(read_media(&mut &media(msg::VIDEO_DATA, &[1, 2, 3], 7)[..], &mut body).unwrap(), msg::VIDEO_DATA);
        assert_eq!(body, [1, 2, 3]);
    }

    #[test]
    fn absurd_length_is_rejected_before_allocating() {
        let e = read_media(&mut &[0x7F, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 1][..], &mut Vec::new()).unwrap_err();
        assert!(e.to_string().contains("length"));
    }

    #[test]
    fn cipher_matches_fips_197() {
        let plain: Vec<u8> = (0..16).map(|i| i * 0x11).collect();
        for (n, first) in [(16, 0x69), (24, 0xDD), (32, 0x8E)] {
            let c = BodyCipher::new(&(0..n).collect::<Vec<u8>>()).unwrap();
            let mut e = c.encrypt(&plain);
            assert_eq!((e.len(), e[0]), (32, first));
            c.decrypt(&mut e).unwrap();
            assert_eq!(e, plain);
            assert!(c.encrypt(&[]).is_empty());
        }
        assert!(BodyCipher::new(&[0; 5]).is_err());
        let c = BodyCipher::new(&[0; 16]).unwrap();
        assert!(c.decrypt(&mut vec![1; 15]).is_err() && c.decrypt(&mut vec![1; 16]).is_err());
    }
}
