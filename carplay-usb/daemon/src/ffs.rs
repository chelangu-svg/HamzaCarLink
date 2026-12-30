//! HamzaCarLink addition: the "this is an iPhone" USB gadget without a kernel module.
//!
//! `carplay_gadget.ko` has to be built for one exact kernel. Every Android 10+ kernel also has
//! ConfigFS and FunctionFS, which can present the same four configurations and hand control
//! requests to user space, so phones without a matching module use this. The idea and the
//! FunctionFS details (ALL_CTRL_RECIP | CONFIG0_SETUP, unbinding every gadget that holds the
//! controller) come from mCarPlay (MIT, (c) 2026 lizhihua); the descriptors are those of
//! `carplay_gadget.c`, which cars have accepted.

use std::fs;
use std::io;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};

use crate::configfs;

const NAME: &str = "hamzacarlink";
const DIR: &str = "/config/usb_gadget/hamzacarlink";
const MOUNTS: &str = "/dev/usb-ffs";

const FLAGS: u32 = 1 | 2 | 64 | 128; // full speed, high speed, ALL_CTRL_RECIP, CONFIG0_SETUP
const SERIAL: &str = "00008110000000000000001E";

const HID_REPORT: [u8; 31] = [
    0x06, 0x00, 0xff, 0x09, 0x01, 0xa1, 0x01, 0x15, 0x00, 0x26, 0xff, 0x00, 0x75, 0x08, 0x85, 0x01, 0x95, 0x3f,
    0x09, 0x01, 0x81, 0x02, 0x85, 0x02, 0x95, 0x3f, 0x09, 0x01, 0x91, 0x02, 0xc0,
];
const HID_REPORT_LEN: usize = HID_REPORT.len();

const BULK: u8 = 2;
const INTERRUPT: u8 = 3;

struct Function {
    name: &'static str,
    label: &'static str,
    class: [u8; 3],
    /// (address, type, high-speed packet size)
    endpoints: &'static [(u8, u8, u16)],
}

const FUNCTIONS: [Function; 4] = [
    Function { name: "hcl_ptp", label: "PTP", class: [6, 1, 1], endpoints: &[(0x81, BULK, 512), (0x02, BULK, 512), (0x83, INTERRUPT, 64)] },
    Function { name: "hcl_hid", label: "iPod USB Interface", class: [3, 0, 0], endpoints: &[(0x81, INTERRUPT, 64)] },
    Function { name: "hcl_mux", label: "PTP + Apple Mobile Device", class: [0xff, 0xfe, 2], endpoints: &[(0x81, BULK, 512), (0x02, BULK, 512)] },
    Function { name: "hcl_eth", label: "PTP + Apple Mobile Device + Apple USB Ethernet", class: [0xff, 0xfd, 1], endpoints: &[(0x81, BULK, 512), (0x02, BULK, 512)] },
];

/// Configuration name and the functions in it, as an iPhone lists them.
const CONFIGS: [(&str, &[usize]); 4] = [
    ("PTP", &[0]),
    ("iPod USB Interface", &[1]),
    ("PTP + Apple Mobile Device", &[0, 2]),
    ("PTP + Apple Mobile Device + Apple USB Ethernet", &[0, 2, 3]),
];

fn block(magic: u32, body: &[u8]) -> Vec<u8> {
    let mut out = magic.to_le_bytes().to_vec();
    out.extend((body.len() as u32 + 8).to_le_bytes());
    out.extend(body);
    out
}

fn descriptors(f: &Function) -> Vec<u8> {
    let hid = f.class[0] == 3;
    let count = 1 + hid as u32 + f.endpoints.len() as u32;
    let mut body = FLAGS.to_le_bytes().to_vec();
    body.extend(count.to_le_bytes());
    body.extend(count.to_le_bytes());
    for high in [false, true] {
        body.extend([9, 4, 0, 0, f.endpoints.len() as u8, f.class[0], f.class[1], f.class[2], 1]);
        if hid {
            body.extend([9, 0x21, 0x11, 0x01, 0, 1, 0x22, HID_REPORT_LEN as u8, 0]);
        }
        for &(address, kind, size) in f.endpoints {
            let size = if high { size } else { 64 }.to_le_bytes();
            let interval = if kind == INTERRUPT { 4 } else { 0 };
            body.extend([7, 5, address, kind, size[0], size[1], interval]);
        }
    }
    block(3, &body)
}

fn strings(label: &str) -> Vec<u8> {
    let mut body = 1u32.to_le_bytes().to_vec();
    body.extend(1u32.to_le_bytes());
    body.extend(0x0409u16.to_le_bytes());
    body.extend(label.as_bytes());
    body.push(0);
    block(2, &body)
}

#[derive(Debug, PartialEq, Eq)]
pub struct Setup {
    pub kind: u8,
    pub request: u8,
    pub value: u16,
    pub index: u16,
    pub length: u16,
}

#[derive(Debug, PartialEq, Eq)]
enum Reply {
    Data(Vec<u8>),
    /// Accept, reading what the car sends along, if anything.
    Accept,
    Stall,
}

/// Same answers as `cp_setup` in carplay_gadget.c.
fn answer(s: &Setup) -> Reply {
    let to_car = s.kind & 0x80 != 0;
    let zeros = || Reply::Data(vec![0; s.length.min(512) as usize]);
    match ((s.kind >> 5) & 3, s.request) {
        (2, 0x53) if to_car => {
            let mut d = vec![0; s.length.min(4) as usize];
            if let Some(first) = d.first_mut() {
                *first = 1;
            }
            Reply::Data(d)
        }
        (2, 0x51) if to_car => zeros(),
        (2, _) if !to_car && (s.length > 0 || matches!(s.request, 0x40 | 0x51)) => Reply::Accept,
        (0, 6) if s.kind == 0x81 && s.value >> 8 == 0x22 => {
            Reply::Data(HID_REPORT[..HID_REPORT_LEN.min(s.length as usize)].to_vec())
        }
        (1, 1) if to_car => zeros(),
        (1, 2 | 3) if to_car => Reply::Data(vec![(s.request == 3) as u8]),
        (1, _) if !to_car => Reply::Accept,
        _ => Reply::Stall,
    }
}

fn setup_of(e: &[u8]) -> Setup {
    let u16_at = |i: usize| u16::from_le_bytes([e[i], e[i + 1]]);
    Setup { kind: e[0], request: e[1], value: u16_at(2), index: u16_at(4), length: u16_at(6) }
}

fn describe(event: &str, s: &Setup) -> String {
    format!(
        "{{\"event\":\"{event}\",\"bmRequestType\":\"0x{:02x}\",\"bRequest\":\"0x{:02x}\",\"wValue\":\"0x{:04x}\",\"wIndex\":\"0x{:04x}\",\"wLength\":{}}}",
        s.kind, s.request, s.value, s.index, s.length
    )
}

/// m4-start.sh sets this when no kernel module fits.
pub fn selected() -> bool {
    std::env::var("GADGET").is_ok_and(|v| v == "ffs")
}

fn step<T>(what: &str, r: io::Result<T>) -> io::Result<T> {
    r.map_err(|e| io::Error::new(e.kind(), format!("{what}: {e}")))
}

fn put(path: &str, value: &str) -> io::Result<()> {
    step(path, fs::write(format!("{DIR}/{path}"), value))
}

fn dir(path: &str) -> io::Result<()> {
    step(path, fs::create_dir_all(format!("{DIR}/{path}")))
}

fn cstr(s: &str) -> std::ffi::CString {
    std::ffi::CString::new(s).unwrap()
}

/// Unbinds and unmounts. The ConfigFS folders stay: some Android kernels refuse to create a
/// gadget a second time before a reboot. An unbound gadget does nothing.
pub fn clean_up() {
    if !Path::new(DIR).exists() {
        return;
    }
    let udc = format!("{DIR}/UDC");
    if configfs::read_trimmed(&udc).is_ok_and(|u| !u.is_empty() && u != "none") {
        let _ = fs::write(&udc, "\n").or_else(|_| fs::write(&udc, "none"));
    }
    for f in &FUNCTIONS {
        let at = cstr(&format!("{MOUNTS}/{}", f.name));
        unsafe { libc::umount2(at.as_ptr(), libc::MNT_DETACH) };
    }
}

pub struct Gadget {
    ep0: Vec<i32>,
}

impl Gadget {
    pub fn start() -> io::Result<Gadget> {
        let udc = &configfs::nodes().ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "no USB controller"))?.udc;
        clean_up();
        let mut gadget = Gadget { ep0: Vec::new() };
        match gadget.build().and_then(|_| gadget.bind(udc)) {
            Ok(()) => Ok(gadget),
            Err(e) => {
                gadget.stop();
                Err(e)
            }
        }
    }

    fn build(&mut self) -> io::Result<()> {
        step("gadget", fs::create_dir_all(DIR))?;
        for (k, v) in [("idVendor", "0x05ac"), ("idProduct", "0x12a8"), ("bcdUSB", "0x0200"), ("bcdDevice", "0x0901")] {
            put(k, v)?;
        }
        // Without this a 5 Gbit/s port asks for SuperSpeed descriptors that no iPhone has.
        let _ = put("max_speed", "high-speed");
        dir("strings/0x409")?;
        put("strings/0x409/manufacturer", "Apple Inc.")?;
        put("strings/0x409/product", "iPhone")?;
        put("strings/0x409/serialnumber", SERIAL)?;
        for f in &FUNCTIONS {
            dir(&format!("functions/ffs.{}", f.name))?;
        }
        for (i, (label, functions)) in CONFIGS.iter().enumerate() {
            let c = format!("configs/c.{}", i + 1);
            dir(&format!("{c}/strings/0x409"))?;
            put(&format!("{c}/strings/0x409/configuration"), label)?;
            put(&format!("{c}/bmAttributes"), "0xc0")?;
            put(&format!("{c}/MaxPower"), "500")?;
            for (n, &f) in functions.iter().enumerate() {
                let link = format!("{DIR}/{c}/f{n}");
                if fs::symlink_metadata(&link).is_err() {
                    let target = format!("{DIR}/functions/ffs.{}", FUNCTIONS[f].name);
                    step(&link, std::os::unix::fs::symlink(target, &link))?;
                }
            }
        }
        for f in &FUNCTIONS {
            let at = format!("{MOUNTS}/{}", f.name);
            step(&at, fs::create_dir_all(&at))?;
            let (source, target, kind) = (cstr(f.name), cstr(&at), cstr("functionfs"));
            if unsafe { libc::mount(source.as_ptr(), target.as_ptr(), kind.as_ptr(), 0, std::ptr::null()) } != 0 {
                return step(&format!("mount {at}"), Err(io::Error::last_os_error()));
            }
            let path = cstr(&format!("{at}/ep0"));
            let fd = unsafe { libc::open(path.as_ptr(), libc::O_RDWR | libc::O_CLOEXEC) };
            if fd < 0 {
                return step("ep0", Err(io::Error::last_os_error()));
            }
            self.ep0.push(fd);
            for data in [descriptors(f), strings(f.label)] {
                if unsafe { libc::write(fd, data.as_ptr().cast(), data.len()) } != data.len() as isize {
                    return step(&format!("describe {}", f.name), Err(io::Error::last_os_error()));
                }
            }
        }
        Ok(())
    }

    /// Android may put its own gadget back while we work, so take the controller a few times.
    fn bind(&self, udc: &str) -> io::Result<()> {
        let mut last = Ok(());
        for _ in 0..5 {
            configfs::unbind_other_gadgets(NAME);
            last = put("UDC", udc);
            if last.is_ok() {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(400));
        }
        last
    }

    /// Answers the car until it asks for the role switch (true), or `stop` is set or the app is gone.
    pub fn serve(&mut self, stop: &AtomicBool, on_line: &mut dyn FnMut(&str) -> bool) -> bool {
        on_line("{\"event\":\"bound\",\"gadget\":\"functionfs\",\"ncfg\":4}");
        while !stop.load(Ordering::Relaxed) {
            let mut fds: Vec<libc::pollfd> =
                self.ep0.iter().map(|&fd| libc::pollfd { fd, events: libc::POLLIN, revents: 0 }).collect();
            if unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as _, 100) } <= 0 {
                continue;
            }
            for (i, p) in fds.iter().enumerate() {
                if p.revents & libc::POLLIN == 0 {
                    continue;
                }
                let mut buf = [0u8; 12 * 4];
                let n = unsafe { libc::read(p.fd, buf.as_mut_ptr().cast(), buf.len()) };
                for e in buf[..n.max(0) as usize].chunks_exact(12) {
                    if e[8] == 4 {
                        let s = setup_of(e);
                        reply(p.fd, &s);
                        let switch = (s.kind >> 5) & 3 == 2 && s.request == 0x51;
                        if !on_line(&describe("ctrl_req", &s)) {
                            return false;
                        }
                        if switch {
                            on_line(&describe("role_switch_req", &s));
                            return true;
                        }
                    } else {
                        const NAMES: [&str; 7] = ["bind", "unbind", "enable", "disable", "setup", "suspend", "resume"];
                        let what = NAMES.get(e[8] as usize).unwrap_or(&"unknown");
                        if !on_line(&format!("{{\"event\":\"{what}\",\"tag\":\"{}\"}}", FUNCTIONS[i].name)) {
                            return false;
                        }
                    }
                }
            }
        }
        false
    }

    pub fn stop(&mut self) {
        let udc = format!("{DIR}/UDC");
        let _ = fs::write(&udc, "\n").or_else(|_| fs::write(&udc, "none"));
        for fd in self.ep0.drain(..) {
            unsafe { libc::close(fd) };
        }
        clean_up();
    }
}

fn reply(fd: i32, s: &Setup) {
    let to_car = s.kind & 0x80 != 0;
    let mut buf = [0u8; 512];
    unsafe {
        match answer(s) {
            Reply::Data(d) => libc::write(fd, d.as_ptr().cast(), d.len()),
            Reply::Accept => libc::read(fd, buf.as_mut_ptr().cast(), (s.length as usize).min(buf.len())),
            // FunctionFS stalls when the transfer goes the wrong way.
            Reply::Stall if to_car => libc::read(fd, buf.as_mut_ptr().cast(), 0),
            Reply::Stall => libc::write(fd, buf.as_ptr().cast(), 0),
        }
    };
}

#[cfg(test)]
mod tests {
    use super::*;

    fn vendor(kind: u8, request: u8, length: u16) -> Setup {
        Setup { kind, request, value: 0, index: 0, length }
    }

    #[test]
    fn answers_what_cars_ask_an_iphone() {
        assert_eq!(answer(&vendor(0xc0, 0x53, 4)), Reply::Data(vec![1, 0, 0, 0]));
        assert_eq!(answer(&vendor(0x40, 0x51, 0)), Reply::Accept);
        assert_eq!(answer(&vendor(0x40, 0x40, 0)), Reply::Accept);
        assert_eq!(answer(&vendor(0xc0, 0x45, 2)), Reply::Stall);
        assert_eq!(answer(&vendor(0x40, 0x99, 0)), Reply::Stall);
        let report = Setup { kind: 0x81, request: 6, value: 0x2200, index: 0, length: 255 };
        assert!(matches!(answer(&report), Reply::Data(d) if d.len() == HID_REPORT_LEN && d[HID_REPORT_LEN - 1] == 0xc0));
    }

    #[test]
    fn descriptor_blocks_are_well_formed() {
        for f in &FUNCTIONS {
            let d = descriptors(f);
            assert_eq!(u32::from_le_bytes(d[4..8].try_into().unwrap()) as usize, d.len());
            let count = u32::from_le_bytes(d[12..16].try_into().unwrap());
            let (mut at, mut n) = (20, 0);
            while at < d.len() {
                at += d[at] as usize;
                n += 1;
            }
            assert_eq!((at, n), (d.len(), count * 2), "{}", f.name);
            let s = strings(f.label);
            assert_eq!(u32::from_le_bytes(s[4..8].try_into().unwrap()) as usize, s.len());
        }
    }

    #[test]
    fn events_read_like_those_of_the_module() {
        let s = setup_of(&[0x40, 0x51, 1, 0, 0, 0, 0, 0, 4, 0, 0, 0]);
        assert_eq!(describe("role_switch_req", &s),
            r#"{"event":"role_switch_req","bmRequestType":"0x40","bRequest":"0x51","wValue":"0x0001","wIndex":"0x0000","wLength":0}"#);
    }
}
