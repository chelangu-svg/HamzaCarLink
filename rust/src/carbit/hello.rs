// SPDX-License-Identifier: GPL-3.0-only
//! CarbitLink 的 ECP_PXC_MDNS_RESPOND，端口 10930：请车机反过来连手机。改写自 AA-Bridge。
use std::io::{Read, Write};
use std::net::{IpAddr, SocketAddr, TcpStream};
use std::time::Duration;

const REQUEST: u32 = 0x7000_0010;
const ANSWER: u32 = 0x7000_0011;

/// 包名只有字母、数字、点和下划线，不用转义。
fn packet(package: &str) -> Vec<u8> {
    let body = format!(r#"{{"phoneType":"Android","packageName":"{package}"}}"#);
    let total = 16 + body.len() as u32;
    [&[REQUEST, total, REQUEST ^ total, 0].map(u32::to_le_bytes).concat()[..], body.as_bytes()].concat()
}

/// 车机答应了返回真。只有连不上时才重试，隔一秒一次，共十次；连上了却不回答的车机马上放弃，好换一种方式。
pub fn send(host: IpAddr, local: Option<IpAddr>, package: &str, port: u16, pause: Duration) -> bool {
    for _ in 0..10 {
        let s = socket2::Socket::new(socket2::Domain::for_address(SocketAddr::new(host, port)), socket2::Type::STREAM, None);
        let connected = s.and_then(|s| {
            if let Some(l) = local { s.bind(&SocketAddr::new(l, 0).into())?; }
            s.connect_timeout(&SocketAddr::new(host, port).into(), Duration::from_secs(3))?;
            Ok(TcpStream::from(s))
        });
        let Ok(mut s) = connected else { std::thread::sleep(pause); continue };
        let mut head = [0; 16];
        let r = s.set_read_timeout(Some(Duration::from_secs(5))).and_then(|_| s.write_all(&packet(package))).and_then(|_| s.read_exact(&mut head));
        return r.is_ok() && head[..4] == ANSWER.to_le_bytes();
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    const LOCAL: IpAddr = IpAddr::V4(std::net::Ipv4Addr::LOCALHOST);
    const PACKAGE: &str = "io.github.alimorgaan.aabridge";

    /// 车机收到招呼以后回这些字节。
    fn car(reply: &'static [u8]) -> (bool, Vec<u8>) {
        let l = TcpListener::bind((LOCAL, 0)).unwrap();
        let port = l.local_addr().unwrap().port();
        let t = std::thread::spawn(move || { let mut s = l.accept().unwrap().0; let mut b = vec![0; 200]; let n = s.read(&mut b).unwrap(); b.truncate(n); s.write_all(reply).unwrap(); b });
        (send(LOCAL, Some(LOCAL), PACKAGE, port, Duration::ZERO), t.join().unwrap())
    }

    #[test]
    fn the_greeting_and_its_answer() {
        let (ok, asked) = car(&[0x11, 0, 0, 0x70, 0x10, 0, 0, 0, 1, 0, 0, 0x70, 0, 0, 0, 0]);
        let body = br#"{"phoneType":"Android","packageName":"io.github.alimorgaan.aabridge"}"#;
        let total = 16 + body.len() as u8;
        assert!(ok);
        assert_eq!(asked[..16], [0x10, 0, 0, 0x70, total, 0, 0, 0, 0x10 ^ total, 0, 0, 0x70, 0, 0, 0, 0]);
        assert_eq!(&asked[16..], body);
        assert!(!car(&[0x12, 0, 0, 0x70, 0x10, 0, 0, 0, 1, 0, 0, 0x70, 0, 0, 0, 0]).0);
        assert!(!car(&[0x11, 0, 0, 0x70]).0);
    }

    #[test]
    fn nobody_there_ends_after_ten_tries() {
        let port = TcpListener::bind((LOCAL, 0)).unwrap().local_addr().unwrap().port();
        assert!(!send(LOCAL, None, PACKAGE, port, Duration::ZERO));
    }
}
