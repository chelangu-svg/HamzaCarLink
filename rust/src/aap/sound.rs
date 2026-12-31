// SPDX-License-Identifier: GPL-3.0-only
//! 把车联的声音经数据线送进车机。Android Auto 连上后，不少车会断开手机的蓝牙音乐，再走蓝牙就没声音了。
//! 音乐用媒体通道，导航和语音助手用导航通道。
use super::sink::{packet, Sink};
use super::*;
use crate::audio::{Kind as Sound, Resampler};

const AUDIO_CHUNK: usize = 4096;
/// 停了一小会儿才关闭通道，让车机恢复自己的声音；歌曲之间的空隙不算停。
const IDLE: Duration = Duration::from_millis(1500);
/// 车机常常攒几条再一起确认，允许超出窗口一点。
const SLACK: i32 = 4;
const MAX_WAITING: usize = 48;
const GAIN: [i64; 2] = [1, 3];
const RELEASE: i64 = 4;

pub struct Audio { pub sink: Sink, configs: Vec<(i32, i32)>, music: bool, newer: bool }

impl Audio {
    pub fn new(sink: Sink, configs: Vec<Proto>, music: bool, newer: bool) -> Self {
        Self { sink, music, newer, configs: configs.iter().map(|c| (c.int(1).unwrap_or(48_000), c.int(3).unwrap_or(1))).collect() }
    }
    /// 车机点名的格式优先；否则音乐用 48k 立体声，其他用 48k 或 16k 单声道，都没有就用第一种。
    fn choice(&self) -> usize {
        if let Some(&i) = self.sink.indices.first() { if (0..self.configs.len() as i32).contains(&i) { return i as usize; } }
        let find = |rate, stereo| self.configs.iter().position(|c| c.0 == rate && (c.1 == 2) == stereo);
        if self.music { find(48_000, true) } else { find(48_000, false).filter(|_| self.newer).or(find(16_000, false)) }.unwrap_or(0)
    }
    fn has_room(&self) -> bool { self.sink.ackless || self.sink.unacked < self.sink.max_unacked + SLACK }
}

#[derive(Default)]
pub struct Lane { queue: Mutex<(bool, VecDeque<(usize, Sound, Vec<u8>)>)>, more: Condvar }
impl Lane {
    pub fn wake(&self) { drop(lock(&self.queue)); self.more.notify_all(); }
}

impl Session {
    /// `lane`：0 音乐 1 导航 2 语音。返回 false 表示车机没有合适的通道，由手机自己播放。
    pub fn sound(&self, lane: usize, kind: Sound, pcm: &[u8]) -> bool {
        let to = {
            let s = lock(&self.state);
            let to = if lane == 0 || s.audio[1].is_none() { 0 } else { 1 };
            if !s.audio[to].as_ref().is_some_and(|a| a.sink.ready) { return false; }
            to
        };
        if self.ended() { return true; }
        let mut q = lock(&self.lanes[to].queue);
        q.1.push_back((lane, kind, pcm.to_vec()));
        // 太慢时丢最旧的声音，格式说明要留着。
        if q.1.len() > MAX_WAITING { if let Some(i) = q.1.iter().position(|x| matches!(x.1, Sound::Data)) { q.1.remove(i); } }
        self.lanes[to].more.notify_one();
        if !std::mem::replace(&mut q.0, true) {
            if let Some(s) = self.me.upgrade() { spawn(["aap-music", "aap-guidance"][to], move || s.play_loop(to)); }
        }
        true
    }

    fn play_loop(&self, to: usize) {
        let mut formats = [None; 3];
        let mut convert: Option<((i32, i32), (i32, i32), Resampler)> = None;
        let mut muted: Option<(Instant, bool)> = None;
        let mut out = VecDeque::new();
        loop {
            let next = {
                let q = lock(&self.lanes[to].queue);
                let mut q = self.lanes[to].more.wait_timeout_while(q, IDLE, |q| q.1.is_empty() && !self.ended()).unwrap_or_else(|e| e.into_inner()).0;
                if self.ended() { return; }
                q.1.pop_front()
            };
            let Some((lane, kind, pcm)) = next else { self.silence(to); continue };
            match kind { Sound::Init(rate, channels) => formats[lane.min(2)] = Some((rate, channels)), Sound::Data => {} _ => continue }
            let (false, Some(from)) = (pcm.is_empty(), formats[lane.min(2)]) else { continue };
            // 每半秒问一次。
            let quiet = match muted {
                Some((at, m)) if at.elapsed() < Duration::from_millis(500) => m,
                old => {
                    let m = self.host.muted(lane == 0);
                    if m != old.is_some_and(|o| o.1) { self.host.log(&format!("car audio {to} {}", if m { "muted" } else { "playing" })); }
                    muted = Some((Instant::now(), m));
                    m
                }
            };
            if quiet { self.silence(to); continue; }
            let Some(format) = self.change(|s, out| {
                let a = s.audio[to].as_mut().filter(|a| a.sink.ready)?;
                let i = a.choice();
                let format = a.configs[i];
                if !a.sink.started {
                    out.send(0, AUDIO_FOCUS_REQUEST, &Writer::new().varint(1, GAIN[to]).build(), CONTROL);
                    a.sink.start(i, out);
                    out.log(format!("car audio {to} {from:?} -> {format:?}"));
                }
                Some(format)
            }) else { continue };
            if !convert.as_ref().is_some_and(|c| (c.0, c.1) == (from, format)) { convert = Some((from, format, Resampler::new(from.0, from.1, format.0, format.1))); }
            if let Some(c) = &mut convert { c.2.convert(&pcm, &mut out); }
            let bytes: Vec<u8> = out.drain(..).flat_map(i16::to_le_bytes).collect();
            for part in bytes.chunks(AUDIO_CHUNK) { self.send_pcm(to, part); }
        }
    }

    /// 最多等 200 毫秒，车机还没有空位就丢掉这一段：声音必须跟上时间。
    fn send_pcm(&self, to: usize, pcm: &[u8]) {
        for wait in 0..=40 {
            let done = self.change(|s, out| {
                let Some(a) = s.audio[to].as_mut().filter(|a| a.sink.started) else { return true };
                if a.has_room() { a.sink.data(packet(micros(), pcm), out); return true; }
                if wait == 40 { a.sink.attempt(); }
                wait == 40
            });
            if done || self.ended() { return; }
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    fn silence(&self, to: usize) {
        self.change(|s, out| {
            let Some(a) = s.audio[to].as_mut().filter(|a| a.sink.started) else { return };
            a.sink.stop(out);
            // 跟在停止后面，不能抢到还没发完的声音前面。
            out.send(0, AUDIO_FOCUS_REQUEST, &Writer::new().varint(1, RELEASE).build(), AUDIO);
            out.log(format!("car audio {to} stopped"));
        });
    }
}

/// 媒体时间，微秒，从第一次调用算起。
pub fn micros() -> u64 {
    static START: std::sync::OnceLock<Instant> = std::sync::OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_micros() as u64 + 1
}
