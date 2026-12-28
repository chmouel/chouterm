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
mod ssh;
mod terminal;

use jni::{
    JNIEnv,
    objects::{JByteArray, JObject},
    sys::{jboolean, jbyteArray, jint, jintArray, jstring},
};
use std::{cell::RefCell, ffi::CStr, ptr::null_mut};
use terminal::Terminal;

// Each session has a dedicated HandlerThread. No pointers cross JNI.
thread_local! {
    static SESSION: RefCell<Option<Terminal>> = const { RefCell::new(None) };
}

fn with_terminal<T>(
    env: &mut JNIEnv,
    f: impl FnOnce(&mut Terminal) -> Result<T, i32>,
) -> Option<T> {
    let result =
        SESSION.with_borrow_mut(|slot| slot.as_mut().ok_or(vt::GHOSTTY_INVALID_VALUE).and_then(f));
    result
        .map_err(|code| {
            let _ = env.throw_new(
                "java/lang/IllegalStateException",
                format!("Ghostty error {code}"),
            );
        })
        .ok()
}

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

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_resize(
    mut env: JNIEnv,
    _: JObject,
    cols: jint,
    rows: jint,
    width: jint,
    height: jint,
) {
    if !(1..=1024).contains(&cols) || !(1..=512).contains(&rows) || width < 1 || height < 1 {
        let _ = env.throw_new(
            "java/lang/IllegalArgumentException",
            "Invalid terminal geometry",
        );
        return;
    }
    let (cols, rows) = (cols as u16, rows as u16);
    let result = SESSION.with_borrow_mut(|slot| {
        if slot.is_none() {
            *slot = Some(Terminal::new(cols, rows)?);
        }
        slot.as_mut()
            .unwrap()
            .resize(cols, rows, width as u32, height as u32)
    });
    if let Err(code) = result {
        let _ = env.throw_new(
            "java/lang/IllegalStateException",
            format!("Ghostty resize error {code}"),
        );
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_write(
    mut env: JNIEnv,
    _: JObject,
    data: JByteArray,
) {
    if let Ok(bytes) = env.convert_byte_array(data) {
        with_terminal(&mut env, |t| {
            t.write(&bytes);
            Ok(())
        });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_scroll(
    mut env: JNIEnv,
    _: JObject,
    delta: jint,
) {
    with_terminal(&mut env, |t| t.scroll(delta));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_mouse(
    mut env: JNIEnv,
    _: JObject,
    x: jint,
    y: jint,
    lines: jint,
) -> jbyteArray {
    with_terminal(&mut env, |t| t.mouse(x, y, lines))
        .flatten()
        .and_then(|bytes| env.byte_array_from_slice(&bytes).ok())
        .map_or(null_mut(), |array| array.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_key(
    mut env: JNIEnv,
    _: JObject,
    key: jint,
    mods: jint,
    text: JByteArray,
    base: jint,
) -> jbyteArray {
    let Ok(bytes) = env.convert_byte_array(text) else {
        return null_mut();
    };
    let Some(encoded) = with_terminal(&mut env, |t| {
        t.key(key as u32, mods as u16, &bytes, base as u32)
    }) else {
        return null_mut();
    };
    env.byte_array_from_slice(&encoded)
        .map_or(null_mut(), |s| s.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_replies(
    mut env: JNIEnv,
    _: JObject,
) -> jbyteArray {
    let Some(bytes) = with_terminal(&mut env, Terminal::replies) else {
        return null_mut();
    };
    env.byte_array_from_slice(&bytes)
        .map_or(null_mut(), |s| s.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_frame(
    mut env: JNIEnv,
    _: JObject,
    full: jboolean,
) -> jintArray {
    let Some(data) = with_terminal(&mut env, |t| t.frame(full != 0)) else {
        return null_mut();
    };
    int_array(&env, &data)
}

fn int_array(env: &JNIEnv, data: &[i32]) -> jintArray {
    let Ok(array) = env.new_int_array(data.len() as i32) else {
        return null_mut();
    };
    if env.set_int_array_region(&array, 0, data).is_err() {
        return null_mut();
    }
    array.into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_close(_: JNIEnv, _: JObject) {
    SESSION.with_borrow_mut(|slot| *slot = None);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_paste(
    mut env: JNIEnv,
    _: JObject,
    text: JByteArray,
) -> jbyteArray {
    let Ok(bytes) = env.convert_byte_array(text) else {
        return null_mut();
    };
    let Some(encoded) = with_terminal(&mut env, |t| {
        t.paste(&bytes)?;
        t.replies()
    }) else {
        return null_mut();
    };
    env.byte_array_from_slice(&encoded)
        .map_or(null_mut(), |s| s.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_selectionFrame(
    mut env: JNIEnv,
    _: JObject,
    delta: jint,
) -> jintArray {
    with_terminal(&mut env, |t| Ok(t.selection_frame(delta).ok()))
        .flatten()
        .map_or(null_mut(), |data| int_array(&env, &data))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_endSelection(
    mut env: JNIEnv,
    _: JObject,
) {
    with_terminal(&mut env, |t| {
        t.selection = None;
        Ok(())
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_selectedText(
    env: JNIEnv,
    _: JObject,
    start: jint,
    end: jint,
    cols: jint,
) -> jstring {
    terminal_string(env, |t| {
        if start < 0 || end < start || cols <= 0 {
            return None;
        }
        t.selection
            .as_ref()?
            .extract(
                (start % cols) as u16,
                (start / cols) as u32,
                (end % cols) as u16,
                (end / cols) as u32,
            )
            .ok()
    })
}

fn terminal_string(mut env: JNIEnv, read: impl FnOnce(&Terminal) -> Option<String>) -> jstring {
    let Some(value) = with_terminal(&mut env, |t| Ok(read(t))).flatten() else {
        return null_mut();
    };
    env.new_string(value).map_or(null_mut(), |s| s.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_link(
    env: JNIEnv,
    _: JObject,
    x: jint,
    y: jint,
) -> jstring {
    terminal_string(env, |t| t.link(x.try_into().ok()?, y.try_into().ok()?).ok())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_clipboard(
    env: JNIEnv,
    _: JObject,
) -> jstring {
    terminal_string(env, Terminal::clipboard)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_lastOutput(
    env: JNIEnv,
    _: JObject,
) -> jstring {
    terminal_string(env, |t| t.last_output().ok())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_metadata(
    env: JNIEnv,
    _: JObject,
    title: jboolean,
) -> jstring {
    terminal_string(env, |t| t.metadata(title != 0).ok())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_configure(
    mut env: JNIEnv,
    _: JObject,
    light: jboolean,
    cursor: jint,
    lines: jint,
) {
    if !(0..=2).contains(&cursor) || lines < 0 {
        let _ = env.throw_new(
            "java/lang/IllegalArgumentException",
            "Invalid terminal preferences",
        );
        return;
    }
    with_terminal(&mut env, |t| {
        t.configure(light != 0, cursor as u32, lines as usize)
    });
}
