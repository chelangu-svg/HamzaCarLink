// SPDX-License-Identifier: GPL-3.0-only
use super::adb::{header, CLSE, CNXN, OKAY, OPEN, VERSION, VERSION_SKIP_CHECKSUM, WRTE};
use super::channels::{pxc, request, Conn, Service, APP_FOREGROUND, HEARTBEAT, P2C_CHANNEL};
use super::pump::Pump;
use super::qd::{watchdog, Qd};
use super::qd_frames::{self as f, Block, Piece, Reader};
use super::touch::Tracker;
use super::*;
use std::io::{Read, Write};
use std::os::unix::net::UnixStream;

#[derive(Default)]
struct Fake { captures: Mutex<Vec<Capture>>, touches: Mutex<Vec<Vec<f32>>>, keys: Mutex<Vec<i32>>, info: Mutex<Vec<String>>, reason: Mutex<Option<String>>, redraws: Mutex<u32>, no_encoder: bool }
impl Host for Fake {
    fn log(&self, _: &str) {}
    fn client_info(&self, json: &str) { lock(&self.info).push(json.into()); }
    fn car_bluetooth(&self, json: &str) { lock(&self.info).push(json.into()); }
    fn answer(&self, c: i32) -> Option<Vec<u8>> { (c == 0x10750).then(|| br#"{"status":1}"#.to_vec()) }
    fn allowed(&self, _: &str) -> bool { true }
    fn configure(&self, c: &Capture) { lock(&self.captures).push(*c); }
    fn start_video(&self) -> bool { !self.no_encoder }
    fn redraw(&self) { *lock(&self.redraws) += 1; }
    fn streaming(&self) {}
    fn touch(&self, e: &[f32]) { lock(&self.touches).push(e.to_vec()); }
    fn key(&self, k: i32) { lock(&self.keys).push(k); }
    fn closed(&self, r: &str) { *lock(&self.reason) = Some(r.into()); }
}

#[derive(Default)]
struct Tape { out: Mutex<Vec<Vec<u8>>>, closed: AtomicBool, late: AtomicBool }
impl Wire for Tape {
    fn id(&self) -> u32 { 1 }
    fn write(&self, d: &[u8]) { lock(&self.out).push(d.to_vec()); }
    fn closed(&self) -> bool { self.closed.load(Ordering::SeqCst) }
    fn age(&self) -> Duration { Duration::from_millis(if self.late.load(Ordering::SeqCst) { 500 } else { 0 }) }
    fn clear(&self) { lock(&self.out).clear(); }
}

fn options() -> Options {
    let phone = Phone { brand: "Xiaomi".into(), manufacturer: "Xiaomi".into(), model: "A \"B\"".into(), sdk: 34, short: 1224, long: 2912 };
    Options { phone, multi_touch: true, calibration: Calibration::default(), verbose: false }
}
fn fixture() -> (Arc<Fake>, Channels, Arc<Tape>) { let h = Arc::new(Fake::default()); (h.clone(), Channels::new(h, options()), Arc::default()) }
fn eventually(mut f: impl FnMut() -> bool) -> bool { for _ in 0..1000 { if f() { return true; } std::thread::sleep(Duration::from_millis(5)); } false }
fn nal(n: u8) -> Vec<u8> { vec![0, 0, 0, 1, n] }
fn wire(all: &[u8]) -> Vec<u8> { all.iter().flat_map(|&n| [vec![5, 0, 0, 0], nal(n)].concat()).collect() }
/// 实车（1920×720 的屏幕）发来的画面请求。
fn capture_body() -> Vec<u8> {
    let mut b = Vec::new();
    b.extend(1920u16.to_le_bytes()); b.extend(720u16.to_le_bytes());
    for v in [0i32, 2, 0, 0, 4_194_304] { b.extend(v.to_le_bytes()); }
    b.extend([0, 0, 1, 0, 0, 0, 0, 0]);
    b
}

#[test]
fn control_channel_answers_each_request() {
    let (h, c, t) = fixture();
    let mut conn = Conn::new(Service::Control, t.clone());
    let event = |v: [i16; 5]| request(0x20, &v.iter().flat_map(|x| x.to_le_bytes()).collect::<Vec<_>>());
    let all = [request(0x40, &[]), request(0x10, &capture_body()), request(0x70, &[]), request(0x9999, &[]),
        event([2, 960, 360, 0, 0]), event([1, 1920, 720, 0, 0]), event([4, 0, 0, 0, 1042])].concat();
    // 报文可能在任意位置断开。
    for part in all.chunks(7) { c.data(&mut conn, part); }
    let out = lock(&t.out).clone();
    assert_eq!(out.iter().map(|m| le16(m, 0)).collect::<Vec<_>>(), [0x41, 0x11, 0x71, 0x7F02]);
    assert_eq!((le32(&out[1], 8), le16(&out[1], 12), le16(&out[1], 14), out[1].len()), (2, 1920, 720, 16));
    assert_eq!(lock(&h.captures)[..], [Capture { width: 1920, height: 720, encode_width: 1920, encode_height: 720, fps: 0, bit_rate: 4_194_304, extended: 0 }]);
    assert_eq!(lock(&h.touches)[..], [vec![0., 0., 0., 959.5, 359.5], vec![1., 0., 0., 1919., 719.]]);
    assert_eq!(lock(&h.keys)[..], [1042]);
}

#[test]
fn a_missing_encoder_is_reported_and_sizes_round_down() {
    let h = Arc::new(Fake { no_encoder: true, ..Fake::default() });
    let (c, t) = (Channels::new(h.clone(), options()), Arc::new(Tape::default()));
    let mut conn = Conn::new(Service::Control, t.clone());
    let mut body = capture_body();
    body[0..4].copy_from_slice(&[0x0A, 5, 0xD5, 2]); // 1290×725，尾部不带
    body.truncate(24);
    c.data(&mut conn, &[request(0x70, &[]), request(0x10, &body)].concat());
    assert_eq!(le16(&lock(&t.out)[0], 0), 0x7F05);
    let got = lock(&h.captures)[0];
    assert_eq!((got.encode_width, got.encode_height), (1280, 720));
}

#[test]
fn the_phone_keeps_telling_the_car_it_is_in_the_foreground() {
    let (_h, c, t) = fixture();
    let mut conn = Conn::new(Service::Pxc, t.clone());
    c.data(&mut conn, &pxc(P2C_CHANNEL, &[], 0));
    let count = |cmd| lock(&t.out).iter().filter(|m| le32(m, 0) == cmd).count();
    assert!(eventually(|| count(APP_FOREGROUND) >= 2 && count(HEARTBEAT) >= 2));
    t.closed.store(true, Ordering::SeqCst);
    let m = lock(&t.out).iter().find(|m| le32(m, 0) == APP_FOREGROUND).unwrap().clone();
    assert_eq!((le32(&m, 4), le32(&m, 8)), (m.len() as i32, APP_FOREGROUND ^ m.len() as i32));
    let v: serde_json::Value = serde_json::from_slice(&m[16..]).unwrap();
    assert_eq!((v["width"].as_i64(), v["mode"].as_i64()), (Some(1224), Some(2)));
}

#[test]
fn car_requests_get_replies_except_the_silent_ones() {
    let (h, c, t) = fixture();
    let mut conn = Conn::new(Service::Pxc, t.clone());
    let all = [pxc(0x10000, &[], 7), pxc(0x10010, br#"{"HUName":"x"}"#, 0), pxc(0x10750, &[], 0), pxc(0x40010, &[], 0), pxc(0x10430, &[], 0), pxc(0x6000_0001, &[], 0)].concat();
    for part in all.chunks(9) { c.data(&mut conn, part); }
    let out = lock(&t.out).clone();
    assert_eq!(out.iter().map(|m| le32(m, 0)).collect::<Vec<_>>(), [0x10001, 0x10011, 0x10751, 0x10431]);
    assert_eq!(le32(&out[0], 12), 7);
    let v: serde_json::Value = serde_json::from_slice(&out[1][16..]).unwrap();
    assert_eq!((v["phoneModel"].as_str(), v["phoneUUID"].as_str(), v["phoneOsVersion"].as_str()), (Some("A \"B\""), Some("caraalink-A_\"B\""), Some("34")));
    assert_eq!(&out[2][16..], br#"{"status":1}"#);
    assert_eq!(lock(&h.info).len(), 1);
    c.data(&mut conn, &pxc(0x10400, br#"{"name":"CAR"}"#, 0));
    assert_eq!((lock(&h.info).last().unwrap().as_str(), le32(lock(&t.out).last().unwrap(), 0)), (r#"{"name":"CAR"}"#, 0x10401));
    c.data(&mut conn, &[1; 40]); // 错位的数据丢掉，之后还能继续
    c.data(&mut conn, &pxc(0x10750, &[], 0));
    assert_eq!(lock(&t.out).len(), 6);
}

fn pump(pull: bool) -> (Arc<Fake>, Pump, Arc<Tape>, Stream) {
    let h = Arc::new(Fake::default());
    let (p, t) = (Pump::new(h.clone()), Arc::new(Tape::default()));
    p.reset(pull);
    p.open(t.clone());
    p.config(&nal(0));
    (h, p, t.clone(), t)
}

#[test]
fn parameter_sets_go_out_with_the_first_key_frame_only() {
    let (_h, p, t, s) = pump(true);
    p.request(&s);
    assert!(!p.frame(&nal(9), false));
    assert!(p.frame(&nal(1), true));
    p.request(&s);
    assert!(p.frame(&nal(2), false));
    assert_eq!(lock(&t.out)[..], [wire(&[0, 1]), wire(&[2])]);
}

#[test]
fn a_still_picture_answers_with_an_empty_frame_and_asks_for_a_redraw() {
    let (h, p, t, s) = pump(true);
    let before = *lock(&h.redraws);
    p.request(&s);
    assert!(eventually(|| *lock(&h.redraws) > before));
    assert_eq!(lock(&t.out)[..], [vec![0; 4]]);
    // 已经答复过的请求不能再占用下一帧。
    p.frame(&nal(1), true);
    assert_eq!((lock(&t.out).len(), p.stats().queued), (1, 1));
}

#[test]
fn a_slow_car_restarts_from_the_next_key_frame() {
    let (_h, p, t, s) = pump(true);
    assert!(p.frame(&nal(1), true) && p.frame(&nal(2), false));
    assert!(!p.frame(&nal(3), false) && !p.frame(&nal(4), false));
    p.frame(&nal(5), true);
    p.request(&s);
    assert_eq!(lock(&t.out)[..], [wire(&[0, 5])]);

    let (_h, p, t, _) = pump(false);
    p.frame(&nal(1), true);
    t.late.store(true, Ordering::SeqCst);
    assert!(!p.frame(&nal(2), false));
    assert!(p.frame(&nal(3), true));
    assert_eq!(lock(&t.out)[..], [wire(&[3])]);
}

#[test]
fn switching_streams_resends_the_parameter_sets() {
    let (_h, p, t, _) = pump(false);
    p.frame(&nal(1), true);
    p.restart();
    assert!(!p.frame(&nal(2), false));
    p.frame(&nal(3), true);
    assert_eq!(lock(&t.out)[..], [wire(&[0, 1]), wire(&[0, 3])]);
}

#[test]
fn fingers_become_pointer_events() {
    let mut one = Tracker::new(false);
    assert_eq!(one.on(2, 1., 1., 0), None);
    assert_eq!(one.on(0, 1., 1., 3).unwrap()[0], 0.);
    assert_eq!(one.on(2, 1., 1., 5).unwrap().len(), 5);
    assert_eq!(one.on(0, 1., 1., 3).unwrap()[0], 0.);
    assert_eq!(one.on(1, 1., 1., 3).unwrap()[0], 1.);
    let mut many = Tracker::new(true);
    many.on(0, 1., 1., 0);
    assert_eq!(many.on(0, 2., 2., 1).unwrap(), [5., 1., 0., 1., 1., 1., 2., 2.]);
    assert_eq!(many.on(0, 3., 3., 1).unwrap()[0], 2.);
    assert_eq!(many.on(1, 1., 1., 0).unwrap()[..2], [6., 0.]);
    assert_eq!(many.on(1, 4., 4., 1).unwrap(), [1., 0., 1., 4., 4.]);
}

/// 车机一侧的 ADB。
struct Car(UnixStream);
impl Car {
    fn send(&mut self, cmd: u32, a: u32, b: u32, payload: &[u8]) { self.0.write_all(&header(cmd, a, b, payload)).unwrap(); self.0.write_all(payload).unwrap(); }
    fn read(&mut self) -> (u32, u32, u32, Vec<u8>) {
        let mut h = [0; 24];
        self.0.read_exact(&mut h).unwrap();
        let w = |i: usize| le32(&h, i * 4) as u32;
        assert_eq!(w(5), !w(0));
        let mut p = vec![0; w(3) as usize];
        self.0.read_exact(&mut p).unwrap();
        (w(0), w(1), w(2), p)
    }
    fn open(&mut self, remote: u32, name: &str) -> u32 {
        self.send(OPEN, remote, 0, format!("{name}\0").as_bytes());
        let (cmd, local, to, _) = self.read();
        assert_eq!((cmd, to), (OKAY, remote));
        local
    }
}

#[test]
fn a_car_over_usb_from_first_byte_to_video() {
    let (phone, car) = UnixStream::pair().unwrap();
    car.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    let h = Arc::new(Fake::default());
    let link = Link::usb(File::from(std::os::fd::OwnedFd::from(phone)), Cable::CarBit, h.clone(), options());
    let mut car = Car(car);
    let mut kick = [1; 24];
    car.0.read_exact(&mut kick).unwrap();
    assert_eq!(kick, [0; 24]);
    car.0.write_all(&[0; 5]).unwrap(); // 车机开头也可能多几个零
    car.send(CNXN, VERSION_SKIP_CHECKSUM, 4096 * 2, b"host::\0");
    let (cmd, version, max, banner) = car.read();
    assert_eq!((cmd, version, max, &banner[..]), (CNXN, VERSION_SKIP_CHECKSUM, 8192, &b"device::ro.product.name=jadbd"[..]));
    car.send(OPEN, 9, 0, b"shell:\0");
    assert_eq!(car.read().0, CLSE);

    let control = car.open(21, "tcp:10921");
    car.send(WRTE, 21, control, &request(0x10, &capture_body()));
    assert_eq!(car.read().0, OKAY);
    let (cmd, _, _, reply) = car.read();
    assert_eq!((cmd, le16(&reply, 0)), (WRTE, 0x11));
    car.send(OKAY, 21, control, &[]);

    let c = link.channels();
    c.pump.reset(true);
    c.pump.config(&nal(7));
    let data = car.open(20, "tcp:10920");
    car.send(WRTE, 20, data, &request(0x72, &[]));
    assert_eq!(car.read().0, OKAY);
    assert!(eventually(|| c.stats().requests == 1));
    let big = [vec![0, 0, 0, 1, 5], vec![9; 10_000]].concat();
    assert!(c.pump.frame(&big, true));
    // 超过对方上限的数据分两段，第二段要等第一段被确认。
    let first = car.read();
    assert_eq!((first.0, first.3.len()), (WRTE, 8192));
    car.0.set_read_timeout(Some(Duration::from_millis(100))).unwrap();
    assert!(car.0.read(&mut [0; 1]).is_err());
    car.0.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    car.send(OKAY, 20, data, &[]);
    let whole = [first.3, car.read().3].concat();
    assert_eq!(whole[9..], [&(big.len() as i32).to_le_bytes()[..], &big].concat());

    link.stop("stopped by user");
    assert_eq!(lock(&h.reason).as_deref(), Some("stopped by user"));
    assert_eq!(VERSION + 1, VERSION_SKIP_CHECKSUM);
}

#[test]
fn an_unplugged_cable_ends_the_session_with_a_retryable_reason() {
    let (phone, car) = UnixStream::pair().unwrap();
    drop(car);
    let h = Arc::new(Fake::default());
    let _link = Link::usb(File::from(std::os::fd::OwnedFd::from(phone)), Cable::CarBit, h.clone(), options());
    assert!(eventually(|| lock(&h.reason).is_some()));
    assert!(lock(&h.reason).as_deref().unwrap().starts_with("write failed"));
}

#[test]
fn a_car_over_wifi_gets_the_same_channels_and_the_port_is_free_again() {
    use std::net::TcpStream;
    for _ in 0..2 {
        let h = Arc::new(Fake::default());
        let link = Link::wireless(h.clone(), options());
        let before = accepted();
        let mut pxc_socket = TcpStream::connect("127.0.0.1:10922").unwrap();
        pxc_socket.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        pxc_socket.write_all(&pxc(0x10000, &[], 0)).unwrap();
        let mut r = [0; 16];
        pxc_socket.read_exact(&mut r).unwrap();
        assert_eq!(le32(&r, 0), 0x10001);
        assert!(listening() && accepted() > before);
        let mut data = TcpStream::connect("127.0.0.1:10920").unwrap();
        data.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        data.write_all(&request(0x72, &[])).unwrap();
        assert!(eventually(|| link.channels().stats().requests == 1));
        link.channels().pump.frame(&nal(1), true);
        let mut f = [0; 9];
        data.read_exact(&mut f).unwrap();
        assert_eq!(f[..], wire(&[1])[..]);
        drop(pxc_socket);
        assert!(eventually(|| lock(&h.reason).is_some()));
        assert!(!listening());
    }
}

fn hex_bytes(s: &str) -> Vec<u8> { s.split(' ').map(|x| u8::from_str_radix(x, 16).unwrap()).collect() }

#[test]
fn qd_frames_match_the_protocol_notes() {
    let hb = f::frame(f::CMD, f::JSON, br#"{"CMD":"HEARTBEAT"}"#, &[]);
    assert_eq!((hb.len(), &hb[..16]), (512, &hex_bytes("35 41 35 41 00 00 00 23 00 00 00 00 00 01 00 00")[..]));
    let v = f::frame(f::VIDEO, f::H264, &[0; 1000], &f::video_ext(1280, 720, 3, 30, 4_000_000, 2));
    assert_eq!(v.len(), 1536);
    assert_eq!(v[..48], hex_bytes("35 41 35 41 00 00 04 18 00 20 01 00 00 02 00 00 00 20 01 00 00 00 05 00 00 00 02 d0 00 5a 01 03 00 00 00 1e 00 3d 09 00 00 00 00 02 01 00 00 00"));
}

fn pieces(r: &mut Reader) -> Vec<Piece> { std::iter::from_fn(|| r.next()).collect() }

#[test]
fn the_qd_reader_handles_padded_split_and_unpadded_frames() {
    let mut r = Reader::default();
    let padded = f::frame(f::VIDEO, f::H264, &[1; 700], &[]);
    r.feed(&padded[..512]);
    assert_eq!(pieces(&mut r), []);
    r.feed(&padded[512..]);
    assert_eq!(pieces(&mut r), [Piece::Frame { kind: 1, format: 2, payload: vec![1; 700] }]);
    let small = &f::frame(f::CMD, f::JSON, br#"{"CMD":"CAR_INFO"}"#, &[])[..34];
    r.feed(&[&[1, 2], small, small].concat());
    let info = || Piece::Frame { kind: 0, format: 1, payload: br#"{"CMD":"CAR_INFO"}"#.to_vec() };
    assert_eq!(pieces(&mut r), [Piece::Junk(vec![1, 2]), info(), info()]);
}

#[test]
fn the_old_format_matches_a_real_capture() {
    // 车机自己发的 BTADDRESS 请求带的就是这个校验值。
    assert_eq!(f::crc16(b"A6A6010000003110QDRIVE_ASSISTANT09BTADDRESS00"), 0xb83b);
    assert_eq!(f::a6a6("BTADDRESS", &[]), b"A6A6000000003110QDRIVE_ASSISTANT09BTADDRESS00569f");
    assert_eq!(f::a6a6("LEGAL_APP_ON", &[f::INT_1]), br#"A6A6000000005110QDRIVE_ASSISTANT0cLEGAL_APP_ON0100000015{"D":0,"T":"i","V":1}f441"#);
    let text = f::a6a6("HUINFO", &["x"]);
    let mut hu = Block::new(f::BIN_HU, 1, 0, 0).put(8, &[1024]).put(64, &[text.len() as i32]).0;
    hu.extend(&text);
    hu.resize(1024, 0);
    let mut r = Reader::default();
    r.feed(&hu[..512]);
    assert_eq!(pieces(&mut r), []);
    r.feed(&[&hu[512..], &Block::new(f::BIN_CMD, 1, 128, 128).put(68, &[f::CMD_VERSION]).0].concat());
    let got = pieces(&mut r);
    assert!(matches!(&got[0], Piece::Bin { extra, .. } if f::logic_id(extra) == Some(b"HUINFO")));
    assert!(matches!(&got[1], Piece::Bin { block, .. } if f::get(block, 68) == f::CMD_VERSION));
}

fn qd() -> (Arc<Fake>, Arc<Qd>) { let (h, c, _) = fixture(); (h, Qd::create(None, Arc::new(c), options().phone)) }
fn bin(b: Block) -> Piece { Piece::Bin { block: b.0, extra: vec![] } }
fn screen() -> Piece { bin(Block::new(f::BIN_SCREEN, 1, 128, 128).put(64, &[1536, 576])) }
fn play() -> Piece { bin(Block::new(f::BIN_CMD, 1, 128, 128).put(68, &[f::CMD_PLAY_STATUS, 1])) }

#[test]
fn a_qd_car_reopened_mid_session_keeps_the_screen_it_asked_for() {
    let (h, q) = qd();
    q.piece(screen());
    q.piece(bin(Block::new(f::BIN_SCREEN, f::ACTION_ENCODER_ARGS, 128, 128).put(68, &[2_265_600, 2])));
    q.piece(play());
    let first = *lock(&h.captures).last().unwrap();
    assert_eq!((first.width, first.height, first.bit_rate), (1536, 576, 2_265_600));
    let (h, q) = qd();
    q.piece(play());
    assert_eq!(*lock(&h.captures).last().unwrap(), first);
}

#[test]
fn a_qd_car_that_started_on_the_new_format_stays_on_it() {
    let (h, q) = qd();
    q.piece(Piece::Frame { kind: 99, format: 0, payload: vec![] });
    q.piece(screen());
    q.piece(play());
    assert!(lock(&h.captures).is_empty());
}

#[test]
fn a_new_format_qd_car_gets_video_with_parameter_sets() {
    let (phone, mut car) = UnixStream::pair().unwrap();
    car.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    let h = Arc::new(Fake::default());
    let link = Link::usb(File::from(std::os::fd::OwnedFd::from(phone)), Cable::Qd, h.clone(), options());
    let mut say = |t: &str| car.write_all(&f::frame(f::CMD, f::JSON, t.as_bytes(), &[])).unwrap();
    say(r#"{"CMD":"CAR_INFO","PARA":{"CarWidth":1281,"CarHeight":"720"}}"#);
    say(r#"{"CMD":"VIDEO_ARGS","PARA":{"FrameRate":30,"BitRate":3000000}}"#);
    say(r#"{"CMD":"VIDEO_CTRL","PARA":{"PlayStatus":1}}"#);
    assert!(eventually(|| lock(&h.captures).len() == 1));
    let c = lock(&h.captures)[0];
    assert_eq!((c.width, c.height, c.fps, c.bit_rate), (1282, 720, 30, 3_000_000));
    let p = &link.channels().pump;
    p.reset(false);
    p.config(&[0, 0, 0, 1, 0x67]);
    assert!(eventually(|| p.frame(&[0, 0, 0, 1, 0x65], true) && p.stats().sent > 0));
    let (mut r, mut buf, mut names, mut video) = (Reader::default(), [0; 512], String::new(), Vec::new());
    while video.len() < 2 {
        let n = car.read(&mut buf).unwrap();
        r.feed(&buf[..n]);
        for p in pieces(&mut r) {
            if let Piece::Frame { kind, payload, .. } = p { if kind == f::VIDEO { video.push(payload[4] & 31); } else { names += &String::from_utf8(payload).unwrap(); } }
        }
    }
    assert_eq!(video[..2], [7, 5]);
    for want in ["PHONE_INFO", "UPDATE_NOTIFY", "SPEECH_ARGS"] { assert!(names.contains(want), "{want}"); }
    car.write_all(&f::frame(f::TOUCH, 0, &[&[0, 0, 0, 0, 1, 0, 1][..], &641f32.to_be_bytes(), &360f32.to_be_bytes()].concat(), &[])).unwrap();
    assert!(eventually(|| lock(&h.touches).len() == 1));
    assert_eq!(lock(&h.touches)[0], [0., 0., 0., 640.5, 359.5]);
    link.stop("done");
}

#[test]
fn the_watchdog_ends_only_sessions_the_car_stopped_serving() {
    let w = |now, last, spoke, info, write| watchdog(now, 0, last, spoke, info, write).is_some();
    assert!(!w(60_000, 46_000, true, true, 0));
    assert!(w(60_000, 45_000, true, true, 0));
    assert!(!w(60_000, 0, false, true, 0)); // 从没说过话的车机交给握手超时
    assert!(!w(60_000, 60_000, true, true, 49_000)); // 车机还在说话时，写卡住最多等 20 秒
    assert!(w(60_000, 54_000, true, true, 49_000));
    assert!(w(60_000, 60_000, true, true, 39_000));
    assert!(!w(11_000, 11_000, true, false, 0));
    assert!(w(12_000, 12_000, true, false, 0));
}
