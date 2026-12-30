use super::*;
use serde::Serialize;
use std::collections::VecDeque;
use std::ptr::null_mut;

const MAX_COPY: usize = 256 * 1024;
const MAX_NOTIFICATIONS: usize = 16;
pub(crate) const MAX_NOTIFICATION_TITLE: usize = 120;
pub(crate) const MAX_NOTIFICATION_BODY: usize = 240;

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct DesktopNotification {
    pub title: String,
    pub body: String,
}

#[derive(Default)]
pub(super) struct Actions {
    pub clipboard: Option<String>,
    pub notifications: VecDeque<DesktopNotification>,
    start: Option<Marker>,
    end: Option<Marker>,
    end_inclusive: bool,
    command: Option<Marker>,
    command_start_wrap: bool,
}

fn invisible_format(c: char) -> bool {
    matches!(
        c,
        '\u{061C}'
            | '\u{200B}'..='\u{200F}'
            | '\u{202A}'..='\u{202E}'
            | '\u{2060}'..='\u{2069}'
            | '\u{FEFF}'
    )
}

pub(crate) fn sanitize_notification_text(raw: &str, max_chars: usize) -> String {
    let mut out = String::new();
    let mut count = 0;
    let mut pending_space = false;
    for c in raw.chars() {
        if invisible_format(c) {
            continue;
        }
        if matches!(c, '\r' | '\n' | '\t') || c.is_whitespace() {
            if !out.is_empty() {
                pending_space = true;
            }
            continue;
        }
        if c.is_control() {
            continue;
        }
        let need = 1 + usize::from(pending_space);
        if count + need > max_chars {
            break;
        }
        if pending_space {
            out.push(' ');
            count += 1;
            pending_space = false;
        }
        out.push(c);
        count += 1;
    }
    out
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

    fn position(&self, tag: GhosttyPointTag) -> Result<GhosttyPointCoordinate> {
        let mut pos = GhosttyPointCoordinate::default();
        unsafe {
            check(ghostty_tracked_grid_ref_point(self.0, tag, &mut pos))?;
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
        GHOSTTY_SEMANTIC_PROMPT_PROMPT_START => {
            if actions.end.is_none() {
                actions.start = None;
            }
        }
        GHOSTTY_SEMANTIC_PROMPT_INPUT_START => {
            actions.command = Marker::cursor(term).ok();
            actions.command_start_wrap = false;
            unsafe {
                let _ = ghostty_terminal_get(
                    term,
                    GHOSTTY_TERMINAL_DATA_CURSOR_PENDING_WRAP,
                    from_mut(&mut actions.command_start_wrap).cast(),
                );
            }
        }
        GHOSTTY_SEMANTIC_PROMPT_OUTPUT_START => {
            actions.command = None;
            actions.start = Marker::cursor(term).ok();
            actions.end = None;
        }
        GHOSTTY_SEMANTIC_PROMPT_COMMAND_END => {
            actions.command = None;
            if actions.start.is_some() && actions.end.is_none() {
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
        }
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

pub(super) unsafe extern "C" fn notification(
    _: GhosttyTerminal,
    data: *mut c_void,
    request: *const GhosttyTerminalDesktopNotification,
) {
    if request.is_null() {
        return;
    }
    let request = unsafe { &*request };
    let decode = |s: GhosttyString, limit: usize| -> String {
        if s.len == 0 || s.ptr.is_null() {
            return String::new();
        }
        let bytes = unsafe { std::slice::from_raw_parts(s.ptr, s.len) };
        sanitize_notification_text(&String::from_utf8_lossy(bytes), limit)
    };
    let title = decode(request.title, MAX_NOTIFICATION_TITLE);
    let body = decode(request.body, MAX_NOTIFICATION_BODY);
    if title.is_empty() && body.is_empty() {
        return;
    }
    let mut state = unsafe { &*data.cast::<RefCell<Replies>>() }.borrow_mut();
    let queue = &mut state.actions.notifications;
    if queue.len() >= MAX_NOTIFICATIONS {
        queue.pop_front();
    }
    queue.push_back(DesktopNotification { title, body });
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

    pub fn notifications(&self) -> Vec<DesktopNotification> {
        self.replies
            .borrow_mut()
            .actions
            .notifications
            .drain(..)
            .collect()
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
            .position(GHOSTTY_POINT_TAG_SCREEN)?;
        let mut end = state
            .actions
            .end
            .as_ref()
            .ok_or(GHOSTTY_NO_VALUE)?
            .position(GHOSTTY_POINT_TAG_SCREEN)?;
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

    // A shell's semantic prompt markers delimit editable command input. Mouse
    // reporting takes precedence in the caller, so this is only used when the
    // active program did not claim the tap.
    pub fn command_cursor(&mut self, x: u16, y: u16) -> Result<Option<Vec<u8>>> {
        if !primary(self.term) {
            return Ok(None);
        }
        let state = self.replies.borrow();
        let Some(command) = state.actions.command.as_ref() else {
            return Ok(None);
        };
        let mut start = command.position(GHOSTTY_POINT_TAG_SCREEN)?;
        let start_wrap = state.actions.command_start_wrap;
        drop(state);

        let bar = self.viewport()?;
        let data = self.frame(true)?;
        let cols = data[0] as usize;
        let rows = data[1] as usize;
        let offset = bar.offset as u32;
        let active_top = bar.total.saturating_sub(bar.len);
        if cols == 0 || rows == 0 || bar.offset != active_top {
            return Ok(None);
        }
        if start_wrap && start.x as usize + 1 == cols {
            start.x = cols as u16;
        }
        let (mut cursor_x, mut cursor_y) = (0u16, 0u16);
        let mut pending_wrap = false;
        unsafe {
            check(ghostty_terminal_get(
                self.term,
                GHOSTTY_TERMINAL_DATA_CURSOR_X,
                from_mut(&mut cursor_x).cast(),
            ))?;
            check(ghostty_terminal_get(
                self.term,
                GHOSTTY_TERMINAL_DATA_CURSOR_Y,
                from_mut(&mut cursor_y).cast(),
            ))?;
            check(ghostty_terminal_get(
                self.term,
                GHOSTTY_TERMINAL_DATA_CURSOR_PENDING_WRAP,
                from_mut(&mut pending_wrap).cast(),
            ))?;
        }
        if pending_wrap && usize::from(cursor_x) + 1 == cols {
            cursor_x += 1;
        }
        let cursor_x = usize::from(cursor_x);
        let cursor_y = usize::from(cursor_y);
        if cursor_x > cols || cursor_y >= rows {
            return Ok(None);
        }
        let cursor_screen_y = offset + cursor_y as u32;
        let tap_screen_y = offset + u32::from(y);
        if start.y > cursor_screen_y {
            return Ok(None);
        }

        let mut wraps = vec![false; rows];
        let mut cells = vec![vec![(false, false); cols]; rows];
        let mut at = 8;
        while at < data.len() {
            let header = data[at] as u32;
            at += 1;
            let row = (header & 0xffff) as usize;
            if row >= rows {
                return Ok(None);
            }
            wraps[row] = header & 0x10000 != 0;
            for col in 0..cols {
                if at + 4 > data.len() {
                    return Ok(None);
                }
                let flags = data[at + 2] as u32;
                let len = data[at + 3] as usize;
                at += 4;
                if at + len > data.len() {
                    return Ok(None);
                }
                cells[row][col] = (flags & (1 << 17) != 0, len != 0);
                at += len;
            }
        }

        let visible_start = start.y.saturating_sub(offset) as usize;
        if visible_start >= rows
            || cursor_y >= rows
            || usize::from(x) >= cols
            || tap_screen_y < start.y
            || tap_screen_y < offset
        {
            return Ok(None);
        }
        let tap_y = (tap_screen_y - offset) as usize;
        let mut end_y = visible_start;
        while end_y + 1 < rows && wraps[end_y] {
            end_y += 1;
        }
        if cursor_y > end_y {
            return Ok(None);
        }
        let mut end_x = if wraps[end_y] {
            cols
        } else {
            (0..cols)
                .rev()
                .find(|&col| cells[end_y][col].1 && !cells[end_y][col].0)
                .map_or(0, |col| col + 1)
        };
        if cursor_y == end_y {
            end_x = end_x.max(cursor_x);
        }
        if tap_y < visible_start
            || tap_y > end_y
            || (tap_y == visible_start && usize::from(x) < usize::from(start.x))
            || (tap_y == end_y && usize::from(x) > end_x)
        {
            return Ok(None);
        }

        let start_col = if start.y < offset {
            0
        } else {
            usize::from(start.x)
        };
        let offset_at = |row: usize, col: usize| -> Option<usize> {
            if row < visible_start || row > end_y || col > cols {
                return None;
            }
            let mut count = 0;
            for current in visible_start..=row {
                let first = if current == visible_start {
                    start_col
                } else {
                    0
                };
                let last = if current == row { col } else { cols };
                if first > last {
                    return None;
                }
                count += cells[current][first..last]
                    .iter()
                    .filter(|(spacer, _)| !spacer)
                    .count();
            }
            Some(count)
        };
        let Some(target) = offset_at(tap_y, usize::from(x)) else {
            return Ok(None);
        };
        let Some(cursor) = offset_at(cursor_y, cursor_x) else {
            return Ok(None);
        };
        let distance = target as isize - cursor as isize;
        if distance.unsigned_abs() > 524_288 {
            return Ok(None);
        }
        let key = if distance < 0 {
            GHOSTTY_KEY_ARROW_LEFT
        } else {
            GHOSTTY_KEY_ARROW_RIGHT
        };
        let mut encoded = Vec::new();
        for _ in 0..distance.unsigned_abs() {
            encoded.extend(self.key(key, 0, b"", 0)?);
        }
        Ok(Some(encoded))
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
    fn prompt_taps_move_within_a_soft_wrapped_command() {
        let mut t = Terminal::new(8, 5).unwrap();
        assert!(t.command_cursor(2, 0).unwrap().is_none());
        t.write(b"\x1b]133;A\x07$ \x1b]133;B\x07abcdefghijklmnopqr\x1b[?25l");
        assert_eq!(
            t.command_cursor(4, 0).unwrap().unwrap(),
            b"\x1b[D".repeat(16)
        );

        // The command buffer can extend past the caret after the user moves
        // left, so tapping its suffix must also move the caret right.
        t.write(b"\x1b[2D");
        assert_eq!(t.command_cursor(3, 2).unwrap().unwrap(), b"\x1b[C");

        t.write(b"\x1b]133;C\x07");
        assert!(t.command_cursor(4, 0).unwrap().is_none());

        let mut skipped_output_start = Terminal::new(8, 3).unwrap();
        skipped_output_start.write(b"\x1b]133;A\x07$ \x1b]133;B\x07cmd\x1b]133;D\x07");
        assert!(skipped_output_start.command_cursor(3, 0).unwrap().is_none());
    }

    #[test]
    fn prompt_taps_follow_wrapped_input_into_scrollback() {
        let mut t = Terminal::new(8, 3).unwrap();
        t.write(b"\x1b]133;A\x07$ \x1b]133;B\x07abcdefghijklmnopqrstuvwx");
        assert_eq!(
            t.command_cursor(4, 0).unwrap().unwrap(),
            b"\x1b[D".repeat(14)
        );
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

    #[test]
    fn osc9_and_osc777_support_split_bel_and_st_and_ignore_progress_and_bells() {
        let mut t = Terminal::new(40, 4).unwrap();
        // Split OSC 9 with BEL terminator
        t.write(b"\x1b]9;Build ");
        assert!(t.notifications().is_empty());
        t.write(b"finished\x07");
        assert_eq!(
            t.notifications(),
            vec![DesktopNotification {
                title: String::new(),
                body: "Build finished".into(),
            }]
        );
        assert!(t.notifications().is_empty());

        // Split OSC 9 with ST terminator
        t.write(b"\x1b]9;Tests ");
        assert!(t.notifications().is_empty());
        t.write(b"passed\x1b\\");
        assert_eq!(
            t.notifications(),
            vec![DesktopNotification {
                title: String::new(),
                body: "Tests passed".into(),
            }]
        );

        // Split OSC 777 with BEL and ST terminators
        t.write(b"\x1b]777;notify;Agent;Ready ");
        assert!(t.notifications().is_empty());
        t.write(b"now\x07\x1b]777;notify;Build;All ");
        t.write(b"green\x1b\\");
        assert_eq!(
            t.notifications(),
            vec![
                DesktopNotification {
                    title: "Agent".into(),
                    body: "Ready now".into(),
                },
                DesktopNotification {
                    title: "Build".into(),
                    body: "All green".into(),
                },
            ]
        );

        // OSC 9;4 progress sequences and standalone bells produce no alert
        t.write(b"\x1b]9;4;1;50\x07\x1b]9;4;0\x1b\\\x07\x07");
        assert!(t.notifications().is_empty());
    }

    #[test]
    fn notifications_sanitize_remote_text_and_bound_pending_queue() {
        assert_eq!(
            sanitize_notification_text("\u{202E}Title\t\nLine", 120),
            "Title Line"
        );
        assert_eq!(sanitize_notification_text("hello world", 6), "hello");
        assert_eq!(sanitize_notification_text("hello world", 7), "hello w");
        assert_eq!(sanitize_notification_text("a b", 2), "a");
        let mut t = Terminal::new(40, 4).unwrap();
        t.write("\x1b]777;notify;\u{202E}Title;\u{2066}Body\x01  text\x07".as_bytes());
        assert_eq!(
            t.notifications(),
            vec![DesktopNotification {
                title: "Title".into(),
                body: "Body text".into(),
            }]
        );

        for i in 0..(MAX_NOTIFICATIONS + 4) {
            t.write(format!("\x1b]9;msg-{i}\x07").as_bytes());
        }
        let drained = t.notifications();
        assert_eq!(drained.len(), MAX_NOTIFICATIONS);
        assert_eq!(drained.first().unwrap().body, "msg-4");
        assert_eq!(
            drained.last().unwrap().body,
            format!("msg-{}", MAX_NOTIFICATIONS + 3)
        );
    }
}
