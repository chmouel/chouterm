use super::*;
use std::collections::VecDeque;
use std::ptr::null_mut;

const MAX_COPY: usize = 256 * 1024;

#[derive(Default)]
pub(super) struct Actions {
    pub clipboard: Option<String>,
    start: Option<Marker>,
    end: Option<Marker>,
    end_inclusive: bool,
}

// The terminal owns the screen. Tracked references survive scroll and reflow
// and lose their value when the referenced text leaves scrollback.
struct Marker(GhosttyTrackedGridRef);

impl Drop for Marker {
    fn drop(&mut self) {
        unsafe { ghostty_tracked_grid_ref_free(self.0) }
    }
}

pub(super) fn primary(term: GhosttyTerminal) -> bool {
    let mut screen = GHOSTTY_TERMINAL_SCREEN_ALTERNATE;
    unsafe {
        ghostty_terminal_get(
            term,
            GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN,
            from_mut(&mut screen).cast(),
        ) == GHOSTTY_SUCCESS
            && screen == GHOSTTY_TERMINAL_SCREEN_PRIMARY
    }
}

fn point(tag: GhosttyPointTag, x: u16, y: u32) -> GhosttyPoint {
    GhosttyPoint {
        tag,
        value: GhosttyPointValue {
            coordinate: GhosttyPointCoordinate { x, y },
        },
    }
}

impl Marker {
    fn cursor(term: GhosttyTerminal) -> Result<Self> {
        let (mut x, mut y) = (0u16, 0u16);
        let mut marker = null_mut();
        unsafe {
            check(ghostty_terminal_get(
                term,
                GHOSTTY_TERMINAL_DATA_CURSOR_X,
                from_mut(&mut x).cast(),
            ))?;
            check(ghostty_terminal_get(
                term,
                GHOSTTY_TERMINAL_DATA_CURSOR_Y,
                from_mut(&mut y).cast(),
            ))?;
            check(ghostty_terminal_grid_ref_track(
                term,
                point(GHOSTTY_POINT_TAG_ACTIVE, x, y.into()),
                &mut marker,
            ))?;
        }
        Ok(Self(marker))
    }

    fn position(&self) -> Result<GhosttyPointCoordinate> {
        let mut pos = GhosttyPointCoordinate::default();
        unsafe {
            check(ghostty_tracked_grid_ref_point(
                self.0,
                GHOSTTY_POINT_TAG_SCREEN,
                &mut pos,
            ))?;
        }
        Ok(pos)
    }
}

pub(super) unsafe extern "C" fn prompt(
    term: GhosttyTerminal,
    data: *mut c_void,
    event: *const GhosttyTerminalSemanticPrompt,
) {
    if !primary(term) {
        return;
    }
    let mut state = unsafe { &*data.cast::<RefCell<Replies>>() }.borrow_mut();
    let actions = &mut state.actions;
    match unsafe { (*event).kind } {
        GHOSTTY_SEMANTIC_PROMPT_OUTPUT_START => {
            actions.start = Marker::cursor(term).ok();
            actions.end = None;
        }
        GHOSTTY_SEMANTIC_PROMPT_COMMAND_END if actions.start.is_some() && actions.end.is_none() => {
            actions.end_inclusive = false;
            if unsafe {
                ghostty_terminal_get(
                    term,
                    GHOSTTY_TERMINAL_DATA_CURSOR_PENDING_WRAP,
                    from_mut(&mut actions.end_inclusive).cast(),
                )
            } == GHOSTTY_SUCCESS
            {
                actions.end = Marker::cursor(term).ok();
            }
        }
        GHOSTTY_SEMANTIC_PROMPT_PROMPT_START if actions.end.is_none() => actions.start = None,
        _ => {}
    }
}

pub(super) unsafe extern "C" fn clipboard(
    _: GhosttyTerminal,
    data: *mut c_void,
    request: *const GhosttyClipboardWrite,
) {
    // Capture a bounded plain-text offer. Only an explicit Android action
    // writes to the system clipboard. No remote read handler is installed.
    let request = unsafe { &*request };
    if request.contents_len == 0 {
        return;
    }
    let contents = unsafe { std::slice::from_raw_parts(request.contents, request.contents_len) };
    for content in contents {
        if content.data.len == 0 || content.data.len > MAX_COPY || content.mime.len != 10 {
            continue;
        }
        unsafe {
            if std::slice::from_raw_parts(content.mime.ptr, content.mime.len) != b"text/plain" {
                continue;
            }
            let bytes = std::slice::from_raw_parts(content.data.ptr, content.data.len);
            if let Ok(text) = std::str::from_utf8(bytes)
                && !text.contains('\0')
            {
                (*data.cast::<RefCell<Replies>>())
                    .borrow_mut()
                    .actions
                    .clipboard = Some(text.to_owned());
                break;
            }
        }
    }
}

unsafe extern "C" fn read_text(data: *mut c_void, _: GhosttyString, writer: GhosttyWriter) -> bool {
    let text = unsafe { &*data.cast::<GhosttyString>() };
    writer
        .write
        .is_some_and(|write| unsafe { write(writer.userdata, text.ptr, text.len) })
}

// Copy is all-or-nothing. Search retains the newest bytes of large histories.
struct TextBuffer {
    bytes: VecDeque<u8>,
    limit: usize,
    keep_tail: bool,
}

unsafe extern "C" fn write_text(data: *mut c_void, ptr: *const u8, len: usize) -> bool {
    if len == 0 {
        return true;
    }
    let out = unsafe { &mut *data.cast::<TextBuffer>() };
    let chunk = unsafe { std::slice::from_raw_parts(ptr, len) };
    let overflow = (out.bytes.len() + len).saturating_sub(out.limit);
    if overflow > 0 {
        if !out.keep_tail {
            return false;
        }
        out.bytes.drain(..overflow.min(out.bytes.len()));
    }
    out.bytes.extend(&chunk[len.saturating_sub(out.limit)..]);
    true
}

impl Terminal {
    pub fn paste(&self, bytes: &[u8]) -> Result<()> {
        let mime = GhosttyString {
            ptr: b"text/plain".as_ptr(),
            len: 10,
        };
        let mut text = GhosttyString {
            ptr: bytes.as_ptr(),
            len: bytes.len(),
        };
        let paste = GhosttyPaste {
            size: size_of::<GhosttyPaste>(),
            mimes: &mime,
            mimes_len: 1,
            reader: GhosttyMimeReader {
                read: Some(read_text),
                userdata: from_mut(&mut text).cast(),
            },
            // The UI confirms control characters and multiline pastes.
            allow_unsafe: true,
            ..Default::default()
        };
        let mut pasted = false;
        unsafe { check(ghostty_terminal_paste(self.term, &paste, &mut pasted)) }
    }

    pub fn clipboard(&self) -> Option<String> {
        self.replies.borrow_mut().actions.clipboard.take()
    }

    fn grid_ref(&self, at: GhosttyPoint) -> Result<GhosttyGridRef> {
        let mut cell = GhosttyGridRef::default();
        unsafe {
            check(ghostty_terminal_grid_ref(self.term, at, &mut cell))?;
        }
        Ok(cell)
    }

    pub fn link(&self, x: u16, y: u32) -> Result<String> {
        let cell = self.grid_ref(point(GHOSTTY_POINT_TAG_VIEWPORT, x, y))?;
        let mut uri = [0; 8192];
        let mut len = 0;
        unsafe {
            check(ghostty_grid_ref_hyperlink_uri(
                &cell,
                uri.as_mut_ptr(),
                uri.len(),
                &mut len,
            ))?;
        }
        if len == 0 {
            return Err(GHOSTTY_NO_VALUE);
        }
        String::from_utf8(uri[..len].to_vec()).map_err(|_| GHOSTTY_INVALID_VALUE)
    }

    pub fn metadata(&self, title: bool) -> Result<String> {
        let field = if title {
            GHOSTTY_TERMINAL_DATA_TITLE
        } else {
            GHOSTTY_TERMINAL_DATA_PWD
        };
        let mut value = GhosttyString::default();
        unsafe {
            check(ghostty_terminal_get(
                self.term,
                field,
                from_mut(&mut value).cast(),
            ))?;
            if value.len == 0 || value.len > 8192 {
                return Err(GHOSTTY_NO_VALUE);
            }
            Ok(
                String::from_utf8_lossy(std::slice::from_raw_parts(value.ptr, value.len))
                    .into_owned(),
            )
        }
    }

    pub(super) fn viewport(&self) -> Result<GhosttyTerminalScrollbar> {
        let mut bar = GhosttyTerminalScrollbar::default();
        unsafe {
            check(ghostty_terminal_get(
                self.term,
                GHOSTTY_TERMINAL_DATA_SCROLLBAR,
                from_mut(&mut bar).cast(),
            ))?;
        }
        Ok(bar)
    }

    fn freeze(&mut self) -> Result<()> {
        self.selection = None;
        let mut frozen = Box::<Terminal>::default();
        let mut decoder = null_mut();
        let mut len = 0;
        unsafe {
            let code = ghostty_snapshot_encode_buf(self.term, null_mut(), 0, &mut len);
            if code != GHOSTTY_OUT_OF_SPACE || len > 16 * 1024 * 1024 {
                return Err(GHOSTTY_OUT_OF_SPACE);
            }
            let mut bytes = vec![0; len];
            check(ghostty_snapshot_encode_buf(
                self.term,
                bytes.as_mut_ptr(),
                len,
                &mut len,
            ))?;
            check(ghostty_snapshot_decoder_new_buf(
                null(),
                &mut decoder,
                bytes.as_ptr(),
                len,
            ))?;
            let result = ghostty_snapshot_decoder_decode(decoder, &mut frozen.term);
            ghostty_snapshot_decoder_free(decoder);
            check(result)?;
        }
        frozen.init_render()?;
        let delta = self.viewport()?.offset as i32 - frozen.viewport()?.offset as i32;
        if delta != 0 {
            frozen.scroll(delta)?;
        }
        self.selection = Some(frozen);
        Ok(())
    }

    pub fn selection_frame(&mut self, delta: i32) -> Result<Vec<i32>> {
        if delta == 0 {
            self.freeze()?;
        }
        let frozen = self.selection.as_mut().ok_or(GHOSTTY_NO_VALUE)?;
        if delta != 0 {
            frozen.scroll(delta)?;
        }
        let mut data = frozen.frame(true)?;
        data.push(frozen.viewport()?.offset as i32);
        Ok(data)
    }

    pub fn last_output(&self) -> Result<String> {
        if !primary(self.term) {
            return Err(GHOSTTY_NO_VALUE);
        }
        let state = self.replies.borrow();
        let start = state
            .actions
            .start
            .as_ref()
            .ok_or(GHOSTTY_NO_VALUE)?
            .position()?;
        let mut end = state
            .actions
            .end
            .as_ref()
            .ok_or(GHOSTTY_NO_VALUE)?
            .position()?;
        if state.actions.end_inclusive {
            end.x = end.x.checked_add(1).ok_or(GHOSTTY_INVALID_VALUE)?;
        }
        if (start.y, start.x) >= (end.y, end.x) {
            return Err(GHOSTTY_NO_VALUE);
        }
        // OSC 133 D is exclusive. Ghostty selections include both endpoints.
        if end.x == 0 {
            end.y -= 1;
            unsafe {
                check(ghostty_terminal_get(
                    self.term,
                    GHOSTTY_TERMINAL_DATA_COLS,
                    from_mut(&mut end.x).cast(),
                ))?;
            }
        }
        self.extract(start.x, start.y, end.x - 1, end.y)
    }

    pub fn extract(&self, x: u16, y: u32, last_x: u16, last_y: u32) -> Result<String> {
        let selection = GhosttySelection {
            start: self.grid_ref(point(GHOSTTY_POINT_TAG_SCREEN, x, y))?,
            end: self.grid_ref(point(GHOSTTY_POINT_TAG_SCREEN, last_x, last_y))?,
            rectangle: false,
        };
        self.format_text(Some(selection), MAX_COPY)
    }

    pub fn history(&self) -> Result<String> {
        self.format_text(None, 8 * 1024 * 1024)
    }

    fn format_text(&self, selection: Option<GhosttySelection>, limit: usize) -> Result<String> {
        let mut formatter = null_mut();
        let mut out = TextBuffer {
            bytes: VecDeque::new(),
            limit,
            keep_tail: selection.is_none(),
        };
        unsafe {
            check(ghostty_formatter_terminal_new(
                null(),
                &mut formatter,
                self.term,
            ))?;
            let unwrap = true;
            let result = check(ghostty_formatter_set(
                formatter,
                GHOSTTY_FORMATTER_OPT_UNWRAP,
                (&raw const unwrap).cast(),
            ))
            .and_then(|_| {
                let Some(selection) = selection else {
                    return Ok(());
                };
                check(ghostty_formatter_set(
                    formatter,
                    GHOSTTY_FORMATTER_OPT_SELECTION,
                    (&raw const selection).cast(),
                ))
            })
            .and_then(|_| {
                check(ghostty_formatter_format(
                    formatter,
                    GhosttyWriter {
                        write: Some(write_text),
                        userdata: from_mut(&mut out).cast(),
                    },
                ))
            });
            ghostty_formatter_free(formatter);
            result?;
        }
        while out.bytes.front().is_some_and(|b| b & 0xc0 == 0x80) {
            out.bytes.pop_front();
        }
        String::from_utf8(out.bytes.into()).map_err(|_| GHOSTTY_INVALID_VALUE)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn history_truncates_at_a_utf8_boundary_but_copy_never_truncates() {
        let mut t = Terminal::new(20, 1).unwrap();
        t.write("before🌍after".as_bytes());
        assert_eq!(t.format_text(None, 7).unwrap(), "after");
        let selection = GhosttySelection {
            start: t.grid_ref(point(GHOSTTY_POINT_TAG_SCREEN, 0, 0)).unwrap(),
            end: t.grid_ref(point(GHOSTTY_POINT_TAG_SCREEN, 12, 0)).unwrap(),
            rectangle: false,
        };
        assert!(t.format_text(Some(selection), 7).is_err());
    }

    #[test]
    fn history_joins_soft_wraps_without_moving_the_viewport() {
        let mut t = Terminal::new(8, 3).unwrap();
        t.resize(8, 3, 10, 20).unwrap();
        t.write("abcdefghi\r\n猫🌍\r\nnext\r\nlast".as_bytes());
        t.scroll(-1).unwrap();
        let offset = t.viewport().unwrap().offset;
        assert_eq!(t.history().unwrap(), "abcdefghi\n猫🌍\nnext\nlast");
        assert_eq!(t.viewport().unwrap().offset, offset);
        t.write(b"\x1b[?1049h\x1b[Halt");
        assert_eq!(t.history().unwrap().trim(), "alt");
    }

    #[test]
    fn selection_survives_live_output_and_scroll() {
        let mut t = Terminal::new(8, 3).unwrap();
        t.resize(8, 3, 10, 20).unwrap();
        t.write("abcdefghi\r\n  猫🌍\r\nnext".as_bytes());
        let data = t.selection_frame(0).unwrap();
        assert_eq!(data.last(), Some(&1));
        t.write(b"\r\nmore\r\nmore");
        assert_eq!(t.selection_frame(-1).unwrap().last(), Some(&0));
        assert_eq!(
            t.selection.as_ref().unwrap().extract(2, 0, 5, 2).unwrap(),
            "cdefghi\n  猫🌍"
        );
        assert_eq!(t.viewport().unwrap().offset, 3);
    }

    #[test]
    fn selection_starts_at_scrolled_viewport_and_never_uses_hidden_primary_text() {
        let mut t = Terminal::new(12, 3).unwrap();
        t.resize(12, 3, 10, 20).unwrap();
        t.write(b"one\r\ntwo\r\nthree\r\nfour\r\nfive");
        t.scroll(-1).unwrap();
        assert_eq!(t.selection_frame(0).unwrap().last(), Some(&1));
        assert_eq!(
            t.selection.as_ref().unwrap().extract(0, 1, 2, 1).unwrap(),
            "two"
        );
        t.write(b"\x1b[?1049h\x1b[Hother\x1b[");
        assert_eq!(t.selection_frame(0).unwrap().last(), Some(&0));
        assert_eq!(
            t.selection.as_ref().unwrap().extract(0, 0, 4, 0).unwrap(),
            "other"
        );
    }

    #[test]
    fn split_link_and_metadata_survive_scrollback() {
        let mut t = Terminal::new(16, 3).unwrap();
        t.write(b"\x1b]0;title\x07\x1b]7;file://localhost/tmp\x1b\\\x1b]8;id=1;https://exa");
        t.write(b"mple.org\x1b\\docs\x1b]8;;\x07.\r\n1\r\n2\r\n3");
        assert_eq!(t.metadata(true).unwrap(), "title");
        assert_eq!(t.metadata(false).unwrap(), "file://localhost/tmp");
        t.scroll(-1).unwrap();
        assert_eq!(t.link(2, 0).unwrap(), "https://example.org");
        assert!(t.link(4, 0).is_err());
    }

    #[test]
    fn clipboard_offer_is_consumed_once_and_reads_do_not_return_data() {
        let mut t = Terminal::new(20, 3).unwrap();
        t.write(b"\x1b]52;c;aGVs");
        assert_eq!(t.clipboard(), None);
        t.write(b"bG8=\x07\x1b]52;c;?\x1b\\");
        assert!(!t.replies().unwrap().windows(8).any(|s| s == b"aGVsbG8="));
        assert_eq!(t.clipboard().as_deref(), Some("hello"));
        assert_eq!(t.clipboard(), None);
        t.write(b"\x1b]52;c;!!\x07\x1b]52;c;AA==\x07");
        assert_eq!(t.clipboard(), None);
    }

    #[test]
    fn paste_respects_terminal_modes_and_neutralizes_escapes() {
        let mut t = Terminal::new(20, 3).unwrap();
        t.paste(b"abc\ndef").unwrap();
        assert_eq!(t.replies().unwrap(), b"abc\rdef");
        t.write(b"\x1b[?2004h");
        t.paste(b"a\x1b[201~\nb").unwrap();
        assert_eq!(t.replies().unwrap(), b"\x1b[200~a [201~\nb\x1b[201~");
    }

    #[test]
    fn output_ending_in_the_last_column_includes_the_final_cell() {
        let mut t = Terminal::new(4, 3).unwrap();
        t.write(b"\x1b]133;C\x07abcd\x1b]133;D\x07");
        assert_eq!(t.last_output().unwrap(), "abcd");
    }

    #[test]
    fn copy_joins_soft_wraps_and_excludes_prompts() {
        let mut t = Terminal::new(8, 3).unwrap();
        t.write(b"hello\r\n");
        assert!(t.last_output().is_err());
        t.write(b"\x1b]133;A\x07$ \x1b]133;B\x07cmd\r\n\x1b]133;C\x07abcdefghi\r\nline2\r\n");
        assert!(t.last_output().is_err());
        t.write(b"\x1b]133;D;0\x07\x1b]133;A\x07$ ");
        assert_eq!(t.last_output().unwrap(), "abcdefghi\nline2");
        t.write(b"\x1b[?1049h");
        assert!(t.last_output().is_err());
        t.write(b"\x1b[?1049l");
        t.resize(16, 5, 10, 20).unwrap();
        assert_eq!(t.last_output().unwrap(), "abcdefghi\nline2");
        t.write(b"\x1b]133;B\x07cmd\r\n\x1b]133;C\x07new\x1b]133;D\x07$ ");
        assert_eq!(t.last_output().unwrap(), "new");
    }
}
