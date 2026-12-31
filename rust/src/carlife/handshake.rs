// SPDX-License-Identifier: GPL-3.0-only
use super::dialect::Dialect;
use super::wire::{msg, BodyCipher, Frame};
use crate::proto::{Reader, Writer};
use base64::{engine::general_purpose::STANDARD, Engine};
use md5::{Digest, Md5};
use rsa::pkcs8::EncodePublicKey;
use rsa::{Pkcs1v15Encrypt, RsaPrivateKey};
use std::sync::Arc;
use std::time::{Duration, Instant};

/// 我们以车机身份报给手机的信息。蓝牙地址和名称是协议必填字段。
#[derive(Clone)]
pub struct Identity { pub manufacturer: String, pub model: String, pub bt_address: String, pub bt_name: String }

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Video { pub width: i32, pub height: i32, pub fps: i32 }

impl Video {
    /// 宽高取偶数，长边不超过 2560，等比缩小。
    pub fn normalized(self) -> Video {
        let longest = self.width.max(self.height);
        let scale = if longest > 2560 { 2560.0 / longest as f64 } else { 1.0 };
        let edge = |v: i32| (((v as f64 * scale) as i32) & !1).max(2);
        Video { width: edge(self.width), height: edge(self.height), fps: self.fps.clamp(1, 60) }
    }
}

const FEATURE_WAIT: Duration = Duration::from_secs(2);
type Step<T = ()> = Result<T, String>;

/// 命令通道的状态机。只处理消息，不碰网络：`receive` 吃一条已解密的消息，返回要发出去的消息。
/// 挑战应答、通道准入、加密就绪是三道独立的门，都过了才请求视频。出错返回给用户看的原因。
pub struct Handshake {
    identity: Identity,
    video: Video,
    dialect: Dialect,
    nonce: String,
    pub log: Vec<String>,
    pub cipher: Option<Arc<BodyCipher>>,
    pub source: Option<Video>,
    pub phone: Option<String>,
    /// 对端已经开始认证，说明它是活的，握手期限可以放宽。
    pub saw_authentication: bool,
    pub version_rejected: bool,
    matched: bool,
    info: Option<String>,
    proof_ok: bool,
    admitted: bool,
    features_requested: bool,
    features_sent: Option<Instant>,
    ready: bool,
    init_sent: bool,
    rsa: Option<RsaPrivateKey>,
    plain_info: bool,
    feature_ack: bool,
}

pub fn md5_hex(s: &str) -> String { Md5::digest(s.as_bytes()).iter().map(|b| format!("{b:02x}")).collect() }

impl Handshake {
    pub fn new(identity: Identity, video: Video, dialect: Dialect) -> Self {
        Handshake {
            identity, video, dialect,
            nonce: rand::random::<[u8; 16]>().iter().map(|b| format!("{b:02x}")).collect(),
            log: Vec::new(), cipher: None, source: None, phone: None, saw_authentication: false, version_rejected: false,
            matched: false, info: None, proof_ok: false, admitted: false, features_requested: false, features_sent: None,
            ready: false, init_sent: false, rsa: None, plain_info: false, feature_ack: false,
        }
    }

    pub fn open(&self) -> Frame {
        let (major, minor) = self.dialect.version();
        Frame::new(msg::HU_PROTOCOL_VERSION, Writer::new().varint(1, major).varint(2, minor).build())
    }

    /// 定时调用：明文 3.0 的对端可能不回应功能列表，等够两秒就直接请求画面。
    pub fn tick(&mut self) -> Vec<Frame> {
        let mut out = Vec::new();
        if self.dialect.plain() { self.advance_plain(&mut out); }
        out
    }

    pub fn receive(&mut self, kind: u32, body: &[u8]) -> Step<Vec<Frame>> {
        let mut out = Vec::new();
        if self.dialect.plain() {
            if !self.receive_plain(kind, body, &mut out)? { self.common(kind, body, &mut out)?; }
            self.advance_plain(&mut out);
            return Ok(out);
        }
        self.receive_41(kind, body, &mut out)?;
        if self.features_sent.is_none() && self.proof_ok && self.features_requested {
            self.features_sent = Some(Instant::now());
            // VOICE_MIC=1：语音助手用手机麦克风，本应用不采集车机麦克风。
            out.push(Frame::new(msg::HU_FEATURE_RESPONSE, features(&[("CONTENT_ENCRYPTION", 1), ("VOICE_MIC", 1), ("DISABLE_RESOLUTION_OPTION", 1)]).build()));
        }
        if !self.init_sent && self.proof_ok && self.admitted && self.ready { self.request_video(&mut out); }
        Ok(out)
    }

    fn receive_41(&mut self, kind: u32, body: &[u8], out: &mut Vec<Frame>) -> Step {
        let p = Reader::parse(body);
        match kind {
            msg::VERSION_MATCH_STATUS => { self.version(&p, out)?; }
            msg::MD_INFO => {
                if !self.matched { return Err("MD_INFO 先于版本确认到达".into()); }
                if self.info.is_some() { return Ok(()); }
                let text = |id| p.string(id).filter(|s| !s.trim().is_empty()).ok_or(format!("MD_INFO 缺少字段 {id}"));
                let (brand, model, sdk) = (text(4)?, text(14)?, text(20)?);
                let phone = format!("{brand} {model} (SDK {sdk})");
                self.log.push(format!("phone={phone}"));
                self.phone = Some(phone);
                self.info = Some(format!("{brand}{model}{sdk}"));
                let me = &self.identity;
                out.push(Frame::new(msg::HU_INFO, Writer::new().string(1, "Android").string(13, &me.manufacturer).string(14, &me.model)
                    .string(19, "14").string(23, &me.bt_address).string(24, &me.bt_name).build()));
                out.push(Frame::new(msg::HU_AUTH_REQUEST, Writer::new().string(1, &format!("2.0;{}", self.nonce)).build()));
            }
            msg::MD_AUTH_RESPONSE => {
                self.saw_authentication = true;
                let info = self.info.as_ref().ok_or("认证应答先于 MD_INFO 到达")?;
                if self.proof_ok { return Ok(()); }
                if p.string(1).as_deref() != Some(&md5_hex(&format!("CARLIFE{info}{}", self.nonce))) { return Err("手机车联的挑战应答不匹配".into()); }
                self.proof_ok = true;
                out.push(Frame::new(msg::HU_AUTH_RESULT, Writer::new().varint(1, 1).build()));
            }
            msg::MD_AUTH_RESULT => {
                self.saw_authentication = true;
                let first = !self.admitted;
                self.admit(&p, self.info.is_some())?;
                if first { out.push(Frame::empty(msg::HU_AUTH_RESULT_ACK)); }
            }
            msg::MD_RSA_KEY_REQUEST => {
                if self.rsa.is_none() { self.rsa = Some(RsaPrivateKey::new(&mut rand::thread_rng(), 2048).map_err(|e| format!("生成密钥失败：{e}"))?); }
                let der = self.rsa.as_ref().unwrap().to_public_key().to_public_key_der().map_err(|e| format!("生成密钥失败：{e}"))?;
                out.push(Frame::new(msg::HU_RSA_PUBLIC_KEY, Writer::new().string(1, &STANDARD.encode(der.as_bytes())).build()));
            }
            msg::MD_AES_SEED => {
                let key = self.rsa.as_ref().ok_or("AES 种子先于 RSA 公钥到达")?;
                // 对方的 Base64 可能带换行。
                let mut text = p.bytes(1).ok_or("AES 种子为空")?.to_vec();
                text.retain(|c| c.is_ascii_alphanumeric() || b"+/=".contains(c));
                let wrapped = STANDARD.decode(text).map_err(|e| format!("AES 种子损坏：{e}"))?;
                let seed = key.decrypt(Pkcs1v15Encrypt, &wrapped).map_err(|e| format!("AES 种子损坏：{e}"))?;
                // 应答必须在装上密钥之后发出；正文为空，加不加密都一样。
                self.cipher = Some(Arc::new(BodyCipher::new(&seed)?));
                out.push(Frame::empty(msg::HU_AES_ACK));
            }
            msg::MD_ENCRYPT_READY => {
                if self.cipher.is_none() { return Err("加密就绪先于密钥到达".into()); }
                self.ready = true;
            }
            _ => self.common(kind, body, out)?,
        }
        Ok(())
    }

    /// 各版本相同的消息。
    fn common(&mut self, kind: u32, body: &[u8], out: &mut Vec<Frame>) -> Step {
        match kind {
            msg::MD_FEATURE_REQUEST => self.features_requested = true,
            msg::VIDEO_ENCODER_INIT_DONE if self.init_sent && self.source.is_none() => {
                let p = Reader::parse(body);
                let (w, h) = (p.int(1).unwrap_or(0), p.int(2).unwrap_or(0));
                if w < 2 || h < 2 { return Err(format!("手机车联返回了无效画面尺寸 {w}x{h}")); }
                let fps = p.int(3).filter(|v| *v > 0).unwrap_or(self.video.fps);
                out.push(Frame::empty(msg::VIDEO_ENCODER_START));
                self.source = Some(Video { width: w, height: h, fps });
                self.log.push(format!("video init done: {w}x{h}@{fps}"));
            }
            msg::FOREGROUND | msg::SCREEN_ON if self.matched => out.push(Frame::empty(msg::HU_GO_TO_FOREGROUND)),
            // 只在开始加密之前应答，与 HyperCar 一致；之后的上报只表示播放状态变化。
            msg::MODULE_STATUS if self.matched && self.cipher.is_none() => {
                if let Some(b) = self.modules_to_open(body) { out.push(Frame::new(msg::MODULE_CONTROL, b)); }
            }
            msg::MD_EXIT => return Err("手机车联主动退出".into()),
            _ => {}
        }
        Ok(())
    }

    /// 首次确认版本时返回 true。
    fn version(&mut self, p: &Reader, out: &mut Vec<Frame>) -> Step<bool> {
        let status = p.int(1);
        if status != Some(1) {
            self.version_rejected = true;
            let (major, minor) = self.dialect.version();
            return Err(format!("手机车联拒绝了协议 {major}.{minor}（status={}）", status.unwrap_or(0)));
        }
        if self.matched { return Ok(false); }
        self.matched = true;
        out.push(Frame::new(msg::HU_STATISTIC_INFO, Writer::new().string(1, "carlinkbridge").string(2, "4.0.0")
            .varint(3, 16).string(4, "20352101").varint(5, 0).varint(6, 0).varint(7, 0).build()));
        Ok(true)
    }

    fn admit(&mut self, p: &Reader, introduced: bool) -> Step {
        let result = p.int(1);
        if !introduced || result != Some(1) { return Err(format!("手机车联未准入本次连接（result={}）", result.unwrap_or(0))); }
        self.admitted = true;
        Ok(())
    }

    fn request_video(&mut self, out: &mut Vec<Frame>) {
        self.init_sent = true;
        let v = self.video.normalized();
        self.log.push(format!("request video {}x{}@{}", v.width, v.height, v.fps));
        out.push(Frame::new(msg::VIDEO_ENCODER_INIT, Writer::new().varint(1, v.width as i64).varint(2, v.height as i64).varint(3, v.fps as i64).build()));
    }

    /// 明文版本与 4.1 不同的消息在这里处理并返回 true，其余走公共分支。
    fn receive_plain(&mut self, kind: u32, body: &[u8], out: &mut Vec<Frame>) -> Step<bool> {
        let p = Reader::parse(body);
        let v32 = self.dialect == Dialect::Plain32;
        match kind {
            msg::VERSION_MATCH_STATUS => {
                if self.version(&p, out)? && v32 { out.push(Frame::new(msg::HU_AUTH_REQUEST, Writer::new().string(1, "CarLife_1.0.0").build())); }
            }
            msg::MD_INFO if !self.plain_info => {
                self.plain_info = true;
                let phone = [p.string(4), p.string(14)].into_iter().flatten().collect::<Vec<_>>().join(" ");
                let (major, minor) = self.dialect.version();
                self.log.push(format!("phone={phone} (CarLife {major}.{minor})"));
                self.phone = Some(phone).filter(|s| !s.trim().is_empty());
                let (v, me) = (self.video.normalized(), &self.identity);
                out.push(Frame::new(msg::HU_INFO, Writer::new().string(1, "Android").string(2, "unknown").string(3, "unknown")
                    .string(4, &me.manufacturer).string(5, "arm64-v8a").string(6, "arm64-v8a").string(7, &me.model)
                    .string(8, &format!("{}x{}", v.width, v.height)).string(13, &me.manufacturer).string(14, &me.model)
                    .string(19, "14").string(23, &me.bt_address).string(24, &me.bt_name).build()));
            }
            msg::MD_INFO => {}
            msg::MD_AUTH_RESPONSE if v32 => {}
            msg::MD_AUTH_RESPONSE | msg::MD_RSA_KEY_REQUEST | msg::MD_AES_SEED | msg::MD_ENCRYPT_READY => {
                self.saw_authentication = true;
                return Err("手机车联要求加密，改用协议 4.1".into());
            }
            msg::MD_AUTH_RESULT => { self.admit(&p, self.matched)?; out.push(Frame::empty(msg::HU_AUTH_RESULT_ACK)); }
            msg::MD_FEATURE_ACK => self.feature_ack = self.features_sent.is_some(),
            _ => return Ok(false),
        }
        Ok(true)
    }

    fn advance_plain(&mut self, out: &mut Vec<Frame>) {
        let v32 = self.dialect == Dialect::Plain32;
        if self.features_sent.is_none() && self.matched && self.plain_info && (!v32 || self.features_requested) {
            self.features_sent = Some(Instant::now());
            let w = if v32 { features(&[("FOCUS_UI", 0), ("VOICE_MIC", 1), ("AUDIO_TRANSMISSION_MODE", 0)]) } else {
                features(&[("CONTENT_ENCRYPTION", 0), ("VOICE_MIC", 1), ("CONNECT_TYPE", 5), ("I_FRAME_INTERVAL", 20), ("DISABLE_RESOLUTION_OPTION", 1)])
                    .varint(3, 0).string(4, &self.identity.bt_name).string(5, &self.identity.bt_address)
            };
            out.push(Frame::new(msg::HU_FEATURE_RESPONSE, w.build()));
        }
        let Some(sent) = self.features_sent else { return };
        if !self.init_sent && (if v32 { self.admitted } else { self.feature_ack || sent.elapsed() >= FEATURE_WAIT }) { self.request_video(out); }
    }

    /// 请手机打开它报上来的模块，否则导航等声音可能没有数据。
    /// 音乐（3）关着表示已暂停，语音（4）和麦克风（6）关着表示没在用，都不能替用户打开。
    fn modules_to_open(&mut self, body: &[u8]) -> Option<Vec<u8>> {
        let modules: Vec<(i32, i32)> = Reader::parse(body).messages(2).iter().filter_map(|m| Some((m.int(1)?, m.int(2).unwrap_or(0)))).collect();
        self.log.push(format!("modules {}", modules.iter().map(|(id, on)| format!("{id}={on}")).collect::<Vec<_>>().join(" ")));
        let mut open: Vec<i32> = Vec::new();
        for (id, on) in modules {
            if (1..=9).contains(&id) && (on != 0 || ![3, 4, 6].contains(&id)) && !open.contains(&id) { open.push(id); }
        }
        if open.is_empty() { return None; }
        Some(open.iter().fold(Writer::new().varint(1, open.len() as i64), |w, id| w.bytes(2, &Writer::new().varint(1, *id as i64).varint(2, 1).build())).build())
    }
}

fn features(list: &[(&str, i64)]) -> Writer {
    list.iter().fold(Writer::new().varint(1, list.len() as i64), |w, (k, v)| w.bytes(2, &Writer::new().string(1, k).varint(2, *v).build()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn new(d: Dialect) -> Handshake {
        let me = Identity { manufacturer: "a".into(), model: "b".into(), bt_address: "00:11:22:33:44:55".into(), bt_name: "c".into() };
        Handshake::new(me, Video { width: 1920, height: 720, fps: 30 }, d)
    }
    fn one() -> Vec<u8> { Writer::new().varint(1, 1).build() }
    fn status(m: &[(i64, i64)]) -> Vec<u8> {
        m.iter().fold(Writer::new().varint(1, m.len() as i64), |w, (i, on)| w.bytes(2, &Writer::new().varint(1, *i).varint(2, *on).build())).build()
    }
    fn opened(m: &[(i64, i64)]) -> Vec<i32> {
        let mut h = new(Dialect::Encrypted41);
        h.receive(msg::VERSION_MATCH_STATUS, &one()).unwrap();
        let r = h.receive(msg::MODULE_STATUS, &status(m)).unwrap();
        r.iter().flat_map(|f| Reader::parse(&f.body).messages(2).iter().map(|m| { assert_eq!(m.int(2), Some(1)); m.int(1).unwrap() }).collect::<Vec<_>>()).collect()
    }

    #[test]
    fn closed_modules_are_opened_but_paused_music_and_voice_stay_closed() {
        assert_eq!(opened(&[(1, 1), (2, 0), (7, 0)]), [1, 2, 7]);
        assert_eq!(opened(&[(2, 0), (3, 0), (4, 0), (6, 0)]), [2]);
        assert_eq!(opened(&[(3, 1), (4, 1)]), [3, 4]);
        assert!(opened(&[]).is_empty());
        assert!(new(Dialect::Encrypted41).receive(msg::MODULE_STATUS, &status(&[(2, 0)])).unwrap().is_empty());
    }

    #[test]
    fn video_request_keeps_the_ratio_and_even_edges() {
        let n = |w, h, f| { let v = Video { width: w, height: h, fps: f }.normalized(); (v.width, v.height, v.fps) };
        assert_eq!(n(1920, 720, 30), (1920, 720, 30));
        assert_eq!(n(3840, 1440, 90), (2560, 960, 60));
        assert_eq!(n(1279, 719, 30), (1278, 718, 30));
    }

    #[test]
    fn messages_out_of_order_end_the_round() {
        for k in [msg::MD_INFO, msg::MD_AUTH_RESPONSE, msg::MD_AUTH_RESULT, msg::MD_AES_SEED, msg::MD_ENCRYPT_READY, msg::MD_EXIT] {
            assert!(new(Dialect::Encrypted41).receive(k, &one()).is_err(), "{k:x}");
        }
        let mut h = new(Dialect::Plain30);
        assert!(h.receive(msg::MD_RSA_KEY_REQUEST, &[]).is_err() && h.saw_authentication);
        let mut h = new(Dialect::Encrypted41);
        assert!(h.receive(msg::VERSION_MATCH_STATUS, &Writer::new().varint(1, 2).build()).is_err() && h.version_rejected);
    }
}
