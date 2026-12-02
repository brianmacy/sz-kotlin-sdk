//! `SzProduct`, `SzDiagnostic` and error-category native methods.

use crate::bridge::{Outcome, new_string, run, string};
use crate::environment::{current, diagnostic};
use jni::objects::{JClass, JString};
use jni::sys::jlong;
use jni::{Env, EnvUnowned};
use sz_rust_sdk::prelude::*;
use sz_rust_sdk_ffi::helpers::{error_categories_json, error_category};

fn text<'local>(
    env: &mut EnvUnowned<'local>,
    body: impl FnOnce(&mut Env<'local>) -> Outcome<String>,
) -> JString<'local> {
    run(env, |env| {
        let result = body(env)?;
        new_string(env, &result)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_getLicense<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    text(&mut env, |_| Ok(current()?.get_product()?.get_license()?))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_getVersion<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    text(&mut env, |_| Ok(current()?.get_product()?.get_version()?))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_getRepositoryInfo<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    text(&mut env, |_| Ok(diagnostic()?.get_repository_info()?))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_checkRepositoryPerformance<
    'local,
>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    seconds_to_run: jlong,
) -> JString<'local> {
    text(&mut env, |_| {
        Ok(diagnostic()?.check_repository_performance(seconds_to_run)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_purgeRepository<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    expected_repository_id: JString<'local>,
) {
    run(&mut env, |env| {
        let expected_repository_id = string(env, &expected_repository_id)?;
        Ok(diagnostic()?.purge_repository(&expected_repository_id)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_getFeature<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    feature_id: jlong,
) -> JString<'local> {
    text(&mut env, |_| Ok(diagnostic()?.get_feature(feature_id)?))
}

/// The error category libSz names for a native error code (`SzError_getCategory`; `SzError` for
/// unknown codes).
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_errorCategory<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    code: jlong,
) -> JString<'local> {
    text(&mut env, |_| Ok(error_category(code).to_string()))
}

/// Every error category libSz names with its parent (`SzError_getCategories`), as JSON.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_brianmacy_sz_internal_Native_errorCategories<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    text(&mut env, |_| Ok(error_categories_json().to_string()))
}
