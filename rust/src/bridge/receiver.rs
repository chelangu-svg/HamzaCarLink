// SPDX-License-Identifier: GPL-3.0-only
use super::*;
use crate::aap::Tls;
use crate::receiver::{Host, Layout, Options, Receiver, Wish};
use jni::objects::{JClass, JDoubleArray};
use jni::sys::{jintArray, jlongArray};
use std::time::Duration;

static RECEIVERS: Registry<Arc<Receiver>> = Registry::new();

/// `wish` 的顺序见 Kotlin 的 AaLayout.wish。
fn layout(w: [jint; 10]) -> Layout {
    Layout::choose(&Wish { custom: (w[0], w[1]), orientation: w[2], car: (w[3], w[4]), small: w[5] != 0, fps: w[6], density: w[7], crop: w[8] != 0, phone_audio: w[9] != 0 })
}

/// 与 AAP 输出的回调方法同名，但对象不同，所以单独包一层。
struct Events(Target);

impl Host for Events {
    fn log(&self, line: &str) { self.0.line("log", line); }
    fn renew(&self) { self.0.send("renew", "()V", &[]); }
    fn tls(&self, step: Tls, data: &[u8]) -> Result<Vec<u8>, String> { crate::aap::Host::tls(&self.0, step, data) }
    fn answered(&self) { self.0.send("answered", "()V", &[]); }
    fn established(&self) -> Layout {
        let w = self.0.call(|e, t| { let a: JIntArray = e.call_method(t, "established", "()[I", &[])?.l()?.into(); ints(e, &a) });
        layout(w.unwrap_or([0, 0, 0, 0, 0, 1, 30, 0, 0, 1]))
    }
    fn video(&self, micros: u64, data: &[u8]) {
        self.0.call(|e, t| { let a = e.byte_array_from_slice(data)?; e.call_method(t, "video", "(J[B)V", &[(micros as jlong).into(), (&a).into()]).map(drop) });
    }
    fn audio(&self, codec: bool, data: &[u8]) {
        self.0.call(|e, t| { let a = e.byte_array_from_slice(data)?; e.call_method(t, "audio", "(Z[B)V", &[codec.into(), (&a).into()]).map(drop) });
    }
    fn mic(&self, open: bool) { self.0.send("mic", "(Z)V", &[open.into()]); }
    fn place(&self) -> Option<(f64, f64)> {
        self.0.call(|e, t| {
            let a: JDoubleArray = e.call_method(t, "place", "()[D", &[])?.l()?.into();
            if a.is_null() { return Ok(None); }
            let mut p = [0.; 2];
            e.get_double_array_region(&a, 0, &mut p)?;
            Ok(Some((p[0], p[1])))
        }).flatten()
    }
    fn ended(&self, gave_up: bool) { self.0.send("ended", "(Z)V", &[gave_up.into()]); }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_open<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, events: JObject<'a>, port: jint, version_ms: jint, retry_ms: jint) -> jlong {
    let env = &mut env;
    let ms = |v: jint| Duration::from_millis(v.max(1) as u64);
    let r = Target::new(env, &events).map(|t| RECEIVERS.put(Receiver::start(Arc::new(Events(t)), Options { port: port as u16, version: ms(version_ms), retry: ms(retry_ms) })));
    or_throw(env, r)
}

/// 立即返回；真正结束后收到 ended。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_stop(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(r) = RECEIVERS.get(id) { r.stop(); } }

/// ended 之后调用。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_release(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(r) = RECEIVERS.remove(id) { r.stop(); } }

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_replay(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(r) = RECEIVERS.get(id) { r.replay(); } }

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_ping(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(r) = RECEIVERS.get(id) { r.ping(); } }

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_mic(env: JNIEnv, _c: JClass, id: jlong, pcm: JByteArray) { if let Some(r) = RECEIVERS.get(id) { with_bytes(&env, &pcm, |b| r.mic(b)); } }

/// 每个触点三个数：x、y、编号。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_touch(env: JNIEnv, _c: JClass, id: jlong, points: JIntArray, index: jint, action: jint) {
    let Some(r) = RECEIVERS.get(id) else { return };
    let mut p = vec![0; env.get_array_length(&points).unwrap_or(0) as usize];
    if env.get_int_array_region(&points, 0, &mut p).is_err() { return; }
    r.touch(&p.chunks_exact(3).map(|c| [c[0], c[1], c[2]]).collect::<Vec<_>>(), index, action);
}

/// 画面和消息各安静了多少毫秒、是否连着、是否有过画面。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_status(env: JNIEnv, _c: JClass, id: jlong) -> jlongArray {
    let s = RECEIVERS.get(id).map(|r| r.status()).map_or([0; 4], |s| [s.video.as_millis() as i64, s.message.as_millis() as i64, s.up as i64, s.seen_video as i64]);
    env.new_long_array(4).and_then(|a| env.set_long_array_region(&a, 0, &s).map(|_| a.into_raw())).unwrap_or(std::ptr::null_mut())
}

/// 宽、高、帧率、密度、左右和上下留边。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_aa_ReceiverNative_layout<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, wish: JIntArray<'a>) -> jintArray {
    let env = &mut env;
    let r = ints(env, &wish).and_then(|w| {
        let l = layout(w);
        let a = env.new_int_array(6)?;
        env.set_int_array_region(&a, 0, &[l.width(), l.height(), l.fps, l.density, l.margin.0, l.margin.1])?;
        Ok(a.into_raw())
    });
    r.unwrap_or(std::ptr::null_mut())
}
