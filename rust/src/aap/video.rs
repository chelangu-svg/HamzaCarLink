// SPDX-License-Identifier: GPL-3.0-only
//! 画面通道。等车机交出屏幕（投屏焦点）以后才开始送：有的马自达车机如果先收到画面，会一直显示自己的界面。
use super::screen::{self, Screen};
use super::sink::{packet, Sink, CODEC_CONFIG, CONFIG};
use super::{Event, Out, CONTROL, VIDEO};
use crate::proto::{Reader, Writer};
use std::collections::VecDeque;
use std::time::{Duration, Instant};

const FOCUS_REQUEST: u16 = 0x8007;
const FOCUS: u16 = 0x8008;
const UI_REQUEST: u16 = 0x8009;
const UI_REPLY: u16 = 0x800A;
const PROJECTED: i32 = 1;
const NATIVE: i32 = 2;
const PROJECTED_NO_INPUT: i32 = 4;

/// 30 帧时约四分之一秒，再多只会增加延迟。
const MAX_PENDING: usize = 8;
const MAX_RESTARTS: u32 = 2;

pub struct Video {
    pub sink: Sink,
    screens: Vec<Screen>,
    fps: i32,
    index: Option<usize>,
    pub focused: bool,
    /// 画面开始以后，车机表过态。
    pub focus_heard: bool,
    /// 车机一直不表态时我们先开始了；它真正交出屏幕时再重新开始一次。
    unanswered: bool,
    /// 已经按某个配置开始，之后的配置不再理会。
    configured: bool,
    pub waiting: bool,
    pending: VecDeque<Vec<u8>>,
    full_since: Option<Instant>,
    codec: Option<Vec<u8>>,
    need_key: bool,
    restarts: u32,
    dropped: u64,
    sent_at: VecDeque<Instant>,
    latency: Duration,
    ui: Vec<u8>,
    early_ui: Option<Vec<u8>>,
    /// 还没确认的界面布局，跟在下一帧后面回复。
    replies: VecDeque<(u32, Vec<u8>)>,
    reply_id: u32,
}

impl Video {
    pub fn new(sink: Sink, configs: Vec<Reader>, fps: i32) -> Self {
        Self { sink, screens: configs.iter().map(Screen::of).collect(), fps, index: None, focused: false, focus_heard: false, unanswered: false, configured: false, waiting: false,
            pending: VecDeque::new(), full_since: None, codec: None, need_key: true, restarts: 0, dropped: 0, sent_at: VecDeque::new(), latency: Duration::ZERO,
            ui: vec![], early_ui: None, replies: VecDeque::new(), reply_id: 0 }
    }

    pub fn screen(&self) -> Option<&Screen> { self.screens.get(self.index?) }
    /// 车机最大分辨率的可见区域。
    pub fn native(&self) -> (i32, i32) { self.screens.iter().max_by_key(|s| s.width * s.height).map_or((800, 480), |s| (s.visible_width, s.visible_height)) }

    /// `newer` 表示车机协议不低于 4.3。
    pub fn message(&mut self, id: u16, body: &[u8], newer: bool, out: &mut Out) {
        let r = Reader::parse(body);
        match id {
            CONFIG if self.configured => out.log("video: another config while the stream runs, ignored".into()),
            CONFIG => {
                self.sink.config(body);
                if self.sink.ready { self.begin(newer, out); } else if !self.waiting { self.waiting = true; out.push(Event::WaitConfig); }
            }
            super::sink::ACK => if self.sink.ack(body) { self.acked(out); },
            FOCUS => {
                let mode = r.int(1).unwrap_or(PROJECTED);
                out.log(format!("video focus from the car: {mode}"));
                self.focus(mode, false, out);
            }
            FOCUS_REQUEST => {
                // 有的车机反过来要求我们切换，照办并确认。
                let mode = r.int(2).unwrap_or(PROJECTED);
                out.log(format!("the car asks for video focus {mode}"));
                out.send(self.sink.channel, FOCUS, &Writer::new().varint(1, if projected(mode) { mode } else { NATIVE } as i64).varint(2, 0).build(), CONTROL);
                self.focus(mode, false, out);
            }
            UI_REQUEST => self.layout(body, newer, out),
            _ => {}
        }
    }

    /// 选定配置并请求显示。车机说“等一下”却没有下文时，半秒后也从这里开始。
    pub fn begin(&mut self, newer: bool, out: &mut Out) {
        if self.configured { return; }
        self.configured = true;
        let index = screen::choose(&self.screens, &self.sink.indices, self.fps);
        let screen = self.screens[index];
        self.index = Some(index);
        self.focus_heard = false;
        self.sent_at.clear();
        for (i, s) in self.screens.iter().enumerate() { out.log(format!("video config {i}: {s:?}")); }
        out.log(format!("video config chosen: {index}"));
        if self.focused && !self.sink.started { self.sink.start(index, out); }
        out.push(Event::Start(screen));
        if let Some(b) = self.early_ui.take() { self.layout(&b, newer, out); }
        self.ask(out);
    }

    /// 请求车机显示我们的画面。
    pub fn ask(&self, out: &mut Out) { out.send(self.sink.channel, FOCUS_REQUEST, &Writer::new().varint(2, PROJECTED as i64).varint(3, 0).build(), VIDEO); }

    /// 车机始终不表态：也许它在等画面先来。返回是否开始了。
    pub fn assume(&mut self, out: &mut Out) -> bool { self.focus(PROJECTED, true, out) }

    fn focus(&mut self, mode: i32, assumed: bool, out: &mut Out) -> bool {
        if assumed && (self.focus_heard || self.index.is_none() || self.sink.started) { return false; }
        let on = projected(mode);
        let changed = on != self.focused;
        self.focus_heard = true;
        self.focused = on;
        // 有的车机连续多次说“显示画面”。在播放途中重发编码参数，会让德赛西威的车机半秒内停止解码。
        if on && !changed && self.sink.started && !self.unanswered { return true; }
        if on {
            if !assumed && self.unanswered { self.sink.stop(out); }
            self.unanswered = false;
            // 切到车机自己的界面（例如倒车影像）时停止过，现在要重新开始，车机才会重建解码器。
            if let (false, Some(i)) = (self.sink.started, self.index) { self.sink.start(i, out); self.unanswered = assumed; }
            self.resync(out);
        } else if mode == NATIVE {
            // 短暂的遮挡不停，只是不再送画面。
            self.sink.stop(out);
            self.unanswered = false;
        }
        if changed || on { out.push(Event::Focus(on)); }
        true
    }

    /// 丢掉积压，重发编码参数，从关键帧开始。
    fn resync(&mut self, out: &mut Out) {
        self.need_key = true;
        self.pending.clear();
        self.send_codec(out);
    }

    fn send_codec(&self, out: &mut Out) {
        if let (true, Some(c)) = (self.sink.started, &self.codec) { out.send(self.sink.channel, CODEC_CONFIG, c, VIDEO); }
    }

    pub fn codec(&mut self, data: &[u8], out: &mut Out) { self.codec = Some(data.to_vec()); self.send_codec(out); }

    pub fn frame(&mut self, data: &[u8], key: bool, micros: u64, out: &mut Out) {
        if !self.sink.started || !self.focused { return; }
        self.check_stall(out);
        if self.need_key && !key { self.dropped += 1; return; }
        if key {
            // 关键帧替代所有还在等的帧。
            self.dropped += self.pending.len() as u64;
            self.pending.clear();
            self.need_key = false;
        } else if self.pending.len() >= MAX_PENDING {
            // 车机跟不上：丢掉积压，从关键帧重新开始。
            self.dropped += self.pending.len() as u64 + 1;
            self.pending.clear();
            self.need_key = true;
            return out.push(Event::KeyFrame);
        }
        self.pending.push_back(packet(micros, data));
        self.pump(out);
    }

    fn check_stall(&mut self, out: &mut Out) {
        if self.sink.can_send() { self.full_since = None; return; }
        let since = *self.full_since.get_or_insert_with(Instant::now);
        if !self.sink.stalled(since) { return; }
        let ms = self.sink.stall.as_millis();
        if self.restarts < MAX_RESTARTS && self.sink.acks > 0 {
            // 收了一些画面后不再回应，是它的解码器卡住了。继续灌会堵死整条连接，先重新开始一次。
            self.restarts += 1;
            self.full_since = None;
            out.log(format!("video: no ack for {ms} ms, restarting the stream ({}/{MAX_RESTARTS})", self.restarts));
            self.sink.stop(out);
            self.sink.start(self.index.unwrap_or(0), out);
            self.sent_at.clear();
            self.resync(out);
            out.push(Event::KeyFrame);
        } else {
            self.sink.stop_waiting();
            out.log(format!("video: no ack for {ms} ms with {} in flight, no longer waiting for them", self.sink.max_unacked));
        }
    }

    fn acked(&mut self, out: &mut Out) {
        self.full_since = None;
        while self.sent_at.len() > self.sink.unacked as usize { if let Some(t) = self.sent_at.pop_front() { self.latency = t.elapsed(); } }
        self.pump(out);
    }

    fn pump(&mut self, out: &mut Out) {
        while self.sink.can_send() {
            let Some(p) = self.pending.pop_front() else { break };
            if self.sink.ackless { self.sent_at.clear() } else { self.sent_at.push_back(Instant::now()) }
            self.sink.data(p, out);
            while let Some((_, ui)) = self.replies.pop_front() { self.reply(&ui, out); }
        }
    }

    /// 车机途中改变界面布局（边距等），每次都要回复现在使用的布局；等下一帧，画面静止时最多等 250 毫秒。
    fn layout(&mut self, request: &[u8], newer: bool, out: &mut Out) {
        if self.index.is_none() { self.early_ui = Some(request.to_vec()); return; }
        if let Some(update) = Reader::parse(request).bytes(1) { self.ui = apply_layout(&self.ui, update, newer); }
        if self.sink.started && self.focused {
            self.reply_id += 1;
            self.replies.push_back((self.reply_id, self.ui.clone()));
            out.push(Event::WaitFrame(self.reply_id));
        } else { self.reply(&self.ui, out); }
    }
    pub fn reply_due(&mut self, id: u32, out: &mut Out) {
        if let Some(i) = self.replies.iter().position(|r| r.0 == id) { if let Some((_, ui)) = self.replies.remove(i) { self.reply(&ui, out); } }
    }
    fn reply(&self, ui: &[u8], out: &mut Out) { out.send(self.sink.channel, UI_REPLY, &Writer::new().bytes(1, ui).build(), VIDEO); }

    /// 车机接收得怎么样，写进日志。
    pub fn report(&self) -> String {
        let s = &self.sink;
        format!("sent {}, {} acks, window {}, in flight {}, waiting {}, dropped {}, longest ack wait {} ms, last latency {} ms{}{}{}",
            s.sent, s.acks, s.max_unacked, s.unacked, self.pending.len(), self.dropped, s.longest_wait.as_millis(), self.latency.as_millis(),
            if s.ackless { ", no acks from the car, sending unpaced" } else { "" }, if s.started { "" } else { ", stopped" }, if self.focused { "" } else { ", no focus" })
    }

    /// 车机关闭了通道；它再给一次配置时从头开始。
    pub fn close(&mut self) {
        self.sink.close();
        (self.focused, self.index, self.unanswered, self.configured, self.waiting) = (false, None, false, false, false);
        self.pending.clear();
        self.replies.clear();
        self.sent_at.clear();
        self.early_ui = None;
    }
    /// 视频配置里自带的布局，是以后改动的起点。
    pub fn set_layout(&mut self, ui: Option<&[u8]>) { self.ui = ui.unwrap_or_default().to_vec(); }
}

fn projected(mode: i32) -> bool { mode == PROJECTED || mode == PROJECTED_NO_INPUT }

/// 协议 4.3 起车机发送完整的布局，之前只发送有变化的部分。主题（字段 4）不随更新改变。
fn apply_layout(current: &[u8], update: &[u8], newer: bool) -> Vec<u8> {
    let (old, new) = (Reader::parse(current), Reader::parse(update));
    let mut w = Writer::new();
    // 边距类的字段逐项合并，写成一份，不靠对方合并重复的字段。
    let merged = |f: u32| -> bool { !newer && f <= 3 && old.bytes(f).is_some() && new.bytes(f).is_some() };
    for (f, raw) in old.raw().filter(|(f, _)| (!newer || *f == 4) && !merged(*f)) { let _ = f; w = w.raw_field(raw); }
    for (f, raw) in new.raw().filter(|(f, _)| *f != 4 && !merged(*f)) { let _ = f; w = w.raw_field(raw); }
    for f in (1..=3).filter(|f| merged(*f)) {
        let (a, b) = (Reader::parse(old.bytes(f).unwrap_or_default()), Reader::parse(new.bytes(f).unwrap_or_default()));
        let inner = (1..=4).fold(Writer::new(), |w, i| match b.int(i).or(a.int(i)) { Some(v) => w.varint(i, v as u32 as i64), None => w });
        w = w.bytes(f, &inner.build());
    }
    w.build()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn layout_updates_replace_or_merge_but_keep_the_theme() {
        let insets = |v: &[(u32, i64)]| v.iter().fold(Writer::new(), |w, (f, v)| w.varint(*f, *v)).build();
        let current = Writer::new().bytes(1, &insets(&[(1, 5), (3, 7)])).varint(4, 2).build();
        let update = Writer::new().bytes(1, &insets(&[(1, 9)])).varint(4, 1).varint(5, 1).build();
        let new = apply_layout(&current, &update, true);
        let r = Reader::parse(&new);
        assert_eq!((r.ints(4), r.ints(5), r.messages(1)[0].int(1), r.messages(1)[0].int(3)), (vec![2], vec![1], Some(9), None));
        let old = apply_layout(&current, &update, false);
        let r = Reader::parse(&old);
        assert_eq!((r.ints(4), r.messages(1).len(), r.messages(1)[0].int(1), r.messages(1)[0].int(3)), (vec![2], 1, Some(9), Some(7)));
    }
}
