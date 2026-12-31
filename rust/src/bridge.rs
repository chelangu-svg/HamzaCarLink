// SPDX-License-Identifier: GPL-3.0-only
//! 与 Kotlin 的唯一接口。对象用编号代表，停掉以后再调用只会什么都不做，不会访问已释放的内存。
use crate::carlife::client::{Audio, Client, Config, Events, State, Timing};
use crate::carlife::handshake::{Identity, Video};
use crate::carlife::touch::{Action, Point};
use jni::objects::{GlobalRef, JClass, JIntArray, JLongArray, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use jni::{JNIEnv, JavaVM};
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

static CLIENTS: Mutex<Option<HashMap<jlong, Arc<Client>>>> = Mutex::new(None);
static NEXT: AtomicI64 = AtomicI64::new(1);

fn clients() -> MutexGuard<'static, Option<HashMap<jlong, Arc<Client>>>> { CLIENTS.lock().unwrap_or_else(|e| e.into_inner()) }
fn client(id: jlong) -> Option<Arc<Client>> { clients().as_ref()?.get(&id).cloned() }

/// 把事件转给 Kotlin 对象。对方抛出的异常记在系统日志里，不影响连接。
struct Listener { vm: JavaVM, target: GlobalRef }

impl Listener {
    fn call(&self, body: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<()>) {
        // 线程第一次回调时挂到虚拟机上，退出时自动摘下，不用每帧都挂一次。
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else { return };
        // 每次回调都放在自己的局部引用帧里，长期运行的线程才不会越积越多。
        let _ = env.with_local_frame(8, |env| {
            let r = body(env, &self.target);
            if env.exception_check().unwrap_or(false) { let _ = env.exception_describe(); let _ = env.exception_clear(); }
            r
        });
    }
}

fn text<'a>(env: &mut JNIEnv<'a>, s: Option<&str>) -> jni::errors::Result<JObject<'a>> {
    s.map_or(Ok(JObject::null()), |s| env.new_string(s).map(Into::into))
}

impl Events for Listener {
    fn state(&self, s: State, detail: Option<&str>) {
        self.call(|e, t| { let d = text(e, detail)?; e.call_method(t, "state", "(ILjava/lang/String;)V", &[JValue::Int(s as jint), (&d).into()]).map(drop) });
    }
    fn source(&self, w: i32, h: i32, fps: i32) { self.call(|e, t| e.call_method(t, "source", "(III)V", &[w.into(), h.into(), fps.into()]).map(drop)); }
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
    fn listener_missing(&self, ms: i64) { self.call(|e, t| e.call_method(t, "listenerMissing", "(J)V", &[ms.into()]).map(drop)); }
    fn go_to_desktop(&self) { self.call(|e, t| e.call_method(t, "goToDesktop", "()V", &[]).map(drop)); }
    fn round_ended(&self, reason: &str) { self.line("roundEnded", reason); }
    fn log(&self, line: &str) { self.line("log", line); }
}

impl Listener {
    fn line(&self, method: &str, s: &str) {
        self.call(|e, t| { let s = text(e, Some(s))?; e.call_method(t, method, "(Ljava/lang/String;)V", &[(&s).into()]).map(drop) });
    }
}

fn ints<const N: usize>(env: &mut JNIEnv, a: &JIntArray) -> jni::errors::Result<[jint; N]> {
    let mut out = [0; N];
    env.get_int_array_region(a, 0, &mut out)?;
    Ok(out)
}

fn string(env: &mut JNIEnv, a: &JObjectArray, i: jint) -> jni::errors::Result<String> {
    let s: JString = env.get_object_array_element(a, i)?.into();
    let s = env.get_string(&s)?.into();
    Ok(s)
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
        let host = string(env, &texts, 4)?.parse().map_err(|_| jni::errors::Error::WrongJValueType("ip address", "text"))?;
        let events = Listener { vm: env.get_java_vm()?, target: env.new_global_ref(&listener)? };
        let timing = Timing {
            connect: t[0].max(Duration::from_millis(1)), sibling_wait: t[1], fast_retry: t[2], fast_window: t[3], slow_retry: t[4], missing: t[5], missing_repeat: t[6],
            handshake: t[7], authenticated: t[8], first_picture_reset: t[9], first_picture: t[10], heartbeat: t[11], reset_throttle: t[12], idle_flush: t[13],
        };
        let cfg = Config { video: Video { width: v[0], height: v[1], fps: v[2] }, identity, ports: p.map(|x| x as u16), host, timing, probe: probe != 0 };
        Ok(Client::new(cfg, Box::new(events)))
    };
    match build() {
        Ok(c) => { let id = NEXT.fetch_add(1, Ordering::Relaxed); clients().get_or_insert_with(HashMap::new).insert(id, Arc::new(c)); id }
        Err(e) => {
            if !env.exception_check().unwrap_or(true) { let _ = env.throw_new("java/lang/IllegalArgumentException", e.to_string()); }
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_start(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(c) = client(id) { c.start(); } }

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_stop(_e: JNIEnv, _c: JClass, id: jlong) {
    let gone = clients().as_mut().and_then(|m| m.remove(&id));
    if let Some(c) = gone { c.stop(); }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_keyFrame(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(c) = client(id) { c.request_key_frame(); } }

/// `points` 依次是每个触点的编号、横坐标、纵坐标。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_touch(env: JNIEnv, _c: JClass, id: jlong, action: jint, points: JIntArray, index: jint) {
    let Some(c) = client(id) else { return };
    let mut raw = vec![0; env.get_array_length(&points).unwrap_or(0) as usize];
    if env.get_int_array_region(&points, 0, &mut raw).is_err() { return; }
    let points: Vec<Point> = raw.chunks_exact(3).map(|p| Point { id: p[0], x: p[1], y: p[2] }).collect();
    c.touch(Action::from_index(action), &points, usize::try_from(index).unwrap_or(usize::MAX));
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_releaseTouch(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(c) = client(id) { c.release_touch(); } }

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_carlife_CarLifeNative_key(_e: JNIEnv, _c: JClass, id: jlong, code: jint) { if let Some(c) = client(id) { c.key(code); } }

