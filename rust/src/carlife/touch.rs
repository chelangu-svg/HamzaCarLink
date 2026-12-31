// SPDX-License-Identifier: GPL-3.0-only
use super::wire::{msg, Frame};
use crate::proto::Writer;

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Point { pub id: i32, pub x: i32, pub y: i32 }

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Action { Down, PointerDown, Move, PointerUp, Up, Cancel }

impl Action {
    pub fn from_index(i: i32) -> Action {
        use Action::*;
        [Down, PointerDown, Move, PointerUp, Up].get(i as usize).copied().unwrap_or(Cancel)
    }
}

const DOWN: i64 = 0;
const UP: i64 = 1;
pub const MOVE: i64 = 2;
const CANCEL: i64 = 3;
const POINTER_DOWN: i64 = 5;
const POINTER_UP: i64 = 6;
const SECOND: i64 = 1 << 8;

/// 把一组触点变成控制通道消息。单指按下、移动、抬起各有自己的消息号；第二根手指落下后
/// 整个手势改用复合消息，协议最多带两个点。
#[derive(Default)]
pub struct Gesture { active: bool, compound: bool, last: (i32, i32), primary: i32, second: Option<Point> }

impl Gesture {
    /// `points` 是事件发生时仍按着的全部触点（抬起事件包含正在抬起的那个），`index` 是触发者的下标。
    pub fn accept(&mut self, action: Action, points: &[Point], index: usize, (w, h): (i32, i32)) -> Vec<Frame> {
        if action == Action::Cancel || w < 2 || h < 2 || points.is_empty() { return self.release(); }
        let pts: Vec<Point> = points.iter().map(|p| Point { id: p.id, x: p.x.clamp(0, w - 1), y: p.y.clamp(0, h - 1) }).collect();
        if action == Action::Down {
            let mut out = self.release();
            self.active = true;
            self.primary = pts[0].id;
            self.last = (pts[0].x, pts[0].y);
            out.push(self.single(msg::TOUCH_DOWN));
            return out;
        }
        if !self.active { return Vec::new(); }
        let find = |id: i32| pts.iter().find(|p| p.id == id).copied();
        let changed = pts.get(index).copied();
        let primary = find(self.primary);
        if let Some(p) = primary { self.last = (p.x, p.y); }
        match action {
            Action::PointerDown => match (self.second, primary, changed) {
                (None, Some(_), Some(c)) if c.id != self.primary => {
                    self.second = Some(c);
                    self.compound = true;
                    vec![self.compound(POINTER_DOWN | SECOND, Some(c))]
                }
                _ => Vec::new(),
            },
            Action::Move => {
                if primary.is_none() { return Vec::new(); }
                if !self.compound { return vec![self.single(msg::TOUCH_MOVE)]; }
                self.second = self.second.map(|s| find(s.id).unwrap_or(s));
                vec![self.compound(MOVE, self.second)]
            }
            Action::PointerUp => {
                let (Some(s), Some(_), Some(c)) = (self.second, primary, changed) else { return Vec::new() };
                let s = find(s.id).unwrap_or(s);
                if c.id == s.id {
                    self.second = None;
                    vec![self.compound(POINTER_UP | SECOND, Some(s))]
                } else if c.id == self.primary {
                    // 对端只跟踪 0 号触点，剩下的手指要先收尾再以主触点的身份重新按下。
                    let first = self.compound(POINTER_UP, Some(s));
                    self.primary = s.id;
                    self.second = None;
                    self.last = (s.x, s.y);
                    vec![first, self.compound(UP, None), self.compound(DOWN, None)]
                } else { Vec::new() }
            }
            Action::Up if self.compound => self.finish(UP),
            Action::Up => { let up = self.single(msg::TOUCH_UP); self.reset(); vec![up] }
            _ => Vec::new(),
        }
    }

    /// 强制松手，发取消而不是抬起，免得按住的控件被误触发。
    pub fn release(&mut self) -> Vec<Frame> { if self.active { self.finish(CANCEL) } else { Vec::new() } }

    fn finish(&mut self, action: i64) -> Vec<Frame> {
        let mut out = Vec::new();
        if let Some(s) = self.second { out.push(self.compound(POINTER_UP | SECOND, Some(s))); }
        out.push(self.compound(action, None));
        self.reset();
        out
    }

    fn reset(&mut self) { self.active = false; self.compound = false; self.second = None; }

    fn single(&self, kind: u32) -> Frame { Frame::new(kind, Writer::new().varint(1, self.last.0 as i64).varint(2, self.last.1 as i64).build()) }

    fn compound(&self, action: i64, second: Option<Point>) -> Frame {
        let mut w = Writer::new().varint(1, action).varint(2, self.last.0 as i64).varint(3, self.last.1 as i64);
        if let Some(s) = second { w = w.varint(4, s.x as i64).varint(5, s.y as i64); }
        Frame::new(msg::TOUCH_COMPOUND, w.build())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::proto::Reader;

    const A: Point = Point { id: 0, x: 10, y: 20 };
    const B: Point = Point { id: 1, x: 30, y: 40 };
    fn send(g: &mut Gesture, a: Action, p: &[Point], i: usize) -> Vec<Frame> { g.accept(a, p, i, (1920, 720)) }
    fn f(f: &Frame) -> Vec<i32> { let p = Reader::parse(&f.body); (1..=5).map_while(|i| p.int(i)).collect() }

    #[test]
    fn move_or_up_without_a_down_is_ignored() {
        let g = &mut Gesture::default();
        assert!(send(g, Action::Move, &[A], 0).is_empty() && send(g, Action::Up, &[A], 0).is_empty());
    }

    #[test]
    fn pinch_uses_compound_messages() {
        let g = &mut Gesture::default();
        let (a, b) = (Point { x: 11, ..A }, Point { x: 33, ..B });
        send(g, Action::Down, &[A], 0);
        assert_eq!(f(&send(g, Action::PointerDown, &[A, B], 1)[0]), [0x105, 10, 20, 30, 40]);
        assert_eq!(f(&send(g, Action::Move, &[a, b], 0)[0]), [2, 11, 20, 33, 40]);
        assert_eq!(f(&send(g, Action::PointerUp, &[a, b], 1)[0]), [0x106, 11, 20, 33, 40]);
        assert_eq!(f(&send(g, Action::Up, &[a], 0)[0]), [1, 11, 20]);
        assert!(g.release().is_empty());
    }

    #[test]
    fn lifting_the_first_finger_rebases_the_second_one() {
        let g = &mut Gesture::default();
        send(g, Action::Down, &[A], 0); send(g, Action::PointerDown, &[A, B], 1);
        assert_eq!(send(g, Action::PointerUp, &[A, B], 0).iter().map(|x| f(x)[0]).collect::<Vec<_>>(), [6, 1, 0]);
        assert_eq!(f(&send(g, Action::Move, &[Point { x: 31, ..B }], 0)[0]), [2, 31, 40]);
    }

    #[test]
    fn forced_release_and_a_second_down_cancel_instead_of_tapping() {
        let g = &mut Gesture::default();
        send(g, Action::Down, &[A], 0);
        let r = send(g, Action::Down, &[B], 0);
        assert_eq!((r[0].kind, f(&r[0])[0], r[1].kind), (msg::TOUCH_COMPOUND, 3, msg::TOUCH_DOWN));
        assert_eq!(f(&g.release()[0])[0], 3);
    }

    #[test]
    fn single_finger_is_clamped() {
        let g = &mut Gesture::default();
        send(g, Action::Down, &[A], 0);
        let m = send(g, Action::Move, &[Point { id: 0, x: 5000, y: -5 }], 0);
        assert_eq!((m[0].kind, f(&m[0])), (msg::TOUCH_MOVE, vec![1919, 0]));
    }
}
