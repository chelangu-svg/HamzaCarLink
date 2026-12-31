// SPDX-License-Identifier: GPL-3.0-only
//! Wi-Fi 直连：车机主动连到手机的三个端口，报文和 USB 上的一样。
use super::channels::{Conn, Service};
use super::*;
use std::collections::VecDeque;
use std::io::{ErrorKind, Read, Write};
use std::net::{Ipv4Addr, Ipv6Addr, Shutdown, TcpListener, TcpStream};
use std::sync::atomic::{AtomicI32, AtomicU32};
use std::sync::{Condvar, Weak};

const PXC_PORT: u16 = 10922;
pub const PORTS: [u16; 3] = [PXC_PORT, 10921, 10920];

static LISTENING: AtomicBool = AtomicBool::new(false);
static ACCEPTED: AtomicI32 = AtomicI32::new(0);
pub fn listening() -> bool { LISTENING.load(Ordering::SeqCst) }
/// 车机打开过的连接数。
pub fn accepted() -> i32 { ACCEPTED.load(Ordering::SeqCst) }

pub struct Sockets {
    me: Weak<Sockets>,
    channels: Arc<Channels>,
    ended: Once,
    servers: Mutex<Vec<TcpListener>>,
    streams: Mutex<Vec<Arc<SocketStream>>>,
    next: AtomicU32,
    /// 回调逐个进行，和 USB 上一样是单线程的顺序。
    turn: Mutex<()>,
}

struct SocketStream { id: u32, socket: TcpStream, closed: Once, queue: Mutex<VecDeque<Queued>>, more: Condvar }

impl SocketStream {
    fn close(&self) {
        if !self.closed.first() { return; }
        let _ = self.socket.shutdown(Shutdown::Both);
        drop(lock(&self.queue));
        self.more.notify_all();
    }
    /// 等下一段要发的数据；关闭后返回 None。
    fn take(&self) -> Option<Vec<u8>> {
        let mut q = lock(&self.queue);
        loop {
            if self.closed.done() { return None; }
            if let Some(d) = q.pop_front() { return Some(d.bytes); }
            q = self.more.wait(q).unwrap_or_else(|e| e.into_inner());
        }
    }
}

impl Wire for SocketStream {
    fn id(&self) -> u32 { self.id }
    fn write(&self, data: &[u8]) { if !self.closed.done() { lock(&self.queue).push_back(Queued::new(data.to_vec(), true)); self.more.notify_one(); } }
    fn closed(&self) -> bool { self.closed.done() }
    fn age(&self) -> Duration { lock(&self.queue).front().map_or(Duration::ZERO, |q| q.at.elapsed()) }
    fn clear(&self) { lock(&self.queue).clear(); }
}

impl Transport for Sockets {
    fn stop(&self, reason: &str) {
        if !self.ended.first() { return; }
        LISTENING.store(false, Ordering::SeqCst);
        self.log(format!("stopping: {reason}"));
        // 先停止监听再关闭，等在 accept 上的线程才会返回，端口也立刻能再用。
        for l in lock(&self.servers).drain(..) { let _ = socket2::SockRef::from(&l).shutdown(Shutdown::Both); }
        for s in lock(&self.streams).drain(..) { s.close(); }
        self.channels.pump.end();
        self.channels.host.closed(reason);
    }
}

impl Sockets {
    pub fn start(channels: Arc<Channels>, ports: &[u16]) -> Arc<Self> {
        let all = Arc::new_cyclic(|me| Self {
            me: me.clone(), channels, ended: Once::default(), servers: Mutex::default(), streams: Mutex::default(), next: AtomicU32::new(1), turn: Mutex::new(()),
        });
        let mut open = Vec::new();
        for &port in ports {
            match TcpListener::bind((Ipv6Addr::UNSPECIFIED, port)).or_else(|_| TcpListener::bind((Ipv4Addr::UNSPECIFIED, port))).and_then(|l| Ok((l.try_clone()?, l))) {
                Ok((copy, l)) => {
                    lock(&all.servers).push(copy);
                    open.push(port.to_string());
                    let a = all.clone();
                    spawn("HamzaAccept", move || a.accept(l, port));
                }
                Err(e) => all.log(format!("listen on {port} failed: {e}")),
            }
        }
        LISTENING.store(!open.is_empty(), Ordering::SeqCst);
        all.log(format!("listening on {}", open.join(", ")));
        all
    }

    fn log(&self, s: String) { self.channels.host.log(&s); }

    fn accept(&self, l: TcpListener, port: u16) {
        while !self.ended.done() {
            let (socket, from) = match l.accept() {
                Ok(s) => s,
                Err(e) if matches!(e.kind(), ErrorKind::Interrupted | ErrorKind::ConnectionAborted) => continue,
                Err(_) => return,
            };
            // 只接受从车机的 Wi-Fi 直连过来的，手机其他网络上的一律拒绝。
            let local = socket.local_addr().map(|a| a.ip().to_canonical().to_string()).unwrap_or_default();
            if !self.channels.host.allowed(&local) { self.log(format!("refused tcp:{port} from {from}")); continue; }
            let _ = socket.set_nodelay(true);
            self.log(format!("car connected to tcp:{port} from {from}"));
            ACCEPTED.fetch_add(1, Ordering::SeqCst);
            let (Some(service), Some(me)) = (Service::port(port), self.me.upgrade()) else { continue };
            let s = Arc::new(SocketStream { id: self.next.fetch_add(1, Ordering::Relaxed), socket, closed: Once::default(), queue: Mutex::default(), more: Condvar::new() });
            lock(&self.streams).push(s.clone());
            if self.ended.done() { s.close(); return; }
            let (w, writer) = (s.clone(), me.clone());
            spawn("HamzaCarWrite", move || while let Some(d) = w.take() {
                if let Err(e) = (&w.socket).write_all(&d) { writer.log(format!("write failed on stream {}: {e}", w.id)); w.close(); }
            });
            spawn("HamzaCarRead", move || me.read(s, service, port));
        }
    }

    fn read(&self, s: Arc<SocketStream>, service: Service, port: u16) {
        let mut conn = Conn::new(service, s.clone());
        { let _t = lock(&self.turn); self.channels.open(&conn); }
        let mut buf = vec![0; 64 * 1024];
        let mut reads = 0;
        let reason = loop {
            match (&s.socket).read(&mut buf) {
                Ok(0) => break format!("car closed tcp:{port}"),
                Ok(n) => {
                    reads += 1;
                    if reads <= 2 { self.log(dump(&format!("RX tcp:{port}"), &buf[..n.min(512)])); }
                    let _t = lock(&self.turn);
                    self.channels.data(&mut conn, &buf[..n]);
                }
                Err(e) if e.kind() == ErrorKind::Interrupted => {}
                Err(e) => break format!("read failed on tcp:{port}: {e}"),
            }
        };
        self.log(reason.clone());
        s.close();
        lock(&self.streams).retain(|x| x.id != s.id);
        self.channels.close(service, s.id);
        if port == PXC_PORT { self.stop(&reason); }
    }
}
