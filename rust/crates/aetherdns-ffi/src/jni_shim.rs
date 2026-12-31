//! Thin JNI shim for `app.aetherdns.native.NativeBridge`.
//!
//! Exactly seven JNI functions and three callbacks are exported. Each entry
//! point delegates to the same handle-table operations as the C ABI and
//! contains panics at the boundary.

use std::panic::{AssertUnwindSafe, catch_unwind};

use aetherdns_core_rs::resolver::result;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{Global, JObject, JString};
use jni::sys::{jint, jlong};
use jni::{EnvUnowned, JValue, JavaVM, jni_sig, jni_str};

use crate::c_api::{
    CallbackSink, create_engine, destroy_engine, last_create_error, lookup, network_changed,
    set_last_create_error, start_engine, stop_engine,
};

pub(crate) struct JniCallbacks {
    vm: JavaVM,
    callbacks: Global<JObject<'static>>,
}

impl JniCallbacks {
    pub(crate) fn protect_socket(&self, fd: i32) -> bool {
        let vm = self.vm.clone();
        let callbacks = &self.callbacks;
        catch_unwind(AssertUnwindSafe(|| {
            vm.attach_current_thread(|env| -> jni::errors::Result<bool> {
                let ret = env.call_method(
                    callbacks.as_obj(),
                    jni_str!("protectSocket"),
                    jni_sig!("(I)Z"),
                    &[JValue::Int(fd)],
                )?;
                Ok(ret.z()?)
            })
            .unwrap_or(false)
        }))
        .unwrap_or(false)
    }

    pub(crate) fn on_state(&self, state: i32) {
        let vm = self.vm.clone();
        let callbacks = &self.callbacks;
        let _ = catch_unwind(AssertUnwindSafe(|| {
            let _ = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
                let _ = env.call_method(
                    callbacks.as_obj(),
                    jni_str!("onState"),
                    jni_sig!("(I)V"),
                    &[JValue::Int(state)],
                )?;
                Ok(())
            });
        }));
    }

    pub(crate) fn on_log(&self, level: i32, code: &str, message: &str) {
        let vm = self.vm.clone();
        let callbacks = &self.callbacks;
        let _ = catch_unwind(AssertUnwindSafe(|| {
            let _ = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
                let code_j = env.new_string(code)?;
                let message_j = env.new_string(message)?;
                let _ = env.call_method(
                    callbacks.as_obj(),
                    jni_str!("onLog"),
                    jni_sig!("(ILjava/lang/String;Ljava/lang/String;)V"),
                    &[
                        JValue::Int(level),
                        JValue::Object(&code_j),
                        JValue::Object(&message_j),
                    ],
                )?;
                Ok(())
            });
        }));
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_aetherdns_native_NativeBridge_nativeCreate<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    config_json: JString<'local>,
    callbacks: JObject<'local>,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            let config = match config_json.try_to_string(env) {
                Ok(config) => config,
                Err(_) => {
                    set_last_create_error("INVALID_CONFIG: config: unreadable Java string");
                    return Ok(0);
                }
            };
            let callbacks_global = match env.new_global_ref(callbacks) {
                Ok(global) => global,
                Err(_) => {
                    set_last_create_error("PANIC: failed to retain callback reference");
                    return Ok(0);
                }
            };
            let vm = env.get_java_vm()?;
            let sink = CallbackSink::Jni(JniCallbacks {
                vm,
                callbacks: callbacks_global,
            });
            match create_engine(&config, sink) {
                Ok(id) => Ok(id as jlong),
                Err((_code, message)) => {
                    set_last_create_error(message);
                    Ok(0)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_aetherdns_native_NativeBridge_nativeStart<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    handle: jlong,
    tun_fd: jint,
) -> jint {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jint> {
            Ok(
                catch_unwind(AssertUnwindSafe(|| start_engine(handle as u64, tun_fd)))
                    .unwrap_or(result::PANIC),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_aetherdns_native_NativeBridge_nativeStop<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<()> {
            let _ = catch_unwind(AssertUnwindSafe(|| stop_engine(handle as u64)));
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_aetherdns_native_NativeBridge_nativeDestroy<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<()> {
            let _ = catch_unwind(AssertUnwindSafe(|| destroy_engine(handle as u64)));
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_aetherdns_native_NativeBridge_nativeGetStats<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let json = catch_unwind(AssertUnwindSafe(|| {
                lookup(handle as u64)
                    .map(|engine| engine.stats_json())
                    .unwrap_or_default()
            }))
            .unwrap_or_default();
            JString::from_str(env, json)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_aetherdns_native_NativeBridge_nativeGetLastError<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let message = catch_unwind(AssertUnwindSafe(|| {
                if handle == 0 {
                    last_create_error()
                } else {
                    lookup(handle as u64)
                        .map(|engine| engine.get_error())
                        .unwrap_or_else(|| "NOT_RUNNING: unknown handle".to_string())
                }
            }))
            .unwrap_or_else(|_| "PANIC: getLastError failed".to_string());
            JString::from_str(env, message)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_aetherdns_native_NativeBridge_nativeOnNetworkChanged<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<()> {
            let _ = catch_unwind(AssertUnwindSafe(|| network_changed(handle as u64)));
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}
