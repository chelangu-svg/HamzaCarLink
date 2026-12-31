// SPDX-License-Identifier: GPL-3.0-only
//! 一次 CarLink 会话：认证之后打开四个监听端口，车机连回来取画面，画面和声音从这里直接发出去。
use super::auth::{self, Key, Request};
use super::control::{Channel, Event};
use super::net::{self, Closer};
use super::rtsp::{self, Handler, Play};
use super::ts::Muxer;
use super::uibc::{Input, Parser};
use super::keys;
use crate::audio::{Kind, Mixer};
use std::io::Write;
use std::net::{Ipv4Addr, Shutdown, SocketAddr, TcpStream, UdpSocket};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};

/// 与 Kotlin 的 `IccoaLink.Failure` 顺序一致。
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Failure { CarDisconnected, NeverConnected, Lost, Unsupported, NotPlaying, VideoLost }

/// 约定的画面：声明的格式，以及车机自己的屏幕（没报告时为 0）。
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Agreed { pub width: i32, pub height: i32, pub fps: i32, pub screen_width: i32, pub screen_height: i32, pub audio: bool, pub touch: bool, pub tcp: bool }

pub trait Events: Send + Sync {
    /// 把还没连接的套接字绑到车机的网络上；做不到返回 false，改为绑定本机地址。
    fn bind(&self, fd: i32) -> bool;
    /// 会话密钥已得到，返回 false 表示已经不需要了。
    fn authenticated(&self, local: Ipv4Addr, key: Key) -> bool;
    fn log(&self, line: &str);
    fn connected(&self);
    fn refresh(&self);
    /// `android` 是对应的安卓按键码，没有时为 -1。
    fn key(&self, action: i32, code: i32, android: i32);
    /// 动作、宽、高，然后每个触点三个数：编号、x、y。
    fn touch(&self, data: &[i32]);
    fn play(&self, a: Agreed);
    fn video_stopped(&self, reason: &str);
    fn failed(&self, why: Failure, detail: &str);
}

#[derive(Clone, Copy)]
pub struct Ports { pub control: u16, pub media: u16, pub sensor: u16, pub rtsp: u16, pub touch: u16 }

enum Wire { Tcp(TcpStream), Udp(UdpSocket) }
struct Stream { wire: Wire, mux: Muxer, config: Vec<u8>, waiting: bool, broken: bool }

#[derive(Debug, PartialEq, Clone, Copy)]
pub enum Sent { Dropped, Done, NeedKeyFrame }

pub struct Link { events: Box<dyn Events>, ports: Ports, audio: bool, closer: Closer, stream: Mutex<Option<Stream>>, screen: Mutex<Option<TcpStream>>, mixer: Mutex<Mixer>, epoch: Instant }

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(|e| e.into_inner()) }

impl Link {
    pub fn new(events: Box<dyn Events>, ports: Ports, audio: bool) -> Self {
        Self { events, ports, audio, closer: Closer::default(), stream: Mutex::new(None), screen: Mutex::new(None), mixer: Mutex::default(), epoch: Instant::now() }
    }

    /// 会阻塞几秒，要在单独的线程上调用。
    pub fn authenticate(&self, r: &Request) -> String {
        auth::exchange(r, &self.closer, &|fd| self.events.bind(fd), &mut |local, key| self.events.authenticated(local, key))
    }

    /// 打开所有监听端口，返回时已经可以接受连接。
    pub fn listen(self: &Arc<Self>, local: Ipv4Addr, key: Key) -> std::io::Result<()> {
        let at = |port| net::listen(SocketAddr::from((local, port)));
        let (control, screen, touch) = (at(self.ports.control)?, at(self.ports.rtsp)?, at(self.ports.touch)?);
        for (name, port) in [("media", self.ports.media), ("sensor", self.ports.sensor)] {
            match at(port) {
                Ok(l) => self.spawn("cl-side", move |s| {
                    // 这两路断不断都不影响投屏。
                    Channel { key, active: false, silence: Duration::MAX }.run(&l, &s.closer, &|e| if let Event::Key { .. } = e { s.on_control(e) });
                }),
                Err(e) => self.events.log(&format!("{name} channel unavailable: {:?}", e.kind())),
            }
        }
        self.spawn("cl-control", move |s| Channel { key, active: true, silence: Duration::from_secs(20) }.run(&control, &s.closer, &|e| s.on_control(e)));
        self.spawn("cl-screen", move |s| s.serve_screen(screen, local));
        self.spawn("cl-touch", move |s| s.serve_touch(touch, key));
        Ok(())
    }

    fn spawn(self: &Arc<Self>, name: &str, f: impl FnOnce(&Arc<Self>) + Send + 'static) {
        let me = self.clone();
        if let Err(e) = thread::Builder::new().name(name.into()).spawn(move || f(&me)) { self.events.log(&format!("thread {name}: {e}")); }
    }

    fn on_control(&self, e: Event) {
        let ev = &self.events;
        match e {
            Event::Connected => ev.connected(),
            Event::Disconnect => self.fail(Failure::CarDisconnected, ""),
            Event::Foreground => ev.refresh(),
            Event::Key { action, code } => ev.key(action, code, keys::to_android(code).unwrap_or(-1)),
            Event::Note(s) => ev.log(&s),
            Event::NeverConnected => self.fail(Failure::NeverConnected, ""),
            Event::Lost(why) => self.fail(Failure::Lost, why),
        }
    }

    fn fail(&self, why: Failure, detail: &str) { if !self.closer.closed() { self.events.failed(why, detail); } }

    /// 车机切到别的界面时可能只断开画面、保留控制通道，所以每次断开后都重新等它回来。
    fn serve_screen(&self, l: std::net::TcpListener, local: Ipv4Addr) {
        let on = Screen { link: self, local, played: false.into() };
        loop {
            let first = !on.played.load(std::sync::atomic::Ordering::Relaxed);
            let s = match net::accept(&l, first.then_some(Duration::from_secs(30)), &self.closer) {
                Ok(Some(s)) => s,
                Ok(None) => return self.fail(Failure::NotPlaying, "NO_SINK_30S"),
                Err(e) => return self.fail(Failure::VideoLost, &e.to_string()),
            };
            *lock(&self.screen) = s.try_clone().ok();
            let reason = rtsp::serve(s, 15550, &self.closer, &on);
            if let Some(s) = lock(&self.screen).take() { let _ = s.shutdown(Shutdown::Both); }
            self.stop_stream();
            if self.closer.closed() { return; }
            if !on.played.load(std::sync::atomic::Ordering::Relaxed) { return self.fail(Failure::NotPlaying, &reason); }
            self.events.video_stopped(&reason);
        }
    }

    fn serve_touch(&self, l: std::net::TcpListener, key: Key) {
        // 有的车机要等画面出来、用户点第一下才连。
        let Ok(Some(mut s)) = net::accept(&l, None, &self.closer) else { return };
        self.events.log("touch channel connected");
        let _ = s.set_read_timeout(None);
        let (mut parser, mut buf) = (Parser::default(), [0; 3000]);
        while let Ok(n @ 1..) = net::read_some(&mut s, &mut buf, &mut || Ok(())) {
            let data = &buf[..n];
            // 平时是明文 JSON，有的车机会用会话密钥包一层。
            let opened = if data[0] == b'{' { None } else { auth::open(&key, data) };
            for e in parser.feed(opened.as_deref().unwrap_or(data)) {
                match e {
                    Input::Key { action, code } => self.events.key(action, code, keys::to_android(code).unwrap_or(-1)),
                    Input::Touch { action, width, height, points } => {
                        let mut v = vec![action, width, height];
                        v.extend(points.iter().flat_map(|p| [p.0, p.1, p.2]));
                        self.events.touch(&v);
                    }
                }
            }
        }
        if !self.closer.closed() { self.events.log("touch channel closed"); }
    }

    fn stop_stream(&self) { *lock(&self.stream) = None; }

    /// 换了编码器：旧参数集作废，等新的关键帧。
    pub fn reset_video(&self) { if let Some(s) = lock(&self.stream).as_mut() { s.config.clear(); s.waiting = true; } }
    pub fn video_config(&self, data: &[u8]) { if let Some(s) = lock(&self.stream).as_mut() { s.config = data.to_vec(); } }

    /// 一帧画面。车机从关键帧开始解码，参数集放在每个关键帧前面。
    pub fn video(&self, data: &[u8], key: bool) -> Sent {
        let pts = self.epoch.elapsed().as_micros() as i64;
        let mut guard = lock(&self.stream);
        let Some(s) = guard.as_mut() else { return Sent::Dropped };
        if s.waiting && !key { return Sent::NeedKeyFrame; }
        s.waiting = false;
        let Stream { wire, mux, config, broken, .. } = s;
        mux.video(&[if key { &config[..] } else { &[] }, data], pts, key, &mut |d| transmit(wire, broken, d));
        let broken = s.broken;
        drop(guard);
        if broken { self.write_failed(); }
        Sent::Done
    }

    /// 一帧不带头的 AAC，`age_us` 是第一个采样距现在多久。
    pub fn audio_frame(&self, aac: &[u8], age_us: i64) {
        let pts = self.epoch.elapsed().as_micros() as i64 - age_us;
        let mut guard = lock(&self.stream);
        let Some(Stream { wire, mux, broken, .. }) = guard.as_mut() else { return };
        mux.audio(aac, pts, &mut |d| transmit(wire, broken, d));
        let broken = *broken;
        drop(guard);
        if broken { self.write_failed(); }
    }

    /// 断开这一路画面，之后和车机主动停止画面走同样的恢复流程。
    fn write_failed(&self) {
        self.stop_stream();
        if let Some(s) = lock(&self.screen).as_ref() { let _ = s.shutdown(Shutdown::Both); }
        if !self.closer.closed() { self.events.log("video write failed"); }
    }

    pub fn offer_audio(&self, lane: usize, kind: Kind, pcm: &[u8]) { lock(&self.mixer).offer(lane, kind, pcm); }
    pub fn read_audio(&self, out: &mut [u8]) -> usize { lock(&self.mixer).read(out, crate::audio::now(self.epoch)) }

    pub fn close(&self) {
        // 先断开连接，正卡在发送上的编码线程会立刻退出来。
        self.closer.close();
        self.stop_stream();
    }
}

fn transmit(wire: &mut Wire, broken: &mut bool, d: &[u8]) {
    match wire {
        Wire::Tcp(s) => if !*broken { *broken = s.write_all(d).is_err(); },
        Wire::Udp(s) => { let _ = s.send(&d[2..]); }
    }
}

struct Screen<'a> { link: &'a Link, local: Ipv4Addr, played: std::sync::atomic::AtomicBool }

impl Handler for Screen<'_> {
    fn log(&self, line: String) { self.link.events.log(&line); }
    fn refresh(&self) { self.link.events.refresh(); }
    fn unsupported(&self) { self.link.fail(Failure::Unsupported, ""); }
    fn play(&self, p: Play) {
        let tcp = p.tcp.is_some();
        let wire = match p.tcp {
            Some(s) => Wire::Tcp(s),
            None => {
                let s = UdpSocket::bind((self.local, 15550)).or_else(|_| UdpSocket::bind((self.local, 0))).and_then(|s| s.connect((p.sink, p.port)).map(|_| s));
                match s { Ok(s) => Wire::Udp(s), Err(e) => return self.log(format!("udp: {e}")) }
            }
        };
        self.played.store(true, std::sync::atomic::Ordering::Relaxed);
        let audio = p.aac && self.link.audio;
        *lock(&self.link.stream) = Some(Stream { wire, mux: Muxer::new(audio), config: Vec::new(), waiting: true, broken: false });
        let (screen_width, screen_height, _) = p.screen.unwrap_or_default();
        self.link.events.play(Agreed { width: p.mode.width, height: p.mode.height, fps: p.mode.fps, screen_width, screen_height, audio, touch: p.touch, tcp });
    }
}

#[cfg(test)]
mod tests {
    use super::super::frame::{self, HEADER};
    use super::super::rtsp::tests::Sink;
    use super::*;
    use std::io::Read;
    use std::sync::mpsc::{channel, Receiver, Sender};

    #[derive(Debug, PartialEq)]
    enum E { Auth(Key), Connected, Refresh, Key(i32, i32, i32), Touch(Vec<i32>), Play(Agreed), Stopped(String), Failed(Failure) }
    struct Rec(Mutex<Sender<E>>);
    impl Rec { fn put(&self, e: E) { let _ = self.0.lock().unwrap().send(e); } }
    impl Events for Rec {
        fn bind(&self, _: i32) -> bool { false }
        fn authenticated(&self, _: Ipv4Addr, k: Key) -> bool { self.put(E::Auth(k)); true }
        fn log(&self, _: &str) {}
        fn connected(&self) { self.put(E::Connected) }
        fn refresh(&self) { self.put(E::Refresh) }
        fn key(&self, a: i32, c: i32, m: i32) { self.put(E::Key(a, c, m)) }
        fn touch(&self, d: &[i32]) { self.put(E::Touch(d.to_vec())) }
        fn play(&self, a: Agreed) { self.put(E::Play(a)) }
        fn video_stopped(&self, r: &str) { self.put(E::Stopped(r.into())) }
        fn failed(&self, w: Failure, _: &str) { self.put(E::Failed(w)) }
    }

    const KEY: Key = [3; 16];
    const HOST: Ipv4Addr = Ipv4Addr::LOCALHOST;

    fn new() -> (Arc<Link>, Receiver<E>, Ports) {
        let (tx, rx) = channel();
        let held: Vec<_> = (0..5).map(|_| std::net::TcpListener::bind((HOST, 0)).unwrap()).collect();
        let p: Vec<u16> = held.iter().map(|l| l.local_addr().unwrap().port()).collect();
        let ports = Ports { control: p[0], media: p[1], sensor: p[2], rtsp: p[3], touch: p[4] };
        (Arc::new(Link::new(Box::new(Rec(Mutex::new(tx))), ports, true)), rx, ports)
    }
    fn next(rx: &Receiver<E>) -> E { rx.recv_timeout(Duration::from_secs(5)).unwrap() }

    #[test]
    fn a_whole_session_with_touch_and_a_second_picture() {
        let (link, rx, ports) = new();
        link.listen(HOST, KEY).unwrap();
        let _control = TcpStream::connect((HOST, ports.control)).unwrap();
        assert_eq!(next(&rx), E::Connected);
        for round in 0..2 {
            let rtp = std::net::TcpListener::bind((HOST, 0)).unwrap();
            let at = rtp.local_addr().unwrap().port();
            let mut sink = Sink::connect((HOST, ports.rtsp).into());
            sink.negotiate(&format!("wfd_client_rtp_ports: RTP/AVP/TCP;unicast {at} 0 mode=play\r\nwfd_audio_codecs: AAC 00000001 00\r\nwfd_uibc_capability: port=none\r\nwfd_car_display_mode: display=1920:720\r\n"));
            sink.setup(&format!("RTP/AVP/TCP;unicast;client_port={at}"));
            let (mut picture, _) = rtp.accept().unwrap();
            assert_eq!(link.video(&[1], true), Sent::Dropped, "还没播放");
            sink.play();
            assert_eq!(next(&rx), E::Play(Agreed { width: 1280, height: 720, fps: 30, screen_width: 1920, screen_height: 720, audio: true, touch: true, tcp: true }));
            link.video_config(&[0, 0, 0, 1, 0x67, 9]);
            assert_eq!(link.video(&[0, 0, 0, 1, 0x41], false), Sent::NeedKeyFrame);
            assert_eq!(link.video(&[0, 0, 0, 1, 0x65, 8], true), Sent::Done);
            let mut b = [0; 2 + 12 + 3 * 188];
            picture.read_exact(&mut b).unwrap();
            assert_eq!(b[b.len() - 12..], [0, 0, 0, 1, 0x67, 9, 0, 0, 0, 1, 0x65, 8], "参数集在关键帧前面");
            link.audio_frame(&[5; 20], 0);
            picture.read_exact(&mut b[..2 + 12 + 188]).unwrap();
            assert_eq!(b[182..202], [5; 20]);
            assert_eq!(sink.command("SET_PARAMETER", "wfd_idr_request\r\n"), Some(200));
            assert_eq!(next(&rx), E::Refresh);
            if round == 0 { sink.command("TEARDOWN", ""); assert_eq!(next(&rx), E::Stopped("TEARDOWN".into())); }
            else {
                // 车机的画面连接突然没了，发送失败后也要能恢复。
                drop(picture);
                while link.video(&[0; 100_000], true) == Sent::Done {}
                assert!(matches!(next(&rx), E::Stopped(_)));
            }
        }
        let mut touch = TcpStream::connect((HOST, ports.touch)).unwrap();
        touch.write_all(br#"{"type":1,"action":0,"width":100,"height":50,"count":1,"trackID0":2,"x0":7,"y0":8}{"action":0,"keycode":8103}"#).unwrap();
        assert_eq!((next(&rx), next(&rx)), (E::Touch(vec![0, 100, 50, 2, 7, 8]), E::Key(0, 8103, 3)));
        touch.write_all(&auth::seal(&KEY, br#"{"action":1,"keycode":4}"#)).unwrap();
        assert_eq!(next(&rx), E::Key(1, 4, 4));
        link.close();
        assert!(rx.recv_timeout(Duration::from_millis(400)).is_err(), "主动断开不再有事件");
    }

    #[test]
    fn pairing_opens_the_ports_before_confirming() {
        let car = std::net::TcpListener::bind((HOST, 0)).unwrap();
        let port = car.local_addr().unwrap().port();
        for (pin, wanted) in [(b"123456", "CONFIRM_SENT"), (b"000000", "RESPONSE_BAD_PROOF")] {
            let (link, rx, _) = new();
            let l = link.clone();
            let t = thread::spawn(move || l.authenticate(&Request { host: HOST, source: HOST, port, pin, client_id: "abc123", model: "Phone" }));
            let (mut s, _) = car.accept().unwrap();
            let receive = |s: &mut TcpStream| { let mut h = [0; HEADER]; s.read_exact(&mut h).unwrap(); let h = frame::header(&h, 9000).unwrap(); let mut b = vec![0; h.total - HEADER]; s.read_exact(&mut b).unwrap(); (h, b) };
            let (h, request) = receive(&mut s);
            assert_eq!((h.category, h.method, h.kind, h.sequence), (frame::AUTH, 1, frame::REQ, 1));
            let (reply, key) = auth::tests::car(&request, b"123456", 0);
            s.write_all(&frame::frame(frame::flags(frame::PB3, frame::RES) & !1, frame::AUTH, 2, &reply, 1)).unwrap();
            if wanted == "CONFIRM_SENT" {
                assert_eq!(next(&rx), E::Auth(key));
                let (h, confirm) = receive(&mut s);
                assert_eq!((h.method, h.kind, h.sequence), (3, frame::SEND, 2));
                assert_eq!(auth::open(&key, crate::proto::Reader::parse(&confirm).bytes(1).unwrap()).unwrap(), b"127.0.0.1:0");
            }
            drop(s);
            let r = t.join().unwrap();
            assert!(r.contains(wanted), "{r}");
        }
        let (link, _, _) = new();
        let silent = Request { host: HOST, source: HOST, port: 1, pin: b"123456", client_id: "a", model: "b" };
        assert_eq!(link.authenticate(&silent), "IO_FAILURE");
    }

    #[test]
    fn a_car_that_leaves_before_playing_is_a_failure() {
        let (link, rx, ports) = new();
        link.listen(HOST, KEY).unwrap();
        drop(Sink::connect((HOST, ports.rtsp).into()));
        assert_eq!(next(&rx), E::Failed(Failure::NotPlaying));
        assert!(Arc::new(Link::new(Box::new(Rec(Mutex::new(channel().0))), ports, true)).listen(HOST, KEY).is_err(), "端口被占用");
        link.close();
    }
}
