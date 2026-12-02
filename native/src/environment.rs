//! The process's one `SzEnvironmentCore`, its one session, and the environment-level native
//! methods.
//!
//! The Kotlin `SzCoreEnvironment` owns the lifecycle: it allows one active environment, runs
//! every call under its lock, and destroys only when no call is in flight. This module keeps the
//! `sz_rust_sdk` environment and the session (one repository) that the engine, config manager
//! and diagnostic calls run on.

use crate::bridge::{Outcome, run, string};
use crate::errors::{ENVIRONMENT_DESTROYED, Raised};
use jni::EnvUnowned;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jlong};
use std::sync::{Arc, Mutex, MutexGuard};
use sz_rust_sdk::prelude::*;

/// The active environment and the session it opened at creation.
struct Active {
    environment: Arc<SzEnvironmentCore>,
    session: Arc<SzSessionCore>,
}

static ACTIVE: Mutex<Option<Active>> = Mutex::new(None);

fn slot() -> MutexGuard<'static, Option<Active>> {
    ACTIVE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn destroyed() -> Raised {
    Raised::new(
        ENVIRONMENT_DESTROYED,
        "The Senzing environment has already been destroyed.",
    )
}

/// The active environment (process-level calls: product, configurations).
pub fn current() -> Outcome<Arc<SzEnvironmentCore>> {
    slot()
        .as_ref()
        .map(|active| active.environment.clone())
        .ok_or_else(|| destroyed().into())
}

/// The active environment's session (repository-level calls).
pub fn session() -> Outcome<Arc<SzSessionCore>> {
    slot()
        .as_ref()
        .map(|active| active.session.clone())
        .ok_or_else(|| destroyed().into())
}

/// The engine of the active session.
pub fn engine() -> Outcome<Box<dyn SzEngine>> {
    Ok(session()?.get_engine()?)
}

/// The configuration manager of the active session.
pub fn config_manager() -> Outcome<Box<dyn SzConfigManager>> {
    Ok(session()?.get_config_manager()?)
}

/// The diagnostic of the active session.
pub fn diagnostic() -> Outcome<Box<dyn SzDiagnostic>> {
    Ok(session()?.get_diagnostic()?)
}

/// What `envCreate` starts: the runtime tier, then one session on a repository.
struct Request<'a> {
    instance_name: &'a str,
    runtime_settings: &'a str,
    verbose: bool,
    session_name: &'a str,
    session_settings: &'a str,
    config_id: Option<i64>,
}

fn create(request: &Request<'_>) -> Outcome<()> {
    let mut slot = slot();
    if slot.is_some() {
        return Err(Raised::new(
            "SzError",
            "Only one active SzEnvironment is permitted per process; destroy the existing instance first.",
        )
        .into());
    }
    let environment = SzEnvironmentCore::builder()
        .module_name(request.instance_name)
        .settings(request.runtime_settings)
        .verbose_logging(request.verbose)
        .build()?;
    let opened = environment
        .session_builder()
        .name(request.session_name)
        .settings(request.session_settings)
        .config_id(request.config_id)
        .open();
    match opened {
        Ok(session) => {
            *slot = Some(Active {
                environment,
                session: Arc::new(session),
            });
            Ok(())
        }
        Err(error) => {
            // The runtime started but the repository did not open: end the runtime too, so a
            // failed creation leaves nothing active. The open error is the one to report.
            let _ = environment.destroy();
            Err(error.into())
        }
    }
}

fn destroy() -> Outcome<()> {
    let taken = slot().take();
    match taken {
        // The environment's destroy closes the session; dropping it afterwards is a no-op.
        Some(active) => Ok(active.environment.destroy()?),
        None => Ok(()),
    }
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)] // One JNI argument per Kotlin parameter.
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_envCreate<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    instance_name: JString<'local>,
    runtime_settings: JString<'local>,
    verbose: jboolean,
    session_name: JString<'local>,
    session_settings: JString<'local>,
    has_config_id: jboolean,
    config_id: jlong,
) {
    run(&mut env, |env| {
        let instance_name = string(env, &instance_name)?;
        let runtime_settings = string(env, &runtime_settings)?;
        let session_name = string(env, &session_name)?;
        let session_settings = string(env, &session_settings)?;
        create(&Request {
            instance_name: &instance_name,
            runtime_settings: &runtime_settings,
            verbose,
            session_name: &session_name,
            session_settings: &session_settings,
            config_id: has_config_id.then_some(config_id),
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_envDestroy<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) {
    run(&mut env, |_| destroy())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_envGetActiveConfigId<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jlong {
    run(&mut env, |_| Ok(session()?.get_active_config_id()?))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_envReinitialize<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    config_id: jlong,
) {
    run(&mut env, |_| Ok(session()?.reinitialize(config_id)?))
}
