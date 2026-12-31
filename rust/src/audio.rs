// SPDX-License-Identifier: GPL-3.0-only
//! 16 位 PCM 的换算和混音。
use std::collections::VecDeque;
use std::time::Instant;

/// 流式换采样率（线性插值，跨数据块连续）和单双声道。
pub struct Resampler { from: (i32, usize), to: (i32, usize), position: f64, last: [i16; 2] }

impl Resampler {
    pub fn new(from_rate: i32, from_channels: i32, to_rate: i32, to_channels: i32) -> Self {
        Self { from: (from_rate.max(1), from_channels.clamp(1, 2) as usize), to: (to_rate.max(1), to_channels.clamp(1, 2) as usize), position: 0.0, last: [0; 2] }
    }
    /// 把换算后的采样追加到 `out`。
    pub fn convert(&mut self, pcm: &[u8], out: &mut VecDeque<i16>) {
        let ch = self.from.1;
        let frames = pcm.len() / 2 / ch;
        let at = |i: usize| i16::from_le_bytes([pcm[2 * i], pcm[2 * i + 1]]);
        if self.from == self.to { out.extend((0..frames * ch).map(at)); return; }
        if frames == 0 { return; }
        let last = self.last;
        // -1 表示上一块的最后一帧。
        let sample = |frame: i64, c: usize| if frame < 0 { last[c] } else { at(frame as usize * ch + c.min(ch - 1)) } as f64;
        let step = self.from.0 as f64 / self.to.0 as f64;
        let count = (((frames as f64 - 1.0 - self.position) / step).ceil()).max(0.0) as usize;
        for n in 0..count {
            let p = self.position + n as f64 * step;
            let i = p.floor() as i64;
            let v = |c| { let a = sample(i, c); a + (sample(i + 1, c) - a) * (p - i as f64) };
            let (l, r) = (v(0), v(1));
            let mut put = |v: f64| out.push_back((v + 0.5).floor() as i16);
            if self.to.1 == 1 { put((l + r) / 2.0); } else { put(l); put(r); }
        }
        self.position += count as f64 * step - frames as f64;
        self.last = [sample(frames as i64 - 1, 0) as i16, sample(frames as i64 - 1, 1) as i16];
    }
}

pub const LANES: usize = 3;
const RATE: i32 = 48_000;
/// 48 kHz 立体声每毫秒的采样数。
const PER_MS: usize = 96;
const SLICE: usize = 20 * PER_MS;
const PRIME: usize = 60 * PER_MS;
/// 每一路最多积压这么多，超过丢最旧的，延迟不会越积越大。
const MAX: usize = 400 * PER_MS;

#[derive(Default)]
struct Lane { data: VecDeque<i16>, primed: bool, from: Option<(i32, i32)>, convert: Option<Resampler> }

/// 音乐、导航、语音混成一路 48 kHz 立体声，按真实时间匀速取出，没有声音时是静音。
#[derive(Default)]
pub struct Mixer { lanes: [Lane; LANES], started: Option<u64>, produced: u64 }

/// 编号与 `CarLifeListener` 的声音事件一致：0 开始 1 数据 2 结束 3 暂停 4 继续。
pub enum Kind { Init(i32, i32), Data, Stop, Pause, Resume }

impl Mixer {
    pub fn offer(&mut self, lane: usize, kind: Kind, pcm: &[u8]) {
        let Some(l) = self.lanes.get_mut(lane) else { return };
        match kind {
            Kind::Init(rate, ch) => if l.from != Some((rate, ch)) { l.from = Some((rate, ch)); l.convert = Some(Resampler::new(rate, ch, RATE, 2)); },
            Kind::Data => {
                let Some(c) = &mut l.convert else { return };
                c.convert(pcm, &mut l.data);
                let extra = l.data.len().saturating_sub(MAX);
                l.data.drain(..extra + extra % 2);
                l.primed |= l.data.len() >= PRIME;
            }
            Kind::Pause => { l.data.clear(); l.primed = false; }
            Kind::Stop => l.primed |= !l.data.is_empty(), // 很短的提示音也要放完
            Kind::Resume => {}
        }
    }

    /// 填满一个 20 毫秒的时间片，返回字节数；还没到时间返回 0。`now` 是任意起点的纳秒。
    pub fn read(&mut self, out: &mut [u8], now: u64) -> usize {
        let start = *self.started.get_or_insert(now);
        let due = now.saturating_sub(start) / 1_000_000 * PER_MS as u64;
        // 被系统暂停过一阵，从现在重新计时，不补发。
        if due > self.produced + 1000 * PER_MS as u64 { self.started = Some(now); self.produced = 0; return 0; }
        if due < self.produced + SLICE as u64 || out.len() < SLICE * 2 { return 0; }
        let mut mix = [0i32; SLICE];
        for l in self.lanes.iter_mut().filter(|l| l.primed) {
            let n = l.data.len().min(SLICE);
            for (m, v) in mix.iter_mut().zip(l.data.drain(..n)) { *m += v as i32; }
            l.primed = n == SLICE;
        }
        for (o, v) in out.chunks_exact_mut(2).zip(mix) { o.copy_from_slice(&(v.clamp(-32768, 32767) as i16).to_le_bytes()); }
        self.produced += SLICE as u64;
        SLICE * 2
    }
}

pub fn now(start: Instant) -> u64 { start.elapsed().as_nanos() as u64 }

#[cfg(test)]
mod tests {
    use super::*;

    fn pcm(ms: usize, v: i16) -> Vec<u8> { v.to_le_bytes().repeat(ms * PER_MS) }
    fn first(b: &[u8]) -> i16 { i16::from_le_bytes([b[0], b[1]]) }
    const MS20: u64 = 20_000_000;

    #[test]
    fn chunks_join_without_a_seam() {
        // 44.1 kHz 单声道的斜坡，切成长短不一的块，结果应当和一次换算完全一样。
        let ramp: Vec<u8> = (0..4410i32).flat_map(|i| ((i * 7 % 30000) as i16).to_le_bytes()).collect();
        let (mut whole, mut parts) = (VecDeque::new(), VecDeque::new());
        Resampler::new(44100, 1, 48000, 2).convert(&ramp, &mut whole);
        let mut r = Resampler::new(44100, 1, 48000, 2);
        let mut at = 0;
        for n in [2, 6, 200, 1024, 3000].into_iter().cycle() { let end = (at + n).min(ramp.len()); r.convert(&ramp[at..end], &mut parts); at = end; if at == ramp.len() { break; } }
        assert!(whole.len().abs_diff(9600) <= 4 && parts.len() == whole.len());
        assert!(whole.iter().zip(&parts).all(|(a, b)| (*a as i32 - *b as i32).abs() <= 1));
        assert!(whole.iter().step_by(2).eq(whole.iter().skip(1).step_by(2)));
        let mut mono = VecDeque::new();
        Resampler::new(48000, 2, 48000, 1).convert(&[100i16.to_le_bytes(), 300i16.to_le_bytes()].concat().repeat(10), &mut mono);
        assert!(mono.iter().all(|v| *v == 200) && mono.len() >= 9);
    }

    #[test]
    fn lanes_mix_at_a_steady_pace() {
        let (mut m, mut out, mut t) = (Mixer::default(), vec![0; SLICE * 2], 1);
        assert_eq!(m.read(&mut out, t), 0);
        t += MS20;
        assert_eq!((m.read(&mut out, t), first(&out)), (out.len(), 0));
        assert_eq!(m.read(&mut out, t), 0, "不能提前");
        for (lane, v) in [(0, 1000), (1, 500)] { m.offer(lane, Kind::Init(48000, 2), &[]); m.offer(lane, Kind::Data, &pcm(100, v)); }
        t += MS20; m.read(&mut out, t); assert_eq!(first(&out), 1500);
        m.offer(0, Kind::Pause, &[]);
        t += MS20; m.read(&mut out, t); assert_eq!(first(&out), 500);
        t += 5_000_000_000;
        assert_eq!((m.read(&mut out, t), m.read(&mut out, t)), (0, 0), "停顿后不补发");
    }

    #[test]
    fn loud_is_clipped_old_is_dropped_short_is_played() {
        let (mut m, mut out) = (Mixer::default(), vec![0; SLICE * 2]);
        m.read(&mut out, 0);
        for lane in [0, 2] { m.offer(lane, Kind::Init(48000, 2), &[]); for i in 0..10 { m.offer(lane, Kind::Data, &pcm(100, if i < 6 { 1 } else { 30000 })); } }
        m.read(&mut out, MS20); assert_eq!(first(&out), 32767);
        m.offer(0, Kind::Pause, &[]); m.offer(2, Kind::Pause, &[]);
        m.offer(1, Kind::Init(48000, 2), &[]); m.offer(1, Kind::Data, &pcm(30, 7));
        m.read(&mut out, 2 * MS20); assert_eq!(first(&out), 0, "攒够 60 毫秒才开始放");
        m.offer(1, Kind::Stop, &[]);
        m.read(&mut out, 3 * MS20); assert_eq!(first(&out), 7);
        m.offer(9, Kind::Data, &[]);
    }
}
