// SPDX-License-Identifier: GPL-3.0-only
//! CarBitLink 和 QDLink：USB 或 Wi-Fi 直连上的连接、控制通道、画面节奏和触摸。
//! 改写自 AA-Bridge（https://github.com/alimorgaan/AA-Bridge，Ali Morgan，GPL-3.0）。
mod adb;
mod channels;
pub mod hello;
mod pump;
mod qd;
mod qd_frames;
mod sockets;
#[cfg(test)]
mod tests;
mod touch;

use std::fs::File;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub use channels::Channels;
pub use sockets::{accepted, listening};
pub use touch::Calibration;

/// 协议需要手机一侧做的事。都在连接自己的线程上调用。
pub trait Host: Send + Sync {
    fn log(&self, line: &str);
    /// 车机的介绍，JSON 文本。
    fn client_info(&self, json: &str);
    /// 车机的蓝牙，JSON 文本；车机请手机连过去。
    fn car_bluetooth(&self, json: &str);
    /// 车机的查询（定位、网络）；None 表示只回一个空的确认。
    fn answer(&self, command: i32) -> Option<Vec<u8>>;
    /// 无线连接到达的本机地址是否属于车机的 Wi-Fi 直连。
    fn allowed(&self, local: &str) -> bool;
    fn configure(&self, c: &Capture);
    /// 车机要开始收画面，或者要一个关键帧；编码器还没有准备好时返回 false。
    fn start_video(&self) -> bool;
    fn redraw(&self);
    fn streaming(&self);
    /// 动作、下标，之后每个触点三个数：编号、x、y（画面坐标）。
    fn touch(&self, event: &[f32]);
    fn key(&self, key: i32);
    fn closed(&self, reason: &str);
}

/// 车机要的画面。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Capture { pub width: i32, pub height: i32, pub encode_width: i32, pub encode_height: i32, pub fps: i32, pub bit_rate: i32, pub extended: u8 }

#[derive(Clone, Default)]
pub struct Phone { pub brand: String, pub manufacturer: String, pub model: String, pub sdk: i32, pub short: i32, pub long: i32 }

pub struct Options { pub phone: Phone, pub multi_touch: bool, pub calibration: Calibration, pub verbose: bool }

/// 通往车机的一条数据流。
pub trait Wire: Send + Sync {
    fn id(&self) -> u32;
    fn write(&self, data: &[u8]);
    fn closed(&self) -> bool;
    /// 最早一段没发出去的数据等了多久。
    fn age(&self) -> Duration;
    fn clear(&self);
}
type Stream = Arc<dyn Wire>;

trait Transport: Send + Sync { fn stop(&self, reason: &str); }

pub struct Link { channels: Arc<Channels>, transport: Arc<dyn Transport> }

#[derive(Clone, Copy, PartialEq)]
pub enum Cable { CarBit, Qd }

impl Link {
    pub fn usb(file: File, cable: Cable, host: Arc<dyn Host>, o: Options) -> Self {
        let phone = o.phone.clone();
        let channels = Arc::new(Channels::new(host, o));
        let transport: Arc<dyn Transport> = match cable {
            Cable::CarBit => adb::Adb::start(file, channels.clone()),
            Cable::Qd => qd::Qd::start(file, channels.clone(), phone),
        };
        Self { channels, transport }
    }
    pub fn wireless(host: Arc<dyn Host>, o: Options) -> Self {
        let channels = Arc::new(Channels::new(host, o));
        Self { transport: sockets::Sockets::start(channels.clone(), &sockets::PORTS), channels }
    }
    pub fn channels(&self) -> &Channels { &self.channels }
    pub fn stop(&self, reason: &str) { self.transport.stop(reason); }
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(|e| e.into_inner()) }

/// 开一个显示优先级的线程，与安卓的 THREAD_PRIORITY_URGENT_DISPLAY 相同。
fn spawn(name: &str, body: impl FnOnce() + Send + 'static) {
    let _ = std::thread::Builder::new().name(name.into()).spawn(move || {
        // SAFETY: 只改当前线程的优先级，失败也没有影响。
        unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, -8); }
        body()
    });
}

/// 只成功一次的开关。
#[derive(Default)]
struct Once(AtomicBool);
impl Once {
    fn done(&self) -> bool { self.0.load(Ordering::SeqCst) }
    fn first(&self) -> bool { !self.0.swap(true, Ordering::SeqCst) }
}

/// 等待发送的数据，记着排队的时间。
struct Queued { at: Instant, video: bool, bytes: Vec<u8> }
impl Queued { fn new(bytes: Vec<u8>, video: bool) -> Self { Self { at: Instant::now(), video, bytes } } }

fn le32(b: &[u8], at: usize) -> i32 { i32::from_le_bytes(b[at..at + 4].try_into().unwrap()) }
fn le16(b: &[u8], at: usize) -> u16 { u16::from_le_bytes(b[at..at + 2].try_into().unwrap()) }

fn hex(b: &[u8]) -> String { b.iter().map(|x| format!("{x:02X}")).collect() }

/// 十六进制加可读字符，和应用里其他日志的写法一致。
fn dump(what: &str, b: &[u8]) -> String {
    let hex: String = b.iter().map(|x| format!("{x:02X} ")).collect();
    let text: String = b.iter().map(|&x| if (0x20..0x7f).contains(&x) { x as char } else { '.' }).collect();
    format!("{what} ({} bytes): {hex} | {text}", b.len())
}

fn json(s: &str) -> String { serde_json::to_string(s).unwrap_or_else(|_| "\"\"".into()) }
