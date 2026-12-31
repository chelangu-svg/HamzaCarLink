// SPDX-License-Identifier: GPL-3.0-only
//! 送往车机的一路媒体：配置、开始和停止、按车机的确认控制节奏。
use super::Out;
use crate::proto::{Reader, Writer};
use std::time::{Duration, Instant};

pub const DATA: u16 = 0;
pub const CODEC_CONFIG: u16 = 1;
pub const SETUP: u16 = 0x8000;
pub const START: u16 = 0x8001;
pub const STOP: u16 = 0x8002;
pub const CONFIG: u16 = 0x8003;
pub const ACK: u16 = 0x8004;

/// 一次确认最多覆盖多少条，再多就不可信。
const MAX_ACKED: i32 = 4096;
/// 从不确认的车机，超出窗口这么多条以后不再等它。
const ACKLESS_AFTER: i32 = 16;

pub struct Sink {
    pub channel: u8,
    pub priority: u8,
    pub ready: bool,
    pub max_unacked: i32,
    pub started: bool,
    pub indices: Vec<i32>,
    next: i32,
    session: i32,
    previous: i32,
    /// 车机用当前编号确认过。在那之前不核对编号：有的车机一直填别的编号，或者不填。
    echoed: bool,
    previous_echoed: bool,
    pub unacked: i32,
    /// 不再等确认；车机之后又开始确认时恢复。
    pub ackless: bool,
    since_ack: i32,
    ack_seen: bool,
    last_ack: Instant,
    pub sent: u32,
    pub acks: u32,
    pub longest_wait: Duration,
    /// 确认过的车机，窗口满了这么久没有新的确认才算卡住。缓冲满时晚一点确认是它减速的方式，不能算。
    pub stall: Duration,
}

impl Sink {
    pub fn new(channel: u8, priority: u8, stall: Duration) -> Self {
        Self { channel, priority, stall, ready: false, max_unacked: 1, started: false, indices: vec![], next: 0, session: 0, previous: -1, echoed: false, previous_echoed: false,
            unacked: 0, ackless: false, since_ack: 0, ack_seen: false, last_ack: Instant::now(), sent: 0, acks: 0, longest_wait: Duration::ZERO }
    }

    pub fn config(&mut self, body: &[u8]) {
        let c = Reader::parse(body);
        self.max_unacked = c.int(2).filter(|&n| n > 0).unwrap_or(1);
        self.indices = c.ints(3);
        self.ready = c.int(1) == Some(2);
    }

    pub fn start(&mut self, index: usize, out: &mut Out) {
        self.session = self.next;
        (self.echoed, self.unacked, self.since_ack, self.last_ack) = (false, 0, 0, Instant::now());
        (self.sent, self.acks, self.longest_wait) = (0, 0, Duration::ZERO);
        self.started = true;
        out.send(self.channel, START, &Writer::new().varint(1, self.session as i64).varint(2, index as i64).build(), self.priority);
    }

    pub fn stop(&mut self, out: &mut Out) {
        if !self.started { return; }
        self.started = false;
        (self.previous, self.previous_echoed) = (self.session, self.echoed);
        self.next += 1;
        out.send(self.channel, STOP, &[], self.priority);
    }

    /// 返回这条确认是否算数。
    pub fn ack(&mut self, body: &[u8]) -> bool {
        let a = Reader::parse(body);
        let now = Instant::now();
        let waited = now - std::mem::replace(&mut self.last_ack, now); // 不算数的确认也说明连接还活着
        // 有的车机只保留编号的低 8 位。
        let same = |s: i32| a.int(1).unwrap_or(0) & 255 == s & 255;
        if self.started && same(self.session) { self.echoed = true; }
        let (checked, expected) = if self.started { (self.echoed, self.session) } else { (self.previous_echoed, self.previous) };
        if checked && !same(expected) { return false; }
        // 有接收时间时每个时间算一条，否则看数量；都没有就算一条。
        let n = match a.ints(3).len() { 0 => a.int(2).filter(|&n| n > 0).unwrap_or(1), n => n as i32 };
        if n > MAX_ACKED { return false; }
        if self.unacked > 0 { self.longest_wait = self.longest_wait.max(waited); }
        (self.since_ack, self.ack_seen) = (0, true);
        self.acks += 1;
        if self.ackless { self.ackless = false; self.unacked = 0; }
        self.unacked = (self.unacked - n).max(0);
        true
    }

    pub fn can_send(&self) -> bool { self.ackless || self.unacked < self.max_unacked }

    /// 从 `since` 起窗口一直是满的，并且这么久没有确认。
    pub fn stalled(&self, since: Instant) -> bool { since.elapsed().min(self.last_ack.elapsed()) >= self.stall }

    pub fn stop_waiting(&mut self) { self.ackless = true; self.unacked = 0; }

    /// 记一次尝试（发出或丢弃）。很久没有确认时不再等，否则窗口满了以后声音会一直断着。
    pub fn attempt(&mut self) {
        if self.ackless { return; }
        self.since_ack += 1;
        if self.since_ack > 2 * self.max_unacked + ACKLESS_AFTER && (!self.ack_seen || self.last_ack.elapsed() >= self.stall) { self.stop_waiting(); }
    }

    /// `plain` 由 [packet] 生成。
    pub fn data(&mut self, plain: Vec<u8>, out: &mut Out) {
        self.unacked += 1;
        self.sent += 1;
        self.attempt();
        if self.ackless { self.unacked = 0; }
        out.plain(self.channel, plain, self.priority);
    }

    pub fn close(&mut self) { self.ready = false; self.started = false; }
}

/// 编号、8 字节时间（微秒）、数据。
pub fn packet(micros: u64, data: &[u8]) -> Vec<u8> { [&DATA.to_be_bytes()[..], &micros.to_be_bytes(), data].concat() }
