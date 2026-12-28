//! The part of the Android app that talks to Spotify. Kotlin reaches it through three functions,
//! see `android/app/src/main/java/app/mystify/android/core/Core.kt`.

mod api;
mod connect;
mod offline;
mod player;
mod view;
include!(concat!(env!("OUT_DIR"), "/connect/mod.rs"));

use api::App;
use jni::objects::{JByteArray, JClass, JObject, JString};
use jni::sys::{jlong, jstring};
use jni::JNIEnv;
use serde_json::{json, Value};
use std::panic::{catch_unwind, AssertUnwindSafe};
#[cfg(target_os = "android")]
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::OnceLock;
use std::time::Duration;
use tokio::runtime::Runtime;

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static APP: OnceLock<App> = OnceLock::new();
static ZONE: OnceLock<String> = OnceLock::new();
#[cfg(target_os = "android")]
static ANDROID_CONTEXT_READY: AtomicBool = AtomicBool::new(false);

fn string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn answer(env: &mut JNIEnv, v: &Value) -> jstring {
    env.new_string(v.to_string()).map_or(std::ptr::null_mut(), JString::into_raw)
}

/// cpal's AAudio backend asks Android for the audio service through the context set here.
fn init_android_context(env: &mut JNIEnv, context: &JObject) {
    #[cfg(target_os = "android")]
    {
        if ANDROID_CONTEXT_READY.swap(true, Ordering::SeqCst) {
            return;
        }
        let (Ok(vm), Ok(global)) = (env.get_java_vm(), env.new_global_ref(context)) else {
            ANDROID_CONTEXT_READY.store(false, Ordering::SeqCst);
            return;
        };
        let vm = vm.get_java_vm_pointer() as *mut std::ffi::c_void;
        let ctx = global.as_obj().as_raw() as *mut std::ffi::c_void;
        // Your Android context is a process-lifetime global reference; never drop it.
        std::mem::forget(global);
        unsafe { ndk_context::initialize_android_context(vm, ctx) };
    }
    #[cfg(not(target_os = "android"))]
    let _ = (env, context);
}

/// Must run before the others. A second call changes nothing.
#[no_mangle]
pub extern "system" fn Java_app_mystify_android_core_Native_init(
    mut env: JNIEnv, _: JClass, folder: JString, key: JByteArray, language: JString, zone: JString, context: JObject,
) {
    if APP.get().is_some() {
        return;
    }
    init_android_context(&mut env, &context);
    let (folder, language, zone) = (string(&mut env, &folder), string(&mut env, &language), string(&mut env, &zone));
    let key = env.convert_byte_array(&key).unwrap_or_default();
    mystify_core::user_data::set_data_home(folder.into());
    #[cfg(target_os = "android")]
    if let Ok(key) = key.try_into() {
        mystify_core::login::set_storage_key(key);
    }
    #[cfg(not(target_os = "android"))]
    drop(key);
    mystify_core::client::set_accept_language(Some(language).filter(|l| !l.is_empty()));
    let _ = ZONE.set(zone);
    mystify_core::time_zone::set_platform_lookup(|| ZONE.get().cloned());
    let runtime = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build();
    if let Ok(runtime) = runtime {
        let _ = RUNTIME.set(runtime);
        let _ = APP.set(App::default());
    }
}

/// Runs an operation of [`App::call`] and blocks until it is done.
/// Returns `{"ok": …}` or `{"err": "label"}`.
#[no_mangle]
pub extern "system" fn Java_app_mystify_android_core_Native_call(mut env: JNIEnv, _: JClass, op: JString, args: JString) -> jstring {
    let (op, args) = (string(&mut env, &op), string(&mut env, &args));
    // A panic must not cross into Java, where it would end the process.
    let result = catch_unwind(AssertUnwindSafe(|| {
        let (Some(runtime), Some(app)) = (RUNTIME.get(), APP.get()) else { return json!({"err": "failed"}) };
        let args = serde_json::from_str(&args).unwrap_or(Value::Null);
        match runtime.block_on(app.call(&op, &args)) {
            Ok(v) => json!({"ok": v}),
            Err(p) => json!({"err": p.0}),
        }
    }));
    let result = result.unwrap_or_else(|_| json!({"err": "failed"}));
    answer(&mut env, &result)
}

/// Blocks until the Connect state differs from `revision` or `patience_ms` have passed.
#[no_mangle]
pub extern "system" fn Java_app_mystify_android_core_Native_awaitState(
    mut env: JNIEnv, _: JObject, revision: jlong, patience_ms: jlong,
) -> jstring {
    let state = catch_unwind(|| {
        let connect = APP.get()?.connect()?;
        let state = RUNTIME.get()?.block_on(connect.changed(revision as u64, Duration::from_millis(patience_ms.max(0) as u64)));
        serde_json::to_value(state).ok()
    });
    answer(&mut env, &state.ok().flatten().unwrap_or(Value::Null))
}
