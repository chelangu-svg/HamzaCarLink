// SPDX-License-Identifier: GPL-3.0-only
//! Wi-Fi Display 源端的 RTSP 会话：手机监听，车机连进来。顺序是
//! M1 OPTIONS、M2、M3 问能力、M4 定格式、M5 触发、M6 SETUP、M7 PLAY。
use super::net::{self, Closer};
use super::wfd::{self, Mode};
use socket2::{Domain, Socket, Type};
use std::collections::HashMap;
use std::io::{self, ErrorKind, Write};
use std::net::{IpAddr, SocketAddr, TcpStream};
use std::time::{Duration, Instant};

const ASK: [&str; 5] = ["wfd_video_formats", "wfd_audio_codecs", "wfd_client_rtp_ports", "wfd_uibc_capability", "wfd_car_display_mode"];
const URL: &str = "rtsp://localhost/wfd1.0 RTSP/1.0";

pub struct Play { pub sink: IpAddr, pub port: u16, pub tcp: Option<TcpStream>, pub mode: Mode, pub aac: bool, pub touch: bool, pub screen: Option<(i32, i32, i32)> }

pub trait Handler {
    fn log(&self, line: String);
    fn play(&self, p: Play);
    /// 车机要一个新的关键帧。
    fn refresh(&self);
    fn unsupported(&self);
}

pub struct Message { pub line: String, pub headers: HashMap<String, String>, pub body: String }

impl Message {
    fn status(&self) -> Option<u16> { self.line.strip_prefix("RTSP/")?.split(' ').nth(1)?.parse().ok() }
    fn seq(&self) -> Option<u32> { self.headers.get("cseq")?.parse().ok() }
    fn values(&self) -> HashMap<&str, &str> { self.body.lines().filter_map(|l| l.split_once(':')).map(|(k, v)| (k.trim(), v.trim())).collect() }
}

/// 读一条消息；开头就断开返回 None。
pub fn read(s: &mut TcpStream, buf: &mut Vec<u8>, idle: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Option<Message>> {
    let mut more = |buf: &mut Vec<u8>| -> io::Result<bool> {
        let mut chunk = [0; 2048];
        let n = net::read_some(s, &mut chunk, idle)?;
        buf.extend_from_slice(&chunk[..n]);
        Ok(n > 0)
    };
    let end = loop {
        if let Some(i) = buf.windows(4).position(|w| w == b"\r\n\r\n") { break i; }
        if buf.len() > 8192 { return Err(ErrorKind::InvalidData.into()); }
        if !more(buf)? { return if buf.is_empty() { Ok(None) } else { Err(ErrorKind::UnexpectedEof.into()) }; }
    };
    let head = String::from_utf8_lossy(&buf[..end]).into_owned();
    let mut lines = head.split("\r\n").filter(|l| !l.is_empty());
    let line = lines.next().ok_or(ErrorKind::InvalidData)?.to_string();
    let headers: HashMap<String, String> = lines.filter_map(|l| l.split_once(':')).map(|(k, v)| (k.trim().to_ascii_lowercase(), v.trim().to_string())).collect();
    let len = headers.get("content-length").and_then(|n| n.parse::<usize>().ok()).unwrap_or(0);
    if len > 65536 { return Err(ErrorKind::InvalidData.into()); }
    while buf.len() < end + 4 + len { if !more(buf)? { return Err(ErrorKind::UnexpectedEof.into()); } }
    let body = String::from_utf8_lossy(&buf[end + 4..end + 4 + len]).into_owned();
    buf.drain(..end + 4 + len);
    Ok(Some(Message { line, headers, body }))
}

struct Out { s: TcpStream, next: u32, pending: HashMap<u32, &'static str> }

impl Out {
    fn write(&mut self, line: &str, seq: u32, headers: &[&str], body: &str) -> io::Result<()> {
        let mut t = format!("{line}\r\nCSeq: {seq}\r\nDate: {}\r\nServer: HamzaCarLink\r\n", http_date());
        for h in headers { t += h; t += "\r\n"; }
        if !body.is_empty() { t += &format!("Content-Length: {}\r\n", body.len()); }
        self.s.write_all((t + "\r\n" + body).as_bytes())
    }
    fn request(&mut self, line: &str, headers: &[&str], body: &str, label: &'static str) -> io::Result<()> {
        let seq = self.next;
        self.next += 1;
        self.pending.insert(seq, label);
        self.write(line, seq, headers, body)
    }
    fn reply(&mut self, seq: u32, headers: &[&str], status: &str) -> io::Result<()> { self.write(&format!("RTSP/1.0 {status}"), seq, headers, "") }
}

fn http_date() -> String {
    let t = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64);
    date(t)
}
fn date(t: i64) -> String {
    let (days, s) = (t.div_euclid(86400), t.rem_euclid(86400));
    // Howard Hinnant 的 civil_from_days
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let (d, m) = (doy - (153 * mp + 2) / 5 + 1, if mp < 10 { mp + 3 } else { mp - 9 });
    let y = yoe + era * 400 + (m <= 2) as i64;
    let day = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"][days.rem_euclid(7) as usize];
    let month = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][m as usize - 1];
    format!("{day}, {d:02} {month} {y} {:02}:{:02}:{:02} GMT", s / 3600, s / 60 % 60, s % 60)
}

fn connect(from: IpAddr, to: SocketAddr, closer: &Closer) -> io::Result<TcpStream> {
    let s = Socket::new(Domain::for_address(to), Type::STREAM, None)?;
    s.bind(&SocketAddr::new(from, 0).into())?;
    s.connect_timeout(&to.into(), Duration::from_millis(2500))?;
    let s: TcpStream = s.into();
    s.set_nodelay(true)?;
    closer.add(&s)?;
    Ok(s)
}

/// 服务一个已连上的车机，直到它离开。`server_port` 是写给车机看的 UDP 源端口。返回离开的原因。
pub fn serve(s: TcpStream, server_port: u16, closer: &Closer, on: &dyn Handler) -> String {
    match session(s, server_port, closer, on) {
        Ok(reason) => reason.into(),
        Err(e) => match e.kind() { ErrorKind::InvalidData => "INVALID_RTSP", _ => "IO_FAILURE" }.into(),
    }
}

fn session(mut s: TcpStream, server_port: u16, closer: &Closer, on: &dyn Handler) -> io::Result<&'static str> {
    s.set_read_timeout(Some(net::TICK))?;
    let (peer, local) = (s.peer_addr()?.ip(), s.local_addr()?.ip());
    let mut out = Out { s: s.try_clone()?, next: 1, pending: HashMap::new() };
    let session = format!("Session: {}", rand::random::<u32>() >> 1 | 1);
    let (mut mode, mut port, mut aac, mut touch, mut screen, mut tcp) = (None::<Mode>, None::<u16>, false, false, None, None::<TcpStream>);
    let mut alive = None::<Instant>;
    let mut buf = Vec::new();
    out.request("OPTIONS * RTSP/1.0", &["Require: org.wfa.wfd1.0"], "", "M1")?;
    loop {
        let message = read(&mut s, &mut buf, &mut || {
            if let Some(t) = &mut alive { if t.elapsed() >= Duration::from_secs(25) {
                *t = Instant::now();
                out.request(&format!("GET_PARAMETER {URL}"), &[&session], "", "KEEPALIVE")?;
            } }
            Ok(())
        })?;
        let Some(m) = message else { return Ok("CLOSED_BY_SINK") };
        if m.line.starts_with("RTSP/") {
            let Some(label) = m.seq().and_then(|n| out.pending.remove(&n)) else { continue };
            if label != "KEEPALIVE" { on.log(format!("rtsp {label} {}", m.status().unwrap_or(0))); }
            if m.status() != Some(200) { continue; }
            match label {
                "M3" => {
                    let v = m.values();
                    let get = |k: &str| v.get(k).copied();
                    on.log(format!("car display: {}", ASK.map(|k| wfd::excerpt(get(k))).join(" | ")));
                    let (Some(video), Some((p, _))) = (wfd::video(get(ASK[0])), wfd::rtp(get(ASK[2]))) else { on.unsupported(); continue };
                    screen = wfd::screen(get(ASK[4]));
                    touch = wfd::touch(get(ASK[3]));
                    let audio = wfd::audio(get(ASK[1]));
                    aac = audio == Some(wfd::AAC);
                    let mut body = format!("wfd_video_formats: {}\r\n", video.answer());
                    if let Some(a) = audio { body += &format!("wfd_audio_codecs: {a}\r\n"); }
                    if touch { body += &format!("wfd_uibc_capability: {}\r\n", wfd::UIBC); }
                    body += &format!("wfd_presentation_URL: rtsp://{local}/wfd1.0/streamid=0 none\r\nwfd_client_rtp_ports: {}\r\n", get(ASK[2]).unwrap_or(""));
                    (mode, port) = (Some(video), Some(p));
                    out.request(&format!("SET_PARAMETER {URL}"), &["Content-Type: text/parameters"], &body, "M4")?;
                }
                "M4" => out.request(&format!("SET_PARAMETER {URL}"), &["Content-Type: text/parameters"], "wfd_trigger_method: SETUP\r\n", "M5")?,
                _ => {}
            }
            continue;
        }
        let seq = m.seq().ok_or(ErrorKind::InvalidData)?;
        match m.line.split(' ').next().unwrap_or("") {
            "OPTIONS" => {
                out.reply(seq, &["Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER"], "200 OK")?;
                out.request(&format!("GET_PARAMETER {URL}"), &["Content-Type: text/parameters"], &ASK.map(|k| format!("{k}\r\n")).concat(), "M3")?;
            }
            "SETUP" => {
                let transport = m.headers.get("transport").map_or("", String::as_str);
                if transport.contains("interleaved") { on.log("rtsp SETUP interleaved is not supported".into()); out.reply(seq, &[], "461 Unsupported Transport")?; continue; }
                let ports = transport.split(';').find_map(|p| p.trim().strip_prefix("client_port="));
                let (Some(p), Some(_)) = (ports.and_then(|p| p.split('-').next()?.parse().ok()).or(port), mode) else { out.reply(seq, &[], "400 Bad Request")?; continue };
                port = Some(p);
                let over_tcp = transport.starts_with("RTP/AVP/TCP");
                tcp = None;
                // 车机在发 SETUP 之前就已经在监听。
                if over_tcp {
                    match connect(local, SocketAddr::new(peer, p), closer) {
                        Ok(s) => tcp = Some(s),
                        Err(e) => { on.log(format!("rtsp SETUP tcp {p} failed: {:?}", e.kind())); out.reply(seq, &[], "500 Internal Server Error")?; continue; }
                    }
                }
                let kind = if over_tcp { "TCP" } else { "UDP" };
                on.log(format!("rtsp SETUP {kind} {p}"));
                // 车机只接受 “偶数-偶数加一” 的服务端口。
                let given = ports.map_or(p.to_string(), str::to_string);
                out.reply(seq, &[&format!("{session};timeout=30"), &format!("Transport: RTP/AVP/{kind};unicast;client_port={given};server_port={server_port}-{}", server_port + 1)], "200 OK")?;
            }
            "PLAY" => {
                out.reply(seq, &[&session, "Range: npt=now-"], "200 OK")?;
                if let (Some(mode), Some(port)) = (mode, port) {
                    on.play(Play { sink: peer, port, tcp: tcp.as_ref().map(TcpStream::try_clone).transpose()?, mode, aac, touch, screen });
                    alive.get_or_insert_with(Instant::now);
                }
            }
            "SET_PARAMETER" => { out.reply(seq, &[], "200 OK")?; if m.body.contains("wfd_idr_request") { on.refresh(); } }
            "TEARDOWN" => { let _ = out.reply(seq, &[], "200 OK"); return Ok("TEARDOWN"); }
            "GET_PARAMETER" | "PAUSE" => out.reply(seq, &[], "200 OK")?,
            _ => out.reply(seq, &[], "405 Method Not Allowed")?,
        }
    }
}

#[cfg(test)]
pub mod tests {
    use super::*;

    #[test]
    fn dates() {
        assert_eq!(date(784_111_777), "Sun, 06 Nov 1994 08:49:37 GMT"); // RFC 7231 的例子
        assert_eq!(date(1_709_164_800), "Thu, 29 Feb 2024 00:00:00 GMT");
        assert_eq!(date(0), "Thu, 01 Jan 1970 00:00:00 GMT");
    }

    /// 替身车机屏幕：走到 SETUP 或 PLAY。
    pub struct Sink { pub s: TcpStream, buf: Vec<u8> }
    impl Sink {
        pub fn connect(to: SocketAddr) -> Self {
            let s = TcpStream::connect(to).unwrap();
            s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
            Sink { s, buf: vec![] }
        }
        pub fn next(&mut self) -> Message { read(&mut self.s, &mut self.buf, &mut || Err(ErrorKind::TimedOut.into())).unwrap().unwrap() }
        pub fn send(&mut self, t: &str) { self.s.write_all(t.as_bytes()).unwrap(); }
        pub fn ok(&mut self, m: &Message, body: &str) { self.send(&format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n{body}", m.seq().unwrap(), body.len())); }
        /// 走完 M1 到 M5，返回 M4 的内容。
        pub fn negotiate(&mut self, extra: &str) -> Message {
            let m1 = self.next();
            assert_eq!((m1.line.as_str(), m1.headers["require"].as_str()), ("OPTIONS * RTSP/1.0", "org.wfa.wfd1.0"));
            self.ok(&m1, "");
            self.send("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\n\r\n");
            assert!(self.next().headers["public"].contains("org.wfa.wfd1.0"));
            let m3 = self.next();
            assert!(ASK.iter().all(|k| m3.body.contains(k)));
            self.ok(&m3, &format!("wfd_video_formats: 00 00 01 02 00000021 00000000 00000000 00 0000 0000 00 none none\r\n{extra}"));
            let m4 = self.next();
            self.ok(&m4, "");
            let m5 = self.next();
            assert_eq!(m5.values()["wfd_trigger_method"], "SETUP");
            self.ok(&m5, "");
            m4
        }
        pub fn setup(&mut self, transport: &str) -> Message { self.send(&format!("SETUP rtsp://x/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: 2\r\nTransport: {transport}\r\n\r\n")); self.next() }
        pub fn play(&mut self) { self.send("PLAY rtsp://x/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: 3\r\nSession: 1\r\n\r\n"); assert_eq!(self.next().status(), Some(200)); }
        pub fn command(&mut self, method: &str, body: &str) -> Option<u16> { self.send(&format!("{method} rtsp://x RTSP/1.0\r\nCSeq: 9\r\nContent-Length: {}\r\n\r\n{body}", body.len())); self.next().status() }
    }

    struct Quiet;
    impl Handler for Quiet { fn log(&self, _: String) {} fn play(&self, _: Play) {} fn refresh(&self) {} fn unsupported(&self) {} }

    #[test]
    fn answers_match_what_the_car_validates() {
        let l = net::listen(([127, 0, 0, 1], 0).into()).unwrap();
        let mut sink = Sink::connect(l.local_addr().unwrap());
        let t = std::thread::spawn(move || {
            let c = Closer::default();
            let s = net::accept(&l, Some(Duration::from_secs(5)), &c).unwrap().unwrap();
            serve(s, 15550, &c, &Quiet)
        });
        let m4 = sink.negotiate("wfd_audio_codecs: LPCM 00000002 00\r\nwfd_client_rtp_ports: RTP/AVP/UDP;unicast 19000 0 mode=play\r\nwfd_uibc_capability: input_category_list=GENERIC\r\n");
        let v = m4.values();
        assert_eq!(v["wfd_video_formats"], "28 00 01 02 00000020 00000000 00000000 00 0000 0000 00 none none");
        assert_eq!((v["wfd_audio_codecs"], v["wfd_client_rtp_ports"], v["wfd_uibc_capability"]), ("LPCM 00000002 00", "RTP/AVP/UDP;unicast 19000 0 mode=play", wfd::UIBC));
        assert_eq!(v["wfd_presentation_URL"], "rtsp://127.0.0.1/wfd1.0/streamid=0 none");
        assert_eq!(sink.setup("RTP/AVP/TCP;interleaved=0-1").status(), Some(461));
        let closed = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        assert_eq!(sink.setup(&format!("RTP/AVP/TCP;unicast;client_port={closed}")).status(), Some(500));
        assert_eq!(sink.setup("RTP/AVP/UDP;unicast;client_port=19000-19001").headers["transport"], "RTP/AVP/UDP;unicast;client_port=19000-19001;server_port=15550-15551");
        assert_eq!((sink.command("PAUSE", ""), sink.command("RECORD", ""), sink.command("TEARDOWN", "")), (Some(200), Some(405), Some(200)));
        assert_eq!(t.join().unwrap(), "TEARDOWN");
    }
}
