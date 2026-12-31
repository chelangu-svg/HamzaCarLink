// SPDX-License-Identifier: GPL-3.0-only
//! Android Auto 的手机一侧：版本协商、TLS、服务发现、画面、声音、触摸和行车状态。
//! 改写自 AARE（https://github.com/prototux/AARE，prototux 及贡献者，GPL-3.0-or-later）。
//! TLS 由安卓系统完成：有的老车机只支持系统还保留着的旧加密方式。
pub(crate) mod frame;
mod screen;
mod sink;
mod sound;
#[cfg(test)]
mod tests;
mod video;

use crate::carbit::Calibration;
use crate::proto::{Reader as Proto, Writer};
use frame::{plain, Broken, Message};
pub use screen::Screen;
use sink::Sink;
pub use sound::micros;
use sound::{Audio, Lane};
use std::collections::{BTreeMap, BinaryHeap, VecDeque};
use std::fs::File;
use std::io::{BufReader, Read, Write};
use std::os::fd::AsRawFd;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, Weak};
use std::time::{Duration, Instant};
use video::Video;

/// 发送的先后，数字小的先发。控制消息不能排在画面后面。
const CONTROL: u8 = 0;
const AUDIO: u8 = 2;
const VIDEO: u8 = 3;

const VERSION_REQUEST: u16 = 1;
const VERSION_RESPONSE: u16 = 2;
const TLS: u16 = 3;
const AUTH_COMPLETE: u16 = 4;
const DISCOVERY_REQUEST: u16 = 5;
const DISCOVERY_RESPONSE: u16 = 6;
const OPEN_REQUEST: u16 = 7;
const OPEN_RESPONSE: u16 = 8;
const CLOSE: u16 = 9;
const PING: u16 = 11;
const PONG: u16 = 12;
const BYE_REQUEST: u16 = 15;
const BYE_RESPONSE: u16 = 16;
const AUDIO_FOCUS_REQUEST: u16 = 18;
const AUDIO_FOCUS: u16 = 19;
const UNEXPECTED: u16 = 255;
const FRAMING_ERROR: u16 = 65535;

const INPUT_REPORT: u16 = 0x8001;
const KEY_BINDING: u16 = 0x8002;
const SENSOR_REQUEST: u16 = 0x8001;
const SENSOR_ANSWERS: [u16; 2] = [0x8002, 0x8004];

/// 先要行车状态：不少车机等手机订阅以后才肯交出屏幕。
const SENSORS_FIRST: [i32; 8] = [13, 10, 1, 3, 8, 7, 2, 6];
/// 每秒上报很多次的传感器，限制到半秒一次。
const SENSORS_FAST: [i32; 4] = [19, 20, 14, 21];
const LAST_SENSOR: i32 = 26;

/// 车机很久没有动静才算断开。有的车机搜索 Wi-Fi 时会停 20 秒。
const SILENCE: Duration = Duration::from_secs(20);
/// 从没发过心跳的车机，多等一会儿。
const SILENCE_UNPROVEN: Duration = Duration::from_secs(60);

#[derive(Clone, Copy, PartialEq)]
pub enum Tls { /** 返回值的第一个字节表示是否完成，后面是要发给车机的数据 */ Handshake = 0, Seal = 1, Open = 2 }

/// 协议需要手机一侧做的事。都在连接自己的线程上调用。
pub trait Host: Send + Sync {
    fn log(&self, line: &str);
    fn tls(&self, step: Tls, data: &[u8]) -> Result<Vec<u8>, String>;
    fn car(&self, name: &str);
    /// 按这个尺寸启动编码器；尺寸没变时出一个关键帧就行。
    fn start_video(&self, s: &Screen);
    fn focus(&self, projected: bool);
    fn key_frame(&self);
    /// 动作、下标，之后每个触点三个数：编号、x、y（整帧里的坐标）。
    fn touch(&self, event: &[f32]);
    fn key(&self, code: i32);
    /// 现在是否不该出声：通话中，或者音乐已经经蓝牙放到车上。
    fn muted(&self, music: bool) -> bool;
    fn closed(&self, e: &End);
}

/// `failed`：不是双方约好的结束。`refused`：车机不接受手机的证书。
#[derive(Clone, Debug, PartialEq)]
pub struct End { pub reason: String, pub during: String, pub failed: bool, pub refused: bool, pub report: String }

pub struct Options { pub model: String, pub instance: String, pub fps: i32, pub calibration: Calibration, /** 确认过画面的车机多久不回应算卡住 */ pub stall: Duration }

#[derive(Clone, Copy, PartialEq, PartialOrd, Debug)]
enum Phase { Version, Handshake, Auth, Discovery, Opening, Running, Closed }

enum Event { Log(String), Start(Screen), Focus(bool), KeyFrame, WaitConfig, WaitFrame(u32), Touch(Vec<f32>), Key(i32), Car(String), After(Duration, Due) }

/// 到时间要做的事。
#[derive(Clone, Copy, PartialEq, Debug)]
enum Due { Version, Handshake, Auth, Discovery, Open, Bye, Framing, Config, Frame(u32), Sensor(u32), Alive, AskFocus, AssumeFocus }

#[derive(Clone, Debug, PartialEq)]
enum After { Nothing, Bye(String), Framing(String) }

struct Item { priority: u8, seq: u64, channel: u8, control: bool, encrypted: bool, plain: Vec<u8>, after: After }
impl PartialEq for Item { fn eq(&self, o: &Self) -> bool { self.seq == o.seq } }
impl Eq for Item {}
impl PartialOrd for Item { fn partial_cmp(&self, o: &Self) -> Option<std::cmp::Ordering> { Some(self.cmp(o)) } }
impl Ord for Item { fn cmp(&self, o: &Self) -> std::cmp::Ordering { (o.priority, o.seq).cmp(&(self.priority, self.seq)) } }

#[derive(Default)]
struct Queue { items: Mutex<(u64, BinaryHeap<Item>)>, more: Condvar }
impl Queue {
    fn put(&self, priority: u8, channel: u8, control: bool, encrypted: bool, plain: Vec<u8>, after: After) {
        let mut q = lock(&self.items);
        q.0 += 1;
        let seq = q.0;
        q.1.push(Item { priority, seq, channel, control, encrypted, plain, after });
        self.more.notify_one();
    }
}

/// 处理一条消息时要发出的东西：发送立即排队（拿着状态锁，先后不会乱），回调等放开锁以后再做。
struct Out<'a> { queue: &'a Queue, events: Vec<Event> }
impl Out<'_> {
    fn push(&mut self, e: Event) { self.events.push(e); }
    fn log(&mut self, s: String) { self.push(Event::Log(s)); }
    fn send(&mut self, channel: u8, id: u16, body: &[u8], priority: u8) { self.plain(channel, plain(id, body), priority); }
    fn plain(&mut self, channel: u8, plain: Vec<u8>, priority: u8) { self.queue.put(priority, channel, false, true, plain, After::Nothing); }
    fn clear(&mut self, id: u16, body: &[u8], after: After) { self.queue.put(CONTROL, 0, false, false, plain(id, body), after); }
}

#[derive(Clone, Copy, PartialEq)]
enum Kind { Video, Audio(usize), Input, Sensors }
struct Channel { kind: Kind, open: bool, waiting: bool, /** 被拒绝或关闭了 */ shut: bool, early: bool }

#[derive(Default)]
struct Sensors { channel: u8, queue: VecDeque<i32>, pending: bool, turn: u32 }
impl Sensors {
    /// 一次只要一个，等车机回答了再要下一个。
    fn next(&mut self, out: &mut Out) {
        if self.pending { return; }
        let Some(kind) = self.queue.pop_front() else { return };
        self.pending = true;
        self.turn += 1;
        let period = if SENSORS_FAST.contains(&kind) { 500 } else { 0 };
        out.send(self.channel, SENSOR_REQUEST, &Writer::new().varint(1, kind as i64).varint(2, period).build(), CONTROL);
        out.push(Event::After(Duration::from_secs(2), Due::Sensor(self.turn)));
    }
}

struct State {
    phase: Phase,
    version: (u16, u16),
    tls_started: bool,
    tls_up: bool,
    refused: bool,
    /// 车机道别了：之后它可能在我们回答之前就断开，那不算出错。
    car_bye: Option<String>,
    bye_sent: bool,
    last_in: Instant,
    last_out: Instant,
    writing: Option<Instant>,
    slowest: Duration,
    pinged: bool,
    silence: Duration,
    interval: Duration,
    channels: BTreeMap<u8, Channel>,
    video: Option<Video>,
    audio: [Option<Audio>; 2],
    sensors: Sensors,
    keys: Vec<i32>,
    panel: (i32, i32),
}

impl State {
    fn at_least(&self, major: u16, minor: u16) -> bool { self.version >= (major, minor) }
}

pub struct Session {
    me: Weak<Session>,
    host: Arc<dyn Host>,
    file: Mutex<Option<Arc<File>>>,
    options: Options,
    state: Mutex<State>,
    queue: Queue,
    timers: Mutex<Vec<(Instant, Due)>>,
    tick: Condvar,
    ended: AtomicBool,
    lanes: [Lane; 2],
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(|e| e.into_inner()) }

fn spawn(name: &str, body: impl FnOnce() + Send + 'static) {
    let _ = std::thread::Builder::new().name(name.into()).spawn(move || {
        // SAFETY: 只改本线程的优先级，失败也没有影响。
        #[cfg(target_os = "android")]
        unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, -8); }
        body()
    });
}

impl Session {
    pub fn start(file: File, host: Arc<dyn Host>, options: Options) -> Arc<Self> {
        let now = Instant::now();
        let s = Arc::new_cyclic(|me| Self {
            me: me.clone(), host, file: Mutex::new(Some(Arc::new(file))), options, queue: Queue::default(), timers: Mutex::default(), tick: Condvar::new(), ended: AtomicBool::new(false), lanes: Default::default(),
            state: Mutex::new(State {
                phase: Phase::Version, version: (1, 0), tls_started: false, tls_up: false, refused: false, car_bye: None, bye_sent: false,
                last_in: now, last_out: now, writing: None, slowest: Duration::ZERO, pinged: false, silence: SILENCE, interval: Duration::from_secs(1),
                channels: BTreeMap::new(), video: None, audio: [None, None], sensors: Sensors::default(), keys: vec![], panel: (0, 0),
            }),
        });
        s.after(Duration::from_secs(15), Due::Version);
        for (name, body) in [("aap-reader", Self::read_loop as fn(&Self)), ("aap-writer", Self::write_loop), ("aap-timer", Self::timer_loop)] {
            let s = s.clone();
            spawn(name, move || body(&s));
        }
        s
    }

    /// 编码参数（SPS/PPS）。
    pub fn codec(&self, data: &[u8]) { self.change(|s, out| if let Some(v) = &mut s.video { v.codec(data, out) }); }
    pub fn frame(&self, data: &[u8], key: bool, micros: u64) { self.change(|s, out| if let Some(v) = &mut s.video { v.frame(data, key, micros, out) }); }

    /// 礼貌地结束：道别，等车机回答，最多一秒。
    pub fn stop(&self) {
        let early = {
            let mut s = lock(&self.state);
            if s.phase == Phase::Closed { return; }
            s.bye_sent = true;
            if s.phase > Phase::Version { self.queue.put(CONTROL, 0, false, s.tls_up, plain(BYE_REQUEST, &Writer::new().varint(1, 1).build()), After::Nothing); }
            s.phase == Phase::Version
        };
        if early { self.finish("stopped by phone".into(), false); } else { self.after(Duration::from_secs(1), Due::Bye); }
    }

    pub fn ended(&self) -> bool { self.ended.load(Ordering::SeqCst) }

    /// 拿着状态锁做一件事，放开以后再回调。
    fn change<T>(&self, body: impl FnOnce(&mut State, &mut Out) -> T) -> T {
        let mut out = Out { queue: &self.queue, events: vec![] };
        let r = body(&mut lock(&self.state), &mut out);
        for e in out.events {
            match e {
                Event::Log(s) => self.host.log(&s),
                Event::Start(s) => self.host.start_video(&s),
                Event::Focus(on) => self.host.focus(on),
                Event::KeyFrame => self.host.key_frame(),
                Event::Touch(t) => self.host.touch(&t),
                Event::Key(k) => self.host.key(k),
                Event::Car(n) => self.host.car(&n),
                Event::WaitConfig => self.after(Duration::from_millis(500), Due::Config),
                Event::WaitFrame(id) => self.after(Duration::from_millis(250), Due::Frame(id)),
                Event::After(t, d) => self.after(t, d),
            }
        }
        r
    }

    // --- 线程 ---

    fn write_loop(&self) {
        let seal = |b: &[u8]| self.host.tls(Tls::Seal, b);
        loop {
            let item = {
                let mut q = lock(&self.queue.items);
                loop {
                    if self.ended() { return; }
                    if let Some(i) = q.1.pop() { break i; }
                    q = self.queue.more.wait(q).unwrap_or_else(|e| e.into_inner());
                }
            };
            let Some(file) = lock(&self.file).clone() else { return };
            let started = Instant::now();
            let up = { let mut s = lock(&self.state); s.writing = Some(started); s.tls_up };
            let r = if item.encrypted && !up { Err("TLS not ready".into()) } else {
                frame::write(item.channel, item.control, item.encrypted.then_some(&seal), &item.plain, &mut |f| (&*file).write_all(f))
            };
            { let mut s = lock(&self.state); s.writing = None; s.last_out = Instant::now(); s.slowest = s.slowest.max(started.elapsed()); }
            if let Err(e) = r { return self.fail(format!("write failed: {e}")); }
            match item.after { After::Nothing => {} After::Bye(why) => return self.finish(why, false), After::Framing(why) => return self.fail(why) }
        }
    }

    fn read_loop(&self) {
        let Some(file) = lock(&self.file).clone() else { return };
        struct Shared(Arc<File>);
        impl Read for Shared { fn read(&mut self, b: &mut [u8]) -> std::io::Result<usize> { (&*self.0).read(b) } }
        let mut reader = frame::Reader::new(BufReader::with_capacity(64 * 1024, Shared(file)));
        let open = |b: &[u8]| self.host.tls(Tls::Open, b);
        while !self.ended() {
            let up = lock(&self.state).tls_up;
            match reader.read(up.then_some(&open), &|s| self.host.log(&s)) {
                Ok(m) => if let Err(why) = self.dispatch(m) { return self.fail(why); },
                Err(Broken::Read(e)) => return self.fail(format!("read failed: {e}")),
                // 断开前告诉车机它的分帧错了；写不出去也只等 200 毫秒。
                Err(Broken::Framing(e)) => {
                    self.host.log(&e);
                    self.queue.put(CONTROL, 0, false, false, plain(FRAMING_ERROR, &[]), After::Framing("framing error".into()));
                    return self.after(Duration::from_millis(200), Due::Framing);
                }
            }
        }
    }

    fn after(&self, t: Duration, due: Due) {
        lock(&self.timers).push((Instant::now() + t, due));
        self.tick.notify_all();
    }

    fn timer_loop(&self) {
        loop {
            let due = {
                let mut t = lock(&self.timers);
                loop {
                    if self.ended() { return; }
                    let now = Instant::now();
                    let next = t.iter().enumerate().min_by_key(|(_, x)| x.0).map(|(i, x)| (i, x.0));
                    match next {
                        Some((i, at)) if at <= now => break t.swap_remove(i).1,
                        Some((_, at)) => t = self.tick.wait_timeout(t, at - now).unwrap_or_else(|e| e.into_inner()).0,
                        None => t = self.tick.wait(t).unwrap_or_else(|e| e.into_inner()),
                    }
                }
            };
            self.due(due);
        }
    }

    fn due(&self, due: Due) {
        let phase = lock(&self.state).phase;
        let stuck = |p: Phase, why: &str| if phase == p { self.fail(why.into()) };
        match due {
            Due::Version => stuck(Phase::Version, "no version request from head unit"),
            Due::Handshake => stuck(Phase::Handshake, "TLS handshake did not complete (head unit rejected our certificate?)"),
            Due::Auth => stuck(Phase::Auth, "no AUTH_COMPLETE after the TLS handshake"),
            Due::Discovery => stuck(Phase::Discovery, "no service discovery response"),
            Due::Bye => self.finish("stopped by phone".into(), false),
            Due::Framing => self.fail("framing error".into()),
            // 有一个通道始终不回答，也不能让整个连接停在这里。
            Due::Open => self.change(|s, out| if s.phase == Phase::Opening { out.log("some channels were not answered within 10 s".into()); running(s, out) }),
            Due::Config => self.change(|s, out| { let newer = s.at_least(4, 3); if let Some(v) = s.video.as_mut().filter(|v| v.waiting) { v.begin(newer, out) } }),
            Due::Frame(id) => self.change(|s, out| if let Some(v) = &mut s.video { v.reply_due(id, out) }),
            Due::Sensor(turn) => self.change(|s, out| if s.sensors.pending && s.sensors.turn == turn { s.sensors.pending = false; s.sensors.next(out) }),
            Due::AskFocus => self.change(|s, out| if let Some(v) = s.video.as_ref().filter(|v| !v.focus_heard) { v.ask(out) }),
            Due::AssumeFocus => self.change(|s, out| if let Some(v) = &mut s.video { if v.assume(out) { out.log("no focus answer, video started anyway".into()) } }),
            Due::Alive => {
                let (quiet, limit, interval) = { let s = lock(&self.state); (s.last_in.elapsed(), if s.pinged { s.silence } else { SILENCE_UNPROVEN }, s.interval) };
                if quiet > limit { self.fail(format!("head unit silent for {} ms", quiet.as_millis())) } else { self.after(interval, Due::Alive) }
            }
        }
    }

    // --- 收到的消息 ---

    /// 返回错误时结束连接。
    fn dispatch(&self, m: Message) -> Result<(), String> {
        if m.channel == 0 && !m.control && m.id == TLS { return self.handshake(&m); }
        self.change(|s, out| {
            s.last_in = Instant::now();
            // 建立 TLS 以后车机不该再发明文。只有一个例外：有的老索尼主机用明文发服务列表。
            if s.tls_up && !m.encrypted && !(s.phase == Phase::Discovery && m.channel == 0 && !m.control && m.id == DISCOVERY_RESPONSE) {
                out.log(format!("dropping plaintext message 0x{:x} on ch={} after TLS is up", m.id, m.channel));
                return Ok(());
            }
            if m.channel == 0 && !m.control { return self.control(s, &m, out); }
            let Some(ch) = s.channels.get_mut(&m.channel) else { out.log(format!("message 0x{:x} for unknown channel {}", m.id, m.channel)); return Ok(()) };
            if m.control {
                match m.id {
                    OPEN_RESPONSE => opened(s, &m, out),
                    CLOSE => {
                        out.log(format!("the car closed channel {}", m.channel));
                        (ch.open, ch.shut) = (false, true);
                        match ch.kind {
                            Kind::Video => if let Some(v) = &mut s.video { v.close() },
                            Kind::Audio(i) => if let Some(a) = &mut s.audio[i] { a.sink.close() },
                            Kind::Sensors => { s.sensors.queue.clear(); s.sensors.pending = false; }
                            Kind::Input => {}
                        }
                    }
                    id => out.log(format!("unexpected control message 0x{id:x} on channel {}", m.channel)),
                }
                return Ok(());
            }
            if !ch.open && !ch.early {
                // 有的车机还没回答“打开通道”就开始说话，照样收下。
                ch.early = true;
                out.log(format!("data on channel {} {}", m.channel, if ch.shut { "after it was closed, dropping it" } else { "before its open was answered" }));
            }
            if !ch.open && ch.shut { return Ok(()); }
            let newer = s.version >= (4, 3);
            match ch.kind {
                Kind::Video => if let Some(v) = &mut s.video { v.message(m.id, &m.body, newer, out) },
                Kind::Audio(i) => if let Some(a) = &mut s.audio[i] { match m.id { sink::CONFIG => a.sink.config(&m.body), sink::ACK => { a.sink.ack(&m.body); } _ => {} } },
                Kind::Sensors => if SENSOR_ANSWERS.contains(&m.id) && s.sensors.pending { s.sensors.pending = false; s.sensors.next(out); },
                Kind::Input => if m.id == INPUT_REPORT { self.input(s, &m.body, out) },
            }
            Ok(())
        })
    }

    fn input(&self, s: &State, body: &[u8], out: &mut Out) {
        let r = Proto::parse(body);
        if let (Some(t), Some((v, screen))) = (r.bytes(3), s.video.as_ref().and_then(|v| Some((v, v.screen()?)))) {
            let t = Proto::parse(t);
            if let Some(e) = screen::touch(&t, screen, s.panel, v.native(), &self.options.calibration) {
                if e[0] == 0. { let p = &t.messages(1)[0]; out.log(format!("touch down car=({},{}) panel={:?} canvas=({},{})", p.int(1).unwrap_or(0), p.int(2).unwrap_or(0), s.panel, e[3] as i32, e[4] as i32)); }
                out.push(Event::Touch(e));
            }
        }
        for k in r.bytes(4).map(Proto::parse).iter().flat_map(|k| k.messages(1)) { if k.int(2).unwrap_or(0) != 0 { out.push(Event::Key(k.int(1).unwrap_or(0))); } }
    }

    fn control(&self, s: &mut State, m: &Message, out: &mut Out) -> Result<(), String> {
        let r = Proto::parse(&m.body);
        if s.phase < Phase::Discovery && !matches!(m.id, VERSION_REQUEST | AUTH_COMPLETE) { return Err(format!("unexpected control message 0x{:x} in state {:?}", m.id, s.phase)); }
        match m.id {
            VERSION_REQUEST => {
                if s.phase != Phase::Version { return Err(format!("version request in state {:?}", s.phase)); }
                let at = |i: usize, d| m.body.get(i..i + 2).map_or(d, |b| u16::from_be_bytes([b[0], b[1]]));
                s.version = (at(0, 1), at(2, 0));
                // 1.7 及以下答 1.7，更新的都答 6.2。功能按车机自己的版本决定。
                let answer: (u16, u16) = if s.version <= (1, 7) { (1, 7) } else { (6, 2) };
                out.log(format!("head unit protocol {}.{}, answering {}.{}", s.version.0, s.version.1, answer.0, answer.1));
                out.clear(VERSION_RESPONSE, &[&answer.0.to_be_bytes()[..], &answer.1.to_be_bytes(), &[0, 0]].concat(), After::Nothing);
                s.phase = Phase::Handshake;
                out.push(Event::After(Duration::from_secs(15), Due::Handshake));
            }
            AUTH_COMPLETE => {
                let status = r.int(1).unwrap_or(0);
                if status != 0 { s.refused = true; return Err(format!("head unit rejected authentication (status {status})")); }
                if s.phase != Phase::Auth { return Err(format!("auth complete in state {:?}", s.phase)); }
                s.tls_up = true;
                s.phase = Phase::Discovery;
                let mut w = Writer::new().string(4, "Android").string(5, &self.options.model);
                if s.at_least(1, 6) { w = w.bytes(6, &Writer::new().string(1, &self.options.instance).build()); }
                out.send(0, DISCOVERY_REQUEST, &w.build(), CONTROL);
                out.push(Event::After(Duration::from_secs(10), Due::Discovery));
            }
            DISCOVERY_RESPONSE => {
                if s.phase != Phase::Discovery { return Err(format!("service discovery response in state {:?}", s.phase)); }
                if !Proto::complete(&m.body) { out.log("the service discovery response is damaged, using what could be read".into()); }
                self.discover(s, &r, out);
            }
            PING => { s.pinged = true; out.send(0, PONG, &r.raw().find(|f| f.0 == 1).map_or(vec![], |f| f.1.to_vec()), CONTROL); }
            PONG => s.pinged = true,
            AUDIO_FOCUS => out.log(format!("audio focus: {}", r.int(1).unwrap_or(0))),
            BYE_REQUEST => {
                let why = format!("head unit ended the session (reason {})", r.int(1).unwrap_or(0));
                out.log(why.clone());
                s.car_bye = Some(why.clone());
                self.queue.put(CONTROL, 0, false, true, plain(BYE_RESPONSE, &[]), After::Bye(why));
            }
            BYE_RESPONSE => { s.car_bye = Some("session ended".into()); return Err("bye-bye answered".into()); }
            UNEXPECTED => out.log("head unit refused a message (unexpected message)".into()),
            id => out.log(format!("unhandled control message 0x{id:x}")),
        }
        Ok(())
    }

    fn handshake(&self, m: &Message) -> Result<(), String> {
        {
            let mut s = lock(&self.state);
            s.last_in = Instant::now();
            if s.phase > Phase::Handshake { drop(s); self.host.log("TLS bytes after the handshake, ignored"); return Ok(()); }
            // 有的车机不等版本协商就开始握手。
            if s.phase == Phase::Version { s.phase = Phase::Handshake; self.after(Duration::from_secs(15), Due::Handshake); }
            s.tls_started = true;
        }
        let answer = self.host.tls(Tls::Handshake, &m.body).map_err(|e| format!("read failed: {e}"))?;
        self.change(|s, out| {
            if answer.len() > 1 { out.clear(TLS, &answer[1..], After::Nothing); }
            if answer.first() == Some(&1) { s.phase = Phase::Auth; out.push(Event::After(Duration::from_secs(10), Due::Auth)); }
        });
        Ok(())
    }

    /// 从车机的服务列表里挑出要用的，逐个请求打开。
    fn discover(&self, s: &mut State, r: &Proto, out: &mut Out) {
        let info = Proto::parse(r.bytes(17).unwrap_or_default());
        let either = |new: u32, old: u32| info.string(new).filter(|t| !t.is_empty()).or(r.string(old)).unwrap_or_default();
        let make = either(1, 2);
        let services: Vec<(u8, Proto)> = r.messages(1).into_iter().filter_map(|x| Some((u8::try_from(x.int(1).unwrap_or(0)).ok()?, x))).collect();
        out.log(format!("head unit: {make} {} / {} {} services: {}", either(2, 3), either(5, 7), either(6, 8),
            services.iter().map(|(id, x)| format!("{}#{id}", x.raw().filter(|f| f.0 != 1).map(|f| f.0.to_string()).collect::<Vec<_>>().join("+"))).collect::<Vec<_>>().join(", ")));
        if let Some(name) = r.string(14).into_iter().chain([make]).find(|n| !n.trim().is_empty()) { out.push(Event::Car(name)); }
        // 车机自己给的心跳间隔和超时。
        if let Some(p) = r.bytes(16).and_then(|c| Proto::parse(c).bytes(1)).map(Proto::parse) {
            if let Some(t) = p.int(1).filter(|&t| t > 0) { s.silence = SILENCE.max(Duration::from_millis(t as u64) * 3); }
            if let Some(t) = p.int(2).filter(|&t| t > 0) { s.interval = Duration::from_millis(t.clamp(250, 5000) as u64); }
        }
        let mut order = vec![];
        for (id, x) in &services {
            let kind = if let Some(sink) = x.bytes(3).map(Proto::parse) {
                let (audio, video) = (sink.messages(3), sink.messages(4));
                if !video.is_empty() {
                    if s.video.is_some() { continue; }
                    let layout = video[0].bytes(11).map(<[u8]>::to_vec);
                    let mut v = Video::new(Sink::new(*id, VIDEO, self.options.stall), video, self.options.fps);
                    v.set_layout(layout.as_deref());
                    s.video = Some(v);
                    Kind::Video
                } else {
                    // 3 是音乐，1 是导航提示。
                    let lane = match sink.int(2).unwrap_or(1) { 3 => 0, 1 => 1, _ => continue };
                    if audio.is_empty() || s.audio[lane].is_some() { continue; }
                    s.audio[lane] = Some(Audio::new(Sink::new(*id, AUDIO, self.options.stall), audio, lane == 0, s.at_least(1, 6)));
                    Kind::Audio(lane)
                }
            } else if let Some(input) = x.bytes(4).map(Proto::parse) {
                if s.channels.values().any(|c| c.kind == Kind::Input) { continue; }
                // 有仪表或第二块屏幕的车，会把那一块标成“次要”。
                let panels = input.messages(2);
                if let Some(p) = panels.iter().find(|p| p.int(4).unwrap_or(0) == 0).or(panels.first()) { s.panel = (p.int(1).unwrap_or(0), p.int(2).unwrap_or(0)); }
                s.keys = input.ints(1);
                Kind::Input
            } else if let Some(sensors) = x.bytes(2).map(Proto::parse) {
                if s.sensors.channel != 0 { continue; }
                let offered: Vec<i32> = sensors.messages(1).iter().filter_map(|t| t.int(1)).filter(|t| (1..=LAST_SENSOR).contains(t)).collect();
                s.sensors.channel = *id;
                s.sensors.queue = SENSORS_FIRST.iter().filter(|t| offered.contains(t)).chain(offered.iter().filter(|t| !SENSORS_FIRST.contains(t))).copied().collect();
                Kind::Sensors
            } else { continue };
            s.channels.insert(*id, Channel { kind, open: false, waiting: true, shut: false, early: false });
            order.push((match kind { Kind::Video => 0, Kind::Audio(_) => 1, Kind::Input => 2, Kind::Sensors => 3 }, *id));
        }
        order.sort();
        s.phase = Phase::Opening;
        for (_, id) in &order { self.queue.put(CONTROL, *id, true, true, plain(OPEN_REQUEST, &Writer::new().varint(1, 0).varint(2, *id as i64).build()), After::Nothing); }
        if s.video.is_none() { out.log("this head unit offers no video channel".into()); }
        if order.is_empty() { running(s, out); } else { out.push(Event::After(Duration::from_secs(10), Due::Open)); }
        out.push(Event::After(s.interval, Due::Alive));
    }

    // --- 结束 ---

    fn fail(&self, reason: String) {
        if self.ended() { return; }
        let (planned, link) = {
            let s = lock(&self.state);
            // 双方有一方道过别，之后断开就是约好的结束。
            let planned = s.car_bye.clone().or(s.bye_sent.then(|| "stopped by phone".into()));
            (planned, format!("last in {} ms ago, last out {} ms ago{}, slowest write {} ms, {} queued", s.last_in.elapsed().as_millis(), s.last_out.elapsed().as_millis(),
                s.writing.map_or(String::new(), |t| format!(", a write blocked for {} ms", t.elapsed().as_millis())), s.slowest.as_millis(), lock(&self.queue.items).1.len()))
        };
        if let Some(why) = planned { return self.finish(why, false); }
        self.host.log(&format!("session failed: {reason} ({link})"));
        self.finish(reason, true);
    }

    fn finish(&self, reason: String, failed: bool) {
        if self.ended.swap(true, Ordering::SeqCst) { return; }
        let end = {
            let mut s = lock(&self.state);
            let during = std::mem::replace(&mut s.phase, Phase::Closed);
            // 握手到一半车机挂断或报错，也是不接受证书；TLS 完成之后才断开就不是。
            let refused = s.refused || during == Phase::Handshake && s.tls_started && failed;
            End { reason, during: format!("{during:?}"), failed, refused, report: s.video.as_ref().map_or("no video".into(), Video::report) }
        };
        if let Some(f) = lock(&self.file).take() {
            // SAFETY: 描述符还开着。对 USB 没有作用；测试用的套接字靠它叫醒正在读的线程。
            unsafe { libc::shutdown(f.as_raw_fd(), libc::SHUT_RDWR); }
        }
        // 先拿一下锁再通知，等待的线程才不会刚好错过。
        drop(lock(&self.queue.items)); self.queue.more.notify_all();
        drop(lock(&self.timers)); self.tick.notify_all();
        for l in &self.lanes { l.wake(); }
        self.host.closed(&end);
    }
}

/// 车机回答了“打开通道”。
fn opened(s: &mut State, m: &Message, out: &mut Out) {
    let Some(ch) = s.channels.get_mut(&m.channel).filter(|c| c.waiting) else { return out.log(format!("ignoring unexpected open response on channel {}", m.channel)) };
    ch.waiting = false;
    // 没写状态就是成功；认不出的状态也当作成功。
    let status = Proto::parse(&m.body).int(1).unwrap_or(0);
    if status == 1 || (-27..0).contains(&status) || matches!(status, -255..=-250) {
        ch.shut = true;
        out.log(format!("head unit refused channel {}: {status}", m.channel));
    } else {
        ch.open = true;
        let setup = |codec| Writer::new().varint(1, codec).build();
        match ch.kind {
            Kind::Video => out.send(m.channel, sink::SETUP, &setup(3), CONTROL),
            Kind::Audio(_) => out.send(m.channel, sink::SETUP, &setup(1), CONTROL),
            Kind::Sensors => s.sensors.next(out),
            Kind::Input => out.send(m.channel, KEY_BINDING, &{ let packed = s.keys.iter().fold(Writer::new(), |w, k| w.number(*k as i64)).build(); if packed.is_empty() { packed } else { Writer::new().bytes(1, &packed).build() } }, CONTROL),
        }
    }
    if s.phase == Phase::Opening && s.channels.values().all(|c| !c.waiting) { running(s, out); }
}

fn running(s: &mut State, out: &mut Out) {
    s.phase = Phase::Running;
    out.log(format!("session running: {}/{} channels open", s.channels.values().filter(|c| c.open).count(), s.channels.len()));
    // 画面等车机交出屏幕后再开始。有的车一直不表态，就再请求一次，然后直接开始。
    out.push(Event::After(Duration::from_secs(2), Due::AskFocus));
    out.push(Event::After(Duration::from_secs(4), Due::AssumeFocus));
}
