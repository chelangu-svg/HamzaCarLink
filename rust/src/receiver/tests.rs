// SPDX-License-Identifier: GPL-3.0-only
//! 模拟的手机：真的走本机 TCP，TLS 换成一个简单的假实现。真正的 TLS 在 Kotlin 的测试里对着 AARE 的手机端跑。
use super::*;
use std::net::TcpListener;
use std::sync::atomic::{AtomicUsize, Ordering};

#[derive(Default)]
struct Log { lines: Mutex<Vec<String>>, step: AtomicUsize }
impl Log {
    fn add(&self, s: String) { self.lines.lock().unwrap().push(s); }
    fn has(&self, s: &str) -> bool { self.lines.lock().unwrap().iter().any(|l| l.contains(s)) }
    fn wait(&self, s: &str) { for _ in 0..500 { if self.has(s) { return; } std::thread::sleep(Duration::from_millis(10)); } panic!("no {s:?} in {:#?}", self.lines.lock().unwrap()); }
}
fn flip(b: &[u8]) -> Vec<u8> { b.iter().map(|x| x ^ 0x55).collect() }
impl Host for Log {
    fn log(&self, line: &str) { self.add(format!("log {line}")); }
    fn renew(&self) { self.step.store(0, Ordering::SeqCst); }
    fn tls(&self, step: Tls, data: &[u8]) -> Result<Vec<u8>, String> {
        Ok(match step {
            Tls::Handshake => match self.step.fetch_add(1, Ordering::SeqCst) { 0 => b"\0hello".to_vec(), _ => { assert_eq!(data, b"welcome"); vec![1] } },
            _ => flip(data),
        })
    }
    fn answered(&self) { self.add("answered".into()); }
    fn established(&self) -> Layout { self.add("established".into()); Layout { size: 1, fps: 30, density: 160, margin: (0, 0), phone_audio: false } }
    fn video(&self, t: u64, d: &[u8]) { self.add(format!("video {t} {d:?}")); }
    fn audio(&self, codec: bool, d: &[u8]) { self.add(format!("audio {codec} {d:?}")); }
    fn mic(&self, open: bool) { self.add(format!("mic {open}")); }
    fn place(&self) -> Option<(f64, f64)> { Some((0., 0.)) }
    fn ended(&self, gave_up: bool) { self.add(format!("ended {gave_up}")); }
}

struct Phone { reader: frame::Reader<TcpStream>, socket: TcpStream }
impl Phone {
    fn accept(l: &TcpListener) -> Self {
        let socket = l.accept().unwrap().0;
        socket.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        let mut p = Phone { reader: frame::Reader::new(socket.try_clone().unwrap()), socket };
        assert_eq!(p.read(false).body, [0, 1, 0, 6]);
        p.write(0, false, 2, &[0, 1, 0, 7, 0, 0]);
        assert_eq!(p.read(false).body, b"hello");
        p.write(0, false, 3, b"welcome");
        assert_eq!(p.read(false).id, 4);
        p.write(0, true, 5, &Writer::new().string(5, "Test").build());
        assert_eq!(p.read(true).id, 6);
        p
    }
    fn read(&mut self, up: bool) -> Message { let open = |b: &[u8]| Ok(flip(b)); self.reader.read(up.then_some(&open), &|_| {}).unwrap() }
    /// 跳过心跳，等这个通道的这条消息。
    fn expect(&mut self, channel: u8, id: u16) -> Vec<u8> { loop { let m = self.read(true); if (m.channel, m.id) == (channel, id) { return m.body; } assert_eq!(m.id, 11, "waiting for {channel}/{id:x}, got {m:?}"); } }
    fn write(&mut self, channel: u8, up: bool, id: u16, body: &[u8]) {
        let seal = |b: &[u8]| Ok(flip(b));
        frame::write(channel, false, up.then_some(&seal), &plain(id, body), &mut |f| self.socket.write_all(f)).unwrap();
    }
    fn tell(&mut self, channel: u8, id: u16, body: &[u8]) { self.write(channel, true, id, body); }
    fn picture(&mut self, nal: u8) { self.tell(VIDEO, DATA, &[0, 0, 0, 0, 0, 0, 0, 9, 0, 0, 0, 1, nal, 7]); }
}

fn begin() -> (TcpListener, Arc<Log>, Arc<Receiver>) {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let log = Arc::new(Log::default());
    let r = Receiver::start(log.clone(), Options { port: l.local_addr().unwrap().port(), version: Duration::from_millis(300), retry: Duration::from_millis(10) });
    (l, log, r)
}

#[test]
fn a_whole_session_with_everything_the_phone_asks_for() {
    let (l, log, r) = begin();
    let mut p = Phone::accept(&l);
    p.tell(VIDEO, 7, &[8, 0, 16, 3]);
    assert_eq!(p.expect(VIDEO, 8), [8, 0]);
    for (ch, answer, window) in [(VIDEO, CONFIG, 10), (AUDIO, CONFIG, 16), (MIC, SETUP, 1)] {
        p.tell(ch, SETUP, &[8, 3]);
        assert_eq!(p.expect(ch, answer), [8, 2, 16, window, 24, 0]);
        if ch == VIDEO { assert_eq!(p.expect(VIDEO, FOCUS), [8, 1, 16, 0]); }
    }
    // 刚连上时的“回到手机画面”不算退出。
    p.tell(VIDEO, FOCUS_REQUEST, &[16, 2]);
    assert_eq!(p.expect(VIDEO, FOCUS), [8, 1, 16, 0]);
    p.tell(VIDEO, START, &[8, 42]);
    p.tell(VIDEO, CODEC, &[0, 0, 0, 1, 0x67]);
    assert_eq!(p.expect(VIDEO, ACK), [8, 42, 16, 1]);
    p.picture(0x65);
    p.expect(VIDEO, ACK);
    p.picture(0x41);
    p.expect(VIDEO, ACK);
    log.wait("video 9 [0, 0, 0, 1, 65, 7]");
    let count = |s: &str| log.lines.lock().unwrap().iter().filter(|l| l.starts_with(s)).count();
    r.replay();
    log.wait("video 0 [0, 0, 0, 1, 101, 7]");
    assert_eq!((count("video 0 [0, 0, 0, 1, 103]"), count("video 0 [0, 0, 0, 1, 65")), (2, 0));
    p.tell(AUDIO, CODEC, &[0x11, 0x90]);
    p.tell(AUDIO, DATA, &[0, 0, 0, 0, 0, 0, 0, 1, 5]);
    p.expect(AUDIO, ACK);
    p.expect(AUDIO, ACK);
    log.wait("audio true [17, 144]");
    log.wait("audio false [5]");

    p.tell(SENSOR, SENSOR_REQUEST, &[8, 13]);
    assert_eq!(p.expect(SENSOR, SENSOR_RESPONSE), [8, 0]);
    assert_eq!(p.expect(SENSOR, SENSOR_EVENT), [0x6A, 2, 8, 0]);
    p.tell(SENSOR, SENSOR_REQUEST, &[8, 10]);
    p.expect(SENSOR, SENSOR_RESPONSE);
    assert_eq!(p.expect(SENSOR, SENSOR_EVENT)[..3], [0x52, 2, 8]);
    p.tell(INPUT, BINDING_REQUEST, &[]);
    assert_eq!(p.expect(INPUT, BINDING), [8, 0]);
    for (id, ask, answer, reply) in [(18, 1, 19, 1), (18, 4, 19, 3), (13, 1, 14, 2)] { p.tell(0, id, &[8, ask]); assert_eq!(p.expect(0, answer), [8, reply]); }
    p.tell(0, 11, &[8, 99]);
    assert_eq!(p.expect(0, 12), [8, 99]);

    r.touch(&[[10, 20, 0], [30, 40, 1]], 1, 0);
    let b = p.expect(INPUT, REPORT);
    let t = Proto::parse(&b).messages(3).remove(0);
    let at: Vec<_> = t.messages(1).iter().map(|p| [p.int(1), p.int(2), p.int(3)].map(Option::unwrap)).collect();
    assert_eq!((at, t.int(2), t.int(3)), (vec![[10, 20, 0], [30, 40, 1]], Some(1), Some(0)));
    p.tell(MIC, MIC_REQUEST, &[8, 1]);
    p.expect(MIC, MIC_REQUEST);
    log.wait("mic true");
    r.mic(&[1, 2]);
    assert_eq!(p.expect(MIC, DATA)[8..], [1, 2]);
    let s = r.status();
    assert!(s.up && s.seen_video && s.video < Duration::from_secs(5));

    // 有过画面以后，“回到手机画面”就是退出：道别、不再重连。
    p.tell(VIDEO, FOCUS_REQUEST, &[16, 2, 24, 2]);
    assert_eq!(p.expect(0, 15), [8, 1]);
    p.tell(0, 16, &[]);
    log.wait("ended false");
    assert!(log.has("mic false") && log.has("audio true []") && !r.status().up);
    l.set_nonblocking(true).unwrap();
    std::thread::sleep(Duration::from_millis(50));
    assert!(l.accept().is_err());
}

#[test]
fn a_lost_link_comes_back_and_a_goodbye_does_not() {
    let (l, log, _r) = begin();
    let p = Phone::accept(&l);
    let _ = p.socket.shutdown(Shutdown::Both);
    let mut p = Phone::accept(&l);
    assert!(!log.has("ended"));
    p.tell(0, 15, &[8, 1]);
    p.expect(0, 16);
    log.wait("ended false");
}

/// 卡住的服务器接受连接却从不回答；反复重试只会让司机一直看着“正在启动”。
#[test]
fn a_silent_server_is_given_up_at_once_and_an_absent_one_after_eight_tries() {
    let (l, log, _r) = begin();
    log.wait("ended true");
    l.set_nonblocking(true).unwrap();
    assert!(l.accept().is_ok() && l.accept().is_err() && !log.lines.lock().unwrap().iter().any(|l| l == "answered"));

    let port = { let l = TcpListener::bind("127.0.0.1:0").unwrap(); l.local_addr().unwrap().port() };
    let log = Arc::new(Log::default());
    let _r = Receiver::start(log.clone(), Options { port, version: Duration::from_millis(300), retry: Duration::from_millis(1) });
    log.wait("ended true");
    assert!(log.has("attempt 8/8") && !log.has("attempt 9"));
}

#[test]
fn stopping_does_not_wait_for_a_phone_that_ignores_the_goodbye() {
    let (l, log, r) = begin();
    let mut p = Phone::accept(&l);
    for _ in 0..500 { if r.status().up { break; } std::thread::sleep(Duration::from_millis(5)); }
    let began = Instant::now();
    r.stop();
    assert!(began.elapsed() < Duration::from_millis(200));
    p.expect(0, 15);
    log.wait("ended false");
    assert!(began.elapsed() < Duration::from_secs(3));
}
