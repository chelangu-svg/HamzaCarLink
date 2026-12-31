// SPDX-License-Identifier: GPL-3.0-only
//! 六位配对码认证：P-256 签名和密钥协商，双方都证明自己知道配对码，得到 128 位会话密钥。
use super::frame::{self, HEADER};
use super::net::Closer;
use crate::proto::{Reader, Writer};
use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes128Gcm, Nonce};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use p256::ecdsa::signature::{Signer, Verifier};
use p256::ecdsa::{DerSignature, Signature, SigningKey, VerifyingKey};
use p256::{EncodedPoint, PublicKey, SecretKey};
use rand::rngs::OsRng;
use rand::RngCore;
use sha2::{Digest, Sha256};
use socket2::{Domain, Socket, Type};
use std::io::{ErrorKind, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpStream};
use std::os::fd::AsRawFd;
use std::time::Duration;

pub type Key = [u8; 16];
const VERSION: i32 = 1793;
const MAX_BODY: usize = 4096;
/// 普通投屏 | 镜像窗口 | 应用全屏
const WORK_MODES: i64 = 1 | 256 | 4;

/// iv 长度、iv、密文长度、密文（含校验），长度都是 32 位大端。
pub fn seal(key: &Key, plain: &[u8]) -> Vec<u8> {
    let mut iv = [0; 12];
    OsRng.fill_bytes(&mut iv);
    let sealed = Aes128Gcm::new(key.into()).encrypt(Nonce::from_slice(&iv), plain).expect("加密内存数据不会失败");
    [&12u32.to_be_bytes()[..], &iv, &(sealed.len() as u32).to_be_bytes(), &sealed].concat()
}

pub fn open(key: &Key, b: &[u8]) -> Option<Vec<u8>> {
    let len = |at: usize| b.get(at..at + 4).map(|n| u32::from_be_bytes(n.try_into().unwrap()) as usize);
    // 协议允许 12 到 16 字节的 iv，车机实际都用 12。
    if len(0)? != 12 { return None; }
    let sealed = b.get(20..)?;
    if len(16)? != sealed.len() { return None; }
    Aes128Gcm::new(key.into()).decrypt(Nonce::from_slice(&b[4..16]), sealed).ok()
}

fn mac(points: &[&[u8]], nonces: &[&[u8]], pin: &[u8]) -> Hmac<Sha256> {
    let mut d = Sha256::new();
    for n in nonces { d.update(n); }
    d.update(pin);
    let mut m = <Hmac<Sha256> as Mac>::new_from_slice(&d.finalize()).expect("HMAC 接受任意长度");
    for p in points { m.update(p); }
    m
}

fn point(k: &PublicKey) -> [u8; 64] { EncodedPoint::from(k).as_bytes()[1..].try_into().unwrap() }
/// 不在曲线上的点会被拒绝。
fn public(b: &[u8]) -> Option<PublicKey> { PublicKey::from_sec1_bytes(&[&[4][..], b].concat()).ok() }

#[derive(Debug, PartialEq, Clone, Copy)]
pub enum Check { Ok, VersionOrResult, Fields, Proof, Signature }

impl Check {
    fn name(self) -> &'static str {
        match self {
            Check::Ok => "VERIFIED_PROOF_AND_SIGNATURE", Check::VersionOrResult => "BAD_VERSION_OR_RESULT", Check::Fields => "MISSING_OR_INVALID_FIELDS",
            Check::Proof => "BAD_PROOF", Check::Signature => "BAD_SIGNATURE",
        }
    }
}

/// 一次认证，只用一次。私钥、配对码随对象一起释放。
pub struct Attempt { pin: [u8; 6], auth: SigningKey, agreement: SecretKey, nonce: [u8; 32] }

impl Attempt {
    pub fn new(pin: &[u8]) -> Option<Self> {
        let pin: [u8; 6] = pin.try_into().ok()?;
        if !pin.iter().all(u8::is_ascii_digit) { return None; }
        let mut nonce = [0; 32];
        OsRng.fill_bytes(&mut nonce);
        Some(Self { pin, auth: SigningKey::random(&mut OsRng), agreement: SecretKey::random(&mut OsRng), nonce })
    }

    fn auth_point(&self) -> [u8; 64] { point(&self.auth.verifying_key().into()) }

    pub fn request(&self, client_id: &str, model: &str) -> Vec<u8> {
        let (auth, agreement) = (self.auth_point(), point(&self.agreement.public_key()));
        let signature: DerSignature = self.auth.sign(&[&agreement[..], &self.nonce].concat());
        Writer::new().varint(1, VERSION as i64).bytes(2, &auth).bytes(3, &mac(&[&auth], &[&self.nonce], &self.pin).finalize().into_bytes())
            .bytes(4, &agreement).bytes(5, signature.as_bytes()).bytes(6, &self.nonce).string(7, client_id).string(8, model)
            .varint(9, 1).varint(10, WORK_MODES).string(11, "HamzaCarLink").build()
    }

    pub fn verify(self, r: &Reader) -> Result<Key, Check> {
        if r.int(1) != Some(VERSION) || r.int(7).unwrap_or(0) != 0 { return Err(Check::VersionOrResult); }
        let field = |n: u32, len: usize| r.bytes(n).filter(|b| b.len() == len).ok_or(Check::Fields);
        let (auth, proof, agreement, nonce) = (field(2, 64)?, field(3, 32)?, field(4, 64)?, field(6, 32)?);
        let signature = r.bytes(5).filter(|s| (8..=80).contains(&s.len())).ok_or(Check::Fields)?;
        // 对方的证明同时绑定双方的身份和随机数；比较时间固定。
        mac(&[auth, &self.auth_point()], &[nonce, &self.nonce], &self.pin).verify_slice(proof).map_err(|_| Check::Proof)?;
        let auth = public(auth).ok_or(Check::Fields)?;
        let theirs = public(agreement).ok_or(Check::Fields)?;
        let signed = [agreement, &point(&self.agreement.public_key()), nonce, &self.nonce].concat();
        Signature::from_der(signature).and_then(|s| VerifyingKey::from(auth).verify(&signed, &s)).map_err(|_| Check::Signature)?;
        let secret = p256::ecdh::diffie_hellman(self.agreement.to_nonzero_scalar(), theirs.as_affine());
        let salt = Sha256::digest([&self.nonce[..], nonce].concat());
        let mut key = [0; 16];
        Hkdf::<Sha256>::new(Some(&salt), secret.raw_secret_bytes()).expand(b"session_key", &mut key).expect("16 字节在允许范围内");
        Ok(key)
    }
}

pub struct Request<'a> { pub host: Ipv4Addr, pub source: Ipv4Addr, pub port: u16, pub pin: &'a [u8], pub client_id: &'a str, pub model: &'a str }

fn receive(s: &mut TcpStream) -> std::io::Result<(frame::Header, Vec<u8>)> {
    let mut head = [0; HEADER];
    s.read_exact(&mut head)?;
    let h = frame::header(&head, HEADER + MAX_BODY).ok_or(ErrorKind::InvalidData)?;
    let mut body = vec![0; h.total - HEADER];
    s.read_exact(&mut body)?;
    Ok((h, body))
}

/// 连接车机完成认证。`ready` 在确认消息发出之前调用：车机一收到确认就会连回来，监听必须先准备好。
/// 返回值只含结果代码，可以写进日志。
pub fn exchange(r: &Request, closer: &Closer, bind: &dyn Fn(i32) -> bool, ready: &mut dyn FnMut(Ipv4Addr, Key) -> bool) -> String {
    match try_exchange(r, closer, bind, ready) {
        Ok(s) => s,
        Err(e) => match e.kind() {
            ErrorKind::WouldBlock | ErrorKind::TimedOut => "TIMEOUT",
            ErrorKind::UnexpectedEof => "TRUNCATED_OR_CLOSED",
            ErrorKind::InvalidData | ErrorKind::InvalidInput => "INVALID_FRAME_OR_INPUT",
            ErrorKind::AddrNotAvailable | ErrorKind::AddrInUse => "BIND_FAILED",
            _ => "IO_FAILURE",
        }.into(),
    }
}

fn try_exchange(r: &Request, closer: &Closer, bind: &dyn Fn(i32) -> bool, ready: &mut dyn FnMut(Ipv4Addr, Key) -> bool) -> std::io::Result<String> {
    let attempt = Attempt::new(r.pin).ok_or(ErrorKind::InvalidInput)?;
    let socket = Socket::new(Domain::IPV4, Type::STREAM, None)?;
    if !bind(socket.as_raw_fd()) { socket.bind(&SocketAddr::from((r.source, 0)).into())?; }
    socket.connect_timeout(&SocketAddr::from((r.host, r.port)).into(), Duration::from_millis(2500))?;
    let mut s: TcpStream = socket.into();
    closer.add(&s)?;
    s.set_nodelay(true)?;
    s.set_read_timeout(Some(Duration::from_secs(4)))?;
    s.write_all(&frame::frame(frame::flags(frame::PB3, frame::REQ), frame::AUTH, 1, &attempt.request(r.client_id, r.model), 1))?;
    let (h, body) = receive(&mut s)?;
    if h.sequence != 1 || h.from_phone || h.unknown != 0 || (h.category, h.method, h.format, h.kind) != (frame::AUTH, 2, frame::PB3, frame::RES) {
        return Err(ErrorKind::InvalidData.into());
    }
    let reply = Reader::parse(&body);
    let result = match reply.int(7).unwrap_or(0) { n @ 0..=4 => n.to_string(), _ => "OTHER".into() };
    let version = if reply.int(1) == Some(VERSION) { "EXPECTED" } else { "OTHER" };
    let modes = reply.int(8).map_or("NONE".into(), |m| format!("{m:#x}"));
    let outcome = attempt.verify(&reply);
    let summary = |c: Check| format!("RESPONSE_{}; result={result}; version={version}; workModes={modes}", c.name());
    let key = match outcome { Ok(k) => k, Err(c) => return Ok(summary(c)) };
    let summary = summary(Check::Ok);
    let IpAddr::V4(local) = s.local_addr()?.ip() else { return Ok(summary + "; CONFIRM_NOT_SENT_NO_IPV4") };
    if !ready(local, key) { return Ok(summary + "; CONFIRM_NOT_SENT_CLOSED"); }
    let confirm = Writer::new().bytes(1, &seal(&key, format!("{local}:0").as_bytes())).build();
    s.write_all(&frame::frame(frame::flags(frame::PB3, frame::SEND), frame::AUTH, 3, &confirm, 2))?;
    s.set_read_timeout(Some(Duration::from_millis(1500)))?;
    // 只看车机之后有没有再说话，内容不记录。
    let after = match receive(&mut s) {
        Ok((h, _)) => format!("FRAME {}/{} type={}", h.category, h.method, h.kind),
        Err(e) => match e.kind() { ErrorKind::WouldBlock | ErrorKind::TimedOut => "QUIET", ErrorKind::UnexpectedEof => "CLOSED_AFTER_CONFIRM", _ => "UNREADABLE" }.into(),
    };
    Ok(format!("{summary}; CONFIRM_SENT; then={after}"))
}

#[cfg(test)]
pub mod tests {
    use super::*;

    #[test]
    fn envelope_round_trip_and_tampering() {
        let key = [7; 16];
        let b = seal(&key, b"hello");
        assert_eq!(b.len(), 4 + 12 + 4 + 5 + 16);
        assert_eq!(open(&key, &b).unwrap(), b"hello");
        for i in 0..b.len() { let mut bad = b.clone(); bad[i] ^= 1; assert!(open(&key, &bad).is_none(), "第 {i} 字节"); }
        assert!(open(&[8; 16], &b).is_none() && open(&key, &b[..10]).is_none() && open(&key, &[]).is_none());
    }

    #[test]
    fn hkdf_matches_rfc_5869_case_1() {
        let (ikm, salt, info) = ([0x0b; 22], (0..=12).collect::<Vec<u8>>(), (0xf0..=0xf9).collect::<Vec<u8>>());
        let mut out = [0; 16];
        Hkdf::<Sha256>::new(Some(&salt), &ikm).expand(&info, &mut out).unwrap();
        assert_eq!(out, [0x3c, 0xb2, 0x5f, 0x25, 0xfa, 0xac, 0xd5, 0x7a, 0x90, 0x43, 0x4f, 0x64, 0xd0, 0x36, 0x2f, 0x2a]);
    }

    /// 替身车机：按同一份协议独立算出应答。返回应答和它得到的会话密钥。
    pub fn car(request: &[u8], pin: &[u8], result: i64) -> (Vec<u8>, Key) {
        let r = Reader::parse(request);
        let (auth, agreement, nonce) = (r.bytes(2).unwrap(), r.bytes(4).unwrap(), r.bytes(6).unwrap());
        let mine = SigningKey::random(&mut OsRng);
        let my_agreement = SecretKey::random(&mut OsRng);
        let mut my_nonce = [0; 32];
        OsRng.fill_bytes(&mut my_nonce);
        let my_auth = point(&mine.verifying_key().into());
        let my_point = point(&my_agreement.public_key());
        let sig: DerSignature = mine.sign(&[&my_point[..], agreement, &my_nonce, nonce].concat());
        let body = Writer::new().varint(1, 1793).bytes(2, &my_auth).bytes(3, &mac(&[&my_auth, auth], &[&my_nonce, nonce], pin).finalize().into_bytes())
            .bytes(4, &my_point).bytes(5, sig.as_bytes()).bytes(6, &my_nonce).varint(7, result).varint(8, 5).build();
        let secret = p256::ecdh::diffie_hellman(my_agreement.to_nonzero_scalar(), public(agreement).unwrap().as_affine());
        let mut key = [0; 16];
        Hkdf::<Sha256>::new(Some(&Sha256::digest([nonce, &my_nonce[..]].concat())), secret.raw_secret_bytes()).expand(b"session_key", &mut key).unwrap();
        (body, key)
    }

    #[test]
    fn both_sides_get_the_same_key_only_with_the_right_pin() {
        let a = Attempt::new(b"123456").unwrap();
        let (body, key) = car(&a.request("abc123", "Phone"), b"123456", 0);
        assert_eq!(a.verify(&Reader::parse(&body)), Ok(key));
        let a = Attempt::new(b"123456").unwrap();
        let (body, _) = car(&a.request("abc123", "Phone"), b"654321", 0);
        assert_eq!(a.verify(&Reader::parse(&body)), Err(Check::Proof));
        let a = Attempt::new(b"123456").unwrap();
        let (body, _) = car(&a.request("abc123", "Phone"), b"123456", 4);
        assert_eq!(a.verify(&Reader::parse(&body)), Err(Check::VersionOrResult));
        assert_eq!(Attempt::new(b"123456").unwrap().verify(&Reader::parse(&[8, 0x81, 0x0e])), Err(Check::Fields));
        assert!(Attempt::new(b"12345").is_none() && Attempt::new(b"12345x").is_none());
        assert!(public(&[1; 64]).is_none(), "不在曲线上的点");
    }
}
