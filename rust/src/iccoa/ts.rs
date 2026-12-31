// SPDX-License-Identifier: GPL-3.0-only
//! 把一路 H.264 和一路 AAC 封成 MPEG-2 TS，再按 RTP（类型 33）每七个 TS 包发一次。
//! PID 沿用 Wi-Fi Display 的约定：PMT 0x100、视频和 PCR 0x1011、音频 0x1100。
use rand::Rng;

const TS: usize = 188;
const PMT: u16 = 0x100;
const VIDEO: u16 = 0x1011;
const AUDIO: u16 = 0x1100;
const PER_RTP: usize = 7;
/// 显示时间比时钟晚 100 毫秒，留给车机缓冲。
const DELAY: i64 = 9000;
/// 每个包前面留两个字节给 TCP 的长度。
const PREFIX: usize = 2;
const RTP: usize = 12;

fn crc32(b: &[u8]) -> u32 { b.iter().fold(!0, |c, x| (0..8).fold(c ^ (*x as u32) << 24, |c, _| if c >> 31 != 0 { c << 1 ^ 0x04C1_1DB7 } else { c << 1 })) }

/// AAC-LC 48 kHz 立体声的 7 字节 ADTS 头。
fn adts(payload: usize) -> [u8; 7] {
    let n = payload + 7;
    [0xFF, 0xF1, 1 << 6 | 3 << 2, 2 << 6 | (n >> 11) as u8, (n >> 3) as u8, (n as u8 & 7) << 5 | 0x1F, 0xFC]
}

pub struct Muxer {
    audio: bool, ssrc: u32, sequence: u16, frames: u64, clock: u32,
    counters: [u8; 4], // PAT、PMT、视频、音频
    pes: Vec<u8>, out: Vec<u8>,
}

/// 收到的是“两字节长度 + RTP 包”；UDP 跳过前两个字节。
pub type Send<'a> = &'a mut dyn FnMut(&[u8]);

impl Muxer {
    pub fn new(audio: bool) -> Self {
        let mut r = rand::thread_rng();
        Self { audio, ssrc: r.gen(), sequence: r.gen(), frames: 0, clock: 0, counters: [0; 4], pes: Vec::new(), out: Vec::with_capacity(PREFIX + RTP + PER_RTP * TS) }
    }

    /// `parts` 合起来是一帧完整画面，关键帧前面要带参数集。
    pub fn video(&mut self, parts: &[&[u8]], pts_us: i64, key: bool, send: Send) {
        let pcr = pts_us * 90 / 1000;
        self.clock = pcr as u32;
        if key || self.frames % 30 == 0 { self.tables(send); }
        self.frames += 1;
        self.pes(VIDEO, 0xE0, parts, pcr + DELAY, Some((pcr, key)), send);
        self.flush(send);
    }

    /// 一帧不带头的 AAC。第一帧画面之前的声音丢掉，因为节目表还没发。
    pub fn audio(&mut self, aac: &[u8], pts_us: i64, send: Send) {
        if !self.audio || self.frames == 0 || aac.len() > 8000 { return; }
        self.pes(AUDIO, 0xC0, &[&adts(aac.len()), aac], pts_us * 90 / 1000 + DELAY, None, send);
        self.flush(send);
    }

    fn tables(&mut self, send: Send) {
        let pid = |p: u16| [0xE0 | (p >> 8) as u8, p as u8];
        let mut streams = [&pid(VIDEO)[..], &[0xF0, 0, 0x1B], &pid(VIDEO), &[0xF0, 0]].concat();
        if self.audio { streams.extend([&[0x0F][..], &pid(AUDIO), &[0xF0, 0]].concat()); }
        self.table(0, 0, &[&[0, 1][..], &pid(PMT)].concat(), send);
        self.table(PMT, 2, &streams, send);
    }

    fn table(&mut self, pid: u16, id: u8, body: &[u8], send: Send) {
        let mut s = vec![id, 0xB0, (body.len() + 9) as u8, 0, 1, 0xC1, 0, 0];
        s.extend_from_slice(body);
        s.extend(crc32(&s).to_be_bytes());
        self.header(pid, true, false);
        self.out.push(0);
        self.out.extend_from_slice(&s);
        self.out.resize(self.out.len() + TS - 5 - s.len(), 0xFF);
        self.packet_done(send);
    }

    fn header(&mut self, pid: u16, start: bool, adaptation: bool) {
        if self.out.is_empty() { self.out.resize(PREFIX + RTP, 0); }
        let n = &mut self.counters[match pid { 0 => 0, PMT => 1, VIDEO => 2, _ => 3 }];
        self.out.extend([0x47, (start as u8) << 6 | (pid >> 8) as u8, pid as u8, if adaptation { 0x30 } else { 0x10 } | *n]);
        *n = (*n + 1) & 15;
    }

    fn pes(&mut self, pid: u16, stream: u8, parts: &[&[u8]], pts: i64, pcr: Option<(i64, bool)>, send: Send) {
        let mut pes = std::mem::take(&mut self.pes);
        pes.clear();
        // 长度写 0 只允许用在视频上；音频写真实长度。
        let len = if pcr.is_some() { 0 } else { 8 + parts.iter().map(|p| p.len()).sum::<usize>() };
        let v = pts & 0x1_FFFF_FFFF;
        pes.extend([0, 0, 1, stream, (len >> 8) as u8, len as u8, 0x80, 0x80, 5,
            0x21 | (v >> 29) as u8 & 0x0E, (v >> 22) as u8, (v >> 14) as u8 | 1, (v >> 7) as u8, (v << 1) as u8 | 1]);
        for p in parts { pes.extend_from_slice(p); }
        let mut at = 0;
        while at < pes.len() {
            let left = pes.len() - at;
            let clock = pcr.filter(|_| at == 0);
            let mut field = if clock.is_some() { 8 } else { 0 };
            // 最后一包用填充字节补满。
            field += (TS - 4 - field).saturating_sub(left);
            self.header(pid, at == 0, field > 0);
            let end = self.out.len() + field;
            if field > 0 { self.out.push((field - 1) as u8); }
            if let Some((c, key)) = clock {
                let c = c & 0x1_FFFF_FFFF;
                self.out.extend([if key { 0x50 } else { 0x10 }, (c >> 25) as u8, (c >> 17) as u8, (c >> 9) as u8, (c >> 1) as u8, (c << 7) as u8 | 0x7E, 0]);
            } else if field > 1 { self.out.push(0); }
            self.out.resize(end, 0xFF);
            let n = TS - 4 - field;
            self.out.extend_from_slice(&pes[at..at + n]);
            at += n;
            self.packet_done(send);
        }
        self.pes = pes;
    }

    fn packet_done(&mut self, send: Send) { if self.out.len() == PREFIX + RTP + PER_RTP * TS { self.flush(send); } }

    fn flush(&mut self, send: Send) {
        if self.out.is_empty() { return; }
        let len = (self.out.len() - PREFIX) as u16;
        let o = &mut self.out;
        o[..2].copy_from_slice(&len.to_be_bytes());
        o[2..4].copy_from_slice(&[0x80, 33]);
        o[4..6].copy_from_slice(&self.sequence.to_be_bytes());
        o[6..10].copy_from_slice(&self.clock.to_be_bytes());
        o[10..14].copy_from_slice(&self.ssrc.to_be_bytes());
        self.sequence = self.sequence.wrapping_add(1);
        send(o);
        o.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packets(m: &mut Muxer, f: impl Fn(&mut Muxer, Send)) -> Vec<Vec<u8>> {
        let mut out = Vec::new();
        let mut last = None::<u16>;
        f(m, &mut |d| {
            assert_eq!(u16::from_be_bytes([d[0], d[1]]) as usize, d.len() - 2);
            let d = &d[2..];
            assert_eq!(d[..2], [0x80, 33]);
            let seq = u16::from_be_bytes([d[2], d[3]]);
            if let Some(l) = last { assert_eq!(seq, l.wrapping_add(1)); }
            last = Some(seq);
            assert!((d.len() - 12) % TS == 0 && (1..=7).contains(&((d.len() - 12) / TS)));
            for p in d[12..].chunks(TS) { assert_eq!(p[0], 0x47); out.push(p.to_vec()); }
        });
        out
    }
    fn pid(p: &[u8]) -> u16 { (p[1] as u16 & 0x1F) << 8 | p[2] as u16 }
    fn payload(p: &[u8]) -> &[u8] { if p[3] & 0x20 != 0 { &p[5 + p[4] as usize..] } else { &p[4..] } }

    #[test]
    fn every_size_survives_with_tables_clock_and_counters() {
        assert_eq!(crc32(b"123456789"), 0x0376_E6E7); // CRC-32/MPEG-2 的标准校验值
        for size in (1..600).chain([5000, 200_000]) {
            let au: Vec<u8> = (0..size).map(|i| (i * 7) as u8).collect();
            let mut m = Muxer::new(false);
            let p = packets(&mut m, |m, s| m.video(&[&au[..size / 3], &au[size / 3..]], 1_000_000, true, s));
            assert_eq!((pid(&p[0]), pid(&p[1])), (0, PMT));
            for t in &p[..2] { assert_eq!(crc32(&t[5..8 + t[7] as usize]), 0, "带校验一起算应为 0"); }
            let v = &p[2..];
            assert!(v.iter().enumerate().all(|(i, p)| pid(p) == VIDEO && p[3] & 15 == i as u8 & 15 && (p[1] & 0x40 != 0) == (i == 0)));
            assert_eq!(v[0][5] & 0x50, 0x50);
            let base = (v[0][6] as i64) << 25 | (v[0][7] as i64) << 17 | (v[0][8] as i64) << 9 | (v[0][9] as i64) << 1 | (v[0][10] >> 7) as i64;
            assert_eq!(base, 90_000);
            let es: Vec<u8> = v.iter().flat_map(|p| payload(p).to_vec()).collect();
            assert_eq!(es[..4], [0, 0, 1, 0xE0]);
            let pts = (es[9] as i64 >> 1 & 7) << 30 | (es[10] as i64) << 22 | (es[11] as i64 >> 1) << 15 | (es[12] as i64) << 7 | es[13] as i64 >> 1;
            assert_eq!(pts, 99_000);
            assert_eq!(es[14..], au[..], "{size}");
        }
    }

    #[test]
    fn audio_follows_the_first_picture_with_a_real_length() {
        let mut m = Muxer::new(true);
        assert!(packets(&mut m, |m, s| m.audio(&[9; 300], 0, s)).is_empty());
        assert_eq!(packets(&mut m, |m, s| m.video(&[&[0, 0, 0, 1, 0x65, 1]], 0, true, s)).len(), 3);
        let p = packets(&mut m, |m, s| m.audio(&[9; 300], 20_000, s));
        assert!(p.iter().all(|p| pid(p) == AUDIO));
        let es: Vec<u8> = p.iter().flat_map(|p| payload(p).to_vec()).collect();
        assert_eq!((&es[..4], u16::from_be_bytes([es[4], es[5]])), (&[0, 0, 1, 0xC0][..], 8 + 307));
        assert_eq!(es[14..21], [0xFF, 0xF1, 0x4C, 0x80, 0x26, 0x7F, 0xFC], "48 kHz 立体声 AAC-LC，长度 307");
        assert_eq!(es[21..], [9; 300]);
        assert!(packets(&mut Muxer::new(false), |m, s| m.audio(&[1], 0, s)).is_empty());
    }
}
