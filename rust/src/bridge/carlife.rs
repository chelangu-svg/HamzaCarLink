// SPDX-License-Identifier: GPL-3.0-only
use super::*;
use crate::carlife::client::{Audio, Client, Config, Events, State, Timing};
use crate::carlife::handshake::{Identity, Video};
use crate::carlife::touch::{Action, Point};
use jni::objects::{JClass, JLongArray};
use jni::sys::jboolean;
use std::time::Duration;

static CLIENTS: Registry<Client> = Registry::new();

impl Events for Target {
    fn state(&self, s: State, detail: Option<&str>) {
        self.call(|e, t| { let d = text(e, detail)?; e.call_method(t, "state", "(ILjava/lang/String;)V", &[JValue::Int(s as jint), (&d).into()]).map(drop) });
    }
    fn source(&self, w: i32, h: i32, fps: i32) { self.send("source", "(III)V", &[w.into(), h.into(), fps.into()]); }
    fn video(&self, data: &[u8], key: bool) {
        self.call(|e, t| { let d = e.byte_array_from_slice(data)?; e.call_method(t, "video", "([BZ)V", &[(&d).into(), key.into()]).map(drop) });
    }
    fn audio(&self, lane: i32, event: Audio) {
        let (kind, a, b, data) = match event {
            Audio::Init(rate, channels) => (0, rate, channels, None),
            Audio::Data(d) => (1, 0, 0, Some(d)),
            Audio::Stop => (2, 0, 0, None),
            Audio::Pause => (3, 0, 0, None),
            Audio::Resume => (4, 0, 0, None),
        };
        self.call(|e, t| {
            let d: JObject = match data { Some(d) => e.byte_array_from_slice(d)?.into(), None => JObject::null() };
            e.call_method(t, "audio", "(IIII[B)V", &[lane.into(), kind.into(), a.into(), b.into(), (&d).into()]).map(drop)
        });
    }
    fn listener_missing(&self, ms: i64) { self.send("listenerMissing", "(J)V", &[ms.into()]); }
    fn go_to_desktop(&self) { self.send("goToDesktop", "()V", &[]); }
    fn round_ended(&self, reason: &str) { self.line("roundEnded", reason); }
    fn log(&self, line: &str) { self.line("log", line); }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_create<'a>(
    mut env: JNIEnv<'a>, _c: JClass<'a>, listener: JObject<'a>, video: JIntArray<'a>, ports: JIntArray<'a>, texts: JObjectArray<'a>, timing: JLongArray<'a>, probe: jboolean,
) -> jlong {
    let env = &mut env;
    let mut build = || -> jni::errors::Result<Client> {
        let v: [jint; 3] = ints(env, &video)?;
        let p: [jint; 7] = ints(env, &ports)?;
        let mut t = [0i64; 14];
        env.get_long_array_region(&timing, 0, &mut t)?;
        let t = t.map(|ms| Duration::from_millis(ms.max(0) as u64));
        let identity = Identity { manufacturer: string(env, &texts, 0)?, model: string(env, &texts, 1)?, bt_address: string(env, &texts, 2)?, bt_name: string(env, &texts, 3)? };
        let host = string(env, &texts, 4)?.parse().map_err(|_| invalid("ip address"))?;
        let events = Target::new(env, &listener)?;
        let timing = Timing {
            connect: t[0].max(Duration::from_millis(1)), sibling_wait: t[1], fast_retry: t[2], fast_window: t[3], slow_retry: t[4], missing: t[5], missing_repeat: t[6],
            handshake: t[7], authenticated: t[8], first_picture_reset: t[9], first_picture: t[10], heartbeat: t[11], reset_throttle: t[12], idle_flush: t[13],
        };
        let cfg = Config { video: Video { width: v[0], height: v[1], fps: v[2] }, identity, ports: p.map(|x| x as u16), host, timing, probe: probe != 0 };
        Ok(Client::new(cfg, Box::new(events)))
    };
    let id = build().map(|c| CLIENTS.put(c));
    or_throw(env, id)
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_start(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(c) = CLIENTS.get(id) { c.start(); } }

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_stop(_e: JNIEnv, _c: JClass, id: jlong) {
    if let Some(c) = CLIENTS.remove(id) { c.stop(); }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_keyFrame(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(c) = CLIENTS.get(id) { c.request_key_frame(); } }

/// `points` 依次是每个触点的编号、横坐标、纵坐标。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_touch(env: JNIEnv, _c: JClass, id: jlong, action: jint, points: JIntArray, index: jint) {
    let Some(c) = CLIENTS.get(id) else { return };
    let mut raw = vec![0; env.get_array_length(&points).unwrap_or(0) as usize];
    if env.get_int_array_region(&points, 0, &mut raw).is_err() { return; }
    let points: Vec<Point> = raw.chunks_exact(3).map(|p| Point { id: p[0], x: p[1], y: p[2] }).collect();
    c.touch(Action::from_index(action), &points, usize::try_from(index).unwrap_or(usize::MAX));
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_releaseTouch(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(c) = CLIENTS.get(id) { c.release_touch(); } }

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_key(_e: JNIEnv, _c: JClass, id: jlong, code: jint) { if let Some(c) = CLIENTS.get(id) { c.key(code); } }

