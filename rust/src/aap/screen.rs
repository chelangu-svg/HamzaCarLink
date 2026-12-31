// SPDX-License-Identifier: GPL-3.0-only
//! 视频配置、可见区域、触摸坐标。触摸坐标的判定规则来自 AARE 的 TouchMapper。
use crate::carbit::Calibration;
use crate::proto::Reader;

/// 一路视频：整帧 width×height，车机实际显示的是去掉四周边距后的部分。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Screen { pub width: i32, pub height: i32, pub left: i32, pub top: i32, pub visible_width: i32, pub visible_height: i32, pub fps: i32, pub h264: bool, pub density: i32 }

const SIZES: [(i32, i32); 9] = [(800, 480), (1280, 720), (1920, 1080), (2560, 1440), (3840, 2160), (720, 1280), (1080, 1920), (1440, 2560), (2160, 3840)];

impl Screen {
    /// 解析 VideoConfiguration。
    pub fn of(c: &Reader) -> Self {
        let (w, h) = c.int(1).and_then(|r| SIZES.get((r - 1) as usize)).copied().unwrap_or(SIZES[0]);
        // 边距大到不合理时当作没有，宁可边缘被挡也不能没有画面。
        let margin = |f, max| c.int(f).filter(|m| (0..=max).contains(m)).unwrap_or(0);
        let (mw, mh) = (margin(3, w / 2), margin(4, h * 2 / 3));
        let (mut left, mut top, mut vw, mut vh) = (mw / 2, mh / 2, w - mw, h - mh);
        if let Some(m) = c.bytes(11).and_then(|ui| Reader::parse(ui).bytes(1)).map(Reader::parse) {
            let [t, b, l, r] = [1, 2, 3, 4].map(|f| m.int(f).unwrap_or(0) as i64);
            if (0..=w as i64 / 2).contains(&(l + r)) && (0..=h as i64 * 2 / 3).contains(&(t + b)) && l.min(r).min(t).min(b) >= 0 {
                (left, top, vw, vh) = (l as i32, t as i32, w - (l + r) as i32, h - (t + b) as i32);
            }
        }
        // 帧率没写时按协议是 60。
        Self { width: w, height: h, left, top, visible_width: vw & !1, visible_height: vh & !1, fps: if c.int(2).is_none_or(|f| f != 2) { 60 } else { 30 },
            h264: c.int(10).is_none_or(|f| f == 3), density: c.int(5).unwrap_or(0) }
    }
    fn area(&self) -> i32 { self.width * self.height }
}

/// 只用 H.264：不超过 1080P 里最清晰的一档，帧率选最接近 `fps` 的。`preferred` 是车机点名的几项。
pub fn choose(all: &[Screen], preferred: &[i32], fps: i32) -> usize {
    let usable: Vec<usize> = (0..all.len()).filter(|&i| all[i].h264).collect();
    if usable.is_empty() { return preferred.first().map_or(0, |&i| i as usize).min(all.len().saturating_sub(1)); }
    let narrow = |from: Vec<usize>, keep: &dyn Fn(usize) -> bool| { let v: Vec<usize> = from.iter().copied().filter(|&i| keep(i)).collect(); if v.is_empty() { from } else { v } };
    let allowed = narrow(usable, &|i| preferred.contains(&(i as i32)));
    let small = narrow(allowed, &|i| all[i].width.min(all[i].height) <= 1080);
    small.into_iter().min_by_key(|&i| (-all[i].area(), (all[i].fps - fps).abs())).unwrap_or(0)
}

/// 车机触摸坐标在可见区域里的比例。`panel` 是车机申报的触摸屏：没有申报，或比可见区域大而比例相同，
/// 说明它报的就是可见区域的像素；否则按申报尺寸缩放。`native` 是车机最大分辨率的可见区域。
pub fn fraction(x: i32, y: i32, panel: (i32, i32), native: (i32, i32)) -> (f32, f32) {
    let ((pw, ph), (nw, nh)) = (panel, native);
    let ratio = |w: i32, h: i32| w as f32 / h as f32;
    let pixels = pw <= 0 || ph <= 0 || pw > nw && ph > nh && (ratio(pw, ph) - ratio(nw, nh)).abs() <= 0.01 * ratio(nw, nh);
    let (w, h) = if pixels { native } else { panel };
    ((x as f32 / w as f32).clamp(0., 1.), (y as f32 / h as f32).clamp(0., 1.))
}

/// 触摸事件换成动作、下标，之后每个触点三个数：编号、x、y（整帧里的坐标）。
pub fn touch(event: &Reader, screen: &Screen, panel: (i32, i32), native: (i32, i32), c: &Calibration) -> Option<Vec<f32>> {
    let action = event.int(3).unwrap_or(0);
    let points = event.messages(1);
    if points.is_empty() || !matches!(action, 0 | 1 | 2 | 5 | 6) { return None; }
    let mut out = vec![action as f32, event.int(2).unwrap_or(0).clamp(0, points.len() as i32 - 1) as f32];
    for p in &points {
        let (x, y) = fraction(p.int(1).unwrap_or(0), p.int(2).unwrap_or(0), panel, native);
        let (x, y) = c.apply(x, y);
        out.extend([p.int(3).unwrap_or(0) as f32, screen.left as f32 + x * (screen.visible_width - 1) as f32, screen.top as f32 + y * (screen.visible_height - 1) as f32]);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::proto::Writer;
    fn config(size: i64, fps60: bool, codec: Option<i64>, tail: Writer) -> Screen {
        let w = Writer::new().varint(1, size).varint(2, if fps60 { 1 } else { 2 });
        let w = if let Some(c) = codec { w.varint(10, c) } else { w };
        Screen::of(&Reader::parse(&w.raw_field(&tail.build()).build()))
    }

    #[test]
    fn margins_surround_the_visible_picture() {
        let s = config(3, false, None, Writer::new().varint(4, 360));
        assert_eq!((s.width, s.height, s.left, s.top, s.visible_width, s.visible_height, s.fps), (1920, 1080, 0, 180, 1920, 720, 30));
        let insets = Writer::new().varint(1, 10).varint(2, 30).varint(3, 100).build();
        let s = config(2, false, None, Writer::new().bytes(11, &Writer::new().bytes(1, &insets).build()));
        assert_eq!((s.left, s.top, s.visible_width, s.visible_height), (100, 10, 1180, 680));
        let s = config(1, false, None, Writer::new().varint(3, 700));
        assert_eq!((s.left, s.visible_width), (0, 800), "离谱的边距不采用");
    }

    #[test]
    fn the_sharpest_h264_stream_up_to_1080p_wins() {
        let n = Writer::new;
        let list = [config(1, false, None, n()), config(3, true, None, n()), config(3, false, None, n()), config(4, false, None, n()), config(3, false, Some(7), n())];
        assert_eq!((choose(&list, &[], 30), choose(&list, &[], 60), choose(&list, &[0], 30)), (2, 1, 0));
        assert_eq!(choose(&list[4..], &[9], 30), 0);
    }

    #[test]
    fn touch_is_scaled_from_the_declared_panel() {
        let v = (1920, 720);
        assert_eq!(fraction(400, 240, (800, 480), v), (0.5, 0.5));
        assert_eq!(fraction(960, 360, (0, 0), v), (0.5, 0.5));
        assert_eq!(fraction(960, 360, (2880, 1080), v), (0.5, 0.5), "申报的屏幕更大、比例相同：报的其实是可见区域像素");
        assert_eq!(fraction(9999, -5, (800, 480), v), (1., 0.));
        let s = config(3, false, None, Writer::new().varint(4, 360));
        let e = Writer::new().bytes(1, &Writer::new().varint(1, 400).varint(2, 240).varint(3, 4).build()).varint(2, 9).build();
        assert_eq!(touch(&Reader::parse(&e), &s, (800, 480), v, &Calibration::default()).unwrap(), [0., 0., 4., 959.5, 539.5]);
    }
}
