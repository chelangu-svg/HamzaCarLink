//! HamzaCarLink addition: actively finds the car on the CDC NCM link.
//!
//! The upstream app pinged `ff02::1` through Shizuku. The daemon already runs as root, so it does
//! this itself: brings the interface up, makes sure it has a link-local address, sends an ICMPv6
//! echo to all nodes and asks for `_airplay._tcp` over mDNS. Any ICMPv6 packet from the other
//! side reveals its address; an SRV record also reveals the port.

use std::io;
use std::net::Ipv6Addr;
use std::time::{Duration, Instant};

const ALL_NODES: Ipv6Addr = Ipv6Addr::new(0xff02, 0, 0, 0, 0, 0, 0, 1);
const MDNS: Ipv6Addr = Ipv6Addr::new(0xff02, 0, 0, 0, 0, 0, 0, 0xfb);

/// One mDNS question: PTR `_airplay._tcp.local`.
pub fn mdns_query() -> Vec<u8> {
    let mut q = vec![0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0];
    for label in ["_airplay", "_tcp", "local"] {
        q.push(label.len() as u8);
        q.extend_from_slice(label.as_bytes());
    }
    q.extend_from_slice(&[0, 0, 12, 0, 1]);
    q
}

/// Reads a possibly compressed DNS name; returns it with the offset just after it.
fn read_name(msg: &[u8], mut at: usize) -> Option<(String, usize)> {
    let mut name = String::new();
    let mut end = None;
    for _ in 0..64 {
        let len = *msg.get(at)? as usize;
        if len == 0 {
            return Some((name, end.unwrap_or(at + 1)));
        }
        if len & 0xc0 == 0xc0 {
            let low = *msg.get(at + 1)? as usize;
            end.get_or_insert(at + 2);
            at = (len & 0x3f) << 8 | low;
            continue;
        }
        name.push_str(&String::from_utf8_lossy(msg.get(at + 1..at + 1 + len)?));
        name.push('.');
        at += 1 + len;
    }
    None
}

/// The port of the first `_airplay._tcp` SRV record in an mDNS answer.
pub fn airplay_port(msg: &[u8]) -> Option<u16> {
    let u16_at = |i: usize| Some(u16::from_be_bytes([*msg.get(i)?, *msg.get(i + 1)?]));
    let questions = u16_at(4)?;
    let records = u16_at(6)? as u32 + u16_at(8)? as u32 + u16_at(10)? as u32;
    let mut at = 12;
    for _ in 0..questions {
        at = read_name(msg, at)?.1 + 4;
    }
    for _ in 0..records {
        let (name, next) = read_name(msg, at)?;
        let kind = u16_at(next)?;
        let len = u16_at(next + 8)? as usize;
        let data = next + 10;
        if kind == 33 && name.to_ascii_lowercase().contains("_airplay._tcp") {
            return u16_at(data + 4).filter(|p| *p != 0);
        }
        at = data + len;
    }
    None
}

#[cfg(any(target_os = "linux", target_os = "android"))]
struct Fd(i32);
#[cfg(any(target_os = "linux", target_os = "android"))]
impl Drop for Fd {
    fn drop(&mut self) {
        unsafe { libc::close(self.0) };
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub struct Prober {
    ifname: String,
    index: u32,
    since: Instant,
    last_send: Option<Instant>,
    last_report: Instant,
    icmp: Option<Fd>,
    udp: Option<Fd>,
    error: String,
    heard: u32,
    pub peer: Option<Ipv6Addr>,
    pub port: u16,
}

#[cfg(any(target_os = "linux", target_os = "android"))]
impl Prober {
    /// Starts over when the interface was re-created: its index changes, old sockets are dead.
    pub fn for_iface(old: Option<Prober>, ifname: &str) -> Prober {
        let index = index_of(ifname);
        match old {
            Some(p) if p.ifname == ifname && p.index == index => p,
            _ => Prober {
                ifname: ifname.to_string(),
                index,
                since: Instant::now(),
                last_send: None,
                last_report: Instant::now(),
                icmp: None,
                udp: None,
                error: String::new(),
                heard: 0,
                peer: None,
                port: 0,
            },
        }
    }

    pub fn peer_host(&self) -> Option<String> {
        self.peer.map(|p| format!("{p}%{}", self.ifname))
    }

    /// One round; never blocks for longer than about 100 ms.
    pub fn step(&mut self) {
        if let Err(e) = bring_up(&self.ifname) {
            self.error = format!("up: {e}");
        }
        if carrier(&self.ifname) && own_addresses(&self.ifname).is_empty() && self.since.elapsed() > Duration::from_millis(1500) {
            self.add_link_local();
        }
        let found = self.peer.is_some() && self.port != 0;
        let every = Duration::from_millis(if found { 10_000 } else { 1_000 });
        if self.last_send.map_or(true, |t| t.elapsed() >= every) {
            self.last_send = Some(Instant::now());
            self.send();
        }
        self.receive();
    }

    fn send(&mut self) {
        self.error.clear();
        // Kernel fills in the ICMPv6 checksum. id "HC", sequence 1.
        let echo = [128u8, 0, 0, 0, b'H', b'C', 0, 1, 0, 0, 0, 0, 0, 0, 0, 0];
        for (what, to, port, data) in [("ping", ALL_NODES, 0u16, &echo[..]), ("mdns", MDNS, 5353, &mdns_query()[..])] {
            let slot = if port == 0 { &mut self.icmp } else { &mut self.udp };
            if slot.is_none() {
                match open(&self.ifname, self.index, port == 0) {
                    Ok(fd) => *slot = Some(fd),
                    Err(e) => {
                        self.error.push_str(&format!("{what} socket: {e}; "));
                        continue;
                    }
                }
            }
            let fd = slot.as_ref().unwrap().0;
            let mut res = send_to(fd, to, port, self.index, data);
            if res.is_err() {
                // Upstream saw the policy rule swallow multicast; the watcher adds it back.
                let _ = std::process::Command::new("ip").args(["-6", "rule", "del", "pref", "10500"])
                    .stderr(std::process::Stdio::null()).status();
                res = send_to(fd, to, port, self.index, data);
            }
            if let Err(e) = res {
                self.error.push_str(&format!("{what}: {e}; "));
            }
        }
    }

    fn receive(&mut self) {
        let own = own_addresses(&self.ifname);
        let deadline = Instant::now() + Duration::from_millis(100);
        loop {
            let fd = |s: &Option<Fd>| s.as_ref().map_or(-1, |f| f.0);
            let mut fds = [fd(&self.icmp), fd(&self.udp)]
                .map(|fd| libc::pollfd { fd, events: libc::POLLIN, revents: 0 });
            let left = deadline.saturating_duration_since(Instant::now()).as_millis() as i32;
            if left == 0 || unsafe { libc::poll(fds.as_mut_ptr(), 2, left) } <= 0 {
                return;
            }
            for (i, p) in fds.iter().enumerate() {
                if p.revents & libc::POLLIN == 0 {
                    continue;
                }
                let mut buf = [0u8; 4096];
                let Some((n, from)) = receive_from(p.fd, &mut buf) else { continue };
                if (from.segments()[0] & 0xffc0) != 0xfe80 || own.contains(&from) {
                    continue;
                }
                self.heard += 1;
                if i == 1 {
                    if let Some(port) = airplay_port(&buf[..n]) {
                        // Whoever offers AirPlay is the car, whatever else answered the ping.
                        self.peer = Some(from);
                        self.port = port;
                    }
                }
                self.peer.get_or_insert(from);
            }
        }
    }

    /// What the interface looks like, every 5 s while the car isn't found; for the app's log.
    pub fn report(&mut self) -> Option<String> {
        if self.peer.is_some() || self.last_report.elapsed() < Duration::from_secs(5) {
            return None;
        }
        self.last_report = Instant::now();
        let read = |f: &str| {
            std::fs::read_to_string(format!("/sys/class/net/{}/{f}", self.ifname)).unwrap_or_default().trim().to_string()
        };
        Some(format!(
            "ncm no peer yet: flags={} carrier={} oper={} rx={} tx={} addrs={} heard={} errors={}",
            read("flags"), read("carrier"), read("operstate"), read("statistics/rx_packets"),
            read("statistics/tx_packets"), own_addresses(&self.ifname).len(), self.heard, self.error
        ))
    }

    fn add_link_local(&mut self) {
        let addr = link_local(&std::fs::read_to_string(format!("/sys/class/net/{}/address", self.ifname)).unwrap_or_default());
        let ok = std::process::Command::new("ip")
            .args(["-6", "addr", "add", &format!("{addr}/64"), "dev", &self.ifname])
            .stderr(std::process::Stdio::null()).status().map(|s| s.success());
        eprintln!("added {addr} on {}: {ok:?}", self.ifname);
        self.since = Instant::now();
    }
}

/// EUI-64 link-local address of a MAC such as `02:11:22:33:44:55`.
pub fn link_local(mac: &str) -> Ipv6Addr {
    let m: Vec<u16> = mac.trim().split(':').filter_map(|b| u16::from_str_radix(b, 16).ok()).collect();
    if m.len() != 6 {
        return Ipv6Addr::new(0xfe80, 0, 0, 0, 0, 0, 0, 0x4843);
    }
    Ipv6Addr::new(0xfe80, 0, 0, 0, (m[0] ^ 2) << 8 | m[1], m[2] << 8 | 0xff, 0xfe00 | m[3], m[4] << 8 | m[5])
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn own_addresses(ifname: &str) -> Vec<Ipv6Addr> {
    let text = std::fs::read_to_string("/proc/net/if_inet6").unwrap_or_default();
    crate::net::parse_if_inet6(&text, ifname).iter()
        .filter_map(|a| a.split('%').next()?.parse().ok()).collect()
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn carrier(ifname: &str) -> bool {
    std::fs::read_to_string(format!("/sys/class/net/{ifname}/carrier")).map_or(false, |c| c.trim() == "1")
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn index_of(ifname: &str) -> u32 {
    std::ffi::CString::new(ifname).map_or(0, |n| unsafe { libc::if_nametoindex(n.as_ptr()) })
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn check(r: i64) -> io::Result<i64> {
    if r < 0 { Err(io::Error::last_os_error()) } else { Ok(r) }
}

/// Nobody else raises this interface: Android only manages the ones it knows.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn bring_up(ifname: &str) -> io::Result<()> {
    let off = format!("/proc/sys/net/ipv6/conf/{ifname}/disable_ipv6");
    if std::fs::read_to_string(&off).map_or(false, |v| v.trim() != "0") {
        std::fs::write(&off, "0")?;
    }
    let fd = Fd(check(unsafe { libc::socket(libc::AF_INET6, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC, 0) } as i64)? as i32);
    let mut req: libc::ifreq = unsafe { std::mem::zeroed() };
    for (d, s) in req.ifr_name.iter_mut().take(libc::IFNAMSIZ - 1).zip(ifname.bytes()) {
        *d = s as _;
    }
    unsafe {
        check(libc::ioctl(fd.0, libc::SIOCGIFFLAGS as _, &mut req) as i64)?;
        if req.ifr_ifru.ifru_flags & libc::IFF_UP as libc::c_short == 0 {
            req.ifr_ifru.ifru_flags |= libc::IFF_UP as libc::c_short;
            check(libc::ioctl(fd.0, libc::SIOCSIFFLAGS as _, &mut req) as i64)?;
            eprintln!("{ifname} is up");
        }
    }
    Ok(())
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn open(ifname: &str, index: u32, icmp: bool) -> io::Result<Fd> {
    let (kind, proto) = if icmp { (libc::SOCK_RAW, libc::IPPROTO_ICMPV6) } else { (libc::SOCK_DGRAM, 0) };
    let fd = Fd(check(unsafe { libc::socket(libc::AF_INET6, kind | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK, proto) } as i64)? as i32);
    crate::net::bind_socket_to_device(fd.0, ifname)?;
    for (opt, v) in [(libc::IPV6_MULTICAST_HOPS, 255), (libc::IPV6_MULTICAST_IF, index as i32), (libc::IPV6_MULTICAST_LOOP, 0)] {
        check(unsafe {
            libc::setsockopt(fd.0, libc::IPPROTO_IPV6, opt, &v as *const i32 as *const libc::c_void, 4)
        } as i64)?;
    }
    Ok(fd)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn send_to(fd: i32, to: Ipv6Addr, port: u16, index: u32, data: &[u8]) -> io::Result<()> {
    let mut sa: libc::sockaddr_in6 = unsafe { std::mem::zeroed() };
    sa.sin6_family = libc::AF_INET6 as _;
    sa.sin6_port = port.to_be();
    sa.sin6_addr.s6_addr = to.octets();
    sa.sin6_scope_id = index;
    check(unsafe {
        libc::sendto(fd, data.as_ptr() as *const libc::c_void, data.len(), 0,
            &sa as *const _ as *const libc::sockaddr, std::mem::size_of_val(&sa) as libc::socklen_t)
    } as i64).map(|_| ())
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn receive_from(fd: i32, buf: &mut [u8]) -> Option<(usize, Ipv6Addr)> {
    let mut sa: libc::sockaddr_in6 = unsafe { std::mem::zeroed() };
    let mut len = std::mem::size_of_val(&sa) as libc::socklen_t;
    let n = check(unsafe {
        libc::recvfrom(fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len(), 0, &mut sa as *mut _ as *mut libc::sockaddr, &mut len)
    } as i64).ok()?;
    Some((n as usize, Ipv6Addr::from(sa.sin6_addr.s6_addr)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn link_local_follows_the_mac() {
        assert_eq!(link_local("02:11:22:33:44:55\n").to_string(), "fe80::11:22ff:fe33:4455");
        assert_eq!(link_local("").to_string(), "fe80::4843");
    }

    #[test]
    fn airplay_port_comes_from_the_srv_record() {
        // PTR answer, then an SRV whose name is compressed.
        let mut m = vec![0, 0, 0x84, 0, 0, 1, 0, 1, 0, 0, 0, 1];
        m.extend_from_slice(&mdns_query()[12..]);
        m.extend_from_slice(&[0xc0, 12, 0, 12, 0, 1, 0, 0, 0, 9, 0, 6, 3, b'C', b'a', b'r', 0xc0, 12]);
        let instance = (m.len() - 6) as u8;
        m.extend_from_slice(&[0xc0, instance, 0, 33, 0, 1, 0, 0, 0, 9, 0, 8, 0, 0, 0, 0, 0x1b, 0x59, 0xc0, 12]);
        assert_eq!(airplay_port(&m), Some(7001));
        for cut in 0..m.len() {
            let _ = airplay_port(&m[..cut]); // truncated input must not panic
        }
        assert_eq!(airplay_port(&[0xff; 40]), None);
        assert_eq!(airplay_port(&mdns_query()), None);
    }
}
