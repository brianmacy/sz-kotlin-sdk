//! `SzLogging` native methods. Log callbacks call back into Kotlin: each registration keeps a
//! global reference to a Kotlin `NativeLogSink` and calls its `deliver(...)` on the thread that
//! logged, attaching that thread to the JVM when needed.
//!
//! Logging is process-global native state: each method calls an `SzLogging` associated
//! function directly, with no environment, so it works before the first environment and after
//! `destroy()`.
//!
//! sz-rust-sdk's v5 logging passes each closure to native with a release hook: native drops the
//! closure (and with it the sink's global reference) exactly once, when the registration is gone
//! and no invocation is in flight. That can be on a native thread that finishes the last
//! invocation; `jni::refs::Global`'s `Drop` attaches such a thread for the `DeleteGlobalRef`.

use crate::bridge::{Outcome, new_string, optional_string, run};
use crate::errors::Raised;
use jni::objects::{JClass, JObject, JObjectArray, JString, JValue};
use jni::refs::Global;
use jni::sys::{jboolean, jint, jlong};
use jni::vm::JavaVM;
use jni::{Env, EnvUnowned, jni_sig, jni_str};
use std::ffi::c_void;
use sz_rust_sdk::prelude::*;

fn level(value: jint) -> Outcome<SzLogLevel> {
    usize::try_from(value)
        .ok()
        .and_then(|i| SzLogLevel::ALL.get(i).copied())
        .ok_or_else(|| Raised::new("SzBadInputError", format!("unknown log level {value}")).into())
}

fn format(value: jint) -> Outcome<SzLogFormat> {
    usize::try_from(value)
        .ok()
        .and_then(|i| SzLogFormat::ALL.get(i).copied())
        .ok_or_else(|| Raised::new("SzBadInputError", format!("unknown log format {value}")).into())
}

/// `present` bits of `NativeLogSink.deliver`: which optional record fields are set.
const HAS_TIMESTAMP: jint = 1;
const HAS_THREAD_ID: jint = 2;

/// The `present` bits for a record's optional numeric fields.
fn present_bits(timestamp_ns: Option<i64>, thread_id: Option<u64>) -> jint {
    let mut bits = 0;
    if timestamp_ns.is_some() {
        bits |= HAS_TIMESTAMP;
    }
    if thread_id.is_some() {
        bits |= HAS_THREAD_ID;
    }
    bits
}

/// A log callback that forwards records to a Kotlin `NativeLogSink`.
fn forwarder(env: &mut Env<'_>, sink: &JObject<'_>) -> Outcome<SzLogCallback> {
    if sink.is_null() {
        return Err(Raised::new("SzBadInputError", "unexpected null log callback").into());
    }
    let vm: JavaVM = env.get_java_vm()?;
    let sink: Global<JObject<'static>> = env.new_global_ref(sink)?;
    Ok(Box::new(move |record: &SzLogRecord<'_>| {
        let level = record.level() as jint;
        let module = record.module();
        let message = record.message();
        let session = record.session();
        let timestamp_ns = record.timestamp_ns();
        // The OS thread id, as Kotlin's Long (same bits).
        let thread_id = record.thread_id();
        let present = present_bits(timestamp_ns, thread_id);
        // NativeLogSink.deliver never throws (it hands a callback's exception to the thread's
        // uncaught-exception handler), so the only failures here are JNI failures such as an
        // OutOfMemoryError, which the JVM reports itself; a log callback has no caller to
        // return them to.
        let _ = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
            let module = env.new_string(module.as_ref())?;
            let message = env.new_string(message.as_ref())?;
            let session = match &session {
                Some(name) => env.new_string(name.as_ref())?.into(),
                None => JObject::null(),
            };
            env.call_method(
                sink.as_obj(),
                jni_str!("deliver"),
                jni_sig!("(ILjava/lang/String;Ljava/lang/String;JJLjava/lang/String;I)V"),
                &[
                    JValue::Int(level),
                    JValue::Object(&module),
                    JValue::Object(&message),
                    JValue::Long(timestamp_ns.unwrap_or(0)),
                    JValue::Long(thread_id.unwrap_or(0).cast_signed()),
                    JValue::Object(&session),
                    JValue::Int(present),
                ],
            )?;
            Ok(())
        });
    }))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logRegister<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    min_level: jint,
    log_format: jint,
    thread_local: jboolean,
    sink: JObject<'local>,
) -> jlong {
    run(&mut env, |env| {
        let options = SzLogCallbackOptions::new(level(min_level)?).format(format(log_format)?);
        let callback = forwarder(env, &sink)?;
        let registration = if thread_local {
            SzLogging::register_thread_local_callback(options, callback)?
        } else {
            SzLogging::register_callback(options, callback)?
        };
        Ok(Box::into_raw(Box::new(registration)) as jlong)
    })
}

/// Takes back a registration handed to Kotlin by `logRegister`.
///
/// # Safety
/// `handle` must come from `logRegister` and not have been passed here before (the Kotlin
/// registration object guarantees both).
unsafe fn take(handle: jlong) -> Box<SzLogRegistration> {
    unsafe { Box::from_raw(handle as *mut c_void as *mut SzLogRegistration) }
}

/// Borrows a registration handed to Kotlin by `logRegister`.
///
/// # Safety
/// `handle` must come from `logRegister` and not have been passed to `take` yet; the Kotlin
/// registration object holds its lock across this call, so `take` cannot run meanwhile.
unsafe fn borrow<'a>(handle: jlong) -> &'a SzLogRegistration {
    unsafe { &*(handle as *const c_void as *const SzLogRegistration) }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logSetCallbackLevel<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    min_level: jint,
) {
    run(&mut env, |_| {
        let min_level = level(min_level)?;
        // SAFETY: see `borrow`.
        Ok(unsafe { borrow(handle) }.set_level(min_level)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logGetCallbackLevel<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    run(&mut env, |_| {
        // SAFETY: see `borrow`.
        Ok(unsafe { borrow(handle) }.level()? as jint)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logUnregister<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    run(&mut env, |_| {
        // SAFETY: see `take`.
        unsafe { take(handle) }.unregister();
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logLeak<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    run(&mut env, |_| {
        // SAFETY: see `take`.
        unsafe { take(handle) }.leak();
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logSetDefaultCallback<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    min_level: jint,
    log_format: jint,
    sink: JObject<'local>,
) {
    run(&mut env, |env| {
        let options = SzLogCallbackOptions::new(level(min_level)?).format(format(log_format)?);
        let callback = forwarder(env, &sink)?;
        Ok(SzLogging::set_default_callback(options, callback)?)
    })
}

/// Output types, as Kotlin's `SzLogOutputType` ordinals (the native `SZ_LOG_OUTPUT_*` values).
const OUTPUT_STDERR: jint = 0;
const OUTPUT_STDOUT: jint = 1;
const OUTPUT_FILE: jint = 2;
const OUTPUT_NULL: jint = 3;
const OUTPUT_CALLBACK: jint = 4;
const OUTPUT_FILE_APPEND: jint = 5;

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logSetDefaultOutput<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    output_type: jint,
    path: JString<'local>,
) {
    run(&mut env, |env| {
        let output = match (output_type, optional_string(env, &path)?) {
            (OUTPUT_STDERR, _) => SzLogOutput::Stderr,
            (OUTPUT_STDOUT, _) => SzLogOutput::Stdout,
            (OUTPUT_NULL, _) => SzLogOutput::Null,
            (OUTPUT_CALLBACK, _) => SzLogOutput::Callback,
            (OUTPUT_FILE, Some(path)) => SzLogOutput::file(path),
            (OUTPUT_FILE_APPEND, Some(path)) => SzLogOutput::append_file(path),
            (other, _) => {
                return Err(
                    Raised::new("SzBadInputError", format!("invalid log output {other}")).into(),
                );
            }
        };
        Ok(SzLogging::set_default_output(output)?)
    })
}

/// The output type and, for a file, its path.
fn output_parts(output: &SzLogOutput) -> Outcome<(jint, Option<String>)> {
    Ok(match output {
        SzLogOutput::Stderr => (OUTPUT_STDERR, None),
        SzLogOutput::Stdout => (OUTPUT_STDOUT, None),
        SzLogOutput::Null => (OUTPUT_NULL, None),
        SzLogOutput::Callback => (OUTPUT_CALLBACK, None),
        SzLogOutput::File { path, append } => {
            let output_type = if *append {
                OUTPUT_FILE_APPEND
            } else {
                OUTPUT_FILE
            };
            (output_type, Some(path.to_string_lossy().into_owned()))
        }
        other => {
            return Err(Raised::new("SzError", format!("unknown log output {other:?}")).into());
        }
    })
}

/// Returns the default output's type; stores a file output's path in `path[0]` (else null).
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logGetDefaultOutput<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JObjectArray<'local>,
) -> jint {
    run(&mut env, |env| {
        let (output_type, file) = output_parts(&SzLogging::get_default_output()?)?;
        let file = match file {
            Some(file) => new_string(env, &file)?.into(),
            None => JObject::null(),
        };
        path.set_element(env, 0, &file)?;
        Ok(output_type)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logGetDefaultFormat<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jint {
    run(&mut env, |_| {
        let format = SzLogging::get_default_format()?;
        format_ordinal(format)
    })
}

/// A format's Kotlin `SzLogFormat` ordinal.
fn format_ordinal(value: SzLogFormat) -> Outcome<jint> {
    SzLogFormat::ALL
        .iter()
        .position(|f| *f == value)
        .and_then(|i| jint::try_from(i).ok())
        .ok_or_else(|| Raised::new("SzError", format!("unknown log format {value}")).into())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logGetDefaultLevel<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jint {
    run(
        &mut env,
        |_| Ok(SzLogging::get_default_log_level()? as jint),
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logSetDefaultFormat<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    log_format: jint,
) {
    run(&mut env, |_| {
        Ok(SzLogging::set_default_format(format(log_format)?)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logSetDefaultLevel<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    min_level: jint,
) {
    run(&mut env, |_| {
        Ok(SzLogging::set_default_log_level(level(min_level)?)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_logEffectiveLevel<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jint {
    run(&mut env, |_| {
        Ok(SzLogging::get_effective_log_level()? as jint)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_levels_and_formats_follow_native_values() {
        assert_eq!(level(0).unwrap(), SzLogLevel::Trace);
        assert_eq!(level(6).unwrap(), SzLogLevel::Off);
        assert!(level(7).is_err());
        assert!(level(-1).is_err());
        assert_eq!(format(1).unwrap(), SzLogFormat::Jsonl);
        assert!(format(4).is_err());
        for (i, f) in SzLogFormat::ALL.iter().enumerate() {
            assert_eq!(format_ordinal(*f).unwrap(), jint::try_from(i).unwrap());
        }
    }

    #[test]
    fn test_present_bits_mark_the_set_fields() {
        assert_eq!(present_bits(None, None), 0);
        assert_eq!(present_bits(Some(5), None), HAS_TIMESTAMP);
        assert_eq!(present_bits(None, Some(7)), HAS_THREAD_ID);
        assert_eq!(
            present_bits(Some(5), Some(7)),
            HAS_TIMESTAMP | HAS_THREAD_ID
        );
    }

    #[test]
    fn test_output_parts_follow_kotlin_ordinals() {
        let parts = |o: SzLogOutput| output_parts(&o).unwrap();
        assert_eq!(parts(SzLogOutput::Stderr), (OUTPUT_STDERR, None));
        assert_eq!(parts(SzLogOutput::Stdout), (OUTPUT_STDOUT, None));
        assert_eq!(parts(SzLogOutput::Null), (OUTPUT_NULL, None));
        assert_eq!(parts(SzLogOutput::Callback), (OUTPUT_CALLBACK, None));
        assert_eq!(
            parts(SzLogOutput::file("a.log")),
            (OUTPUT_FILE, Some("a.log".to_string()))
        );
        assert_eq!(
            parts(SzLogOutput::append_file("a.log")),
            (OUTPUT_FILE_APPEND, Some("a.log".to_string()))
        );
    }
}
