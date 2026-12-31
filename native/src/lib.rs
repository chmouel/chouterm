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
mod speech;
mod ssh;
mod terminal;

use jni::{
    JNIEnv,
    objects::{JByteArray, JIntArray, JObject},
    sys::{jboolean, jbyteArray, jint, jintArray, jlong, jstring},
};
use std::{cell::RefCell, collections::HashMap, ffi::CStr, ptr::null_mut};
use terminal::Terminal;

// Each session has a dedicated HandlerThread. No pointers cross JNI.
thread_local! {
    static IDLE: RefCell<HashMap<u32, Terminal>> = RefCell::new(HashMap::new());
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
) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(data) else {
        return 0;
    };
    with_terminal(&mut env, |t| Ok(t.write(&bytes))).unwrap_or(false) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_restore(
    env: JNIEnv,
    _: JObject,
    packet: JByteArray,
) -> jintArray {
    let Ok(bytes) = env.convert_byte_array(packet) else {
        return null_mut();
    };
    let Some(snapshot) = bytes.strip_prefix(&[3]) else {
        return null_mut();
    };
    let Ok(term) = Terminal::from_snapshot(snapshot) else {
        return null_mut();
    };
    let Ok(size) = term.dimensions() else {
        return null_mut();
    };
    SESSION.with_borrow_mut(|slot| *slot = Some(term));
    int_array(&env, &size)
}

fn switch_pane(previous: u32, next: u32) {
    SESSION.with_borrow_mut(|slot| {
        IDLE.with_borrow_mut(|idle| {
            if let Some(mut old) = slot.take()
                && previous != 0
            {
                old.selection = None;
                old.clipboard();
                let _ = old.notifications();
                idle.insert(previous, old);
            }
            *slot = idle.remove(&next);
        });
    });
}

fn idle_output(packet: &[u8]) -> Vec<terminal::DesktopNotification> {
    let Some((id, bytes)) = packet.split_at_checked(5) else {
        return Vec::new();
    };
    let channel = u32::from_le_bytes(id[1..].try_into().unwrap());
    IDLE.with_borrow_mut(|idle| {
        if let Some(t) = idle.get_mut(&channel) {
            t.write(bytes);
            // Background output must never trigger foreground actions.
            let _ = t.replies();
            t.clipboard();
            t.notifications()
        } else {
            Vec::new()
        }
    })
}

fn notifications_json(items: Vec<terminal::DesktopNotification>) -> Option<String> {
    if items.is_empty() {
        return None;
    }
    serde_json::to_string(&items).ok()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_switchPane(
    _: JNIEnv,
    _: JObject,
    previous: jlong,
    next: jlong,
) {
    switch_pane(previous as u32, next as u32);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_dropPane(
    _: JNIEnv,
    _: JObject,
    channel: jlong,
) {
    IDLE.with_borrow_mut(|idle| idle.remove(&(channel as u32)));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_idleOutput(
    env: JNIEnv,
    _: JObject,
    data: JByteArray,
) -> jstring {
    let Ok(packet) = env.convert_byte_array(data) else {
        return null_mut();
    };
    let Some(json) = notifications_json(idle_output(&packet)) else {
        return null_mut();
    };
    env.new_string(json).map_or(null_mut(), |s| s.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_scroll(
    mut env: JNIEnv,
    _: JObject,
    delta: jint,
) -> jboolean {
    with_terminal(&mut env, |t| t.scroll(delta))
        .unwrap_or(false)
        .into()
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
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_commandCursor(
    mut env: JNIEnv,
    _: JObject,
    x: jint,
    y: jint,
) -> jbyteArray {
    if !(0..1024).contains(&x) || !(0..512).contains(&y) {
        return null_mut();
    }
    with_terminal(&mut env, |t| {
        Ok(t.command_cursor(x as u16, y as u16).ok().flatten())
    })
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

// Placements found by the last frame, or null when they did not change.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_images(
    mut env: JNIEnv,
    _: JObject,
) -> jintArray {
    with_terminal(&mut env, |t| Ok(t.take_images()))
        .flatten()
        .map_or(null_mut(), |data| int_array(&env, &data))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_imagePixels(
    mut env: JNIEnv,
    _: JObject,
    id: jint,
) -> jintArray {
    with_terminal(&mut env, |t| t.image_pixels(id as u32))
        .flatten()
        .map_or(null_mut(), |data| int_array(&env, &data))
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
    IDLE.with_borrow_mut(HashMap::clear);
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
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_notifications(
    env: JNIEnv,
    _: JObject,
) -> jstring {
    terminal_string(env, |t| notifications_json(t.notifications()))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_TerminalNative_history(
    env: JNIEnv,
    _: JObject,
) -> jstring {
    terminal_string(env, |t| t.history().ok())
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
    palette: JIntArray,
) {
    let mut colors = [-1; 18];
    if env.get_int_array_region(&palette, 0, &mut colors).is_err() {
        return;
    }
    if !(0..=2).contains(&cursor) || lines < 0 {
        let _ = env.throw_new(
            "java/lang/IllegalArgumentException",
            "Invalid terminal preferences",
        );
        return;
    }
    with_terminal(&mut env, |t| {
        t.configure(light != 0, cursor as u32, lines as usize, &colors)
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn switching_preserves_live_pane_state_without_forwarding_hidden_actions() {
        let mut a = Terminal::new(10, 4).unwrap();
        a.write(b"a\r\nb\r\nc\r\nd");
        SESSION.with_borrow_mut(|slot| *slot = Some(a));
        switch_pane(7, 9);
        let mut b = Terminal::new(10, 2).unwrap();
        b.write(b"\x1b[?1049hB");
        SESSION.with_borrow_mut(|slot| *slot = Some(b));
        idle_output(b"\x02\x07\0\0\0\r\ne\x1b[6n\x1b]52;c;SGk=\x07");
        switch_pane(9, 7);
        SESSION.with_borrow_mut(|slot| {
            let t = slot.as_mut().unwrap();
            let frame = t.frame(true).unwrap();
            assert_eq!((frame[1], frame[7], frame[13]), (4, 0, b'b' as i32));
            t.scroll(-1).unwrap();
            assert_eq!(t.frame(true).unwrap()[13], b'a' as i32);
            assert!(t.clipboard().is_none());
            assert!(t.replies().unwrap().is_empty());
        });
        switch_pane(0, 9);
        assert!(IDLE.with_borrow(|idle| idle.is_empty()));
        SESSION.with_borrow_mut(|slot| {
            let frame = slot.take().unwrap().frame(true).unwrap();
            assert_eq!((frame[1], frame[7], frame[13]), (2, 1, b'B' as i32));
        });
    }

    #[test]
    fn pane_switching_keeps_osc_notifications_attributed_to_their_source_pane() {
        let mut a = Terminal::new(20, 4).unwrap();
        a.write(b"\x1b]9;from-a-before-switch\x07");
        // Unread notification is discarded on switch so it never leaks to pane B.
        SESSION.with_borrow_mut(|slot| *slot = Some(a));
        switch_pane(7, 9);

        let mut b = Terminal::new(20, 4).unwrap();
        b.write(b"\x1b]9;from-b\x07");
        assert_eq!(b.notifications().len(), 1);
        SESSION.with_borrow_mut(|slot| *slot = Some(b));

        // Idle output on pane A drains only pane A's notification and not pane B's.
        let mut packet = vec![2];
        packet.extend_from_slice(&7u32.to_le_bytes());
        packet.extend_from_slice(b"\x1b]777;notify;PaneA;Done\x07");
        let idle = idle_output(&packet);
        assert_eq!(idle.len(), 1);
        assert_eq!(idle[0].title, "PaneA");
        assert_eq!(idle[0].body, "Done");

        // Switching back to pane A has no leftover unread notifications.
        switch_pane(9, 7);
        SESSION.with_borrow_mut(|slot| {
            let t = slot.as_mut().unwrap();
            assert!(t.notifications().is_empty());
        });
        switch_pane(0, 9);
        SESSION.with_borrow_mut(|slot| {
            slot.take();
        });
    }
}
