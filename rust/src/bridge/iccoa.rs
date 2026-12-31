// SPDX-License-Identifier: GPL-3.0-only
use super::*;
use crate::audio::Kind;
use crate::iccoa::auth::{Key, Request};
use crate::iccoa::link::{Agreed, Events, Failure, Link, Ports, Sent};
use crate::iccoa::pairing;
use jni::objects::JClass;
use jni::sys::{jboolean, jstring};
use std::net::Ipv4Addr;

static LINKS: Registry<Link> = Registry::new();

impl Events for Target {
    fn bind(&self, fd: i32) -> bool { self.call(|e, t| e.call_method(t, "bind", "(I)Z", &[fd.into()])?.z()).unwrap_or(false) }
    fn authenticated(&self, local: Ipv4Addr, key: Key) -> bool {
        self.call(|e, t| {
            let (a, k) = (text(e, Some(&local.to_string()))?, e.byte_array_from_slice(&key)?);
            e.call_method(t, "authenticated", "(Ljava/lang/String;[B)Z", &[(&a).into(), (&k).into()])?.z()
        }).unwrap_or(false)
    }
    fn log(&self, line: &str) { self.line("log", line); }
    fn connected(&self) { self.send("connected", "()V", &[]); }
    fn refresh(&self) { self.send("refresh", "()V", &[]); }
    fn key(&self, action: i32, code: i32, android: i32) { self.send("key", "(III)V", &[action.into(), code.into(), android.into()]); }
    fn touch(&self, data: &[i32]) {
        self.call(|e, t| { let a = e.new_int_array(data.len() as jint)?; e.set_int_array_region(&a, 0, data)?; e.call_method(t, "touch", "([I)V", &[(&a).into()]).map(drop) });
    }
    fn play(&self, a: Agreed) {
        self.send("play", "(IIIIIZZZ)V", &[a.width.into(), a.height.into(), a.fps.into(), a.screen_width.into(), a.screen_height.into(), a.audio.into(), a.touch.into(), a.tcp.into()]);
    }
    fn video_stopped(&self, reason: &str) { self.line("videoStopped", reason); }
    fn failed(&self, why: Failure, detail: &str) {
        self.call(|e, t| { let d = text(e, Some(detail))?; e.call_method(t, "failed", "(ILjava/lang/String;)V", &[JValue::Int(why as jint), (&d).into()]).map(drop) });
    }
}

fn key(env: &JNIEnv, a: &JByteArray) -> R<Key> { with_bytes(env, a, |b| b.try_into().ok()).flatten().ok_or(invalid("session key")) }

/// `ports` 依次是控制、媒体、传感器、画面、触摸。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_create<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, events: JObject<'a>, ports: JIntArray<'a>, audio: jboolean) -> jlong {
    let env = &mut env;
    let mut build = || -> R<jlong> {
        let [control, media, sensor, rtsp, touch] = ints::<5>(env, &ports)?.map(|p| p as u16);
        Ok(LINKS.put(Link::new(Box::new(Target::new(env, &events)?), Ports { control, media, sensor, rtsp, touch }, audio != 0)))
    };
    let r = build();
    or_throw(env, r)
}

/// `texts` 依次是车机地址、本机地址、手机编号、手机型号。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_authenticate<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, id: jlong, texts: JObjectArray<'a>, port: jint, pin: JByteArray<'a>) -> jstring {
    let env = &mut env;
    let mut run = || -> R<jstring> {
        let link = LINKS.get(id).ok_or(invalid("closed link"))?;
        let mut address = |i| -> R<Ipv4Addr> { string(env, &texts, i)?.parse().map_err(|_| invalid("ip address")) };
        let (host, source) = (address(0)?, address(1)?);
        let (client_id, model) = (string(env, &texts, 2)?, string(env, &texts, 3)?);
        let pin = env.convert_byte_array(&pin)?;
        let result = link.authenticate(&Request { host, source, port: port as u16, pin: &pin, client_id: &client_id, model: &model });
        Ok(env.new_string(result)?.into_raw())
    };
    let r = run().map(|s| s as usize);
    or_throw(env, r) as jstring
}

/// 成功返回 null，失败返回原因。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_listen<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, id: jlong, local: JString<'a>, secret: JByteArray<'a>) -> jstring {
    let env = &mut env;
    let mut run = || -> R<usize> {
        let local: String = env.get_string(&local)?.into();
        let local = local.parse().map_err(|_| invalid("ip address"))?;
        let secret = key(env, &secret)?;
        let Some(link) = LINKS.get(id) else { return Ok(0) };
        match link.listen(local, secret) { Ok(()) => Ok(0), Err(e) => Ok(env.new_string(e.to_string())?.into_raw() as usize) }
    };
    let r = run();
    or_throw(env, r) as jstring
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_close(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(l) = LINKS.remove(id) { l.close(); } }

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_resetVideo(_e: JNIEnv, _c: JClass, id: jlong) { if let Some(l) = LINKS.get(id) { l.reset_video(); } }

/// `kind`：0 普通帧 1 关键帧 2 参数集。返回 0 没有发送 1 已发送 2 需要关键帧。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_video(env: JNIEnv, _c: JClass, id: jlong, data: JByteArray, kind: jint) -> jint {
    let Some(l) = LINKS.get(id) else { return 0 };
    with_bytes(&env, &data, |b| if kind == 2 { l.video_config(b); 1 } else { match l.video(b, kind == 1) { Sent::Dropped => 0, Sent::Done => 1, Sent::NeedKeyFrame => 2 } }).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_audioFrame(env: JNIEnv, _c: JClass, id: jlong, aac: JByteArray, age_us: jlong) {
    if let Some(l) = LINKS.get(id) { with_bytes(&env, &aac, |b| l.audio_frame(b, age_us)); }
}

/// `kind`：0 开始 1 数据 2 结束 3 暂停 4 继续，与 CarLife 的声音事件相同。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_offerAudio(env: JNIEnv, _c: JClass, id: jlong, lane: jint, kind: jint, rate: jint, channels: jint, pcm: JByteArray) {
    let Some(l) = LINKS.get(id) else { return };
    let lane = lane as usize;
    match kind {
        0 => l.offer_audio(lane, Kind::Init(rate, channels), &[]),
        1 => { with_bytes(&env, &pcm, |b| l.offer_audio(lane, Kind::Data, b)); }
        2 => l.offer_audio(lane, Kind::Stop, &[]),
        3 => l.offer_audio(lane, Kind::Pause, &[]),
        _ => l.offer_audio(lane, Kind::Resume, &[]),
    }
}

/// 取一个 20 毫秒的混音片段，返回字节数，还没到时间返回 0。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_readAudio(env: JNIEnv, _c: JClass, id: jlong, out: JByteArray) -> jint {
    let Some(l) = LINKS.get(id) else { return 0 };
    let mut b = [0u8; 3840];
    let n = l.read_audio(&mut b);
    let signed: &[i8] = unsafe { std::slice::from_raw_parts(b.as_ptr().cast(), n) };
    if env.set_byte_array_region(&out, 0, signed).is_ok() { n as jint } else { 0 }
}

/// `texts` 依次是手机编号、型号、配对码、直连地址。内容不合规返回 null。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_clientInfo<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, texts: JObjectArray<'a>, five_ghz: jboolean) -> JByteArray<'a> {
    let env = &mut env;
    let mut run = || -> R<JByteArray<'a>> {
        let [id, model, pin, mac] = [string(env, &texts, 0)?, string(env, &texts, 1)?, string(env, &texts, 2)?, string(env, &texts, 3)?];
        match pairing::client_info(&id, &model, &pin, &mac, five_ghz != 0) { Some(b) => env.byte_array_from_slice(&b), None => Ok(JObject::null().into()) }
    };
    run().unwrap_or_else(|_| JObject::null().into())
}

/// 成功返回名称、密码、地址、频率、是否热点；失败只返回一项，说明哪里不对。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_serverInfo<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, data: JByteArray<'a>) -> JObjectArray<'a> {
    let env = &mut env;
    let mut run = || -> R<JObjectArray<'a>> {
        let b = env.convert_byte_array(&data)?;
        let out = match pairing::server_info(&b) {
            Ok(n) => vec![n.ssid, n.passphrase, n.mac, n.frequency.to_string(), n.hotspot.to_string()],
            Err(e) => vec![e.to_string()],
        };
        let a = env.new_object_array(out.len() as jint, "java/lang/String", JObject::null())?;
        for (i, s) in out.iter().enumerate() { let s = env.new_string(s)?; env.set_object_array_element(&a, i as jint, s)?; }
        Ok(a)
    };
    run().unwrap_or_else(|_| JObject::null().into())
}

/// `candidates` 是网卡上的 “地址/前缀长度”。
#[no_mangle]
pub extern "system" fn Java_dev_caraalink_iccoa_IccoaNative_sourceAddress<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, owner: JString<'a>, candidates: JObjectArray<'a>) -> jstring {
    let env = &mut env;
    let mut run = || -> R<jstring> {
        let owner: String = env.get_string(&owner)?.into();
        let mut all = Vec::new();
        for i in 0..env.get_array_length(&candidates)? {
            let s = string(env, &candidates, i)?;
            if let Some((a, n)) = s.split_once('/') { if let (Ok(a), Ok(n)) = (a.parse(), n.parse()) { all.push((a, n)); } }
        }
        let found = owner.parse().ok().and_then(|o| pairing::source(o, &all));
        Ok(found.map(|a| env.new_string(a.to_string())).transpose()?.map_or(std::ptr::null_mut(), |s| s.into_raw()))
    };
    run().unwrap_or(std::ptr::null_mut())
}
