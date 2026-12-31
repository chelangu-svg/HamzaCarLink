// SPDX-License-Identifier: GPL-3.0-only
//! 替身车机走本机套接字，“TLS”只是加一个字节再取反，只核对协议的次序和时间。
//! 真正的 TLS 和独立写成的模拟车机在 app 的 AaLinkTest 里。
use super::*;
use std::net::{TcpListener, TcpStream};
use std::os::fd::OwnedFd;
use std::sync::mpsc::{channel, Receiver, Sender};

fn flip(b: &[u8]) -> Vec<u8> { b.iter().map(|x| !x).collect() }

struct Phone(Mutex<Sender<String>>);
impl Phone { fn say(&self, s: String) { let _ = lock(&self.0).send(s); } }
impl Host for Phone {
    fn log(&self, line: &str) { self.say(format!("log {line}")); }
    fn tls(&self, step: Tls, d: &[u8]) -> Result<Vec<u8>, String> {
        match step {
            Tls::Handshake if d == b"bad" => Err("alert".into()),
            Tls::Handshake => Ok([&[(d == b"finish") as u8][..], b"server"].concat()),
            Tls::Seal => Ok([&[23][..], &flip(d)].concat()),
            Tls::Open => Ok(flip(&d[1..])),
        }
    }
    fn car(&self, n: &str) { self.say(format!("car {n}")); }
    fn start_video(&self, s: &Screen) { self.say(format!("start {}x{}", s.width, s.height)); }
    fn focus(&self, on: bool) { self.say(format!("focus {on}")); }
    fn key_frame(&self) { self.say("key frame".into()); }
    fn touch(&self, e: &[f32]) { self.say(format!("touch {e:?}")); }
    fn key(&self, c: i32) { self.say(format!("key {c}")); }
    fn muted(&self, _: bool) -> bool { false }
    fn closed(&self, e: &End) { self.say(format!("closed {} during={} failed={} refused={}", e.reason, e.during, e.failed, e.refused)); }
}

struct Car { phone: Arc<Session>, events: Receiver<String>, wire: TcpStream, reader: frame::Reader<TcpStream>, up: bool }
impl Car {
    fn new(stall: u64) -> Self {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let wire = TcpStream::connect(l.local_addr().unwrap()).unwrap();
        let fd: OwnedFd = l.accept().unwrap().0.into();
        let (tx, events) = channel();
        let o = Options { model: "M".into(), instance: "7".into(), fps: 30, calibration: Calibration::default(), stall: Duration::from_millis(stall) };
        let phone = Session::start(File::from(fd), Arc::new(Phone(Mutex::new(tx))), o);
        wire.set_read_timeout(Some(Duration::from_secs(8))).unwrap();
        Self { phone, events, reader: frame::Reader::new(wire.try_clone().unwrap()), wire, up: false }
    }
    fn raw(&mut self, channel: u8, control: bool, sealed: bool, id: u16, body: &[u8]) {
        let seal = |b: &[u8]| Ok([&[23][..], &flip(b)].concat());
        frame::write(channel, control, sealed.then_some(&seal), &plain(id, body), &mut |f| (&self.wire).write_all(f)).unwrap();
    }
    fn send(&mut self, channel: u8, id: u16, w: Writer) { let up = self.up; self.raw(channel, false, up, id, &w.build()); }
    fn read(&mut self) -> Message {
        let open = |b: &[u8]| Ok(flip(&b[1..]));
        self.reader.read(self.up.then_some(&open), &|_| ()).unwrap()
    }
    /// 读到指定的消息为止，返回它的内容和途中经过的其他消息。
    fn until(&mut self, channel: u8, id: u16) -> (Vec<u8>, Vec<(u8, u16)>) {
        let mut passed = vec![];
        loop { let m = self.read(); if (m.channel, m.id) == (channel, id) { return (m.body, passed); } passed.push((m.channel, m.id)); }
    }
    fn event(&self, start: &str) -> String {
        loop { let e = self.events.recv_timeout(Duration::from_secs(8)).unwrap_or_else(|_| panic!("no {start}")); if e.starts_with(start) { return e; } }
    }
    fn secure(&mut self, major: u8, minor: u8) {
        self.raw(0, false, false, VERSION_REQUEST, &[0, major, 0, minor]);
        let answer = self.until(0, VERSION_RESPONSE).0;
        assert_eq!(answer, if (major, minor) <= (1, 7) { [0, 1, 0, 7, 0, 0] } else { [0, 6, 0, 2, 0, 0] });
        self.raw(0, false, false, TLS, b"hello");
        assert_eq!(self.until(0, TLS).0, b"server");
        self.raw(0, false, false, TLS, b"finish");
        self.until(0, TLS);
        self.raw(0, false, false, AUTH_COMPLETE, &[8, 0]);
        self.up = true;
    }
    /// 1 画面、2 音乐、3 导航、4 触摸、5 行车状态。
    fn services() -> Writer {
        let sink = |id, w: Writer| Writer::new().varint(1, id).bytes(3, &w.build()).build();
        let video = Writer::new().varint(1, 2).varint(2, 2).build();
        let pcm = |rate, ch| Writer::new().varint(1, rate).varint(2, 16).varint(3, ch).build();
        let input = Writer::new().bytes(1, &[3, 4]).bytes(2, &Writer::new().varint(1, 1280).varint(2, 720).build()).build();
        let sensors = [1, 13, 19].iter().fold(Writer::new(), |w, t| w.bytes(1, &Writer::new().varint(1, *t).build())).build();
        Writer::new().bytes(1, &sink(1, Writer::new().bytes(4, &video))).bytes(1, &sink(2, Writer::new().varint(2, 3).bytes(3, &pcm(48000, 2)))).bytes(1, &sink(3, Writer::new().varint(2, 1).bytes(3, &pcm(16000, 1))))
            .bytes(1, &Writer::new().varint(1, 4).bytes(4, &input).build()).bytes(1, &Writer::new().varint(1, 5).bytes(2, &sensors).build()).string(14, "测试车")
    }
    fn open(stall: u64) -> Self {
        let mut c = Self::new(stall);
        c.secure(1, 6);
        let ask = c.until(0, DISCOVERY_REQUEST).0;
        assert_eq!((Proto::parse(&ask).string(4).unwrap(), Proto::parse(&ask).string(5).unwrap(), Proto::parse(&ask).bytes(6).is_some()), ("Android".into(), "M".into(), true));
        c.send(0, DISCOVERY_RESPONSE, Self::services());
        for id in 1..=5 { let m = c.read(); assert_eq!((m.channel, m.control, m.id), (id, true, OPEN_REQUEST)); c.raw(id, true, true, OPEN_RESPONSE, &[8, 0]); }
        c
    }
    fn focus(&mut self, mode: i64) { self.send(1, 0x8008, Writer::new().varint(1, mode)); }
    fn ack(&mut self, channel: u8, session: i64) { self.send(channel, sink::ACK, Writer::new().varint(1, session).varint(2, 1)); }
    /// 画面开始播放，窗口是 2 条。
    fn streaming(stall: u64) -> Self {
        let mut c = Self::open(stall);
        c.send(1, sink::CONFIG, Writer::new().varint(1, 2).varint(2, 2).varint(3, 0));
        assert_eq!(c.event("start"), "start 1280x720");
        c.until(1, 0x8007);
        c.focus(1);
        assert_eq!(c.until(1, sink::START).0, [8, 0, 16, 0]);
        c.event("focus true");
        c.phone.codec(b"sps");
        assert_eq!(c.until(1, sink::CODEC_CONFIG).0, b"sps");
        c
    }
    fn data(&mut self, channel: u8) -> Vec<u8> { self.until(channel, sink::DATA).0[8..].to_vec() }
}

#[test]
fn opens_everything_and_asks_for_driving_state_first() {
    let mut c = Car::open(2000);
    assert_eq!(c.event("car"), "car 测试车");
    assert_eq!(c.until(4, KEY_BINDING).0, [10, 2, 3, 4]);
    // 一次只要一个，先要行车状态。
    for (kind, period) in [(13, 0), (1, 0), (19, 500)] {
        let r = c.until(5, SENSOR_REQUEST).0;
        assert_eq!((Proto::parse(&r).int(1), Proto::parse(&r).int(2)), (Some(kind), Some(period)));
        c.send(5, 0x8002, Writer::new().varint(1, 0));
    }
    c.send(0, PING, Writer::new().varint(1, 1 << 40));
    assert_eq!(c.until(0, PONG).0, Writer::new().varint(1, 1 << 40).build());
    c.phone.stop();
    assert_eq!(c.until(0, BYE_REQUEST).0, [8, 1]);
    c.send(0, BYE_RESPONSE, Writer::new());
    assert!(c.event("closed").contains("failed=false refused=false"));
}

#[test]
fn frames_follow_the_window_and_a_backlog_waits_for_a_key_frame() {
    let mut c = Car::streaming(2000);
    c.phone.frame(b"lost", false, 1);
    for i in 0..5u8 { c.phone.frame(&[i], i == 0, 1); }
    assert_eq!((c.data(1), c.data(1)), (vec![0], vec![1]));
    c.ack(1, 0);
    assert_eq!(c.data(1), [2]);
    for i in 0..9 { c.phone.frame(&[50 + i], false, 1); }
    c.event("key frame");
    c.phone.frame(&[99], false, 1); // 关键帧之前的都不发
    c.phone.frame(&[100], true, 1);
    c.ack(1, 0);
    assert_eq!(c.data(1), [100]);
}

#[test]
fn repeated_focus_changes_nothing_and_a_real_switch_restarts() {
    let mut c = Car::streaming(2000);
    for _ in 0..3 { c.focus(1); }
    c.phone.frame(&[1], true, 1);
    let (_, passed) = c.until(1, sink::DATA);
    assert!(!passed.iter().any(|m| m.0 == 1 && matches!(m.1, sink::START | sink::CODEC_CONFIG)), "{passed:?}");
    c.focus(2);
    c.until(1, sink::STOP);
    c.focus(1);
    assert_eq!(c.until(1, sink::START).0, [8, 1, 16, 0]);
    assert_eq!(c.until(1, sink::CODEC_CONFIG).0, b"sps");
}

#[test]
fn a_stuck_decoder_gets_a_fresh_stream_and_then_unpaced_video() {
    let mut c = Car::streaming(60);
    for i in 0..2 { c.phone.frame(&[i], i == 0, 1); }
    c.data(1);
    c.ack(1, 0);
    let mut starts = 0;
    let end = Instant::now() + Duration::from_secs(8);
    let sent = std::thread::spawn({ let p = c.phone.clone(); move || for i in 0..100u8 { p.frame(&[i], true, 1); std::thread::sleep(Duration::from_millis(10)); } });
    let mut after = 0;
    while after < 20 && Instant::now() < end { match c.read() { m if (m.channel, m.id) == (1, sink::START) => { starts += 1; after = 0; } m if (m.channel, m.id) == (1, sink::DATA) => after += 1, _ => {} } }
    sent.join().unwrap();
    assert_eq!((starts, after), (1, 20), "重新开始后仍不回应，就不再等它");
}

#[test]
fn a_car_that_never_answers_about_focus_still_gets_a_picture() {
    let mut c = Car::open(2000);
    c.send(1, sink::CONFIG, Writer::new().varint(1, 1).varint(2, 1)); // “等一下”，没有下文
    c.event("start");
    c.until(1, 0x8007);
    c.until(1, 0x8007);
    c.until(1, sink::START);
    c.focus(1); // 真正交出屏幕，重新开始
    assert_eq!(c.until(1, sink::START).0, [8, 1, 16, 0]);
}

#[test]
fn sound_takes_focus_plays_and_gives_it_back() {
    let mut c = Car::open(2000);
    for id in [2, 3] { c.until(id, sink::SETUP); }
    assert!(!c.phone.sound(0, crate::audio::Kind::Init(48000, 2), &[]), "通道还没准备好");
    for id in [2, 3] { c.send(id, sink::CONFIG, Writer::new().varint(1, 2).varint(2, 1)); }
    let end = Instant::now() + Duration::from_secs(5);
    while !(c.phone.sound(0, crate::audio::Kind::Init(48000, 2), &[]) && c.phone.sound(1, crate::audio::Kind::Init(16000, 1), &[])) { assert!(Instant::now() < end); std::thread::sleep(Duration::from_millis(5)); }
    c.phone.sound(0, crate::audio::Kind::Data, &[7; 5000]);
    assert_eq!(c.until(0, AUDIO_FOCUS_REQUEST).0, [8, 1]);
    c.until(2, sink::START);
    assert_eq!((c.data(2).len(), c.data(2).len()), (4096, 904));
    c.phone.sound(1, crate::audio::Kind::Data, &[7; 320]);
    assert_eq!(c.until(0, AUDIO_FOCUS_REQUEST).0, [8, 3]);
    assert_eq!(c.data(3).len(), 320);
    c.until(2, sink::STOP);
    assert_eq!(c.until(0, AUDIO_FOCUS_REQUEST).0, [8, 4]);
}

#[test]
fn touch_and_keys_arrive() {
    let mut c = Car::streaming(2000);
    let p = Writer::new().varint(1, 640).varint(2, 360).varint(3, 0).build();
    c.send(4, INPUT_REPORT, Writer::new().bytes(3, &Writer::new().bytes(1, &p).varint(2, 0).varint(3, 0).build()));
    assert_eq!(c.event("touch"), "touch [0.0, 0.0, 0.0, 639.5, 359.5]");
    let k = |down| Writer::new().varint(1, 4).varint(2, down).build();
    c.send(4, INPUT_REPORT, Writer::new().bytes(4, &Writer::new().bytes(1, &k(0)).bytes(1, &k(1)).build()));
    assert_eq!((c.event("key"), c.events.recv_timeout(Duration::from_millis(100)).is_err()), ("key 4".into(), true));
}

#[test]
fn endings_are_told_apart() {
    let mut c = Car::open(2000);
    c.send(0, BYE_REQUEST, Writer::new().varint(1, 1));
    c.until(0, BYE_RESPONSE);
    assert!(c.event("closed").starts_with("closed head unit ended the session (reason 1)"));

    let c = Car::open(2000);
    let _ = c.wire.shutdown(std::net::Shutdown::Both);
    let e = c.event("closed");
    assert!((e.starts_with("closed read failed") || e.starts_with("closed write failed")) && e.ends_with("failed=true refused=false"), "{e}");

    for case in 0..3 {
        let mut c = Car::new(2000);
        c.raw(0, false, false, VERSION_REQUEST, &[0, 1, 0, 6]);
        match case {
            0 => c.raw(0, false, false, TLS, b"bad"),
            1 => { c.raw(0, false, false, TLS, b"hello"); c.until(0, TLS); let _ = c.wire.shutdown(std::net::Shutdown::Both); }
            _ => { c.raw(0, false, false, TLS, b"finish"); c.until(0, TLS); c.raw(0, false, false, AUTH_COMPLETE, &Writer::new().varint(1, -7).build()); }
        }
        let e = c.event("closed");
        assert!(e.ends_with("refused=true"), "{case}: {e}");
    }

    let mut c = Car::open(2000);
    c.send(5, 0x8002, Writer::new());
    (&c.wire).write_all(&[9, 0, 0, 1, 5]).unwrap();
    loop { let m = c.reader.read(None, &|_| ()).unwrap(); if m.id == FRAMING_ERROR { break; } }
    assert!(c.event("closed").starts_with("closed framing error"));
}

#[test]
fn plaintext_after_tls_is_dropped_except_the_service_list() {
    let mut c = Car::new(2000);
    c.secure(4, 3);
    let services = Car::services().build();
    c.raw(0, false, false, BYE_REQUEST, &[8, 1]);
    c.raw(0, false, false, DISCOVERY_RESPONSE, &services);
    c.until(1, OPEN_REQUEST);
}
