// SPDX-License-Identifier: GPL-3.0-only

/// 把视频通道的字节流重组成完整的帧（Annex-B）。视频包的边界不等于帧边界，一帧可能分在几个包里，
/// 一个包里也可能有几帧。这里按 H.264 起始码切 NAL，再按切片头判断帧边界。
#[derive(Default)]
pub struct Assembler {
    buf: Vec<u8>,
    /// 当前 NAL 的起始码位置。
    nal: Option<usize>,
    scan: usize,
    unit: Vec<u8>,
    vcl: bool, idr: bool, has_sps: bool, has_pps: bool,
    sps: Option<Vec<u8>>,
    pps: Option<Vec<u8>>,
    /// 码流里写的实际画面尺寸，变化时更新。
    pub size: Option<(u32, u32)>,
}

const MAX_BUFFER: usize = 4 * 1024 * 1024;

fn code_len(b: &[u8]) -> usize { if b[2] == 1 { 3 } else { 4 } }

/// 切片头第一个字段 first_mb_in_slice 用 ue(v) 编码，值为 0 时最高位是 1。
fn starts_new_unit(kind: u8, next: u8) -> bool {
    match kind { 6..=9 => true, 1 | 5 => next & 0x80 != 0, _ => false }
}

impl Assembler {
    /// `out` 收到一帧完整画面；第二个参数为真时必定自带 SPS/PPS，可以直接拿去初始化解码器。
    pub fn feed(&mut self, data: &[u8], out: &mut dyn FnMut(&[u8], bool)) {
        if self.buf.len() + data.len() > MAX_BUFFER {
            // 正常码流的单个 NAL 不会这么大，说明已经失步，从头再找起始码。
            self.buf.clear(); self.nal = None; self.scan = 0;
            self.clear_unit();
            if data.len() > MAX_BUFFER { return; }
        }
        self.buf.extend_from_slice(data);
        self.split(out);
        // 后一帧的头已经到了，上一帧就完整了，不必等后一帧收完。
        if let (Some(n), true) = (self.nal, self.vcl) {
            let h = n + code_len(&self.buf[n..]);
            if h + 1 < self.buf.len() && starts_new_unit(self.buf[h] & 0x1F, self.buf[h + 1]) { self.emit(out); }
        }
    }

    pub fn has_pending(&self) -> bool { self.nal.is_some_and(|n| self.buf.len() - n > code_len(&self.buf[n..])) }

    /// 画面静止时最后一帧后面没有数据，超时后由调用方催一次，避免一直慢一帧。
    pub fn flush(&mut self, out: &mut dyn FnMut(&[u8], bool)) {
        if !self.has_pending() { return; }
        let buf = std::mem::take(&mut self.buf);
        self.on_nal(&buf[self.nal.unwrap_or(0)..], out);
        self.buf = buf;
        self.buf.clear(); self.nal = None; self.scan = 0;
        self.emit(out);
    }

    fn split(&mut self, out: &mut dyn FnMut(&[u8], bool)) {
        let mut buf = std::mem::take(&mut self.buf);
        let len = buf.len();
        let mut i = self.scan;
        while i + 3 <= len {
            if buf[i + 2] > 1 { i += 3; continue; }
            if buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 1 {
                // 四字节起始码前面的那个 0 属于起始码，不属于上一个 NAL。
                let start = if i > self.nal.unwrap_or(0) && buf[i - 1] == 0 { i - 1 } else { i };
                if let Some(n) = self.nal { if start > n { self.on_nal(&buf[n..start], out); } }
                self.nal = Some(start);
                i += 3;
            } else { i += 1; }
        }
        self.scan = i.min(len.saturating_sub(2));
        if let Some(n) = self.nal {
            if n > 0 { buf.drain(..n); self.scan = self.scan.saturating_sub(n); self.nal = Some(0); }
            self.scan = self.scan.max(code_len(&buf));
        }
        self.buf = buf;
    }

    fn on_nal(&mut self, nal: &[u8], out: &mut dyn FnMut(&[u8], bool)) {
        let h = code_len(nal);
        if nal.len() <= h { return; }
        let kind = nal[h] & 0x1F;
        if self.vcl && starts_new_unit(kind, nal.get(h + 1).copied().unwrap_or(0)) { self.emit(out); }
        match kind {
            7 => {
                if self.sps.as_deref() != Some(nal) {
                    // 换了 SPS，旧 PPS 就不能再配着用。
                    self.pps = None;
                    if let Some(s) = sps_size(&nal[h + 1..]) { self.size = Some(s); }
                    self.sps = Some(nal.to_vec());
                }
                self.has_sps = true;
            }
            8 => { self.pps = Some(nal.to_vec()); self.has_pps = true; }
            5 => { self.vcl = true; self.idr = true; }
            1 => self.vcl = true,
            _ => {}
        }
        self.unit.extend_from_slice(nal);
    }

    fn emit(&mut self, out: &mut dyn FnMut(&[u8], bool)) {
        if !self.vcl { return; }
        if self.idr && !(self.has_sps && self.has_pps) {
            if let (Some(s), Some(p)) = (&self.sps, &self.pps) { out(&[&s[..], p, &self.unit].concat(), true); }
        } else { out(&self.unit, self.idr); }
        self.clear_unit();
    }

    fn clear_unit(&mut self) {
        self.unit.clear();
        (self.vcl, self.idr, self.has_sps, self.has_pps) = (false, false, false, false);
    }
}

struct Bits<'a> { b: &'a [u8], pos: usize }

impl Bits<'_> {
    fn u(&mut self, n: u32) -> Option<u32> {
        let mut v = 0;
        for _ in 0..n {
            v = v << 1 | (*self.b.get(self.pos >> 3)? >> (7 - (self.pos & 7)) & 1) as u32;
            self.pos += 1;
        }
        Some(v)
    }
    fn ue(&mut self) -> Option<u32> {
        let mut zeros = 0;
        while self.u(1)? == 0 { zeros += 1; if zeros > 31 { return None; } }
        ((1u32 << zeros) - 1).checked_add(self.u(zeros)?)
    }
    fn se(&mut self) -> Option<i32> { self.ue().map(|v| if v & 1 == 1 { (v / 2) as i32 + 1 } else { -((v / 2) as i32) }) }
}

/// 从 SPS（不含 NAL 头字节）读实际画面尺寸。
fn sps_size(nal: &[u8]) -> Option<(u32, u32)> {
    let mut raw = Vec::with_capacity(nal.len());
    let mut zeros = 0;
    for &v in nal {
        if zeros >= 2 && v == 3 { zeros = 0; continue; }
        zeros = if v == 0 { zeros + 1 } else { 0 };
        raw.push(v);
    }
    let r = &mut Bits { b: &raw, pos: 0 };
    let profile = r.u(8)?;
    r.u(16)?;
    r.ue()?;
    let mut chroma = 1;
    if [100, 110, 122, 244, 44, 83, 86, 118, 128].contains(&profile) {
        chroma = r.ue()?;
        if chroma == 3 { r.u(1)?; }
        r.ue()?; r.ue()?; r.u(1)?;
        if r.u(1)? == 1 {
            for i in 0..if chroma != 3 { 8 } else { 12 } {
                if r.u(1)? == 0 { continue; }
                let (mut last, mut next) = (8i32, 8i32);
                for _ in 0..if i < 6 { 16 } else { 64 } {
                    if next != 0 { next = last.wrapping_add(r.se()?).rem_euclid(256); }
                    if next != 0 { last = next; }
                }
            }
        }
    }
    r.ue()?;
    match r.ue()? {
        0 => { r.ue()?; }
        1 => { r.u(1)?; r.se()?; r.se()?; for _ in 0..r.ue()? { r.se()?; } }
        _ => {}
    }
    r.ue()?; r.u(1)?;
    let mb_w = r.ue()? as i64 + 1;
    let map_h = r.ue()? as i64 + 1;
    let fields = 2 - r.u(1)? as i64;
    if fields == 2 { r.u(1)?; }
    r.u(1)?;
    let (mut w, mut h) = (mb_w * 16, fields * map_h * 16);
    if r.u(1)? == 1 {
        let x = if chroma == 0 || chroma == 3 { 1 } else { 2 };
        let y = if chroma == 1 { 2 } else { 1 } * fields;
        let (l, right, t, b) = (r.ue()? as i64, r.ue()? as i64, r.ue()? as i64, r.ue()? as i64);
        w -= (l + right) * x;
        h -= (t + b) * y;
    }
    ((16..=8192).contains(&w) && (16..=8192).contains(&h)).then_some((w as u32, h as u32))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 1280x720 Baseline 的 SPS。
    const SPS: &[u8] = &[0, 0, 0, 1, 0x67, 0x42, 0xC0, 0x1F, 0xD9, 0x00, 0x50, 0x05, 0xBB, 0x01, 0x10, 0x00, 0x00, 0x03, 0x00, 0x10, 0x00, 0x00, 0x03, 0x03, 0xC0, 0xF1, 0x83, 0x24, 0x80];
    const PPS: &[u8] = &[0, 0, 0, 1, 0x68, 0xCB, 0x83, 0xCB, 0x20];
    fn idr(t: u8) -> Vec<u8> { vec![0, 0, 0, 1, 0x65, 0x88, 0x11, t, 0x22] }
    fn p(t: u8) -> Vec<u8> { vec![0, 0, 0, 1, 0x41, 0x9A, 0x33, t, 0x44] }
    fn run(parts: &[&[u8]], flush: bool) -> (Vec<(Vec<u8>, bool)>, Assembler) {
        let mut a = Assembler::default();
        let mut units = Vec::new();
        for d in parts { a.feed(d, &mut |u, k| units.push((u.to_vec(), k))); }
        if flush { a.flush(&mut |u, k| units.push((u.to_vec(), k))); }
        (units, a)
    }

    #[test]
    fn every_split_position_gives_the_same_frames() {
        let s = [SPS, PPS, &idr(1), &p(2), &p(3), &p(4)].concat();
        let want = vec![([SPS, PPS, &idr(1)].concat(), true), (p(2), false), (p(3), false), (p(4), false)];
        for cut in 0..=s.len() { assert_eq!(run(&[&s[..cut], &s[cut..]], true).0, want, "cut={cut}"); }
        assert_eq!(run(&s.chunks(1).collect::<Vec<_>>(), true).0, want);
    }

    #[test]
    fn size_comes_from_the_sps() { assert_eq!(run(&[SPS, PPS], false).1.size, Some((1280, 720))); }

    #[test]
    fn short_start_codes_and_multi_slice_pictures_stay_together() {
        let second = [0, 0, 1, 0x41, 0x40, 0x55, 0x66];
        let u = run(&[&[SPS, PPS, &idr(1), &p(2), &second, &p(3)].concat()], true).0;
        assert_eq!((u.len(), &u[1].0), (3, &[&p(2)[..], &second].concat()));
    }

    #[test]
    fn later_key_frames_get_the_cached_parameter_sets() {
        let u = run(&[&[SPS, PPS, &idr(1), &p(2), &idr(3), &p(4)].concat()], true).0;
        assert_eq!(u[2], ([SPS, PPS, &idr(3)].concat(), true));
        assert!(!u[3].1);
    }

    #[test]
    fn a_frame_is_released_as_soon_as_the_next_one_begins() {
        assert_eq!(run(&[SPS, PPS, &idr(1)], false).0.len(), 0);
        assert_eq!(run(&[SPS, PPS, &idr(1), &p(2)[..6]], false).0.len(), 1);
    }

    #[test]
    fn a_key_frame_without_parameters_is_dropped() {
        let u = run(&[&idr(1), &p(2)], true).0;
        assert_eq!(u, [(p(2), false)]);
    }

    #[test]
    fn garbage_never_panics() {
        let mut x = 1u32;
        let noise: Vec<u8> = (0..200_000).map(|_| { x ^= x << 13; x ^= x >> 17; x ^= x << 5; if x % 3 == 0 { (x >> 8) as u8 & 1 } else { (x >> 8) as u8 } }).collect();
        run(&noise.chunks(37).collect::<Vec<_>>(), true);
        for w in noise.windows(40).step_by(7) { sps_size(w); }
        run(&[&vec![0; MAX_BUFFER + 1], &noise], true);
    }
}
