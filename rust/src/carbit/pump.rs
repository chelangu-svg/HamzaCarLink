// SPDX-License-Identifier: GPL-3.0-only
//! 把编码后的画面送上数据通道。车机有两种取流方式：主动来要，或由我们推。
use super::*;
use std::collections::VecDeque;
use std::sync::Condvar;

const MAX_QUEUE: usize = 2;
const STALL: Duration = Duration::from_millis(200);
/// 排队超过这个时间说明车机跟不上，跳到新的关键帧。
const MAX_PUSH_LAG: Duration = Duration::from_millis(150);

#[derive(Clone, Copy, Default)]
pub struct Stats { pub requests: u64, pub sent: u64, pub encoded: u64, pub queued: u64, pub dropped: u64 }

#[derive(Default)]
struct State {
    stream: Option<Stream>,
    config: Option<Vec<u8>>,
    config_sent: bool,
    queue: VecDeque<Vec<u8>>,
    pending: u32,
    waiting: bool,
    pull: bool,
    stats: Stats,
    /// 还没答复的请求：到期时间、当时已发送的帧数、数据流。
    timers: VecDeque<(Instant, u64, u32)>,
    ended: bool,
}

pub struct Pump { host: Arc<dyn Host>, state: Arc<(Mutex<State>, Condvar)> }

fn wrap(out: &mut Vec<u8>, b: &[u8]) { out.extend((b.len() as u32).to_le_bytes()); out.extend(b); }

impl State {
    /// 参数集总在第一帧之前送出。
    fn send(&mut self, s: &Stream, frame: &[u8]) -> Option<String> {
        let config = self.config.as_deref().filter(|_| !self.config_sent);
        let mut out = Vec::with_capacity(8 + frame.len() + config.map_or(0, <[u8]>::len));
        if let Some(c) = config { wrap(&mut out, c); self.config_sent = true; }
        wrap(&mut out, frame);
        s.write(&out);
        self.stats.sent += 1;
        let n = self.stats.sent;
        (n <= 3 || n % 1000 == 0).then(|| format!("frame sent #{n} ({} bytes)", frame.len()))
    }
    fn lost(&mut self) -> bool { self.waiting = true; self.stats.dropped += 1; false }
}

impl Pump {
    pub fn new(host: Arc<dyn Host>) -> Self {
        let state = Arc::new((Mutex::new(State { waiting: true, pull: true, ..State::default() }), Condvar::new()));
        let (h, s) = (host.clone(), state.clone());
        spawn("HamzaPump", move || Self::answer_stalled(&*h, &s));
        Self { host, state }
    }

    /// 车机会等，编码器一出帧就答复；200 毫秒还没有就回一个空帧，并重画一次逼编码器出帧。
    fn answer_stalled(host: &dyn Host, state: &(Mutex<State>, Condvar)) {
        let mut st = lock(&state.0);
        while !st.ended {
            let Some(&(due, before, id)) = st.timers.front() else { st = state.1.wait(st).unwrap_or_else(|e| e.into_inner()); continue };
            let now = Instant::now();
            if now < due { st = state.1.wait_timeout(st, due - now).unwrap_or_else(|e| e.into_inner()).0; continue; }
            st.timers.pop_front();
            let Some(s) = st.stream.clone().filter(|s| s.id() == id && st.stats.sent == before && st.pending > 0) else { continue };
            st.pending -= 1;
            s.write(&[0; 4]);
            drop(st);
            host.redraw();
            st = lock(&state.0);
        }
    }

    fn lock(&self) -> MutexGuard<'_, State> { lock(&self.state.0) }

    /// 编码器重建：旧参数集和排队的帧全部作废。
    pub fn reset(&self, pull: bool) {
        let mut s = self.lock();
        s.pull = pull;
        s.config = None;
        s.config_sent = false;
        s.waiting = true;
        s.queue.clear();
    }

    /// 换了码流（重编码与直通互切）：车机必须从关键帧重新开始。
    pub fn restart(&self) { let mut s = self.lock(); s.waiting = true; s.config_sent = false; s.queue.clear(); }

    pub fn open(&self, stream: Stream) {
        {
            let mut s = self.lock();
            s.stream = Some(stream);
            s.config_sent = false;
            s.waiting = true;
            s.pending = 0;
            s.queue.clear();
        }
        self.host.start_video();
        self.host.redraw();
    }

    pub fn close(&self, id: u32) {
        let mut s = self.lock();
        if s.stream.as_ref().is_some_and(|x| x.id() == id) { s.stream = None; s.queue.clear(); s.pending = 0; }
    }

    pub fn end(&self) { let mut s = self.lock(); s.ended = true; s.stream = None; s.queue.clear(); self.state.1.notify_all(); }

    pub fn request(&self, stream: &Stream) {
        let mut st = self.lock();
        st.stats.requests += 1;
        let n = st.stats.requests;
        let line = match st.queue.pop_front() {
            Some(next) => st.send(stream, &next),
            None => {
                st.pending += 1;
                let sent = st.stats.sent;
                st.timers.push_back((Instant::now() + STALL, sent, stream.id()));
                self.state.1.notify_all();
                None
            }
        };
        drop(st);
        if n <= 3 || n % 1000 == 0 { self.host.log(&format!("frame request #{n}")); }
        if let Some(l) = line { self.host.log(&l); }
    }

    pub fn config(&self, data: &[u8]) { let mut s = self.lock(); s.stats.encoded += 1; s.config = Some(data.to_vec()); s.config_sent = false; }

    /// 返回 false 表示车机要从新的关键帧开始，这一帧没有送出。
    pub fn frame(&self, data: &[u8], key: bool) -> bool {
        let mut st = self.lock();
        st.stats.encoded += 1;
        let Some(s) = st.stream.clone() else { return true };
        if st.waiting {
            if !key { return st.lost(); }
            st.waiting = false;
        }
        if st.pull {
            if st.pending == 0 {
                if st.queue.len() >= MAX_QUEUE {
                    // 后面的帧都参考被丢的这一帧，只能等下一个关键帧。
                    if !key { return st.lost(); }
                    st.stats.dropped += st.queue.len() as u64;
                    st.queue.clear();
                }
                st.queue.push_back(data.to_vec());
                return true;
            }
            st.pending -= 1;
        } else if s.age() > MAX_PUSH_LAG {
            if !key { return st.lost(); }
            s.clear();
        }
        let line = st.send(&s, data);
        drop(st);
        if let Some(l) = line { self.host.log(&l); }
        true
    }

    pub fn stats(&self) -> Stats { let s = self.lock(); Stats { queued: s.queue.len() as u64, ..s.stats } }
}
