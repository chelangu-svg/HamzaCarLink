// SPDX-License-Identifier: GPL-3.0-only
//! 把车机一条条“某触点按下、移动、抬起”拼成安卓的多指事件，并换算成画面坐标。
pub const DOWN: i32 = 0;
pub const UP: i32 = 1;
pub const MOVE: i32 = 2;
const POINTER_DOWN: i32 = 5;
const POINTER_UP: i32 = 6;

/// 按宽高归一化的线性修正。
#[derive(Clone, Copy, Debug)]
pub struct Calibration { pub scale_x: f32, pub offset_x: f32, pub scale_y: f32, pub offset_y: f32 }
impl Default for Calibration { fn default() -> Self { Self { scale_x: 1., offset_x: 0., scale_y: 1., offset_y: 0. } } }
impl Calibration {
    pub fn apply(&self, x: f32, y: f32) -> (f32, f32) {
        ((x * self.scale_x + self.offset_x).clamp(0., 1.), (y * self.scale_y + self.offset_y).clamp(0., 1.))
    }
}

/// 单点模式下所有触点编号都当作同一根手指。
pub struct Tracker { multi: bool, down: Vec<[f32; 3]> }

impl Tracker {
    pub fn new(multi: bool) -> Self { Self { multi, down: Vec::new() } }

    pub fn on(&mut self, action: i32, x: f32, y: f32, slot: i32) -> Option<Vec<f32>> {
        let id = if self.multi { slot.clamp(0, 9) as f32 } else { 0. };
        let at = self.down.iter().position(|p| p[0] == id);
        if let Some(i) = at { self.down[i] = [id, x, y]; }
        match (action, at) {
            // 漏掉抬起又来一次按下：单指时重新开始，多指时当作移动。
            (DOWN, Some(_)) if self.down.len() > 1 => Some(self.event(MOVE, 0)),
            (DOWN, Some(i)) => Some(self.event(DOWN, i)),
            (DOWN, None) => {
                self.down.push([id, x, y]);
                Some(self.event(if self.down.len() == 1 { DOWN } else { POINTER_DOWN }, self.down.len() - 1))
            }
            (MOVE, Some(_)) => Some(self.event(MOVE, 0)),
            (UP, Some(i)) => {
                let e = self.event(if self.down.len() == 1 { UP } else { POINTER_UP }, i);
                self.down.remove(i);
                Some(e)
            }
            _ => None,
        }
    }

    fn event(&self, action: i32, index: usize) -> Vec<f32> {
        let mut e = vec![action as f32, index as f32];
        self.down.iter().for_each(|p| e.extend(p));
        e
    }
}
