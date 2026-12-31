// SPDX-License-Identifier: GPL-3.0-only
//! 与 Kotlin 的唯一接口。对象用编号代表，停掉以后再调用只会什么都不做，不会访问已释放的内存。
mod aap;
mod carbit;
mod carlife;
mod iccoa;
mod receiver;

use jni::objects::{GlobalRef, JByteArray, JIntArray, JObject, JObjectArray, JString, JValue};
use jni::sys::{jint, jlong};
use jni::{JNIEnv, JavaVM};
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

type R<T> = jni::errors::Result<T>;

/// 按编号存放正在使用的对象。
struct Registry<T>(Mutex<Option<HashMap<jlong, Arc<T>>>>);
static NEXT: AtomicI64 = AtomicI64::new(1);

impl<T> Registry<T> {
    const fn new() -> Self { Self(Mutex::new(None)) }
    fn lock(&self) -> MutexGuard<'_, Option<HashMap<jlong, Arc<T>>>> { self.0.lock().unwrap_or_else(|e| e.into_inner()) }
    fn get(&self, id: jlong) -> Option<Arc<T>> { self.lock().as_ref()?.get(&id).cloned() }
    fn put(&self, t: T) -> jlong {
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        self.lock().get_or_insert_with(HashMap::new).insert(id, Arc::new(t));
        id
    }
    fn remove(&self, id: jlong) -> Option<Arc<T>> { self.lock().as_mut()?.remove(&id) }
}

/// 接收回调的 Kotlin 对象。对方抛出的异常记在系统日志里，不影响连接。
struct Target { vm: JavaVM, object: GlobalRef }

impl Target {
    fn new(env: &mut JNIEnv, o: &JObject) -> R<Self> { Ok(Self { vm: env.get_java_vm()?, object: env.new_global_ref(o)? }) }

    fn call<T>(&self, body: impl FnOnce(&mut JNIEnv, &JObject) -> R<T>) -> Option<T> {
        // 线程第一次回调时挂到虚拟机上，退出时自动摘下，不用每帧都挂一次。
        let mut env = self.vm.attach_current_thread_as_daemon().ok()?;
        // 每次回调都放在自己的局部引用帧里，长期运行的线程才不会越积越多。
        env.with_local_frame(8, |env| {
            let r = body(env, &self.object);
            if env.exception_check().unwrap_or(false) { let _ = env.exception_describe(); let _ = env.exception_clear(); }
            r
        }).ok()
    }
    fn send(&self, method: &str, signature: &str, args: &[JValue]) { self.call(|e, t| e.call_method(t, method, signature, args).map(drop)); }
    fn line(&self, method: &str, s: &str) {
        self.call(|e, t| { let s = text(e, Some(s))?; e.call_method(t, method, "(Ljava/lang/String;)V", &[(&s).into()]).map(drop) });
    }
}

fn text<'a>(env: &mut JNIEnv<'a>, s: Option<&str>) -> R<JObject<'a>> { s.map_or(Ok(JObject::null()), |s| env.new_string(s).map(Into::into)) }

fn ints<const N: usize>(env: &mut JNIEnv, a: &JIntArray) -> R<[jint; N]> {
    let mut out = [0; N];
    env.get_int_array_region(a, 0, &mut out)?;
    Ok(out)
}

fn string(env: &mut JNIEnv, a: &JObjectArray, i: jint) -> R<String> {
    let s: JString = env.get_object_array_element(a, i)?.into();
    let s = env.get_string(&s)?.into();
    Ok(s)
}

fn invalid(what: &'static str) -> jni::errors::Error { jni::errors::Error::WrongJValueType(what, "value") }

/// 出错时在 Kotlin 一侧抛出 IllegalArgumentException。
fn or_throw<T: Default>(env: &mut JNIEnv, r: R<T>) -> T {
    r.unwrap_or_else(|e| {
        if !env.exception_check().unwrap_or(true) { let _ = env.throw_new("java/lang/IllegalArgumentException", e.to_string()); }
        T::default()
    })
}

/// 把数组的前 `len` 个字节读进这个线程自己的缓冲区，不用每帧都申请内存。
fn with_bytes<T>(env: &JNIEnv, a: &JByteArray, f: impl FnOnce(&[u8]) -> T) -> Option<T> {
    thread_local!(static BUFFER: std::cell::Cell<Vec<i8>> = const { std::cell::Cell::new(Vec::new()) });
    let mut b = BUFFER.take();
    b.resize(env.get_array_length(a).ok()? as usize, 0);
    let ok = env.get_byte_array_region(a, 0, &mut b).is_ok();
    // SAFETY: i8 和 u8 的大小、对齐相同，任何位模式都有效。
    let r = ok.then(|| f(unsafe { std::slice::from_raw_parts(b.as_ptr().cast(), b.len()) }));
    BUFFER.set(b);
    r
}
