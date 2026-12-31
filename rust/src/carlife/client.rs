// SPDX-License-Identifier: GPL-3.0-only
use super::dialect::{Dialect, Outcome, Picker};
use super::handshake::{Handshake, Identity, Video};
use super::touch::{Action, Gesture, Point, MOVE};
use super::video::Assembler;
use super::wire::{self, msg, BodyCipher, Frame};
use crate::proto::{Reader, Writer};
use std::collections::VecDeque;
use std::io::{self, BufReader, ErrorKind, Read, Write};
use std::net::{IpAddr, Shutdown, SocketAddr, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, RwLock};
use std::thread::{self, ThreadId};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

/// 顺序与 Kotlin 的 CarLifeState 一致。
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum State { Idle, WaitingListener, Handshaking, WaitingVideo, Streaming }

pub enum Audio<'a> { Init(i32, i32), Data(&'a [u8]), Stop, Pause, Resume }

/// 回调都在客户端自己的线程上。
pub trait Events: Send + Sync {
    fn state(&self, _s: State, _detail: Option<&str>) {}
    fn source(&self, _w: i32, _h: i32, _fps: i32) {}
    fn video(&self, _data: &[u8], _key: bool) {}
    fn audio(&self, _lane: i32, _e: Audio) {}
    fn listener_missing(&self, _waited_ms: i64) {}
    fn go_to_desktop(&self) {}
    fn round_ended(&self, _reason: &str) {}
    fn log(&self, _line: &str) {}
}

#[derive(Clone, Copy)]
pub struct Timing {
    pub connect: Duration,
    /// 命令端口先开、其它端口稍晚，持有命令连接等这么久。
    pub sibling_wait: Duration,
    pub fast_retry: Duration,
    pub fast_window: Duration,
    pub slow_retry: Duration,
    pub missing: Duration,
    pub missing_repeat: Duration,
    pub handshake: Duration,
    pub authenticated: Duration,
    pub first_picture_reset: Duration,
    pub first_picture: Duration,
    pub heartbeat: Duration,
    pub reset_throttle: Duration,
    /// 画面停下这么久后，把压在手里的最后一帧放出去。
    pub idle_flush: Duration,
}

pub struct Config {
    pub video: Video,
    pub identity: Identity,
    /// 命令、视频、音乐、导航、语音、控制、数据，顺序就是拨号顺序。
    pub ports: [u16; 7],
    pub host: IpAddr,
    pub timing: Timing,
    /// 对方是哪一版 CarLife 不确定：自动试版本，并且只要求命令通道先通，其余通道可能要等协商完才开放。
    pub probe: bool,
}

const VIDEO: usize = 1;
const CTRL: usize = 5;
const DATA: usize = 6;
const STOPPED: &str = "已停止";

/// 某个线程崩溃时锁会被标记为中毒；数据本身仍然可用，不能让整个应用跟着崩。
fn lock<T: ?Sized>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(|e| e.into_inner()) }

/// 只能触发一次的信号。
#[derive(Default)]
struct Signal { set: Mutex<bool>, cv: Condvar }

impl Signal {
    fn fire(&self) { *lock(&self.set) = true; self.cv.notify_all(); }
    fn fired(&self) -> bool { *lock(&self.set) }
    /// 返回是否已经触发。
    fn wait(&self, d: Duration) -> bool { *self.cv.wait_timeout_while(lock(&self.set), d, |s| !*s).unwrap_or_else(|e| e.into_inner()).0 }
}

/// 以车机身份连接手机自带的车联服务，取得原生车联画面和声音，并回传触摸。
/// 七个连接同生共死：任何一个断开就整轮重来，不混用两轮的密钥、参数集或半帧数据。
pub struct Client { shared: Arc<Shared>, supervisor: Mutex<Option<ThreadId>>, done: Arc<Signal> }

struct Shared {
    cfg: Config,
    events: Box<dyn Events>,
    stopped: Signal,
    round: Mutex<Option<Arc<Round>>>,
    state: Mutex<State>,
}

impl Client {
    pub fn new(cfg: Config, events: Box<dyn Events>) -> Client {
        let shared = Shared { cfg, events, stopped: Signal::default(), round: Mutex::new(None), state: Mutex::new(State::Idle) };
        Client { shared: Arc::new(shared), supervisor: Mutex::new(None), done: Arc::default() }
    }

    pub fn start(&self) {
        let mut slot = lock(&self.supervisor);
        if slot.is_some() || self.shared.stopped.fired() { return; }
        let (sh, done) = (self.shared.clone(), self.done.clone());
        match spawn("supervisor", move || { sh.supervise(); done.fire(); }) {
            Ok(id) => *slot = Some(id),
            Err(e) => self.shared.events.log(&format!("cannot start: {e}")),
        }
    }

    /// 可重复调用。返回后不会再有新的连接。
    pub fn stop(&self) {
        self.shared.stopped.fire();
        if let Some(r) = self.round() { r.end(STOPPED); }
        let id = *lock(&self.supervisor);
        if id.is_some_and(|t| t != thread::current().id()) { self.done.wait(Duration::from_secs(2)); }
        self.shared.set_state(State::Idle, None);
    }

    fn round(&self) -> Option<Arc<Round>> { lock(&self.shared.round).clone() }
    pub fn request_key_frame(&self) { if let Some(r) = self.round() { r.want_key.store(true, SeqCst); } }
    pub fn touch(&self, action: Action, points: &[Point], index: usize) { if let Some(r) = self.round() { r.touch(action, points, index); } }
    pub fn release_touch(&self) {
        if let Some(r) = self.round() { let mut c = lock(&r.ctrl); let f = c.0.release(); c.1.extend(f); r.ctrl_cv.notify_all(); }
    }
    pub fn key(&self, code: i32) {
        let Some(r) = self.round().filter(|r| r.source().is_some()) else { return };
        lock(&r.ctrl).1.push_back(Frame::new(msg::HARD_KEY, Writer::new().varint(1, code as i64).build()));
        r.ctrl_cv.notify_all();
    }
}

fn spawn(name: &str, body: impl FnOnce() + Send + 'static) -> io::Result<ThreadId> {
    // Linux 线程名最多 15 个字符。
    thread::Builder::new().name(format!("cl-{name}")).stack_size(512 * 1024).spawn(body).map(|h| h.thread().id())
}

impl Shared {
    fn set_state(&self, s: State, detail: Option<&str>) {
        { let mut now = lock(&self.state); if *now == s && detail.is_none() { return; } *now = s; }
        self.events.state(s, detail);
    }

    fn supervise(self: &Arc<Self>) {
        let t = self.cfg.timing;
        let mut number = 0;
        let mut waiting = Instant::now();
        let mut next_missing = t.missing;
        let mut quiet_until = Instant::now();
        let mut picker = Picker::new(self.cfg.probe);
        while !self.stopped.fired() {
            let socks = match self.dial_all() {
                Ok(s) => s,
                Err(e) => {
                    let waited = waiting.elapsed();
                    self.set_state(State::WaitingListener, None);
                    if Instant::now() >= quiet_until {
                        quiet_until = Instant::now() + Duration::from_secs(5);
                        self.events.log(&format!("waiting for car service: {e} ({}ms)", waited.as_millis()));
                    }
                    if waited >= next_missing && !self.stopped.fired() {
                        next_missing = waited + t.missing_repeat;
                        self.events.listener_missing(waited.as_millis() as i64);
                    }
                    if self.stopped.wait(if waited < t.fast_window { t.fast_retry } else { t.slow_retry }) { return; }
                    continue;
                }
            };
            number += 1;
            let (major, minor) = picker.current.version();
            self.events.log(&format!("round #{number}: {} channels connected, trying CarLife {major}.{minor}", socks.len()));
            self.set_state(State::Handshaking, None);
            let round = Arc::new(Round::new(self.clone(), socks, picker.current));
            *lock(&self.round) = Some(round.clone());
            if self.stopped.fired() { round.end(STOPPED); }
            let reason = round.run();
            *lock(&self.round) = None;
            picker.ended(round.outcome());
            self.events.log(&format!("round #{number} ended: {reason}"));
            self.events.round_ended(&reason);
            if self.stopped.fired() { return; }
            self.set_state(State::WaitingListener, Some(&reason));
            waiting = Instant::now();
            next_missing = t.missing;
            if self.stopped.wait(t.slow_retry) { return; }
        }
    }

    /// 只有七个端口都通了才算数；失败时已连上的全部关闭。
    fn dial_all(&self) -> io::Result<Vec<Arc<TcpStream>>> {
        let mut open = Vec::new();
        let mut deadline = Instant::now();
        for i in 0..if self.cfg.probe { 1 } else { 7 } {
            loop {
                match self.dial(i) {
                    Ok(s) => { if i == 0 { deadline = Instant::now() + self.cfg.timing.sibling_wait; } open.push(s); break; }
                    Err(e) if i == 0 || e.kind() == ErrorKind::TimedOut || Instant::now() >= deadline =>
                        return Err(io::Error::new(e.kind(), format!("port {}: {e}", self.cfg.ports[i]))),
                    Err(_) => if self.stopped.wait(Duration::from_millis(50)) { return Err(ErrorKind::Interrupted.into()); },
                }
            }
        }
        Ok(open)
    }

    fn dial(&self, i: usize) -> io::Result<Arc<TcpStream>> {
        let s = TcpStream::connect_timeout(&SocketAddr::new(self.cfg.host, self.cfg.ports[i]), self.cfg.timing.connect)?;
        s.set_nodelay(true)?;
        Ok(Arc::new(s))
    }
}

struct Round {
    sh: Arc<Shared>,
    dialect: Dialect,
    sockets: Mutex<Vec<Arc<TcpStream>>>,
    cmd: Arc<TcpStream>,
    hs: Mutex<Handshake>,
    /// 从握手里抄出来的结果，读它们不必等握手（生成密钥要一会儿）。
    cipher: RwLock<Option<Arc<BodyCipher>>>,
    source: Mutex<Option<(Video, Instant)>>,
    phone: Mutex<Option<String>>,
    reason: Mutex<Option<String>>,
    finished: Signal,
    alive: Mutex<usize>,
    alive_cv: Condvar,
    started: Instant,
    cmd_write: Mutex<()>,
    want_key: AtomicBool,
    saw_key: AtomicBool,
    assembler: Mutex<(Assembler, Instant)>,
    video_socket: Mutex<Option<Arc<TcpStream>>>,
    ctrl: Mutex<(Gesture, VecDeque<Frame>)>,
    ctrl_cv: Condvar,
}

/// 通道结束的原因：读写失败，或握手给出的说明。
enum Stop { Io(io::Error), Why(String) }
impl From<io::Error> for Stop { fn from(e: io::Error) -> Self { Stop::Io(e) } }
impl From<String> for Stop { fn from(e: String) -> Self { Stop::Why(e) } }
type Loop = Result<(), Stop>;

impl Round {
    fn new(sh: Arc<Shared>, sockets: Vec<Arc<TcpStream>>, dialect: Dialect) -> Round {
        let now = Instant::now();
        Round {
            hs: Mutex::new(Handshake::new(sh.cfg.identity.clone(), sh.cfg.video, dialect)),
            sh, dialect, cmd: sockets[0].clone(), sockets: Mutex::new(sockets),
            cipher: RwLock::new(None), source: Mutex::new(None), phone: Mutex::new(None), reason: Mutex::new(None),
            finished: Signal::default(), alive: Mutex::new(0), alive_cv: Condvar::new(), started: now, cmd_write: Mutex::new(()),
            want_key: AtomicBool::new(false), saw_key: AtomicBool::new(false), assembler: Mutex::new((Assembler::default(), now)),
            video_socket: Mutex::new(None), ctrl: Mutex::default(), ctrl_cv: Condvar::new(),
        }
    }

    fn source(&self) -> Option<(Video, Instant)> { *lock(&self.source) }
    fn cipher(&self) -> Option<Arc<BodyCipher>> { self.cipher.read().unwrap_or_else(|e| e.into_inner()).clone() }
    fn log(&self, line: &str) { self.sh.events.log(line); }

    fn outcome(&self) -> Outcome {
        let h = lock(&self.hs);
        Outcome { picture: self.saw_key.load(SeqCst), authenticated: h.saw_authentication, rejected: h.version_rejected, negotiating: h.source.is_none() }
    }

    fn end(&self, why: &str) {
        { let mut r = lock(&self.reason); if r.is_none() { *r = Some(why.to_string()); } }
        self.finished.fire();
        self.ctrl_cv.notify_all();
    }

    fn run(self: &Arc<Self>) -> String {
        self.worker("cmd", |r| r.cmd_loop());
        self.worker("video", |r| { let s = r.channel(VIDEO)?; *lock(&r.video_socket) = Some(s.clone()); r.video_loop(&s) });
        for (i, name) in [(2, "media"), (3, "tts"), (4, "vr")] { self.worker(name, move |r| r.spare(i, |r, s| r.audio_loop(s, i as i32 - 2))); }
        self.worker("ctrl", |r| {
            let s = r.channel(CTRL)?;
            let input = s.clone();
            r.worker("ctrl-in", move |_| drain(&input));
            r.ctrl_loop(&s)
        });
        self.worker("data", |r| r.spare(DATA, |_, s| drain(s)));
        self.worker("tick", |r| r.tick_loop());
        while !self.finished.wait(Duration::from_secs(3600)) {}
        for s in lock(&self.sockets).iter() { let _ = s.shutdown(Shutdown::Both); }
        self.ctrl_cv.notify_all();
        // 等旧线程全部退出再开新一轮，旧数据才不会混进来。
        drop(self.alive_cv.wait_timeout_while(lock(&self.alive), Duration::from_secs(1), |n| *n > 0));
        lock(&self.reason).clone().unwrap_or_else(|| "连接结束".into())
    }

    fn worker(self: &Arc<Self>, name: &'static str, body: impl FnOnce(&Arc<Round>) -> Loop + Send + 'static) {
        struct Leave(Arc<Round>, &'static str);
        impl Drop for Leave {
            fn drop(&mut self) {
                if thread::panicking() { self.0.end(&format!("{} 通道出错", self.1)); }
                *lock(&self.0.alive) -= 1;
                self.0.alive_cv.notify_all();
            }
        }
        *lock(&self.alive) += 1;
        let leave = Leave(self.clone(), name);
        let started = spawn(name, move || {
            let r = &leave.0;
            match body(r) {
                Ok(()) => r.end(&format!("{name} 通道关闭")),
                Err(Stop::Why(s)) => r.end(&s),
                Err(Stop::Io(e)) if e.kind() == ErrorKind::UnexpectedEof => r.end(&format!("{name} 通道断开：对方已关闭")),
                Err(Stop::Io(e)) => r.end(&format!("{name} 通道断开：{e}")),
            }
        });
        if let Err(e) = started { self.end(&format!("{name} 通道无法启动：{e}")); }
    }

    /// 取得一个通道：已经连好就直接用；试探模式下等对方开放端口。
    fn channel(&self, i: usize) -> io::Result<Arc<TcpStream>> {
        if !self.sh.cfg.probe { return Ok(lock(&self.sockets)[i].clone()); }
        loop {
            if let Ok(s) = self.sh.dial(i) {
                let mut all = lock(&self.sockets);
                if self.finished.fired() { return Err(ErrorKind::Interrupted.into()); }
                all.push(s.clone());
                return Ok(s);
            }
            if self.finished.wait(Duration::from_millis(200)) { return Err(ErrorKind::Interrupted.into()); }
        }
    }

    /// 声音和数据通道在试探模式下可有可无，断了就重连，不影响画面。
    fn spare(&self, i: usize, body: impl Fn(&Round, &TcpStream) -> Loop) -> Loop {
        loop {
            let s = self.channel(i)?;
            let r = body(self, &s);
            if !self.sh.cfg.probe { return r; }
            lock(&self.sockets).retain(|x| !Arc::ptr_eq(x, &s));
            if self.finished.wait(Duration::from_millis(500)) { return Ok(()); }
        }
    }

    /// 就地解密。明文协议没有密钥；加密协议在密钥到位之前的内容不可用，返回 false。
    fn unseal(&self, body: &mut Vec<u8>) -> io::Result<bool> {
        match self.cipher() { Some(c) => c.decrypt(body).map(|_| true), None => Ok(self.dialect.plain()) }
    }

    // --- 命令通道 ---

    fn cmd_loop(&self) -> Loop {
        let mut input = BufReader::new(&*self.cmd);
        let hello = lock(&self.hs).open();
        self.send_cmd(&hello)?;
        loop {
            let mut f = wire::read_cmd(&mut input)?;
            if let Some(c) = self.cipher() { c.decrypt(&mut f.body)?; }
            let was_started = self.source().is_some();
            if !was_started { self.log(&format!("CMD rx 0x{:05X} len={}", f.kind, f.body.len())); }
            let (result, lines, source) = {
                let mut h = lock(&self.hs);
                let r = h.receive(f.kind, &f.body);
                *self.cipher.write().unwrap_or_else(|e| e.into_inner()) = h.cipher.clone();
                *lock(&self.phone) = h.phone.clone();
                (r, std::mem::take(&mut h.log), h.source)
            };
            for l in &lines { self.log(l); }
            let replies = result?;
            if let (false, Some(v)) = (was_started, source) {
                // 先通知尺寸再发 START，第一帧到达时解码器已经准备好。
                *lock(&self.source) = Some((v, Instant::now()));
                self.sh.events.source(v.width, v.height, v.fps);
                self.sh.set_state(State::WaitingVideo, lock(&self.phone).clone().as_deref());
            }
            for r in &replies { self.send_cmd(r)?; }
            if f.kind == msg::GO_TO_DESKTOP { self.sh.events.go_to_desktop(); }
        }
    }

    fn send_cmd(&self, f: &Frame) -> io::Result<()> {
        let _one_at_a_time = lock(&self.cmd_write);
        match self.cipher() { Some(c) => write(&self.cmd, f.kind, &c.encrypt(&f.body)), None => write(&self.cmd, f.kind, &f.body) }
    }

    // --- 视频通道 ---

    fn video_loop(&self, video: &TcpStream) -> Loop {
        let mut input = BufReader::with_capacity(64 * 1024, video);
        let mut body = Vec::new();
        let mut size = None;
        loop {
            if wire::read_media(&mut input, &mut body)? != msg::VIDEO_DATA || body.is_empty() || !self.unseal(&mut body)? { continue; }
            let mut a = lock(&self.assembler);
            a.1 = Instant::now();
            a.0.feed(&body, &mut |u, key| self.on_unit(u, key));
            if a.0.size != size { size = a.0.size; if let Some((w, h)) = size { self.log(&format!("video SPS {w}x{h}")); } }
        }
    }

    fn on_unit(&self, data: &[u8], key: bool) {
        if !self.saw_key.load(SeqCst) {
            if !key { return; }
            self.saw_key.store(true, SeqCst);
            self.log(&format!("first key frame after {}ms", self.started.elapsed().as_millis()));
            self.sh.set_state(State::Streaming, lock(&self.phone).clone().as_deref());
        }
        self.sh.events.video(data, key);
    }

    // --- 音频通道 ---

    fn audio_loop(&self, socket: &TcpStream, lane: i32) -> Loop {
        let mut input = BufReader::with_capacity(16 * 1024, socket);
        let mut body = Vec::new();
        let mut ready = false;
        loop {
            let kind = wire::read_media(&mut input, &mut body)?;
            if self.source().is_none() && !self.dialect.plain() { continue; }
            let event = match kind {
                msg::MEDIA_INIT | msg::TTS_INIT | msg::VR_INIT => {
                    self.unseal(&mut body)?;
                    let p = Reader::parse(&body);
                    let rate = p.int(1).filter(|r| (4_000..=96_000).contains(r)).unwrap_or(44_100);
                    // 有的版本直接给声道数，有的给 Android 的声道常量。
                    let channels = if matches!(p.int(2), Some(1 | 4 | 16)) { 1 } else { 2 };
                    ready = true;
                    self.log(&format!("audio {} init {rate}Hz x{channels}", ["MEDIA", "TTS", "VR"][lane as usize]));
                    Audio::Init(rate, channels)
                }
                // 音乐 PCM 是明文，导航和语音是密文，这是对端的既定行为。
                msg::MEDIA_DATA if ready && !body.is_empty() => Audio::Data(&body),
                msg::TTS_DATA | msg::VR_DATA if ready && !body.is_empty() => { self.unseal(&mut body)?; Audio::Data(&body) }
                msg::MEDIA_STOP | msg::TTS_STOP | msg::VR_STOP => Audio::Stop,
                msg::MEDIA_PAUSE => Audio::Pause,
                msg::MEDIA_RESUME => Audio::Resume,
                _ => continue,
            };
            self.sh.events.audio(lane, event);
        }
    }

    // --- 控制通道 ---

    fn touch(&self, action: Action, points: &[Point], index: usize) {
        let Some((v, _)) = self.source() else { return };
        let mut c = lock(&self.ctrl);
        for f in c.0.accept(action, points, index, (v.width, v.height)) {
            // 写得慢时只保留最新的移动位置。
            if action == Action::Move && c.1.back().is_some_and(|b| b.kind == f.kind && is_move(b)) { c.1.pop_back(); }
            c.1.push_back(f);
        }
        self.ctrl_cv.notify_all();
    }

    fn ctrl_loop(&self, ctrl: &TcpStream) -> Loop {
        let mut last_key: Option<Instant> = None;
        loop {
            let f = {
                let mut q = lock(&self.ctrl);
                loop {
                    if self.finished.fired() { return Ok(()); }
                    if let Some(f) = q.1.pop_front() { break f; }
                    // 结束信号可能恰好在检查之后到，所以不无限等。
                    q = self.ctrl_cv.wait_timeout(q, Duration::from_millis(500)).unwrap_or_else(|e| e.into_inner()).0;
                }
            };
            if f.kind == msg::HARD_KEY {
                // 对端会吞掉 55 ms 内的重复按键。
                if let Some(left) = last_key.and_then(|t| Duration::from_millis(55).checked_sub(t.elapsed())) { thread::sleep(left); }
                last_key = Some(Instant::now());
            }
            match self.cipher() {
                Some(c) => write(ctrl, f.kind, &c.encrypt(&f.body))?,
                None if self.dialect.plain() => write(ctrl, f.kind, &f.body)?,
                None => {}
            }
        }
    }

    // --- 心跳与期限 ---

    fn tick_loop(&self) -> Loop {
        let t = self.sh.cfg.timing;
        let mut next_beat = Instant::now() + t.heartbeat;
        let mut last_reset: Option<Instant> = None;
        while !self.finished.wait(Duration::from_millis(20)) {
            let (frames, lines, authenticated) = { let mut h = lock(&self.hs); (h.tick(), std::mem::take(&mut h.log), h.saw_authentication) };
            for l in &lines { self.log(l); }
            for f in &frames { self.send_cmd(f)?; }
            {
                let mut a = lock(&self.assembler);
                if a.0.has_pending() && a.1.elapsed() >= t.idle_flush { a.0.flush(&mut |u, key| self.on_unit(u, key)); }
            }
            let now = Instant::now();
            if now >= next_beat {
                next_beat = now + t.heartbeat;
                let video = lock(&self.video_socket).clone();
                if let Some(s) = video {
                    let secs = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
                    (&*s).write_all(&wire::media(msg::VIDEO_HEARTBEAT, &[], secs as u32))?;
                }
            }
            let Some((_, since)) = self.source() else {
                self.want_key.store(false, SeqCst);
                if self.started.elapsed() > if authenticated { t.authenticated } else { t.handshake } { return Err(Stop::Why("手机车联握手超时".into())); }
                continue;
            };
            let mut want = self.want_key.swap(false, SeqCst);
            if !self.saw_key.load(SeqCst) {
                if since.elapsed() > t.first_picture { return Err(Stop::Why("手机车联没有送出画面".into())); }
                want |= since.elapsed() > t.first_picture_reset;
            }
            if want && last_reset.is_none_or(|r| r.elapsed() >= t.reset_throttle) {
                last_reset = Some(now);
                self.send_cmd(&Frame::empty(msg::VIDEO_ENCODER_RESET))?;
            }
        }
        Ok(())
    }
}

fn is_move(f: &Frame) -> bool { f.kind == msg::TOUCH_MOVE || f.kind == msg::TOUCH_COMPOUND && Reader::parse(&f.body).int(1) == Some(MOVE as i32) }

fn write(mut s: &TcpStream, kind: u32, body: &[u8]) -> io::Result<()> { s.write_all(&wire::cmd(kind, body)?) }

fn drain(mut s: &TcpStream) -> Loop {
    let mut sink = [0; 4096];
    while s.read(&mut sink)? > 0 {}
    Ok(())
}
