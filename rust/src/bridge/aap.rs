// SPDX-License-Identifier: GPL-3.0-only
use super::*;
use crate::aap::{micros, End, Host, Options, Screen, Session, Tls};
use crate::audio::Kind;
use crate::carbit::Calibration;
use jni::objects::{JClass, JFloatArray};
use jni::sys::{jboolean, jfloat};
use std::fs::File;
use std::os::fd::FromRawFd;
use std::time::Duration;

static LINKS: Registry<Arc<Session>> = Registry::new();

impl Host for Target {
    fn log(&self, line: &str) { self.line("log", line); }
    fn tls(&self, step: Tls, data: &[u8]) -> Result<Vec<u8>, String> {
        self.call(|e, t| {
            let a = e.byte_array_from_slice(data)?;
            let r: JByteArray = e.call_method(t, "tls", "(I[B)[B", &[(step as jint).into(), (&a).into()])?.l()?.into();
            if r.is_null() { Ok(None) } else { e.convert_byte_array(&r).map(Some) }
        }).flatten().ok_or_else(|| "TLS failed".into())
    }
    fn car(&self, name: &str) { self.line("car", name); }
    fn start_video(&self, s: &Screen) {
        self.send("startVideo", "(IIIIIII)V", &[s.width.into(), s.height.into(), s.left.into(), s.top.into(), s.visible_width.into(), s.visible_height.into(), s.fps.into()]);
    }
    fn focus(&self, projected: bool) { self.send("focus", "(Z)V", &[projected.into()]); }
    fn key_frame(&self) { self.send("keyFrame", "()V", &[]); }
    fn touch(&self, event: &[f32]) {
        self.call(|e, t| { let a = e.new_float_array(event.len() as jint)?; e.set_float_array_region(&a, 0, event)?; e.call_method(t, "touch", "([F)V", &[(&a).into()]).map(drop) });
    }
    fn key(&self, code: i32) { self.send("key", "(I)V", &[code.into()]); }
    fn muted(&self, music: bool) -> bool { self.call(|e, t| e.call_method(t, "muted", "(Z)Z", &[music.into()])?.z()).unwrap_or(false) }
    fn closed(&self, end: &End) {
        self.call(|e, t| {
            let (why, during, report) = (text(e, Some(&end.reason))?, text(e, Some(&end.during))?, text(e, Some(&end.report))?);
            e.call_method(t, "closed", "(Ljava/lang/String;Ljava/lang/String;ZZLjava/lang/String;)V", &[(&why).into(), (&during).into(), end.failed.into(), end.refused.into(), (&report).into()]).map(drop)
        });
    }
}

/// `fd` 归 Rust 所有。`texts` 是手机型号和编号；`calibration` 是横向比例和偏移、纵向比例和偏移。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_androidauto_AaNative_open<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, events: JObject<'a>, fd: jint, texts: JObjectArray<'a>, fps: jint, stall_ms: jint, calibration: JFloatArray<'a>) -> jlong {
    let env = &mut env;
    // SAFETY: Kotlin 用 detachFd 交出了所有权。
    let file = (fd >= 0).then(|| unsafe { File::from_raw_fd(fd) });
    let run = || -> R<jlong> {
        let file = file.ok_or(invalid("file descriptor"))?;
        let mut c: [jfloat; 4] = [0.; 4];
        env.get_float_array_region(&calibration, 0, &mut c)?;
        let o = Options { model: string(env, &texts, 0)?, instance: string(env, &texts, 1)?, fps, stall: Duration::from_millis(stall_ms.max(1) as u64),
            calibration: Calibration { scale_x: c[0], offset_x: c[1], scale_y: c[2], offset_y: c[3] } };
        Ok(LINKS.put(Session::start(file, Arc::new(Target::new(env, &events)?), o)))
    };
    let r = run();
    or_throw(env, r)
}

/// 礼貌地结束，之后会收到 closed。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_androidauto_AaNative_stop(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(l) = LINKS.get(id) { l.stop(); } }

/// closed 之后调用。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_androidauto_AaNative_release(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(l) = LINKS.remove(id) { l.stop(); } }

/// `kind`：0 普通帧 1 关键帧 2 参数集。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_androidauto_AaNative_video(env: JNIEnv, _c: JClass, id: jlong, data: JByteArray, kind: jint) {
    if let Some(l) = LINKS.get(id) { with_bytes(&env, &data, |b| if kind == 2 { l.codec(b) } else { l.frame(b, kind == 1, micros()) }); }
}

/// `kind`：0 开始 1 数据 2 结束 3 暂停 4 继续。返回 false 表示车机没有合适的通道，由手机自己播放。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_androidauto_AaNative_audio(env: JNIEnv, _c: JClass, id: jlong, lane: jint, kind: jint, rate: jint, channels: jint, pcm: JByteArray) -> jboolean {
    let Some(l) = LINKS.get(id) else { return 0 };
    let kind = match kind { 0 => Kind::Init(rate, channels), 1 => Kind::Data, 2 => Kind::Stop, 3 => Kind::Pause, _ => Kind::Resume };
    with_bytes(&env, &pcm, |b| l.sound(lane.max(0) as usize, kind, b)).unwrap_or(false) as jboolean
}

/// 单元测试没有安卓的文件描述符，由这里连上模拟车机。
#[cfg(debug_assertions)]
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_androidauto_AaNative_dial(_e: JNIEnv, _c: JClass, port: jint) -> jint {
    use std::os::fd::IntoRawFd;
    std::net::TcpStream::connect(("127.0.0.1", port as u16)).map_or(-1, |s| { let _ = s.set_nodelay(true); s.into_raw_fd() })
}
