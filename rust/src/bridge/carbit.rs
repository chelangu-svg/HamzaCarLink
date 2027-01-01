// SPDX-License-Identifier: GPL-3.0-only
use super::*;
use crate::carbit::{accepted, listening, Cable, Calibration, Capture, Host, Link, Options, Phone};
use jni::objects::JClass;
use jni::sys::{jboolean, jfloat, jlongArray};
use std::fs::File;
use std::os::fd::FromRawFd;

static LINKS: Registry<Link> = Registry::new();

impl Host for Target {
    fn log(&self, line: &str) { self.line("log", line); }
    fn client_info(&self, json: &str) { self.line("clientInfo", json); }
    fn car_bluetooth(&self, json: &str) { self.line("carBluetooth", json); }
    fn answer(&self, command: i32) -> Option<Vec<u8>> {
        self.call(|e, t| {
            let a: JByteArray = e.call_method(t, "answer", "(I)[B", &[command.into()])?.l()?.into();
            if a.is_null() { Ok(None) } else { e.convert_byte_array(&a).map(Some) }
        }).flatten()
    }
    fn allowed(&self, local: &str) -> bool {
        self.call(|e, t| { let s = text(e, Some(local))?; e.call_method(t, "allowed", "(Ljava/lang/String;)Z", &[(&s).into()])?.z() }).unwrap_or(false)
    }
    fn configure(&self, c: &Capture) {
        self.send("configure", "(IIIIII)V", &[c.width.into(), c.height.into(), c.encode_width.into(), c.encode_height.into(), c.fps.into(), c.bit_rate.into()]);
    }
    fn start_video(&self) -> bool { self.call(|e, t| e.call_method(t, "startVideo", "()Z", &[])?.z()).unwrap_or(false) }
    fn redraw(&self) { self.send("redraw", "()V", &[]); }
    fn streaming(&self) { self.send("streaming", "()V", &[]); }
    fn touch(&self, event: &[f32]) {
        self.call(|e, t| { let a = e.new_float_array(event.len() as jint)?; e.set_float_array_region(&a, 0, event)?; e.call_method(t, "touch", "([F)V", &[(&a).into()]).map(drop) });
    }
    fn key(&self, key: i32) { self.send("key", "(I)V", &[key.into()]); }
    fn closed(&self, reason: &str) { self.line("closed", reason); }
}

/// `cable`：0 CarBitLink 1 QDLink 2 无线。`fd` 归 Rust 所有，无线时不用。
/// `texts` 是品牌、厂商、型号；`numbers` 是系统版本、屏幕短边、长边、是否多点、是否详细日志；`calibration` 是横向比例和偏移、纵向比例和偏移。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_open<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, events: JObject<'a>, cable: jint, fd: jint, texts: JObjectArray<'a>, numbers: JIntArray<'a>, calibration: jni::objects::JFloatArray<'a>) -> jlong {
    let env = &mut env;
    // SAFETY: Kotlin 用 detachFd 交出了所有权。
    let file = (cable != 2 && fd >= 0).then(|| unsafe { File::from_raw_fd(fd) });
    let run = || -> R<jlong> {
        let [sdk, short, long, multi, verbose] = ints::<5>(env, &numbers)?;
        let mut c: [jfloat; 4] = [0.; 4];
        env.get_float_array_region(&calibration, 0, &mut c)?;
        let phone = Phone { brand: string(env, &texts, 0)?, manufacturer: string(env, &texts, 1)?, model: string(env, &texts, 2)?, sdk, short, long };
        let o = Options { phone, multi_touch: multi != 0, verbose: verbose != 0, calibration: Calibration { scale_x: c[0], offset_x: c[1], scale_y: c[2], offset_y: c[3] } };
        let host = Arc::new(Target::new(env, &events)?);
        Ok(LINKS.put(match file {
            Some(f) => Link::usb(f, if cable == 1 { Cable::Qd } else { Cable::CarBit }, host, o),
            None => Link::wireless(host, o),
        }))
    };
    let r = run();
    or_throw(env, r)
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_stop(mut env: JNIEnv, _c: JClass, id: jlong, reason: JString) {
    let reason: String = env.get_string(&reason).map(Into::into).unwrap_or_default();
    if let Some(l) = LINKS.get(id) { l.stop(&reason); }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_release(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(l) = LINKS.remove(id) { l.stop("released"); } }

/// `kind`：0 普通帧 1 关键帧 2 参数集。返回 false 表示车机在等新的关键帧。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_video(env: JNIEnv, _c: JClass, id: jlong, data: JByteArray, kind: jint) -> jboolean {
    let Some(l) = LINKS.get(id) else { return 1 };
    let p = &l.channels().pump;
    with_bytes(&env, &data, |b| if kind == 2 { p.config(b); true } else { p.frame(b, kind == 1) }).unwrap_or(true) as jboolean
}

/// `mode`：0 编码器重建，车机来取；1 编码器重建，我们推；2 换了码流，从关键帧重新开始。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_reset(_e: JNIEnv, _c: JClass, id: jlong, mode: jint) {
    if let Some(l) = LINKS.get(id) { let p = &l.channels().pump; if mode == 2 { p.restart() } else { p.reset(mode == 0) } }
}

/// 依次是请求、已发送、已编码、排队、丢弃的帧数。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_stats(env: JNIEnv, _c: JClass, id: jlong, verbose: jboolean) -> jlongArray {
    let s = LINKS.get(id).map(|l| { l.channels().set_verbose(verbose != 0); l.channels().stats() }).unwrap_or_default();
    let v = [s.requests, s.sent, s.encoded, s.queued, s.dropped].map(|x| x as jlong);
    match env.new_long_array(5) {
        Ok(a) => { let _ = env.set_long_array_region(&a, 0, &v); a.into_raw() }
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_listening(_e: JNIEnv, _c: JClass) -> jboolean { listening() as jboolean }
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_accepted(_e: JNIEnv, _c: JClass) -> jint { accepted() }

/// 请车机连回来，阻塞到车机回答或放弃。`local` 可以为空。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_link_CarBitLinkNative_hello(mut env: JNIEnv, _c: JClass, host: JString, local: JString, package: JString) -> jboolean {
    let mut text = |s: &JString| if s.is_null() { None } else { env.get_string(s).ok().map(String::from) };
    let (Some(host), local, Some(package)) = (text(&host).and_then(|h| h.parse().ok()), text(&local).and_then(|l| l.parse().ok()), text(&package)) else { return 0 };
    crate::carbit::hello::send(host, local, &package, 10930, std::time::Duration::from_secs(1)) as jboolean
}
