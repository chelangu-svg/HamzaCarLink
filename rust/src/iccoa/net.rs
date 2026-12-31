// SPDX-License-Identifier: GPL-3.0-only
//! 能被随时叫停的阻塞读取和等待连接。
use std::io::{self, ErrorKind, Read};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub const TICK: Duration = Duration::from_millis(100);

/// 一次会话里所有的连接。叫停时全部断开，正卡在读写上的线程会立刻返回。
#[derive(Default)]
pub struct Closer { closed: AtomicBool, open: Mutex<Vec<TcpStream>> }

impl Closer {
    pub fn closed(&self) -> bool { self.closed.load(Ordering::SeqCst) }
    pub fn add(&self, s: &TcpStream) -> io::Result<()> {
        let mut open = self.open.lock().unwrap_or_else(|e| e.into_inner());
        open.retain(|s| s.peer_addr().is_ok());
        open.push(s.try_clone()?);
        if self.closed() { let _ = s.shutdown(std::net::Shutdown::Both); }
        Ok(())
    }
    pub fn close(&self) {
        self.closed.store(true, Ordering::SeqCst);
        for s in self.open.lock().unwrap_or_else(|e| e.into_inner()).drain(..) { let _ = s.shutdown(std::net::Shutdown::Both); }
    }
}

pub fn listen(at: SocketAddr) -> io::Result<TcpListener> {
    let l = TcpListener::bind(at)?; // 标准库在 Unix 上已经打开 SO_REUSEADDR
    l.set_nonblocking(true)?;
    Ok(l)
}

/// 等到有连接进来；超时或被叫停返回 None。
pub fn accept(l: &TcpListener, wait: Option<Duration>, closer: &Closer) -> io::Result<Option<TcpStream>> {
    let start = Instant::now();
    while !closer.closed() && wait.map_or(true, |w| start.elapsed() < w) {
        match l.accept() {
            Ok((s, _)) => {
                s.set_nonblocking(false)?;
                s.set_nodelay(true)?;
                closer.add(&s)?;
                return Ok(Some(s));
            }
            Err(e) if e.kind() == ErrorKind::WouldBlock => std::thread::sleep(Duration::from_millis(30)),
            Err(e) if e.kind() == ErrorKind::Interrupted => {}
            Err(e) => return Err(e),
        }
    }
    Ok(None)
}

/// 读一段数据；没有数据时每隔 [`TICK`] 调用一次 `idle`，由它决定是否放弃。要求套接字已设置读超时。
pub fn read_some(s: &mut impl Read, buf: &mut [u8], idle: &mut dyn FnMut() -> io::Result<()>) -> io::Result<usize> {
    loop {
        match s.read(buf) {
            Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => idle()?,
            Err(e) if e.kind() == ErrorKind::Interrupted => {}
            r => return r,
        }
    }
}

/// 读满整个缓冲区；第一个字节之前就断开返回 false。
pub fn read_full(s: &mut impl Read, buf: &mut [u8], idle: &mut dyn FnMut() -> io::Result<()>) -> io::Result<bool> {
    let mut at = 0;
    while at < buf.len() {
        match read_some(s, &mut buf[at..], idle)? {
            0 if at == 0 => return Ok(false),
            0 => return Err(ErrorKind::UnexpectedEof.into()),
            n => at += n,
        }
    }
    Ok(true)
}
