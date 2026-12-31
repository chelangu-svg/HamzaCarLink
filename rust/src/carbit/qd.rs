// SPDX-License-Identifier: GPL-3.0-only
//! QDLink 的 USB 连接。车机的第一帧决定用新格式还是旧格式。
use super::qd_frames::{self as f, get, get16, Block, Piece, Reader};
use super::touch;
use super::*;
use serde_json::Value;
use std::collections::VecDeque;
use std::io::{ErrorKind, Read, Write};
use std::sync::atomic::AtomicU64;
use std::sync::{Condvar, OnceLock, Weak};

const VERSION: &str = "1.9.8";
const RAW_READS_LOGGED: u64 = 12;
const TOUCHES_LOGGED: u32 = 200;
const WHITELIST_ON: &str = r#"{"AppID":"Mirror","FunctionID":"WhitelistAppOn","Para":{"WhitelistAppOn":1}}"#;
const CONSENT: Duration = Duration::from_millis(2500);
const APP_STATUS_RESENDS: u32 = 3;
const APP_STATUS_GAP: u64 = 2500;

/// 毫秒时钟，从 1 开始，0 留给“没有”。
fn now() -> u64 {
    static START: OnceLock<Instant> = OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_millis() as u64 + 1
}

/// 车机不再理会这次连接的原因，由服务重新打开；正常时是 None。
/// 时间取自 Shams-eldin 的 Emgrand Auto 在 QDLink 车机上的实测。
pub fn watchdog(now: u64, started: u64, last_read: u64, spoke: bool, car_info: bool, write_since: u64) -> Option<String> {
    let silent = now.saturating_sub(last_read);
    let stuck = if write_since == 0 { 0 } else { now.saturating_sub(write_since) };
    if spoke && silent >= 15_000 { Some(format!("watchdog: no bytes from the car for {}s", silent / 1000)) }
    else if stuck >= 10_000 && (silent >= 5_000 || stuck >= 20_000) { Some(format!("watchdog: a write has been stuck for {}s", stuck / 1000)) }
    else if !car_info && now.saturating_sub(started) >= 12_000 { Some("watchdog: no CAR_INFO after 12s".into()) }
    else { None }
}

fn even(v: i32) -> i32 { v + (v & 1) }

#[derive(Clone)]
struct Remembered { screen: Vec<u8>, fps: i32, rate: i32, interval: i32 }
/// 中途重新打开时，车机直接要画面，不再重复它的屏幕参数。
static LAST: Mutex<Option<Remembered>> = Mutex::new(None);

struct State {
    json: bool, bin: bool, car_info: bool, whitelist: bool, whitelist_wanted: bool, configured: bool,
    w: i32, h: i32, encoding: i32, fps: i32, rate: i32, interval: i32,
    /// 旧格式车机的画面请求，修改后作为每一帧的报文头发回去。
    screen: Option<Vec<u8>>,
    resends: u32, status_at: u64, heartbeats: u32, other: u32, touches: u32,
    parameters: Option<Vec<u8>>, frames: u64, bytes: u64,
}

pub struct Qd {
    me: Weak<Qd>,
    file: Mutex<Option<Arc<File>>>,
    channels: Arc<Channels>,
    phone: Phone,
    ended: Once,
    queue: Mutex<VecDeque<Queued>>,
    more: Condvar,
    state: Mutex<State>,
    started: u64, last_read: AtomicU64, reads: AtomicU64, write_since: AtomicU64,
}

/// 画面通道：收到的是长度加 Annex-B 的若干帧，和 CarBitLink 的数据通道一样。
struct Video(Weak<Qd>);
impl Wire for Video {
    fn id(&self) -> u32 { 0 }
    fn write(&self, data: &[u8]) { if let Some(q) = self.0.upgrade() { q.video(data); } }
    fn closed(&self) -> bool { self.0.upgrade().map_or(true, |q| q.ended.done()) }
    fn age(&self) -> Duration { self.0.upgrade().and_then(|q| lock(&q.queue).front().map(|x| x.at.elapsed())).unwrap_or_default() }
    /// 心跳和答复留着，只丢画面。
    fn clear(&self) { if let Some(q) = self.0.upgrade() { lock(&q.queue).retain(|x| !x.video); } }
}

impl Transport for Qd {
    fn stop(&self, reason: &str) {
        if !self.ended.first() { return; }
        self.log(format!("QD session closed: {reason} (reads={} videoFrames={})", self.reads.load(Ordering::Relaxed), lock(&self.state).frames));
        *lock(&self.file) = None;
        drop(lock(&self.queue));
        self.more.notify_all();
        self.channels.pump.end();
        self.channels.host.closed(reason);
    }
}

fn int(v: &Value, k: &str) -> i32 {
    let v = &v[k];
    v.as_i64().or_else(|| v.as_f64().map(|x| x as i64)).or_else(|| v.as_str()?.trim().parse().ok()).unwrap_or(0) as i32
}

impl Qd {
    pub fn create(file: Option<File>, channels: Arc<Channels>, phone: Phone) -> Arc<Self> {
        let t = now();
        Arc::new_cyclic(|me| Self {
            me: me.clone(), file: Mutex::new(file.map(Arc::new)), channels, phone, ended: Once::default(), queue: Mutex::default(), more: Condvar::new(),
            state: Mutex::new(State {
                json: false, bin: false, car_info: false, whitelist: false, whitelist_wanted: false, configured: false,
                w: 800, h: 480, encoding: 3, fps: 0, rate: 0, interval: 0, screen: None,
                resends: 0, status_at: t, heartbeats: 0, other: 0, touches: 0, parameters: None, frames: 0, bytes: 0,
            }),
            started: t, last_read: AtomicU64::new(t), reads: AtomicU64::new(0), write_since: AtomicU64::new(0),
        })
    }

    pub fn start(file: File, channels: Arc<Channels>, phone: Phone) -> Arc<Self> {
        let q = Self::create(Some(file), channels, phone);
        q.log("QD TX: AppStatus (!BIN)".into());
        q.send(f::app_status(q.phone.sdk), false);
        let (w, r, t) = (q.clone(), q.clone(), q.clone());
        spawn("QDLink-writer", move || w.write_loop());
        spawn("QDLink-reader", move || r.read_loop());
        spawn("QDLink-timer", move || t.timer());
        q
    }

    fn log(&self, s: String) { self.channels.host.log(&s); }
    fn state(&self) -> MutexGuard<'_, State> { lock(&self.state) }

    fn send(&self, bytes: Vec<u8>, video: bool) {
        if self.ended.done() { return; }
        lock(&self.queue).push_back(Queued::new(bytes, video));
        self.more.notify_one();
    }
    fn send_json(&self, kind: u8, text: &str, log: bool) {
        if log { self.log(format!("QD TX: {text}")); }
        self.send(f::frame(kind, f::JSON, text.as_bytes(), &[]), false);
    }
    fn send_cmd(&self, name: &str, para: &str) { self.send_json(f::CMD, &format!(r#"{{"CMD":"{name}","PARA":{para}}}"#), true); }
    fn send_hu(&self, logic: &str, args: &[&str], log: bool) {
        if log { self.log(format!("QD TX A6A6: {logic} {}", args.join(", "))); }
        self.send(f::hu_message(&f::a6a6(logic, args)), false);
    }

    fn write_loop(&self) {
        loop {
            let next = {
                let mut q = lock(&self.queue);
                loop {
                    if self.ended.done() { return; }
                    if let Some(x) = q.pop_front() { break x.bytes; }
                    q = self.more.wait(q).unwrap_or_else(|e| e.into_inner());
                }
            };
            let Some(file) = lock(&self.file).clone() else { return };
            self.write_since.store(now(), Ordering::Relaxed);
            let r = (&*file).write_all(&next);
            self.write_since.store(0, Ordering::Relaxed);
            if let Err(e) = r { return self.stop(&format!("write failed: {e}")); }
        }
    }

    fn read_loop(&self) {
        let mut buf = [0; f::CHUNK];
        let mut reader = Reader::default();
        loop {
            let Some(file) = lock(&self.file).clone() else { return };
            let n = match (&*file).read(&mut buf) {
                Ok(0) => return self.stop("read failed: end of stream"),
                Ok(n) => n,
                Err(e) if e.kind() == ErrorKind::Interrupted => continue,
                Err(e) => return self.stop(&format!("read failed: {e}")),
            };
            self.last_read.store(now(), Ordering::Relaxed);
            let reads = self.reads.fetch_add(1, Ordering::Relaxed) + 1;
            if reads <= RAW_READS_LOGGED { self.log(dump(&format!("QD RX raw #{reads}"), &buf[..n])); }
            reader.feed(&buf[..n]);
            while let Some(p) = reader.next() { self.piece(p); }
        }
    }

    pub fn piece(&self, p: Piece) {
        match p {
            Piece::Frame { kind, format, payload } => self.frame(kind, format, &payload),
            Piece::Bin { block, extra } => self.block(&block, &extra),
            Piece::Junk(j) => self.log(dump("QD RX junk", &j[..j.len().min(64)])),
        }
    }

    fn timer(&self) {
        let (mut tick, mut silent) = (0u64, false);
        while !self.ended.done() {
            std::thread::sleep(Duration::from_secs(1));
            tick += 1;
            let (bin, whitelist, car_info, frames, bytes) = { let s = self.state(); (s.bin, s.whitelist, s.car_info, s.frames, s.bytes) };
            // 每 3 秒一次心跳，第一次在 1 秒后，不等车机先说话。
            if tick % 3 == 1 && !bin { self.send_json(f::CMD, r#"{"CMD":"HEARTBEAT"}"#, tick == 1); }
            if whitelist { if bin { self.send_hu("LEGAL_APP_ON", &[f::INT_1], false) } else { self.send_json(f::APP, WHITELIST_ON, false) } }
            let (t, last, reads) = (now(), self.last_read.load(Ordering::Relaxed), self.reads.load(Ordering::Relaxed));
            let quiet = t.saturating_sub(last) >= 5000;
            if quiet != silent {
                silent = quiet;
                self.log(if quiet { format!("QD: no bytes from the car for {}s (reads={reads})", (t - last) / 1000) } else { "QD: the car is sending again".into() });
            }
            if tick % 10 == 0 {
                let backlog: usize = lock(&self.queue).iter().map(|q| q.bytes.len()).sum();
                self.log(format!("QD stats: reads={reads} videoFrames={frames} videoBytes={bytes} backlog={backlog}"));
            }
            if let Some(why) = watchdog(t, self.started, last, reads > 0, car_info, self.write_since.load(Ordering::Relaxed)) { return self.stop(&why); }
        }
    }

    fn frame(&self, kind: u8, format: u8, payload: &[u8]) {
        self.state().json = true;
        if format == f::JSON {
            let text = String::from_utf8_lossy(payload);
            self.log(format!("QD RX type={kind}: {text}"));
            if kind == f::CMD {
                match serde_json::from_str::<Value>(text.trim_end_matches('\0')) { Ok(v) => self.command(&v), Err(e) => self.log(format!("QD command failed: {e}")) }
            }
        } else if kind == f::TOUCH { self.touched(payload); }
        else { self.log(dump(&format!("QD RX type={kind} format={format} size={}", payload.len()), &payload[..payload.len().min(64)])); }
    }

    fn command(&self, msg: &Value) {
        let p = &msg["PARA"];
        match msg["CMD"].as_str().unwrap_or("") {
            "HEARTBEAT" => if !self.state().car_info { self.resend_status(); },
            "CAR_INFO" => {
                let (w, h) = (int(p, "CarWidth"), int(p, "CarHeight"));
                {
                    let mut s = self.state();
                    s.car_info = true;
                    if w > 0 || h > 0 { s.w = even(w.max(h)); s.h = even(w.min(h)); }
                    s.whitelist_wanted = int(&p["CarFeature"], "legal_app_watch") == 1;
                }
                self.send_cmd("PHONE_INFO", &self.phone_info(w, h, int(p, "MirrorTypeReq")));
                self.send_cmd("UPDATE_NOTIFY", r#"{"UpdateStatus":5}"#);
            }
            "VIDEO_SUP_REQ" => {
                self.send_cmd("VIDEO_SUP_RSP", r#"{"VideoFormat":3,"VideoSupport":1}"#);
                let mut s = self.state();
                s.whitelist = s.whitelist_wanted;
            }
            "VIDEO_ARGS" => {
                {
                    let mut s = self.state();
                    s.encoding = Some(int(p, "EncodingType")).filter(|&v| v > 0).unwrap_or(3);
                    s.fps = int(p, "FrameRate");
                    s.rate = int(p, "BitRate");
                    s.interval = int(p, "FrameInterval");
                }
                self.send_cmd("SPEECH_ARGS", r#"{"EncodingType":1,"SampleRate":16000,"ChannelConfig":1,"AudioFormat":16}"#);
                self.configure();
            }
            "VIDEO_CTRL" if int(p, "PlayStatus") == 1 => self.play(),
            "KEY_FRAME_REQ" => { self.channels.host.start_video(); }
            "LAND_MODE_REQ" => self.send_cmd("LAND_MODE_RSP", &format!(r#"{{"Orientation":{},"Authority":1,"StatusArg":0}}"#, int(p, "Orientation"))),
            _ => {}
        }
    }

    fn play(&self) {
        if !self.state().configured { self.configure(); }
        self.channels.streaming(Arc::new(Video(self.me.clone())));
    }

    /// 旧格式的车机：依次是版本、是否支持投屏、画面请求和播放。
    fn block(&self, b: &[u8], extra: &[u8]) {
        let first = {
            let mut s = self.state();
            if !s.bin && s.json { drop(s); return self.log(dump("QD RX !BIN in a 5A5A session", &b[..96])); }
            s.car_info = true; // 旧格式没有 CAR_INFO，以版本代替
            !std::mem::replace(&mut s.bin, true)
        };
        if first { self.log("QD: the car speaks the old !BIN format".into()); }
        let (kind, action, cmd, value) = (get(b, 4), get(b, 28), get(b, 68), get(b, 72));
        match (kind, action) {
            (f::BIN_CMD, 1) if cmd == f::CMD_HEARTBEAT => {
                let n = { let mut s = self.state(); s.heartbeats += 1; s.heartbeats };
                if n <= 2 { self.log(format!("QD RX !BIN heartbeat value={value}")); }
                if value == 1 { self.send(Block::reply(b, 76).put(192, &[1]).0, false); }
            }
            (f::BIN_CMD, 1) => { self.log(format!("QD RX !BIN cmd={cmd} value={value}")); self.bin_command(b, cmd, value); }
            (f::BIN_SCREEN, f::ACTION_ENCODER_ARGS) => {
                { let mut s = self.state(); (s.fps, s.rate, s.interval) = (get(b, 64), get(b, 68), get(b, 72)); }
                self.configure();
            }
            (f::BIN_SCREEN, _) => {
                self.log(dump("QD RX !BIN screen request", &b[..208]));
                self.use_screen(b);
                self.send(f::speech(), false);
            }
            (f::BIN_HU, 1) => self.hu(&extra[..(get(b, 64).max(0) as usize).min(extra.len())]),
            // 只是确认收到了我们的消息。
            (f::BIN_HU, _) if b[64..].iter().all(|&x| x == 0) => {}
            (f::BIN_TOUCH, _) => {
                // 66 处的事件：0x8000 按下，0x8001 移动，其余抬起；坐标在 68 和 70。
                let (event, x, y) = (get16(b, 66) as u16, get16(b, 68) as i32, get16(b, 70) as i32);
                if self.count_touch() { self.log(format!("QD touch event=0x{event:x} count={} x={x} y={y}", get16(b, 64))); }
                self.channels.touch(match event { 0x8000 => touch::DOWN, 0x8001 => touch::MOVE, _ => touch::UP }, x, y, 0);
            }
            _ => {
                let n = { let mut s = self.state(); s.other += 1; s.other };
                if n <= 60 { self.log(dump(&format!("QD RX !BIN type={kind} action={action} cmd={cmd}"), &b[..208])); }
            }
        }
    }

    fn count_touch(&self) -> bool { let mut s = self.state(); s.touches += 1; s.touches <= TOUCHES_LOGGED }

    fn bin_command(&self, b: &[u8], cmd: i32, value: i32) {
        match cmd {
            f::CMD_VERSION => {
                *lock(&LAST) = None; // 完整的握手，车机会重新要一次画面
                let (w, h) = (get(b, 128), get(b, 132));
                let text = |r: std::ops::Range<usize>| String::from_utf8_lossy(&b[r]).trim_matches(|c| c == '\0' || c == ' ').to_string();
                self.log(format!("QD car: {w}x{h} version='{}' type='{}'", text(72..104), text(104..120)));
                if w > 0 && h > 0 { let mut s = self.state(); s.w = even(w.max(h)); s.h = even(w.min(h)); }
                let [long, short, mw, mh] = self.sizes();
                self.send(Block::reply(b, 72).put(192, &[self.phone.sdk, long, short, mw, mh]).0, false);
                self.send(f::upgrade(), false);
                self.log("QD TX: Version reply + Upgrade".into());
            }
            f::CMD_CAPTURE_SUPPORT => {
                // 官方应用要等用户同意录屏才回答，所以从不立刻答复。
                let (reply, me) = (Block::reply(b, 72).put(192, &[1]).0, self.me.upgrade());
                spawn("QDLink-consent", move || {
                    std::thread::sleep(CONSENT);
                    if let Some(q) = me.filter(|q| !q.ended.done()) { q.send(reply, false); q.log("QD TX: MirrorSupport ret=1".into()); }
                });
                // 官方应用在读取线程上也有这些停顿，它们决定了所有答复的先后。
                std::thread::sleep(Duration::from_millis(300));
                self.send_hu("phoneready", &[], true);
                std::thread::sleep(Duration::from_millis(300));
                self.send_hu("phonereadynew", &[], true);
            }
            f::CMD_PLAY_STATUS if value == 1 => {
                let missing = { let s = self.state(); !s.configured && s.screen.is_none() };
                let last = lock(&LAST).clone().filter(|_| missing);
                if let Some(r) = last {
                    self.log("QD: the car skipped its capture request, using its last one".into());
                    self.use_screen(&r.screen);
                    let mut s = self.state();
                    (s.fps, s.rate, s.interval) = (r.fps, r.rate, r.interval);
                }
                self.play();
            }
            f::CMD_KEY_FRAME => { self.channels.host.start_video(); }
            f::CMD_LAND_MODE => {
                self.send(Block::reply(b, 76).put(192, &[value, 1]).0, false);
                self.log(format!("QD TX: LandMode {value} ok"));
            }
            _ => {}
        }
    }

    /// 画面请求：尺寸在 64、68，编码方式在 80，帧率、码率、关键帧间隔在 180、184、188。
    fn use_screen(&self, b: &[u8]) {
        let mut s = self.state();
        s.screen = Some(b.to_vec());
        let (w, h) = (get(b, 64), get(b, 68));
        if w > 0 && h > 0 { s.w = even(w.max(h)); s.h = even(w.min(h)); }
        s.encoding = Some(get(b, 80)).filter(|&v| v > 0).unwrap_or(3);
        (s.fps, s.rate, s.interval) = (get(b, 180), get(b, 184), get(b, 188));
    }

    fn hu(&self, p: &[u8]) {
        let logic = f::logic_id(p).unwrap_or_default();
        if logic != b"heartbeat" { self.log(format!("QD RX A6A6: {}", String::from_utf8_lossy(p))); }
        match logic {
            b"HUINFO" => {
                std::thread::sleep(Duration::from_millis(500));
                self.send_hu("phoneinitok", &[], true);
                self.send_hu("NEEDUPGRADE", &[f::INT_1], true); // 车机一侧不需要更新
                let text = String::from_utf8_lossy(p);
                self.state().whitelist = text.split("legal_app_watch").skip(1).any(|t| {
                    let rest = t.trim_start_matches(|c: char| !c.is_ascii_alphanumeric() && c != '_');
                    rest.len() < t.len() && rest.starts_with('1')
                });
            }
            b"BTADDRESS" => self.send_hu("BTADDRESS", &[r#"{"D":0,"T":"s","V":"00:00:00:00:00:00"}"#], true),
            // 一律回答“手机已连上车机蓝牙”。
            b"CARBTADDRESS" => self.send_hu("COMPARE_OK", &[], true),
            _ => {}
        }
    }

    /// 车机有心跳却没收到我们的应用状态：再发几次。
    fn resend_status(&self) {
        let n = {
            let mut s = self.state();
            let t = now();
            if s.resends >= APP_STATUS_RESENDS || t - s.status_at < APP_STATUS_GAP { return; }
            s.resends += 1;
            s.status_at = t;
            s.resends
        };
        self.log(format!("QD TX: AppStatus again ({n}/{APP_STATUS_RESENDS}), the car sends heartbeats but no CAR_INFO"));
        self.send(f::app_status(self.phone.sdk), false);
    }

    fn configure(&self) {
        let (c, line) = {
            let mut s = self.state();
            s.configured = true;
            if let Some(b) = &s.screen { *lock(&LAST) = Some(Remembered { screen: b.clone(), fps: s.fps, rate: s.rate, interval: s.interval }); }
            let (fps, rate) = (if s.fps > 0 { s.fps } else { 24 }, if s.rate > 0 { s.rate } else { 4_000_000 });
            (Capture { width: s.w, height: s.h, encode_width: s.w & !1, encode_height: s.h & !1, fps, bit_rate: rate, extended: 0 },
             format!("QD video: {}x{} fps={fps} bitRate={rate} (car asked fps={} bitRate={} interval={} type={})", s.w, s.h, s.fps, s.rate, s.interval, s.encoding))
        };
        self.log(line);
        self.channels.configure(c);
    }

    /// 手机的长边和短边，以及按车机屏幕比例能放下的画面。
    fn sizes(&self) -> [i32; 4] {
        let (w, h) = { let s = self.state(); (s.w, s.h) };
        let (long, short) = (self.phone.long, self.phone.short.max(1));
        let aspect = long as f32 / short as f32;
        let (mw, mh) = if w as f32 / h.max(1) as f32 > aspect { (even((h as f32 * aspect) as i32), h) } else { (w, even((w as f32 / aspect) as i32)) };
        [long, short, mw, mh]
    }

    fn phone_info(&self, w: i32, h: i32, mirror: i32) -> String {
        let ([long, short, mw, mh], p) = (self.sizes(), &self.phone);
        format!(concat!(r#"{{"PhoneWidth":{},"PhoneHeight":{},"MirrorWidth":{},"MirrorHeight":{},"PhoneWidthInApp":{w},"PhoneHeightInApp":{h},"#,
            r#""MirrorWidthInApp":{w},"MirrorHeightInApp":{h},"MirrorTypeSupport":{},"Platform":0,"PlatformVersion":"{}","Version":"{}","#,
            r#""PhoneBrand":{},"PhoneModel":{},"PhoneUUID":"","PhoneName":"","PhoneFeature":{{"PassistMobileNum":""}},"PhoneSystemTime":0}}"#),
            long, short, mw, mh, mirror, p.sdk, VERSION, json(&p.manufacturer), json(&p.model), w = w, h = h)
    }

    fn touched(&self, p: &[u8]) {
        if p.len() < 15 { return self.log(dump("QD RX short touch", p)); }
        let float = |at: usize| f32::from_be_bytes(p[at..at + 4].try_into().unwrap());
        let (action, finger, x, y) = (get(p, 0), p[6], float(7), float(11));
        if self.count_touch() { self.log(format!("QD touch action={action} fingers={} id={} fingerAction={finger} x={x} y={y}", p[4], p[5])); }
        // 新版按手指给动作（1 按下 2 抬起 3 移动），更早的版本直接用安卓的动作编号。
        let a = match (finger, action) { (1, _) => touch::DOWN, (2, _) => touch::UP, (3, _) => touch::MOVE, (_, 0..=2) => action, _ => return };
        self.channels.touch(a, x as i32, y as i32, 0);
    }

    fn video(&self, mut data: &[u8]) {
        while data.len() >= 4 {
            let n = le32(data, 0);
            data = &data[4..];
            if n <= 0 || n as usize > data.len() { return; }
            let (au, rest) = data.split_at(n as usize);
            data = rest;
            let nal = f::nal_type(au);
            let mut s = self.state();
            if nal == 7 { s.parameters = Some(au.to_vec()); continue; }
            // 新格式每一帧前都带参数集；旧格式只在关键帧前重复，有些编码器的关键帧以 SEI 或 AUD 开头。
            let parameters = s.parameters.clone().filter(|_| !s.bin || nal != 1);
            let (bin, screen, first) = (s.bin, s.screen.clone(), s.frames == 0);
            let ext = f::video_ext(s.w, s.h, s.encoding, s.fps, s.rate, s.interval);
            let (w, h) = (s.w, s.h);
            s.frames += 1;
            s.bytes += n as u64;
            let count = s.frames;
            drop(s);
            for (i, au) in parameters.as_deref().into_iter().chain([au]).enumerate() {
                let out = if bin { self.bin_frame(screen.as_deref(), w, h, au) } else { f::frame(f::VIDEO, f::H264, au, &ext) };
                if bin && first && i == 0 { self.log(dump("QD TX !BIN video header", &out[..208])); }
                self.send(out, true);
            }
            if count <= 3 { self.log(format!("QD video frame #{count} ({n} bytes, nal {nal})")); }
        }
    }

    /// 车机画面请求的前 208 字节，按官方应用的做法改过，后面是画面。
    fn bin_frame(&self, screen: Option<&[u8]>, w: i32, h: i32, au: &[u8]) -> Vec<u8> {
        let total = f::CHUNK + au.len().div_ceil(f::CHUNK) * f::CHUNK;
        let blank;
        let b = match screen { Some(s) => s, None => { blank = Block::new(f::BIN_SCREEN, 0, 28, 88).0; &blank } };
        let or = |v: i32, d: i32| if v > 0 { v } else { d };
        let (rate, gop, bits) = (or(get(b, 180), 24), or(get(b, 188), 4), get(b, 184));
        let [long, short, ..] = self.sizes();
        let mut out = Block::reply(b, 208).put(8, &[total as i32]).put(92, &[au.len() as i32]).put(100, &[long, short]).put(116, &[w, h])
            .put(132, &[3, 90, 1]).put(148, &[1920, 1080]).put(180, &[rate]).put(188, &[gop, rate, bits, gop, 1]).0;
        out.extend(au);
        out.resize(total, 0);
        out
    }
}
