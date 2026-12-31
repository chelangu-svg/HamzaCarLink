// SPDX-License-Identifier: GPL-3.0-only
//! 车机在 USB 配件连接上讲的 ADB：手机是设备一侧。报文头和内容分两次写，第一次读之前先写 24 个零。
//! 每条数据流发出一段（WRTE）后，要等对方确认（OKAY）才能发下一段。
use super::channels::{Conn, Service};
use super::*;
use std::collections::{HashMap, VecDeque};
use std::io::{ErrorKind, Read, Write};
use std::sync::atomic::{AtomicU32, AtomicUsize};
use std::sync::Weak;

const fn command(s: &[u8; 4]) -> u32 { u32::from_le_bytes(*s) }
pub const CNXN: u32 = command(b"CNXN");
pub const OPEN: u32 = command(b"OPEN");
pub const OKAY: u32 = command(b"OKAY");
pub const CLSE: u32 = command(b"CLSE");
pub const WRTE: u32 = command(b"WRTE");
pub const VERSION: u32 = 0x0100_0000;
pub const VERSION_SKIP_CHECKSUM: u32 = 0x0100_0001;
const BANNER: &[u8] = b"device::ro.product.name=jadbd";
/// 车机刚枚举完 USB 就写，可能遇到 EIO，先等一下。
const SETTLE: Duration = Duration::from_millis(300);
const MAX_PAYLOAD: usize = 16 << 20;

pub fn header(cmd: u32, a: u32, b: u32, payload: &[u8]) -> Vec<u8> {
    let sum = payload.iter().fold(0u32, |s, &x| s.wrapping_add(x as u32));
    [cmd, a, b, payload.len() as u32, sum, !cmd].iter().flat_map(|v| v.to_le_bytes()).collect()
}

pub struct Adb {
    me: Weak<Adb>,
    file: Mutex<Option<Arc<File>>>,
    channels: Arc<Channels>,
    write: Mutex<()>,
    ended: Once,
    max: AtomicUsize,
    next: AtomicU32,
    streams: Mutex<HashMap<u32, Arc<AdbStream>>>,
}

struct AdbStream { adb: Weak<Adb>, id: u32, remote: u32, service: Service, closed: Once, out: Mutex<Out> }
struct Out { ready: bool, queue: VecDeque<Queued> }

impl AdbStream {
    fn pump(&self) {
        let Some(adb) = self.adb.upgrade() else { return };
        let next = {
            let mut o = lock(&self.out);
            if !o.ready || self.closed.done() { return; }
            let Some(q) = o.queue.pop_front() else { return };
            o.ready = false;
            q.bytes
        };
        adb.send(WRTE, self.id, self.remote, &next);
    }
}

impl Wire for AdbStream {
    fn id(&self) -> u32 { self.id }
    fn write(&self, data: &[u8]) {
        let Some(adb) = self.adb.upgrade().filter(|_| !self.closed.done()) else { return };
        let max = adb.max.load(Ordering::Relaxed).max(1);
        lock(&self.out).queue.extend(data.chunks(max).map(|c| Queued::new(c.to_vec(), true)));
        self.pump();
    }
    fn closed(&self) -> bool { self.closed.done() }
    fn age(&self) -> Duration { lock(&self.out).queue.front().map_or(Duration::ZERO, |q| q.at.elapsed()) }
    fn clear(&self) { lock(&self.out).queue.clear(); }
}

impl Transport for Adb {
    fn stop(&self, reason: &str) {
        if !self.ended.first() { return; }
        self.close_all();
        *lock(&self.file) = None;
        self.channels.pump.end();
        self.log(format!("Transport stopped: {reason}"));
        self.channels.host.closed(reason);
    }
}

impl Adb {
    pub fn start(file: File, channels: Arc<Channels>) -> Arc<Self> {
        let adb = Arc::new_cyclic(|me| Self {
            me: me.clone(), file: Mutex::new(Some(Arc::new(file))), channels, write: Mutex::new(()), ended: Once::default(),
            max: AtomicUsize::new(4096), next: AtomicU32::new(1), streams: Mutex::default(),
        });
        let a = adb.clone();
        spawn("HamzaAdb", move || {
            std::thread::sleep(SETTLE);
            // 配件已经消失时每次写都会失败；这时不能再去读，否则会一直卡住。
            let reason = if a.kick() { a.read() } else { "write failed: device not responding after zero kick retries".into() };
            a.stop(&reason);
        });
        adb
    }

    fn log(&self, s: String) { self.channels.host.log(&s); }
    fn file(&self) -> Option<Arc<File>> { lock(&self.file).clone() }
    fn close_all(&self) {
        let all: Vec<_> = lock(&self.streams).drain().map(|(_, s)| s).collect();
        for s in all { self.closed(&s); }
    }
    fn closed(&self, s: &AdbStream) { if s.closed.first() { self.channels.close(s.service, s.id); } }

    fn kick(&self) -> bool {
        for attempt in 1..=50 {
            let Some(f) = self.file() else { return false };
            let r = { let _w = lock(&self.write); (&*f).write_all(&[0; 24]) };
            match r {
                Ok(()) => { self.log(format!("zero kick sent (attempt {attempt}), waiting for CNXN")); return true; }
                Err(e) => self.log(format!("zero kick attempt {attempt} failed: {e}")),
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        false
    }

    /// 返回结束的原因。
    fn read(&self) -> String {
        let mut buf = vec![0; 16 * 1024]; // 配件驱动一次最多给这么多
        let mut pending: Vec<u8> = Vec::new();
        let mut conns: HashMap<u32, Conn> = HashMap::new();
        let word = |b: &[u8], i: usize| le32(b, i * 4) as u32;
        loop {
            let Some(f) = self.file() else { return "stopped".into() };
            let n = match (&*f).read(&mut buf) {
                Ok(0) => return "eof".into(),
                Ok(n) => n,
                Err(e) if e.kind() == ErrorKind::Interrupted => continue,
                Err(e) => return format!("read failed: {e}"),
            };
            pending.extend_from_slice(&buf[..n]);
            let mut at = 0;
            loop {
                let b = &pending[at..];
                if b.len() < 24 { break; }
                let len = word(b, 3) as usize;
                // 开头的零和错位的数据逐字节跳过，直到又对上报文头。
                if word(b, 5) != !word(b, 0) || len > MAX_PAYLOAD { at += 1; continue; }
                if b.len() < 24 + len { break; }
                self.packet(&mut conns, word(b, 0), word(b, 1), word(b, 2), &b[24..24 + len]);
                at += 24 + len;
            }
            pending.drain(..at);
        }
    }

    fn packet(&self, conns: &mut HashMap<u32, Conn>, cmd: u32, a: u32, b: u32, payload: &[u8]) {
        let stream = |id| lock(&self.streams).get(&id).cloned();
        let ascii = || String::from_utf8_lossy(payload).trim_end_matches('\0').to_string();
        match cmd {
            CNXN => {
                let new = matches!(a, VERSION | VERSION_SKIP_CHECKSUM) && b != 0x1000;
                let max = if new { b } else { 4096 };
                self.max.store(max as usize, Ordering::Relaxed);
                self.log(format!("CNXN from head unit v=0x{a:x} maxdata={b} '{}'", ascii()));
                // 旧的数据流属于上一次连接。
                self.close_all();
                conns.clear();
                self.send(CNXN, if new { VERSION_SKIP_CHECKSUM } else { VERSION }, max, BANNER);
            }
            OPEN => {
                let name = ascii();
                let Some(service) = Service::named(&name) else {
                    self.log(format!("OPEN '{name}' remote={a} -> refused"));
                    return self.send(CLSE, 0, a, &[]);
                };
                let id = self.next.fetch_add(1, Ordering::Relaxed);
                let s = Arc::new(AdbStream { adb: self.me.clone(), id, remote: a, service, closed: Once::default(), out: Mutex::new(Out { ready: true, queue: VecDeque::new() }) });
                lock(&self.streams).insert(id, s.clone());
                self.log(format!("OPEN '{name}' remote={a} -> local={id}"));
                self.send(OKAY, id, a, &[]);
                let conn = Conn::new(service, s);
                self.channels.open(&conn);
                conns.insert(id, conn);
            }
            WRTE => match (stream(b), conns.get_mut(&b)) {
                (Some(s), Some(c)) => {
                    self.send(OKAY, s.id, s.remote, &[]);
                    self.channels.data(c, payload);
                }
                _ => self.send(CLSE, 0, a, &[]),
            },
            OKAY => if let Some(s) = stream(b) { lock(&s.out).ready = true; s.pump(); },
            CLSE => {
                conns.remove(&b);
                let s = lock(&self.streams).remove(&b);
                if let Some(s) = s { self.log(format!("CLSE '{:?}' local={b}", s.service)); self.closed(&s); }
            }
            _ => self.log(format!("unhandled ADB cmd 0x{cmd:x}")),
        }
    }

    fn send(&self, cmd: u32, a: u32, b: u32, payload: &[u8]) {
        let Some(f) = self.file() else { return };
        let r = {
            let _w = lock(&self.write);
            (&*f).write_all(&header(cmd, a, b, payload)).and_then(|()| if payload.is_empty() { Ok(()) } else { (&*f).write_all(payload) })
        };
        if let (Err(e), Some(me)) = (r, self.me.upgrade()) {
            self.log(format!("write failed: {e}"));
            // 调用方可能正拿着锁，换一个线程收尾。
            spawn("HamzaAdbStop", move || me.stop(&format!("write failed: {e}")));
        }
    }
}
