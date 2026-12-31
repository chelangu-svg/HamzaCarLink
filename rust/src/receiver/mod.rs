// SPDX-License-Identifier: GPL-3.0-only
//! 扮演车机，接收本机 Android Auto 的画面和声音。改写自 AA-Bridge（Ali Morgan，GPL-3.0）的 AaSessionProbe、AaTlsChannel。
//! 对方是手机上 Android Auto 自带的“车机服务器”，只在本机监听。TLS 由安卓系统完成，这里是客户端。
mod layout;
#[cfg(test)]
mod tests;

use crate::aap::{frame, Tls};
use crate::proto::{Reader as Proto, Writer};
use frame::{plain, Message};
use layout::{AUDIO, INPUT, MIC, SENSOR, VIDEO};
pub use layout::{is_night, Layout, Wish};
use std::io::{BufReader, Write};
use std::net::{Shutdown, SocketAddr, TcpStream};
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, Weak};
use std::time::{Duration, Instant};

const DATA: u16 = 0;
const CODEC: u16 = 1;
const SETUP: u16 = 0x8000;
const START: u16 = 0x8001;
const CONFIG: u16 = 0x8003;
const ACK: u16 = 0x8004;
const MIC_REQUEST: u16 = 0x8005;
const FOCUS_REQUEST: u16 = 0x8007;
const FOCUS: u16 = 0x8008;
const REPORT: u16 = 0x8001;
const BINDING_REQUEST: u16 = 0x8002;
const BINDING: u16 = 0x8003;
const SENSOR_REQUEST: u16 = 0x8001;
const SENSOR_RESPONSE: u16 = 0x8002;
const SENSOR_EVENT: u16 = 0x8003;
const NIGHT: i32 = 10;
const DRIVING: i32 = 13;

/// 接收端需要安卓一侧做的事。画面、声音各在自己的线程上回调，一边慢不会拖住另一边和协议。
pub trait Host: Send + Sync {
    fn log(&self, line: &str);
    /// 新的连接，换一个 TLS 会话。
    fn renew(&self);
    fn tls(&self, step: Tls, data: &[u8]) -> Result<Vec<u8>, String>;
    /// 服务器第一次回答了版本请求。
    fn answered(&self);
    /// 手机来问有哪些服务，连接算是成功；按当前设置回答。
    fn established(&self) -> Layout;
    /// 编码参数的时间是 0。
    fn video(&self, micros: u64, data: &[u8]);
    fn audio(&self, codec: bool, data: &[u8]);
    fn mic(&self, open: bool);
    /// 手机所在的经纬度，不知道就没有。
    fn place(&self) -> Option<(f64, f64)>;
    /// `gave_up`：始终没有连上，不是自己停的。之后不再有回调。
    fn ended(&self, gave_up: bool);
}

pub struct Options { pub port: u16, /** 正常的服务器 3 秒内就会回答，不回答说明它卡住了 */ pub version: Duration, pub retry: Duration }

enum Media { Video(u64, Vec<u8>), Audio(bool, Vec<u8>), Wipe }

struct Item { channel: u8, control: bool, encrypted: bool, plain: Vec<u8> }

/// 一次连接。全部发送都经过一个线程，加密的先后才不会乱，调用的线程也不会被网络卡住。
struct Link { socket: TcpStream, out: Sender<Item> }
impl Link {
    fn send(&self, channel: u8, id: u16, body: &[u8]) { let _ = self.out.send(Item { channel, control: false, encrypted: true, plain: plain(id, body) }); }
    fn clear(&self, id: u16, body: &[u8]) { let _ = self.out.send(Item { channel: 0, control: false, encrypted: false, plain: plain(id, body) }); }
    fn status(&self, channel: u8, id: u16) { self.send(channel, id, &Writer::new().varint(1, 0).build()); }
}

#[derive(Default)]
struct Shared {
    link: Option<Arc<Link>>,
    /// TLS 已经建立，可以收发内容。
    up: bool,
    stopped: bool,
    /// 手机确认了我们的道别。
    bye: bool,
    last_message: Option<Instant>,
    last_video: Option<Instant>,
    seen_video: bool,
    /// 手机每次连接只发一次编码参数，关键帧也要很久才有一个；存下来，解码器重建后马上就有画面。
    codec: Option<Vec<u8>>,
    key: Option<Vec<u8>>,
}

pub struct Receiver { me: Weak<Receiver>, host: Arc<dyn Host>, options: Options, shared: Mutex<Shared>, wake: Condvar, video: Sender<Media>, audio: Sender<Media> }

/// 画面和消息各安静了多久、是否连着、是否有过画面。
pub struct Status { pub video: Duration, pub message: Duration, pub up: bool, pub seen_video: bool }

fn spawn(name: &str, urgent: bool, body: impl FnOnce() + Send + 'static) {
    let _ = std::thread::Builder::new().name(name.into()).spawn(move || {
        // SAFETY: 只改本线程的优先级，失败也没有影响。
        #[cfg(target_os = "android")]
        if urgent { unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, -8); } }
        let _ = urgent;
        body()
    });
}

/// 第一个画面 NAL 是不是 IDR（类型 5）。
fn has_idr(b: &[u8]) -> bool { b.windows(4).filter(|w| w[..3] == [0, 0, 1]).map(|w| w[3] & 0x1F).find(|t| matches!(t, 1 | 5)) == Some(5) }

/// 与 System.nanoTime 同一个时钟。
fn micros() -> u64 {
    let mut t = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: t 是有效的可写地址。
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut t); }
    t.tv_sec as u64 * 1_000_000 + t.tv_nsec as u64 / 1000
}

impl Receiver {
    pub fn start(host: Arc<dyn Host>, options: Options) -> Arc<Self> {
        let lane = |name: &str, urgent| {
            let (tx, rx) = channel::<Media>();
            let host = host.clone();
            spawn(name, urgent, move || for m in rx { match m { Media::Video(t, b) => host.video(t, &b), Media::Audio(codec, b) => host.audio(codec, &b), Media::Wipe => host.audio(true, &[]) } });
            tx
        };
        let (video, audio) = (lane("aa-video", true), lane("aa-audio", false));
        let shared = Mutex::new(Shared { last_video: Some(Instant::now()), ..Default::default() });
        let r = Arc::new_cyclic(|me| Self { me: me.clone(), host, options, shared, wake: Condvar::new(), video, audio });
        let s = r.clone();
        spawn("aa-receiver", true, move || s.run());
        r
    }

    fn lock(&self) -> MutexGuard<'_, Shared> { self.shared.lock().unwrap_or_else(|e| e.into_inner()) }
    fn log(&self, s: impl AsRef<str>) { self.host.log(s.as_ref()); }

    pub fn status(&self) -> Status {
        let s = self.lock();
        let since = |t: Option<Instant>| t.map_or(Duration::ZERO, |t| t.elapsed());
        Status { video: since(s.last_video), message: since(s.last_message), up: s.up, seen_video: s.seen_video }
    }

    /// 道别并断开。不说一声就断，Android Auto 的服务器会以为还连着，下次连不上。立即返回。
    pub fn stop(&self) {
        let link = {
            let mut s = self.lock();
            if s.stopped { return; }
            s.stopped = true;
            self.wake.notify_all();
            match (&s.link, s.up) { (Some(l), true) => l.clone(), (Some(l), false) => { let _ = l.socket.shutdown(Shutdown::Both); return; } _ => return }
        };
        link.send(0, 15, &Writer::new().varint(1, 1).build());
        let Some(me) = self.me.upgrade() else { return };
        spawn("aa-stop", false, move || {
            let s = me.lock();
            let s = me.wake.wait_timeout_while(s, Duration::from_secs(1), |s| !s.bye && s.link.is_some()).unwrap_or_else(|e| e.into_inner()).0;
            if !s.bye { drop(s); me.log("no goodbye from the phone within 1 s, closing anyway"); }
            let _ = link.socket.shutdown(Shutdown::Both);
        });
    }

    /// 解码器换了：重发编码参数和最近的关键帧。
    pub fn replay(&self) {
        let s = self.lock();
        for b in [&s.codec, &s.key].into_iter().flatten() { let _ = self.video.send(Media::Video(0, b.clone())); }
    }

    fn live(&self) -> Option<Arc<Link>> { let s = self.lock(); s.link.clone().filter(|_| s.up) }

    /// 0 按下 1 抬起 2 移动；每个触点是 x、y、编号。
    pub fn touch(&self, points: &[[i32; 3]], index: i32, action: i32) {
        let (Some(l), false) = (self.live(), points.is_empty()) else { return };
        let t = points.iter().fold(Writer::new(), |w, p| w.bytes(1, &Writer::new().varint(1, p[0] as i64).varint(2, p[1] as i64).varint(3, p[2] as i64).build()));
        let t = t.varint(2, index as i64).varint(3, action as i64).build();
        l.send(INPUT, REPORT, &Writer::new().varint(1, micros() as i64).bytes(3, &t).build());
    }

    /// 16 kHz 单声道。
    pub fn mic(&self, pcm: &[u8]) { if let Some(l) = self.live() { l.send(MIC, DATA, &[&micros().to_be_bytes()[..], pcm].concat()); } }

    /// 让手机出个声，好分辨画面静止和连接已死。
    pub fn ping(&self) { if let Some(l) = self.live() { ping(&l); } }

    fn run(&self) {
        let mut established = false;
        let mut answered = false;
        let mut attempt = 0;
        let mut gave_up = false;
        while !self.lock().stopped {
            // 服务器刚启动时可能有 20 秒不接受连接；连上过以后就一直重连，直到有人叫停。
            if !established && attempt == 8 { gave_up = true; break; }
            attempt += 1;
            self.log(if established { "reconnecting".into() } else { format!("attempt {attempt}/8") });
            let silent = match self.attempt(&mut answered, &mut established) { Ok(()) => false, Err(e) => {
                self.log(format!("failed: {}", e.0));
                // 正常结束时不强行断开，让最后一条回应发完。
                if let Some(l) = &self.lock().link { let _ = l.socket.shutdown(Shutdown::Both); }
                e.1
            } };
            {
                let mut s = self.lock();
                (s.link, s.up, s.codec, s.key) = (None, false, None, None);
                self.wake.notify_all();
            }
            self.host.mic(false);
            let _ = self.audio.send(Media::Wipe);
            // 卡住的服务器要司机重新启动才会好，再试没有用。
            if silent && !established { self.log("the server never answered: stuck until restarted"); gave_up = true; break; }
            let s = self.lock();
            drop(self.wake.wait_timeout_while(s, self.options.retry, |s| !s.stopped));
        }
        let gave_up = { let mut s = self.lock(); let g = gave_up && !s.stopped; s.stopped = true; g };
        self.host.ended(gave_up);
    }

    /// 一次连接，从握手到断开。错误的第二项表示服务器完全没有回答。
    fn attempt(&self, answered: &mut bool, established: &mut bool) -> Result<(), (String, bool)> {
        fn e(e: impl ToString) -> (String, bool) { (e.to_string(), false) }
        let socket = TcpStream::connect_timeout(&SocketAddr::from(([127, 0, 0, 1], self.options.port)), Duration::from_secs(5)).map_err(e)?;
        socket.set_nodelay(true).map_err(e)?;
        socket.set_read_timeout(Some(self.options.version)).map_err(e)?;
        let (out, items) = channel::<Item>();
        let link = Arc::new(Link { socket: socket.try_clone().map_err(e)?, out });
        {
            let mut s = self.lock();
            if s.stopped { return Ok(()); }
            (s.link, s.bye) = (Some(link.clone()), false);
        }
        let (host, mut to) = (self.host.clone(), socket.try_clone().map_err(e)?);
        spawn("aa-writer", true, move || {
            let seal = |b: &[u8]| host.tls(Tls::Seal, b);
            for i in items {
                if let Err(why) = frame::write(i.channel, i.control, i.encrypted.then_some(&seal), &i.plain, &mut |f| to.write_all(f)) {
                    host.log(&format!("write failed: {why}"));
                    let _ = to.shutdown(Shutdown::Both);
                    return;
                }
            }
        });
        let mut reader = frame::Reader::tolerant(BufReader::with_capacity(64 * 1024, socket.try_clone().map_err(e)?));
        let log = |s: String| self.log(s);

        // 版本：请求 1.6。
        link.clear(1, &[0, 1, 0, 6]);
        let asked = Instant::now();
        let m = reader.read(None, &log).map_err(|b| (format!("{b:?}"), asked.elapsed() >= self.options.version * 9 / 10))?;
        if m.id != 2 || m.body.len() < 4 { return Err(e(format!("unexpected first reply 0x{:x}", m.id))); }
        self.log(format!("phone answered with version {}.{}", u16::from_be_bytes([m.body[0], m.body[1]]), u16::from_be_bytes([m.body[2], m.body[3]])));
        socket.set_read_timeout(Some(Duration::from_secs(15))).map_err(e)?;
        if !std::mem::replace(answered, true) { self.host.answered(); }

        // TLS 装在明文消息里。
        self.host.renew();
        let mut input = vec![];
        loop {
            let r = self.host.tls(Tls::Handshake, &input).map_err(e)?;
            let (done, record) = r.split_first().ok_or_else(|| e("TLS failed"))?;
            if !record.is_empty() { link.clear(3, record); }
            if *done != 0 { break; }
            input = loop {
                let m = reader.read(None, &log).map_err(|b| e(format!("during the TLS handshake: {b:?}")))?;
                if m.channel == 0 && m.id == 3 { break m.body; }
                self.log(format!("skipping 0x{:x} during the handshake", m.id));
            };
        }
        self.log("TLS established");
        link.clear(4, &Writer::new().varint(1, 0).build());
        {
            let mut s = self.lock();
            let now = Some(Instant::now());
            (s.up, s.last_message, s.last_video) = (true, now, now);
            if s.stopped { return Ok(()); }
        }

        let open = |b: &[u8]| self.host.tls(Tls::Open, b);
        let mut c = Conversation { link: &link, established, video: false, phone_audio: false, ack: [0; 256], night_wanted: false, night: None };
        let mut pinged = Instant::now();
        loop {
            if pinged.elapsed() > Duration::from_secs(5) {
                pinged = Instant::now();
                ping(&link);
                if c.night_wanted { self.night(&mut c); }
            }
            let m = reader.read(Some(&open), &log).map_err(|b| e(format!("{b:?}")))?;
            self.lock().last_message = Some(Instant::now());
            if !self.heard(&mut c, m) { return Ok(()); }
        }
    }

    fn night(&self, c: &mut Conversation) {
        let Some((lat, lon)) = self.host.place() else { return };
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |t| t.as_millis() as i64);
        let night = is_night(lat, lon, now);
        if c.night.replace(night) == Some(night) { return; }
        self.log(format!("night={night}"));
        c.link.send(SENSOR, SENSOR_EVENT, &Writer::new().bytes(10, &Writer::new().varint(1, night as i64).build()).build());
    }

    /// 返回 false 表示连接正常结束。
    fn heard(&self, c: &mut Conversation, m: Message) -> bool {
        let r = |f| Proto::parse(&m.body).int(f);
        let w = Writer::new;
        if m.channel == 0 { return self.control(c, &m); }
        let ack = |c: &Conversation| c.link.send(m.channel, ACK, &w().varint(1, c.ack[m.channel as usize] as i64).varint(2, 1).build());
        if m.id != DATA { self.log(format!("ch={} 0x{:x} ({} B)", m.channel, m.id, m.body.len())); }
        match (m.channel, m.id) {
            (_, 7) => { let _ = c.link.out.send(Item { channel: m.channel, control: true, encrypted: true, plain: plain(8, &w().varint(1, 0).build()) }); }
            (ch, SETUP) => {
                // 允许多少帧不等回应就继续发。声音给 1 会让 Android Auto 的队列饿死。
                let window = match ch { VIDEO => 10, MIC => 1, _ => 16 };
                c.link.send(ch, if ch == MIC { SETUP } else { CONFIG }, &w().varint(1, 2).varint(2, window).varint(3, 0).build());
                if ch == VIDEO { c.focus(); }
            }
            (VIDEO | AUDIO, START) => c.ack[m.channel as usize] = r(1).unwrap_or(0),
            (VIDEO, DATA) => {
                if m.body.len() > 8 {
                    let (time, data) = m.body.split_at(8);
                    {
                        let mut s = self.lock();
                        if has_idr(data) { s.key = Some(data.to_vec()); }
                        (s.last_video, s.seen_video) = (Some(Instant::now()), true);
                        let _ = self.video.send(Media::Video(u64::from_be_bytes(time.try_into().unwrap()), data.to_vec()));
                    }
                    c.video = true;
                }
                // 收到就回应，不等解码，不然解码慢一点手机就停发。
                ack(c);
            }
            (VIDEO, CODEC) => {
                if !m.body.is_empty() { let mut s = self.lock(); s.codec = Some(m.body.clone()); let _ = self.video.send(Media::Video(0, m.body.clone())); }
                ack(c);
            }
            (AUDIO, DATA | CODEC) => {
                // 音乐在手机上播放时，这里只有系统提示音，不放。
                if !c.phone_audio {
                    if m.id == CODEC { if !m.body.is_empty() { let _ = self.audio.send(Media::Audio(true, m.body.clone())); } }
                    else if m.body.len() > 8 { let _ = self.audio.send(Media::Audio(false, m.body[8..].to_vec())); }
                }
                ack(c);
            }
            (VIDEO, FOCUS_REQUEST) => {
                // 要回手机画面（2）就是司机点了退出，除非原因是手机息屏（1）。刚连上时也会发一次，有过画面才算数。
                self.log(format!("focus request mode={:?} reason={:?}", r(2), r(3)));
                if r(2) == Some(2) && r(3) != Some(1) && c.video { self.stop(); } else { c.focus(); }
            }
            (MIC, MIC_REQUEST) => {
                let on = r(1) == Some(1);
                self.log(format!("microphone open={on}"));
                c.link.send(MIC, MIC_REQUEST, &w().varint(1, 0).varint(2, 0).build());
                self.host.mic(on);
            }
            (INPUT, BINDING_REQUEST) => c.link.status(INPUT, BINDING),
            (SENSOR, SENSOR_REQUEST) => {
                c.link.status(SENSOR, SENSOR_RESPONSE);
                match r(1) {
                    Some(NIGHT) => { c.night_wanted = true; self.night(c); }
                    // 不说明没有限制，Android Auto 就当作正在行驶，不让回到手机。
                    Some(DRIVING) => c.link.send(SENSOR, SENSOR_EVENT, &w().bytes(13, &w().varint(1, 0).build()).build()),
                    _ => {}
                }
            }
            _ => {}
        }
        true
    }

    fn control(&self, c: &mut Conversation, m: &Message) -> bool {
        let r = Proto::parse(&m.body);
        match m.id {
            5 => {
                self.log(format!("phone '{}' ({}) asked for services", r.string(5).unwrap_or_default(), r.string(4).unwrap_or_default()));
                *c.established = true;
                let l = self.host.established();
                c.phone_audio = l.phone_audio;
                self.log(format!("{l:?}"));
                c.link.send(0, 6, &l.services());
            }
            11 => c.link.send(0, 12, &m.body),
            // 手机上点了退出：回应，不再重连。
            15 => {
                self.log(format!("phone said goodbye, reason={:?}", r.int(1)));
                c.link.send(0, 16, &[]);
                self.lock().stopped = true;
                return false;
            }
            16 => { self.lock().bye = true; self.wake.notify_all(); return false; }
            // 放弃（4）回答失去（3），其余都给（1）。
            18 => c.link.send(0, 19, &Writer::new().varint(1, if r.int(1) == Some(4) { 3 } else { 1 }).build()),
            // 导航一直归手机（2）；不回答，15 秒后地图会结束导航。
            13 => c.link.send(0, 14, &Writer::new().varint(1, 2).build()),
            id => self.log(format!("control 0x{id:x} ({} B)", m.body.len())),
        }
        true
    }
}

struct Conversation<'a> { link: &'a Arc<Link>, established: &'a mut bool, /** 这次连接有过画面 */ video: bool, phone_audio: bool, /** 每个通道开始时手机给的编号，回应时带上 */ ack: [i32; 256], night_wanted: bool, night: Option<bool> }
impl Conversation<'_> {
    fn focus(&self) { self.link.send(VIDEO, FOCUS, &Writer::new().varint(1, 1).varint(2, 0).build()); }
}

fn ping(l: &Link) {
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |t| t.as_micros() as i64);
    l.send(0, 11, &Writer::new().varint(1, now).varint(2, 0).build());
}
