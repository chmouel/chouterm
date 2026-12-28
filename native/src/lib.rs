#[allow(
    non_camel_case_types,
    non_snake_case,
    non_upper_case_globals,
    dead_code,
    clippy::all
)]
mod vt {
    include!(concat!(env!("OUT_DIR"), "/vt.rs"));
}

use jni::{JNIEnv, objects::JObject, sys::jstring};
use std::{ffi::CStr, ptr::null_mut};

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_version(
    env: JNIEnv,
    _: JObject,
) -> jstring {
    let ptr = unsafe { vt::ghostty_version() };
    if ptr.is_null() {
        return null_mut();
    }
    let version = unsafe { CStr::from_ptr(ptr) };
    env.new_string(version.to_string_lossy())
        .map_or(null_mut(), |s| s.into_raw())
}
