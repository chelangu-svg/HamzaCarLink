// SPDX-License-Identifier: GPL-3.0-only
//! 手机监听的控制通道。帧头明文，内容用会话密钥加密。主通道每 2 秒发一次心跳，并回答车机关于应用的询问；
//! 媒体和传感器通道只确认收到。
use super::auth::{open, seal, Key};
use super::frame::{self, CONTROL, HEADER, PB3, RAW, REQ, RES, SEND, SEND_SYNC};
use super::keys;
use super::net::{self, Closer};
use crate::proto::{Reader, Writer};
use std::io::{self, ErrorKind, Write};
use std::net::{TcpListener, TcpStream};
use std::time::{Duration, Instant};

const HEARTBEAT: u16 = 1;
const TO_FOREGROUND: u16 = 4;
const CUSTOM_KEY: u16 = 12;
const BLUETOOTH_MAC: u16 = 22;
const DISCONNECT: u16 = 23;
const CONFIG_REQUEST: u16 = 24;
const CONFIG_RESPONSE: u16 = 25;
const APP_LIST_REQUEST: u16 = 26;
const APP_DETAIL_REQUEST: u16 = 28;
const INVOKE_APP: u16 = 30;
const APP_STATE: u16 = 31;

#[derive(Debug, PartialEq, Clone)]
pub enum Event {
    Connected,
    /// 车机主动结束，或者切到前台需要一个新的关键帧。
    Disconnect,
    Foreground,
    Key { action: i32, code: i32 },
    /// 可以写进日志的一行，不含隐私。
    Note(String),
    /// 第一次等了 30 秒没有连接。
    NeverConnected,
    Lost(&'static str),
}

pub struct Channel { pub key: Key, pub active: bool, pub silence: Duration }

impl Channel {
    pub fn run(&self, listener: &TcpListener, closer: &Closer, on: &dyn Fn(Event)) {
        let s = match net::accept(listener, Some(Duration::from_secs(30)), closer) {
            Ok(Some(s)) => s,
            _ => { if !closer.closed() { on(Event::NeverConnected); } return; }
        };
        on(Event::Connected);
        let r = self.serve(s, on);
        if closer.closed() { return; }
        on(Event::Lost(match r.map_err(|e| e.kind()) {
            Ok(()) | Err(ErrorKind::UnexpectedEof) => "CLOSED_BY_RECEIVER",
            Err(ErrorKind::TimedOut) => "CAR_SILENT",
            Err(ErrorKind::InvalidData) => "INVALID_FRAME",
            Err(_) => "IO_FAILURE",
        }));
    }

    fn serve(&self, s: TcpStream, on: &dyn Fn(Event)) -> io::Result<()> {
        s.set_read_timeout(Some(net::TICK))?;
        let mut input = s.try_clone()?;
        let mut out = Out { s, key: &self.key, next: 1 };
        if self.active { out.send(SEND_SYNC, BLUETOOTH_MAC, &[], None)?; }
        let (mut beat, mut asked, mut heard) = (None::<Instant>, false, Instant::now());
        let mut head = [0; HEADER];
        loop {
            let mut idle = || -> io::Result<()> {
                if !self.active { return Ok(()); }
                if heard.elapsed() > self.silence { return Err(ErrorKind::TimedOut.into()); }
                out.heartbeat(&mut beat, &mut asked)
            };
            idle()?;
            if !net::read_full(&mut input, &mut head, &mut idle)? { return Ok(()); }
            let h = frame::header(&head, 1 << 20).ok_or(ErrorKind::InvalidData)?;
            let mut body = vec![0; h.total - HEADER];
            net::read_full(&mut input, &mut body, &mut idle)?;
            heard = Instant::now();
            // proto3 省略默认值，空内容是合法消息。
            let plain = if body.is_empty() { Some(body) } else { open(&self.key, &body) };
            if h.kind == SEND_SYNC { out.s.write_all(&frame::frame(frame::flags(RAW, RES), frame::ACK, 0, &[], h.sequence))?; }
            if h.category != CONTROL {
                if h.category != frame::ACK { on(Event::Note(format!("car message {}/{}", h.category, h.method))); }
                continue;
            }
            let Some(plain) = plain else { on(Event::Note(format!("unreadable car message {}", h.method))); continue };
            match h.method {
                HEARTBEAT => {}
                TO_FOREGROUND => on(Event::Foreground),
                DISCONNECT => on(Event::Disconnect),
                CUSTOM_KEY => if let Some((action, code)) = keys::custom_key(&plain) { on(Event::Key { action, code }) },
                CONFIG_RESPONSE => on(Event::Note(format!("car config: {}", car_config(&plain)))),
                APP_LIST_REQUEST if self.active && h.kind == REQ => out.send(RES, APP_LIST_REQUEST + 1, &app_list(), Some(h.sequence))?,
                APP_DETAIL_REQUEST if self.active && h.kind == REQ => out.send(RES, APP_DETAIL_REQUEST + 1, &app_detail(), Some(h.sequence))?,
                // 3 秒内收不到状态车机就会暂停投屏；没问就发则会被断开，所以只在被问到时回答。
                INVOKE_APP if self.active => if let Some(state) = app_state(&plain) { out.send(SEND_SYNC, APP_STATE, &state, None)?; },
                m => on(Event::Note(format!("car message {}", method_name(m)))),
            }
        }
    }
}

struct Out<'a> { s: TcpStream, key: &'a Key, next: u32 }

impl Out<'_> {
    /// 应答沿用请求的序号，其它消息用自己的下一个。
    fn send(&mut self, kind: u8, method: u16, plain: &[u8], answers: Option<u32>) -> io::Result<()> {
        let seq = answers.unwrap_or_else(|| { let n = self.next; self.next = if n >= 0x7FFF_FFFF { 1 } else { n + 1 }; n });
        let body = if plain.is_empty() { Vec::new() } else { seal(self.key, plain) };
        self.s.write_all(&frame::frame(frame::flags(PB3, kind), CONTROL, method, &body, seq))
    }
    fn heartbeat(&mut self, last: &mut Option<Instant>, asked: &mut bool) -> io::Result<()> {
        if last.is_some_and(|t| t.elapsed() < Duration::from_secs(2)) { return Ok(()); }
        *last = Some(Instant::now());
        let ms = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64);
        self.send(SEND, HEARTBEAT, &Writer::new().varint(1, ms).build(), None)?;
        if !std::mem::replace(asked, true) { self.send(REQ, CONFIG_REQUEST, &[], None)?; }
        Ok(())
    }
}

/// 只取画面和版本信息。字段 1 是车机的蓝牙地址，故意不读。
fn car_config(b: &[u8]) -> String {
    const NAMES: [(u32, &str); 10] = [(2, "width"), (3, "height"), (4, "dpi"), (5, "videoWidth"), (6, "videoHeight"), (7, "fps"), (13, "mic"), (14, "lowLatency"), (18, "workModes"), (23, "hevc")];
    let r = Reader::parse(b);
    let mut out: Vec<String> = NAMES.iter().filter_map(|(f, n)| r.int(*f).map(|v| format!("{n}={v}"))).collect();
    if let Some(v) = r.string(17) { out.push(format!("sdk={}", v.chars().filter(|c| (' '..='~').contains(c)).take(40).collect::<String>())); }
    if out.is_empty() { "nothing known".into() } else { out.join("; ") }
}

/// 车机总是用编号 1 取产品图标；投屏应用自己用 2。
const APP: i64 = 2;
const PRODUCT: i64 = 1;
const LABEL: &str = "HamzaCarLink";
const MEDIA: i64 = 1;
/// 48x48 纯色 PNG。
const ICON: &str = "iVBORw0KGgoAAAANSUhEUgAAADAAAAAwCAIAAADYYG7QAAAAO0lEQVR42u3OQQ0AAAgEoKtiaYtawBbOBxsBSPW8EiEhISEhISEhISEhISEhISEhISEhISEhISGhu9ACF0X602a+pTEAAAAASUVORK5CYII=";

fn app_list() -> Vec<u8> { Writer::new().varint(1, 1).bytes(2, &Writer::new().varint(1, APP).string(2, LABEL).varint(3, MEDIA).build()).build() }

fn app_detail() -> Vec<u8> {
    use base64::Engine;
    let icon = base64::engine::general_purpose::STANDARD.decode(ICON).unwrap_or_default();
    [APP, PRODUCT].iter().fold(Writer::new().varint(1, 2), |w, id| {
        w.bytes(2, &Writer::new().varint(1, *id).string(2, LABEL).varint(3, MEDIA).string(4, "io.github.hamzacarlink.app").bytes(5, &icon).build())
    }).build()
}

fn app_state(invoke: &[u8]) -> Option<Vec<u8>> {
    if !Reader::complete(invoke) { return None; }
    let r = Reader::parse(invoke);
    let (id, action, mode) = (r.int(1).unwrap_or(0), r.int(3).unwrap_or(0), r.int(4).unwrap_or(0));
    // 0 开始 1 停止 2 暂停 3 恢复 4 只改显示方式；状态沿用同一组数，4 对应“正在显示”。
    if !(0..=4).contains(&action) { return None; }
    let show = matches!(action, 0 | 3 | 4) as i64;
    let state = if action == 4 { 3 } else { action };
    Some([(1, id as i64), (2, show), (3, mode as i64), (4, state as i64)].into_iter().filter(|(_, v)| *v != 0).fold(Writer::new(), |w, (f, v)| w.varint(f, v)).build())
}

fn method_name(m: u16) -> String {
    const NAMES: [&str; 35] = ["heartbeat", "get_port_request", "get_port_response", "to_foreground", "to_background", "microphone_state", "mirror_state", "audio_player_state",
        "phone_state", "music_info", "navigation_info", "custom_key", "vr_cmd", "call_hung_up", "day_or_night", "awaken_voice", "audio_player_control", "add_camera",
        "remove_camera", "set_camera_state", "camera_state", "bluetooth_mac", "disconnect", "config_request", "config_response", "app_list_request", "app_list_response",
        "app_detail_request", "app_detail_response", "invoke_app", "app_state", "app_list_changed", "poi_address", "call_info", "pick_up_call"];
    (m as usize).checked_sub(1).and_then(|i| NAMES.get(i)).map_or_else(|| format!("#{m}"), |s| s.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;
    use std::sync::{mpsc, Arc};

    const KEY: Key = [9; 16];

    struct Car { s: TcpStream, events: mpsc::Receiver<Event>, closer: Arc<Closer> }
    impl Car {
        fn new(active: bool, silence: u64) -> Self {
            let l = net::listen(([127, 0, 0, 1], 0).into()).unwrap();
            let s = TcpStream::connect(l.local_addr().unwrap()).unwrap();
            s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            let (tx, events) = mpsc::channel();
            let closer = Arc::new(Closer::default());
            let c = closer.clone();
            std::thread::spawn(move || Channel { key: KEY, active, silence: Duration::from_millis(silence) }.run(&l, &c, &move |e| { let _ = tx.send(e); }));
            Car { s, events, closer }
        }
        fn send(&mut self, kind: u8, method: u16, body: &[u8], seq: u32) {
            let body = if body.is_empty() { vec![] } else { seal(&KEY, body) };
            self.s.write_all(&frame::frame(frame::flags(PB3, kind) & !1, CONTROL, method, &body, seq)).unwrap();
        }
        fn next(&mut self) -> (frame::Header, Vec<u8>) {
            let mut h = [0; HEADER];
            self.s.read_exact(&mut h).unwrap();
            let h = frame::header(&h, 1 << 20).unwrap();
            let mut b = vec![0; h.total - HEADER];
            self.s.read_exact(&mut b).unwrap();
            let b = if b.is_empty() { b } else { open(&KEY, &b).unwrap() };
            (h, b)
        }
        fn until(&mut self, category: u8, method: u16) -> (frame::Header, Vec<u8>) { loop { let f = self.next(); if (f.0.category, f.0.method) == (category, method) { return f; } } }
        fn event(&self, want: impl Fn(&Event) -> bool) -> Event { loop { let e = self.events.recv_timeout(Duration::from_secs(5)).unwrap(); if want(&e) { return e; } } }
    }
    impl Drop for Car { fn drop(&mut self) { self.closer.close(); } }

    #[test]
    fn greets_beats_asks_once_and_answers() {
        let mut c = Car::new(true, 20_000);
        let first: Vec<_> = (0..3).map(|_| c.next()).collect();
        assert_eq!(first.iter().map(|f| (f.0.method, f.0.kind)).collect::<Vec<_>>(), [(BLUETOOTH_MAC, SEND_SYNC), (HEARTBEAT, SEND), (CONFIG_REQUEST, REQ)]);
        assert!(first[0].1.is_empty() && first[0].0.from_phone && Reader::parse(&first[1].1).bytes(1).is_none() && first[1].1[0] == 8);
        c.send(SEND_SYNC, HEARTBEAT, &[8, 42], 77);
        let ack = c.until(frame::ACK, 0).0;
        assert_eq!((ack.sequence, ack.kind, ack.total), (77, RES, HEADER));
        c.send(REQ, APP_LIST_REQUEST, &[], 40);
        let (h, b) = c.until(CONTROL, 27);
        assert_eq!((h.sequence, h.kind, b), (40, RES, app_list()));
        c.send(REQ, APP_DETAIL_REQUEST, &[], 41);
        assert_eq!(c.until(CONTROL, 29).1, app_detail());
        c.send(SEND_SYNC, INVOKE_APP, &[], 42);
        let (h, b) = c.until(CONTROL, APP_STATE);
        assert_eq!((h.kind, &b[..]), (SEND_SYNC, &[16, 1][..]));
        c.send(RES, CONFIG_RESPONSE, &Writer::new().bytes(1, b"secret").varint(5, 1920).string(17, "v1").build(), 3);
        assert_eq!(c.event(|e| matches!(e, Event::Note(_))), Event::Note("car config: videoWidth=1920; sdk=v1".into()));
        c.send(SEND, CUSTOM_KEY, &Writer::new().varint(2, 87).build(), 5);
        assert_eq!(c.event(|e| matches!(e, Event::Key { .. })), Event::Key { action: 0, code: 87 });
        c.send(SEND, DISCONNECT, &[], 6);
        c.event(|e| *e == Event::Disconnect);
    }

    #[test]
    fn passive_channel_only_acknowledges() {
        let mut c = Car::new(false, 100);
        c.send(REQ, APP_LIST_REQUEST, &[], 3);
        std::thread::sleep(Duration::from_millis(300)); // 被动通道安静多久都不算断线
        c.send(SEND_SYNC, HEARTBEAT, &[8, 1], 9);
        let h = c.next().0;
        assert_eq!((h.category, h.sequence), (frame::ACK, 9));
    }

    #[test]
    fn silence_and_closing_are_reported() {
        let c = Car::new(true, 300);
        assert_eq!(c.event(|e| matches!(e, Event::Lost(_))), Event::Lost("CAR_SILENT"));
        let c = Car::new(true, 20_000);
        c.s.shutdown(std::net::Shutdown::Both).unwrap();
        c.event(|e| matches!(e, Event::Lost("CLOSED_BY_RECEIVER" | "IO_FAILURE")));
        let mut c = Car::new(true, 20_000);
        c.s.write_all(&[1; 20]).unwrap();
        assert_eq!(c.event(|e| matches!(e, Event::Lost(_))), Event::Lost("INVALID_FRAME"));
    }

    #[test]
    fn app_state_follows_the_invocation() {
        let state = |w: Writer| app_state(&w.build());
        assert_eq!(state(Writer::new().varint(1, 7).varint(3, 3).varint(4, 1)).unwrap(), [8, 7, 16, 1, 24, 1, 32, 3]);
        let stop = state(Writer::new().varint(3, 1).varint(4, -1)).unwrap();
        let r = Reader::parse(&stop);
        assert_eq!((r.int(2), r.int(3), r.int(4)), (None, Some(-1), Some(1)));
        assert_eq!(Reader::parse(&state(Writer::new().varint(3, 4)).unwrap()).int(4), Some(3));
        assert!(state(Writer::new().varint(3, 9)).is_none() && app_state(&[0x12, 0x7F]).is_none());
        assert_eq!(car_config(&[]), "nothing known");
    }
}
