// SPDX-License-Identifier: GPL-3.0-only
//! CarBitLink 的三条通道：10922 控制协议（PXC），10921 镜像控制，10920 画面。
use super::pump::{Pump, Stats};
use super::touch::{self, Tracker};
use super::*;

const CLIENT_INFO: i32 = 0x10010;
/// 车机的蓝牙：名称、地址、配对码，请手机连过去。刚连上时名称往往是空的。
const CAR_BLUETOOTH: i32 = 0x10400;
pub const P2C_CHANNEL: i32 = 0x20000;
pub const APP_FOREGROUND: i32 = 0x20020;
pub const HEARTBEAT: i32 = 0x7000_0000;
const QUERY_GPS: i32 = 0x10430;
const CHECK_NETWORK: i32 = 0x10750;
const UNSUPPORTED: u16 = 0x7F02;
const INIT_FAILED: u16 = 0x7F05;
const H264: i32 = 2;
/// 比任何正常报文都大得多，超过说明数据已经错位。
const MAX_PXC: i32 = 16 << 20;

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Service { Pxc, Control, Data }
impl Service {
    pub fn port(p: u16) -> Option<Self> { match p { 10922 => Some(Self::Pxc), 10921 => Some(Self::Control), 10920 => Some(Self::Data), _ => None } }
    pub fn named(s: &str) -> Option<Self> { Self::port(s.strip_prefix("tcp:")?.parse().ok()?) }
}

/// 一条数据流和它还没凑齐的报文。
pub struct Conn { pub service: Service, pub stream: Stream, buf: Vec<u8>, channel: Option<i32> }
impl Conn { pub fn new(service: Service, stream: Stream) -> Self { Self { service, stream, buf: Vec::new(), channel: None } } }

struct Screen { capture: Option<Capture>, tracker: Tracker, highest: i32 }

pub struct Channels {
    pub host: Arc<dyn Host>,
    pub pump: Pump,
    phone: Phone,
    calibration: Calibration,
    screen: Mutex<Screen>,
    verbose: AtomicBool,
}

pub fn request(kind: u16, body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(8 + body.len());
    out.extend(kind.to_le_bytes());
    out.extend((body.len() as u16).to_le_bytes());
    out.extend([0; 4]);
    out.extend(body);
    out
}

pub fn pxc(command: i32, body: &[u8], extra: i32) -> Vec<u8> {
    let total = 16 + body.len() as i32;
    let mut out = Vec::with_capacity(total as usize);
    for v in [command, total, command ^ total, extra] { out.extend(v.to_le_bytes()); }
    out.extend(body);
    out
}

fn parse_capture(b: &[u8]) -> Option<Capture> {
    if b.len() < 24 { return None; }
    let (w, h) = (le16(b, 0) as i32, le16(b, 2) as i32);
    // 尾部的六个字节不是每辆车都有：屏幕方式、触摸方式、方向、屏幕编号、视频类型、扩展协议。
    let extended = if b.len() >= 32 { b[29] } else { 0 };
    Some(Capture { width: w, height: h, encode_width: w & !15, encode_height: h & !15, fps: le32(b, 4), bit_rate: le32(b, 20), extended })
}

fn preview(b: &[u8]) -> String {
    match std::str::from_utf8(b) {
        _ if b.is_empty() => String::new(),
        Ok(s) if s.bytes().all(|c| matches!(c, b'\n' | b'\r' | b'\t' | 32..=126)) =>
            format!(" {}", s.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(300).collect::<String>()),
        _ => format!(" hex={}", hex(&b[..b.len().min(48)])),
    }
}

impl Channels {
    pub fn new(host: Arc<dyn Host>, o: Options) -> Self {
        Self {
            pump: Pump::new(host.clone()), host, phone: o.phone, calibration: o.calibration, verbose: AtomicBool::new(o.verbose),
            screen: Mutex::new(Screen { capture: None, tracker: Tracker::new(o.multi_touch), highest: 0 }),
        }
    }
    pub fn stats(&self) -> Stats { self.pump.stats() }
    pub fn set_verbose(&self, on: bool) { self.verbose.store(on, Ordering::Relaxed); }
    fn log(&self, s: String) { self.host.log(&s); }

    pub fn configure(&self, c: Capture) {
        lock(&self.screen).capture = Some(c);
        self.host.configure(&c);
    }

    /// 车机坐标是它自己的屏幕尺寸，编码画面可能小几个像素。
    pub fn touch(&self, action: i32, x: i32, y: i32, slot: i32) {
        let mut s = lock(&self.screen);
        let Some(c) = s.capture.filter(|c| c.width > 0 && c.height > 0) else { return };
        if slot > s.highest { s.highest = slot; self.log(format!("car reports touch slot {slot} -- the panel is multi-touch")); }
        let (fx, fy) = self.calibration.apply(x as f32 / c.width as f32, y as f32 / c.height as f32);
        let at = (fx * (c.encode_width - 1) as f32, fy * (c.encode_height - 1) as f32);
        if action == touch::DOWN { self.log(format!("touch down car=({x},{y}) canvas=({},{})", at.0 as i32, at.1 as i32)); }
        let e = s.tracker.on(action, at.0, at.1, slot);
        drop(s);
        if let Some(e) = e { self.host.touch(&e); }
    }

    pub fn streaming(&self, stream: Stream) {
        self.host.streaming();
        self.pump.open(stream);
    }

    pub fn open(&self, c: &Conn) {
        if c.service == Service::Data {
            self.log(format!("MIRROR data stream open (local {})", c.stream.id()));
            self.streaming(c.stream.clone());
        }
    }

    pub fn close(&self, service: Service, stream: u32) {
        if service != Service::Data { return; }
        self.pump.close(stream);
        let s = self.stats();
        self.log(format!("data stream closed; requests={} sent={} encoded={}", s.requests, s.sent, s.encoded));
    }

    pub fn data(&self, c: &mut Conn, data: &[u8]) {
        c.buf.extend_from_slice(data);
        let mut buf = std::mem::take(&mut c.buf);
        let mut at = 0;
        loop {
            let b = &buf[at..];
            let total = if c.service == Service::Pxc {
                if b.len() < 16 { break; }
                let (cmd, total) = (le32(b, 0), le32(b, 4));
                if cmd ^ total != le32(b, 8) || !(16..=MAX_PXC).contains(&total) {
                    self.log(format!("PXC bad head on {}, dropping {} bytes", c.stream.id(), b.len()));
                    at = buf.len();
                    break;
                }
                if b.len() < total as usize { break; }
                self.pxc(c, cmd, le32(b, 12), &b[16..total as usize]);
                total as usize
            } else {
                if b.len() < 8 { break; }
                let total = 8 + le16(b, 2) as usize;
                if b.len() < total { break; }
                let kind = le16(b, 0);
                if c.service == Service::Control { self.control(&c.stream, kind, &b[8..total]); }
                else if kind == 0x72 { self.pump.request(&c.stream); }
                else { c.stream.write(&request(UNSUPPORTED, &[])); }
                total
            };
            at += total;
        }
        buf.drain(..at);
        c.buf = buf;
    }

    fn control(&self, stream: &Stream, kind: u16, body: &[u8]) {
        // 心跳和触摸太频繁，只有打开详细日志时才记。
        let verbose = self.verbose.load(Ordering::Relaxed);
        if verbose || (kind != 0x20 && kind != 0x40) {
            let detail = if verbose { format!(" {}", hex(&body[..body.len().min(64)])) } else { String::new() };
            self.log(format!("MIRROR ctrl 0x{kind:04X} len={}{detail}", body.len()));
        }
        match kind {
            0x10 => {
                let Some(c) = parse_capture(body) else { return };
                self.log(format!("CONFIG_CAPTURE {c:?}"));
                self.configure(c);
                let mut r = H264.to_le_bytes().to_vec();
                r.extend((c.encode_width as u16).to_le_bytes());
                r.extend((c.encode_height as u16).to_le_bytes());
                if c.extended != 0 { r.push(c.extended); }
                stream.write(&request(0x11, &r));
            }
            0x20 if body.len() >= 10 => {
                let v = |i: usize| le16(body, i * 2);
                let (x, y, slot) = (v(1) as i16 as i32, v(2) as i16 as i32, v(3) as i32);
                match v(0) {
                    1 => self.touch(touch::UP, x, y, slot),
                    2 => self.touch(touch::DOWN, x, y, slot),
                    3 => self.touch(touch::MOVE, x, y, slot),
                    4 => self.host.key(v(4) as i32),
                    _ => {}
                }
            }
            0x20 => {}
            0x30 => { let mut r = 5002i32.to_le_bytes().to_vec(); r.extend(1i32.to_le_bytes()); stream.write(&request(0x31, &r)); }
            0x40 => stream.write(&request(0x41, &[])),
            0x70 => stream.write(&request(if self.host.start_video() { 0x71 } else { INIT_FAILED }, &[])),
            _ => stream.write(&request(UNSUPPORTED, &[])),
        }
    }

    fn pxc(&self, c: &mut Conn, cmd: i32, extra: i32, body: &[u8]) {
        let Some(channel) = c.channel else {
            c.channel = Some(cmd);
            self.log(format!("PXC channel open 0x{cmd:08X} on stream {}", c.stream.id()));
            c.stream.write(&pxc(cmd + 1, &[], extra));
            if cmd == P2C_CHANNEL { self.keep_alive(c.stream.clone()); }
            return;
        };
        if channel == P2C_CHANNEL {
            // 对我们请求的答复，不能再回复。
            if cmd != HEARTBEAT + 1 && cmd != APP_FOREGROUND + 1 { self.log(format!("PXC P2C reply 0x{cmd:08X} len={}{}", body.len(), preview(body))); }
            return;
        }
        if ![HEARTBEAT, CHECK_NETWORK, QUERY_GPS].contains(&cmd) { self.log(format!("PXC C2P 0x{cmd:08X} len={}{}", body.len(), preview(body))); }
        if cmd == CAR_BLUETOOTH { if let Ok(s) = std::str::from_utf8(body) { self.host.car_bluetooth(s); } }
        if cmd == CLIENT_INFO {
            if let Ok(s) = std::str::from_utf8(body) { self.host.client_info(s); }
            c.stream.write(&pxc(cmd + 1, self.client_info().as_bytes(), 0));
        } else if !matches!(cmd, 0x40010 | 0x30030 | 0x30020 | 0x30040 | 0x102B0) && cmd >> 24 != 0x60 {
            c.stream.write(&pxc(cmd + 1, &self.host.answer(cmd).unwrap_or_default(), 0));
        }
    }

    fn client_info(&self) -> String {
        let p = &self.phone;
        format!(r#"{{"pxcVersion":"1.0.2","phoneUUID":{},"phoneBrand":{},"phoneModel":{},"phoneOsVersion":"{}","phoneOs":"android","token":0,"supportH264IFrame":true}}"#,
            json(&format!("caraalink-{}", p.model.replace(' ', "_"))), json(&p.brand), json(&p.model), p.sdk)
    }

    /// 手机到车机的通道上每秒一次心跳，没有它车机约 5 秒就断开。
    /// 同时报告“应用在前台”：车机靠它判断投屏是否留在屏幕上，从来不报的话，手机一放音乐，车机就可能切去自己的蓝牙音乐页。
    /// 画面由本应用持续提供，所以始终算前台；触摸走镜像控制通道，不用 USB HID，enableAOAHid 因此为 false。
    fn keep_alive(&self, stream: Stream) {
        let body = format!(r#"{{"displayRotation":0,"width":{},"height":{},"enableAccessibility":false,"enableAOAHid":false,"mode":2}}"#, self.phone.short, self.phone.long);
        let (beat, status) = (pxc(HEARTBEAT, &[], 0), pxc(APP_FOREGROUND, body.as_bytes(), 0));
        spawn("PxcHeartbeat", move || while !stream.closed() {
            stream.write(&beat);
            stream.write(&status);
            std::thread::sleep(Duration::from_secs(1));
        });
    }
}
