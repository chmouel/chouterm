mod actions;
pub(crate) use actions::{
    DesktopNotification, MAX_NOTIFICATION_BODY, MAX_NOTIFICATION_TITLE, sanitize_notification_text,
};
mod images;
mod mouse;
use crate::vt::*;
use std::ptr::{from_mut, null, null_mut};
use std::{cell::RefCell, ffi::c_void, rc::Rc};

type Result<T> = std::result::Result<T, GhosttyResult>;

fn check(status: GhosttyResult) -> Result<()> {
    if status == GHOSTTY_SUCCESS {
        Ok(())
    } else {
        Err(status)
    }
}

#[derive(Default)]
pub struct Terminal {
    term: GhosttyTerminal,
    state: GhosttyRenderState,
    rows: GhosttyRenderStateRowIterator,
    cells: GhosttyRenderStateRowCells,
    images: GhosttyRenderStateImageIterator,
    placements: u64,
    pending_images: Option<Vec<i32>>,
    encoder: GhosttyKeyEncoder,
    event: GhosttyKeyEvent,
    mouse: GhosttyMouseEncoder,
    pointer: GhosttyMouseEvent,
    pub selection: Option<Box<Terminal>>,
    // The address passed to Ghostty must survive moves of Terminal.
    replies: Rc<RefCell<Replies>>,
}

#[derive(Default)]
struct Replies {
    actions: actions::Actions,
    bytes: Vec<u8>,
    overflow: bool,
    bell: bool,
}

unsafe extern "C" fn bell(_: GhosttyTerminal, data: *mut c_void) {
    unsafe { &*data.cast::<RefCell<Replies>>() }
        .borrow_mut()
        .bell = true;
}

unsafe extern "C" fn reply(_: GhosttyTerminal, data: *mut c_void, buf: *const u8, len: usize) {
    // Ghostty invokes this synchronously during a terminal operation.
    let mut replies = unsafe { &*data.cast::<RefCell<Replies>>() }.borrow_mut();
    if len > 1024 * 1024 - replies.bytes.len() {
        replies.overflow = true;
    } else if len != 0 {
        replies
            .bytes
            .extend_from_slice(unsafe { std::slice::from_raw_parts(buf, len) });
    }
}

impl Drop for Terminal {
    fn drop(&mut self) {
        unsafe {
            ghostty_mouse_event_free(self.pointer);
            ghostty_mouse_encoder_free(self.mouse);
            ghostty_key_event_free(self.event);
            ghostty_key_encoder_free(self.encoder);
            ghostty_render_state_image_iterator_free(self.images);
            ghostty_render_state_row_cells_free(self.cells);
            ghostty_render_state_row_iterator_free(self.rows);
            ghostty_render_state_free(self.state);
            ghostty_terminal_free(self.term);
        }
    }
}

impl Terminal {
    pub fn new(cols: u16, lines: u16) -> Result<Self> {
        images::install_decoder();
        let mut t = Self::default();
        unsafe {
            check(ghostty_terminal_new(null(), &mut t.term, cols, lines))?;
        }
        t.initialize()?;
        t.configure(false, GHOSTTY_CURSOR_STYLE_BLOCK, 10000, &[-1; 18])?;
        Ok(t)
    }

    pub fn from_snapshot(bytes: &[u8]) -> Result<Self> {
        images::install_decoder();
        let mut t = Self::default();
        unsafe {
            let mut decoder = null_mut();
            check(ghostty_snapshot_decoder_new_buf(
                null(),
                &mut decoder,
                bytes.as_ptr(),
                bytes.len(),
            ))?;
            let result = ghostty_snapshot_decoder_decode(decoder, &mut t.term);
            ghostty_snapshot_decoder_free(decoder);
            check(result)?;
        }
        t.initialize()?;
        Ok(t)
    }

    fn initialize(&mut self) -> Result<()> {
        let t = self;
        unsafe {
            t.init_render()?;
            check(ghostty_key_encoder_new(null(), &mut t.encoder))?;
            check(ghostty_mouse_encoder_new(null(), &mut t.mouse))?;
            check(ghostty_mouse_event_new(null(), &mut t.pointer))?;
            check(ghostty_key_event_new(null(), &mut t.event))?;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_USERDATA,
                Rc::as_ptr(&t.replies).cast(),
            ))?;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_WRITE_PTY,
                reply as *const c_void,
            ))?;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_BELL,
                bell as *const c_void,
            ))?;
            // Ghostty's default byte limit evicts history well before the line limit.
            let scrollback = 64 * 1024 * 1024usize;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES,
                (&raw const scrollback).cast(),
            ))?;
            let continuation = 64 * 1024usize;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_CONTINUATION_MAX_BYTES,
                (&raw const continuation).cast(),
            ))?;
            let limit = 256 * 1024usize;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE_MAX_BYTES,
                (&raw const limit).cast(),
            ))?;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE,
                actions::clipboard as *const c_void,
            ))?;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_SEMANTIC_PROMPT,
                actions::prompt as *const c_void,
            ))?;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_DESKTOP_NOTIFICATION,
                actions::notification as *const c_void,
            ))?;
            let images = images::STORAGE_LIMIT;
            check(ghostty_terminal_set(
                t.term,
                GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_STORAGE_LIMIT,
                (&raw const images).cast(),
            ))?;
        }
        Ok(())
    }

    pub fn dimensions(&self) -> Result<[i32; 2]> {
        let (mut cols, mut rows) = (0u16, 0u16);
        unsafe {
            check(ghostty_terminal_get(
                self.term,
                GHOSTTY_TERMINAL_DATA_COLS,
                from_mut(&mut cols).cast(),
            ))?;
            check(ghostty_terminal_get(
                self.term,
                GHOSTTY_TERMINAL_DATA_ROWS,
                from_mut(&mut rows).cast(),
            ))?;
        }
        Ok([cols.into(), rows.into()])
    }

    fn init_render(&mut self) -> Result<()> {
        unsafe {
            check(ghostty_render_state_new(null(), &mut self.state))?;
            check(ghostty_render_state_row_iterator_new(
                null(),
                &mut self.rows,
            ))?;
            check(ghostty_render_state_row_cells_new(null(), &mut self.cells))?;
            check(ghostty_render_state_image_iterator_new(
                null(),
                &mut self.images,
            ))?;
        }
        Ok(())
    }

    pub fn configure(
        &mut self,
        light: bool,
        cursor: GhosttyCursorStyle,
        history: usize,
        colors: &[i32; 18],
    ) -> Result<()> {
        fn color(rgb: i32) -> GhosttyColorRgb {
            GhosttyColorRgb {
                r: (rgb >> 16) as u8,
                g: (rgb >> 8) as u8,
                b: rgb as u8,
            }
        }
        let dark = GhosttyColorRgb {
            r: 16,
            g: 19,
            b: 24,
        };
        let pale = GhosttyColorRgb {
            r: 223,
            g: 231,
            b: 239,
        };
        let (mut bg, mut fg) = if light { (pale, dark) } else { (dark, pale) };
        if colors[0] >= 0 {
            fg = color(colors[0]);
        }
        if colors[1] >= 0 {
            bg = color(colors[1]);
        }
        unsafe {
            check(ghostty_terminal_set(
                self.term,
                GHOSTTY_TERMINAL_OPT_COLOR_PALETTE,
                null(),
            ))?;
            if colors[2..].iter().any(|&rgb| rgb >= 0) {
                let mut palette = [color(0); 256];
                check(ghostty_terminal_get(
                    self.term,
                    GHOSTTY_TERMINAL_DATA_COLOR_PALETTE_DEFAULT,
                    from_mut(&mut palette).cast(),
                ))?;
                for (entry, &rgb) in palette.iter_mut().zip(&colors[2..]) {
                    if rgb >= 0 {
                        *entry = color(rgb);
                    }
                }
                check(ghostty_terminal_set(
                    self.term,
                    GHOSTTY_TERMINAL_OPT_COLOR_PALETTE,
                    palette.as_ptr().cast(),
                ))?;
            }
            check(ghostty_terminal_set(
                self.term,
                GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND,
                (&raw const bg).cast(),
            ))?;
            check(ghostty_terminal_set(
                self.term,
                GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND,
                (&raw const fg).cast(),
            ))?;
            check(ghostty_terminal_set(
                self.term,
                GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES,
                (&raw const history).cast(),
            ))?;
            check(ghostty_terminal_set(
                self.term,
                GHOSTTY_TERMINAL_OPT_DEFAULT_CURSOR_STYLE,
                (&raw const cursor).cast(),
            ))?;
        }
        Ok(())
    }

    pub fn resize(&mut self, cols: u16, lines: u16, width: u32, height: u32) -> Result<()> {
        unsafe {
            let geometry = GhosttyMouseEncoderSize {
                size: size_of::<GhosttyMouseEncoderSize>(),
                screen_width: u32::from(cols) * width,
                screen_height: u32::from(lines) * height,
                cell_width: width,
                cell_height: height,
                ..Default::default()
            };
            check(ghostty_mouse_encoder_set(
                self.mouse,
                GHOSTTY_MOUSE_ENCODER_OPT_SIZE,
                (&raw const geometry).cast(),
            ))?;
            check(ghostty_terminal_resize(
                self.term, cols, lines, width, height,
            ))?;
        }
        Ok(())
    }

    pub fn write(&mut self, bytes: &[u8]) -> bool {
        unsafe { ghostty_terminal_vt_write(self.term, bytes.as_ptr(), bytes.len()) }
        std::mem::take(&mut self.replies.borrow_mut().bell)
    }

    pub fn replies(&mut self) -> Result<Vec<u8>> {
        let mut pending = self.replies.borrow_mut();
        let bytes = std::mem::take(&mut pending.bytes);
        if std::mem::take(&mut pending.overflow) {
            Err(GHOSTTY_OUT_OF_SPACE)
        } else {
            Ok(bytes)
        }
    }

    // Whether the viewport can keep moving in the same direction.
    pub fn scroll(&mut self, delta: i32) -> Result<bool> {
        let behavior = GhosttyTerminalScrollViewport {
            tag: if delta == 0 {
                GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM
            } else {
                GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA
            },
            value: GhosttyTerminalScrollViewportValue {
                delta: delta as isize,
            },
        };
        unsafe { check(ghostty_terminal_scroll_viewport(self.term, behavior))? };
        if delta == 0 {
            return Ok(false);
        }
        let bar = self.viewport()?;
        Ok(if delta < 0 {
            bar.offset > 0
        } else {
            bar.offset + bar.len < bar.total
        })
    }

    pub fn key(&mut self, key: GhosttyKey, mods: u16, text: &[u8], base: u32) -> Result<Vec<u8>> {
        let mut buffer = vec![0; text.len() + 128];
        let mut written = 0;
        unsafe {
            check(ghostty_key_encoder_set_from_terminal(
                self.encoder,
                self.term,
            ))?;
            check(ghostty_key_event_set_action(
                self.event,
                GHOSTTY_KEY_ACTION_PRESS,
            ))?;
            check(ghostty_key_event_set_key(self.event, key))?;
            check(ghostty_key_event_set_mods(self.event, mods))?;
            check(ghostty_key_event_set_unshifted_codepoint(self.event, base))?;
            check(ghostty_key_event_set_utf8(
                self.event,
                GhosttyString {
                    ptr: text.as_ptr(),
                    len: text.len(),
                },
            ))?;
            let mut status = ghostty_key_encoder_encode(
                self.encoder,
                self.event,
                buffer.as_mut_ptr(),
                buffer.len(),
                &mut written,
            );
            if status == GHOSTTY_OUT_OF_SPACE {
                buffer.resize(written, 0);
                status = ghostty_key_encoder_encode(
                    self.encoder,
                    self.event,
                    buffer.as_mut_ptr(),
                    buffer.len(),
                    &mut written,
                );
            }
            ghostty_key_event_set_utf8(
                self.event,
                GhosttyString {
                    ptr: null(),
                    len: 0,
                },
            );
            check(status)?;
        }
        buffer.truncate(written);
        Ok(buffer)
    }

    // One JNI array per frame. Each row starts with its index and contains
    // exactly cols records of (fg, bg, flags, codepoint count, codepoints...).
    pub fn frame(&mut self, full: bool) -> Result<Vec<i32>> {
        let mut cursor = GhosttyRenderStateCursor {
            size: size_of::<GhosttyRenderStateCursor>(),
            ..Default::default()
        };
        let mut colors = GhosttyRenderStateColors {
            size: size_of::<GhosttyRenderStateColors>(),
            ..Default::default()
        };
        let (mut cols, mut lines) = (0u16, 0u16);
        unsafe {
            check(ghostty_render_state_update(self.state, self.term))?;
            check(ghostty_render_state_get(
                self.state,
                GHOSTTY_RENDER_STATE_DATA_COLS,
                from_mut(&mut cols).cast(),
            ))?;
            check(ghostty_render_state_get(
                self.state,
                GHOSTTY_RENDER_STATE_DATA_ROWS,
                from_mut(&mut lines).cast(),
            ))?;
            check(ghostty_render_state_get(
                self.state,
                GHOSTTY_RENDER_STATE_DATA_CURSOR,
                from_mut(&mut cursor).cast(),
            ))?;
            check(ghostty_render_state_get(
                self.state,
                GHOSTTY_RENDER_STATE_DATA_COLORS,
                from_mut(&mut colors).cast(),
            ))?;
            check(ghostty_render_state_get(
                self.state,
                GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR,
                from_mut(&mut self.rows).cast(),
            ))?;
        }
        let visible = cursor.viewport_has_value && cursor.visible;
        let mut frame = vec![
            cols.into(),
            lines.into(),
            rgb(colors.background),
            if visible {
                cursor.viewport_x.into()
            } else {
                -1
            },
            if cursor.viewport_has_value {
                cursor.viewport_y.into()
            } else {
                -1
            },
            cursor.visual_style as i32,
            rgb(if colors.cursor_has_value {
                colors.cursor
            } else {
                colors.foreground
            }),
            i32::from(!actions::primary(self.term)),
        ];
        let mut y = 0;
        while unsafe {
            if full {
                ghostty_render_state_row_iterator_next(self.rows)
            } else {
                ghostty_render_state_row_iterator_next_dirty(self.rows, &mut y)
            }
        } {
            unsafe {
                let mut row: GhosttyRow = 0;
                let mut wraps = false;
                check(ghostty_render_state_row_get(
                    self.rows,
                    GHOSTTY_RENDER_STATE_ROW_DATA_RAW,
                    from_mut(&mut row).cast(),
                ))?;
                check(ghostty_row_get(
                    row,
                    GHOSTTY_ROW_DATA_WRAP,
                    from_mut(&mut wraps).cast(),
                ))?;
                frame.push(i32::from(y) | (i32::from(wraps) << 16));
                check(ghostty_render_state_row_get(
                    self.rows,
                    GHOSTTY_RENDER_STATE_ROW_DATA_CELLS,
                    from_mut(&mut self.cells).cast(),
                ))?;
                while ghostty_render_state_row_cells_next(self.cells) {
                    self.append_cell(&mut frame, &colors)?;
                }
            }
            if full {
                y += 1;
            }
        }
        self.collect_images(full)?;
        unsafe {
            check(ghostty_render_state_clean(self.state))?;
        }
        Ok(frame)
    }

    fn append_cell(&self, frame: &mut Vec<i32>, colors: &GhosttyRenderStateColors) -> Result<()> {
        let mut fg = colors.foreground;
        let mut bg = colors.background;
        let mut style = GhosttyStyle::default();
        let mut points = [0; 16];
        let mut buf = GhosttyCodepointBuffer {
            ptr: points.as_mut_ptr(),
            cap: points.len(),
            len: 0,
        };
        unsafe {
            let get = |kind, out| ghostty_render_state_row_cells_get(self.cells, kind, out);
            for (kind, color) in [
                (GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &mut fg),
                (GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &mut bg),
            ] {
                let status = get(kind, from_mut(color).cast());
                if status != GHOSTTY_NO_VALUE {
                    check(status)?;
                }
            }
            check(get(
                GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE,
                from_mut(&mut style).cast(),
            ))?;
            let kind = GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF;
            let status = get(kind, from_mut(&mut buf).cast());
            let mut raw: GhosttyCell = 0;
            let mut link = false;
            let mut wide = GHOSTTY_CELL_WIDE_NARROW;
            check(get(
                GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW,
                from_mut(&mut raw).cast(),
            ))?;
            check(ghostty_cell_get(
                raw,
                GHOSTTY_CELL_DATA_HAS_HYPERLINK,
                from_mut(&mut link).cast(),
            ))?;
            check(ghostty_cell_get(
                raw,
                GHOSTTY_CELL_DATA_WIDE,
                from_mut(&mut wide).cast(),
            ))?;
            let spacer = matches!(
                wide,
                GHOSTTY_CELL_WIDE_SPACER_TAIL | GHOSTTY_CELL_WIDE_SPACER_HEAD
            );
            let flags =
                i32::from(style.flags) | (i32::from(link) << 16) | (i32::from(spacer) << 17);
            // Kitty draws virtual placements over these placeholder cells.
            if matches!(status, GHOSTTY_SUCCESS | GHOSTTY_OUT_OF_SPACE)
                && buf.len > 0
                && points[0] == 0x10EEEE
            {
                frame.extend([rgb(fg), rgb(bg), flags, 0]);
                return Ok(());
            }
            frame.extend([rgb(fg), rgb(bg), flags, buf.len as i32]);
            if status == GHOSTTY_OUT_OF_SPACE {
                let mut extra = vec![0; buf.len];
                buf.ptr = extra.as_mut_ptr();
                buf.cap = extra.len();
                check(get(kind, from_mut(&mut buf).cast()))?;
                frame.extend(extra.into_iter().map(|p| p as i32));
            } else {
                check(status)?;
                frame.extend(points[..buf.len].iter().map(|&p| p as i32));
            }
        }
        Ok(())
    }
}

fn rgb(c: GhosttyColorRgb) -> i32 {
    i32::from_be_bytes([255, c.r, c.g, c.b])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bell_is_consumed_per_write_and_osc_terminators_are_silent() {
        let mut t = Terminal::new(10, 4).unwrap();
        assert!(!t.write(b"\x1b]0;title\x07"));
        assert!(t.write(b"\x07\x07"));
        assert!(!t.write(b"next"));
    }

    #[test]
    fn custom_colors_apply_to_existing_cells_and_reset() {
        let mut t = Terminal::new(10, 4).unwrap();
        t.write(b"A\x1b[31mB");
        let before = t.frame(true).unwrap();
        let mut colors = [-1; 18];
        colors[0] = 0xabcdef;
        colors[1] = 0x112233;
        colors[3] = 0x445566;
        t.configure(false, GHOSTTY_CURSOR_STYLE_BLOCK, 1000, &colors)
            .unwrap();
        let after = t.frame(true).unwrap();
        assert_eq!(after[2] & 0xffffff, colors[1]);
        assert_eq!(after[9] & 0xffffff, colors[0]);
        assert_eq!(after[14] & 0xffffff, colors[3]);
        t.configure(false, GHOSTTY_CURSOR_STYLE_BLOCK, 1000, &[-1; 18])
            .unwrap();
        assert_eq!(before, t.frame(true).unwrap());
    }

    #[test]
    fn restored_scrollback_survives_until_user_limit_is_applied() {
        let mut t = Terminal::new(80, 24).unwrap();
        t.configure(false, GHOSTTY_CURSOR_STYLE_BLOCK, 50_000, &[-1; 18])
            .unwrap();
        t.write(&b"line\r\n".repeat(18_000));
        let total = t.viewport().unwrap().total;
        assert!(total > 17_000, "{total}");
        let mut len = 0;
        let mut bytes = unsafe {
            assert_eq!(
                ghostty_snapshot_encode_buf(t.term, null_mut(), 0, &mut len),
                GHOSTTY_OUT_OF_SPACE
            );
            vec![0; len]
        };
        unsafe {
            check(ghostty_snapshot_encode_buf(
                t.term,
                bytes.as_mut_ptr(),
                bytes.len(),
                &mut len,
            ))
            .unwrap();
        }
        let mut restored = Terminal::from_snapshot(&bytes).unwrap();
        assert_eq!(restored.dimensions().unwrap(), [80, 24]);
        restored
            .configure(false, GHOSTTY_CURSOR_STYLE_BLOCK, 50_000, &[-1; 18])
            .unwrap();
        assert_eq!(restored.viewport().unwrap().total, total);
        restored
            .configure(false, GHOSTTY_CURSOR_STYLE_BLOCK, 1000, &[-1; 18])
            .unwrap();
        assert!(restored.viewport().unwrap().total < 1100);
    }

    #[test]
    fn dirty_rows_include_graphemes_and_resolved_colours() {
        let mut t = Terminal::new(10, 4).unwrap();
        t.frame(true).unwrap();
        t.write("\x1b[38;2;12;34;56me\u{301}界".as_bytes());
        let f = t.frame(false).unwrap();
        assert_eq!(&f[3..5], &[3, 0]);
        assert_eq!(f[8], 0);
        assert_eq!(f[9] as u32, 0xff0c2238);
        assert_eq!(&f[12..15], &[2, 101, 0x301]);
        assert_eq!(&f[18..20], &[1, '界' as i32]);
        assert_eq!(t.frame(false).unwrap().len(), 8);
    }

    #[test]
    fn frame_tracks_screen_changes_independently_of_mouse_reporting() {
        let mut t = Terminal::new(10, 4).unwrap();
        t.write(b"\x1b[?1000h");
        assert_eq!(t.frame(true).unwrap()[7], 0);
        t.write(b"\x1b[?1049h");
        assert_eq!(t.frame(false).unwrap()[7], 1);
        t.write(b"\x1b[?1049l");
        assert_eq!(t.frame(false).unwrap()[7], 0);
    }

    #[test]
    fn shortcut_steps_use_the_active_terminal_mode() {
        let mut t = Terminal::new(30, 4).unwrap();
        t.write(b"\x1b[?1h");
        let batch = [
            t.key(GHOSTTY_KEY_X, 2, b"x", 120).unwrap(),
            t.key(GHOSTTY_KEY_F, 2, b"f", 102).unwrap(),
            t.key(GHOSTTY_KEY_ARROW_UP, 0, b"", 0).unwrap(),
        ]
        .concat();
        assert_eq!(batch, b"\x18\x06\x1bOA");
    }

    #[test]
    fn keyboard_modes_and_replies_belong_to_one_terminal() {
        let mut t = Terminal::new(30, 4).unwrap();
        let mut other = Terminal::new(30, 4).unwrap();
        t.write(b"abc\x1b[6n\x1b[?1h");
        assert_eq!(t.replies().unwrap(), b"\x1b[1;4R");
        assert!(other.replies().unwrap().is_empty());
        assert_eq!(t.key(GHOSTTY_KEY_ARROW_UP, 0, b"", 0).unwrap(), b"\x1bOA");
        assert_eq!(
            other.key(GHOSTTY_KEY_ARROW_UP, 0, b"", 0).unwrap(),
            b"\x1b[A"
        );
        assert_eq!(t.key(GHOSTTY_KEY_C, 2, b"c", 99).unwrap(), b"\x03");
        assert_eq!(t.key(0, 0, "文".as_bytes(), 0).unwrap(), "文".as_bytes());
    }

    #[test]
    fn theme_changes_preserve_pending_sequences_and_explicit_cursor() {
        let mut t = Terminal::new(16, 5).unwrap();
        t.write(b"\x1b[4 q\x1b]2;long");
        t.configure(true, GHOSTTY_CURSOR_STYLE_BAR, 1000, &[-1; 18])
            .unwrap();
        t.write(b" title\x07");
        assert_eq!(t.metadata(true).unwrap(), "long title");
        assert_eq!(
            t.frame(true).unwrap()[5],
            GHOSTTY_CURSOR_STYLE_UNDERLINE as i32
        );
        t.write(b"\x1b[0 q");
        assert_eq!(t.frame(true).unwrap()[5], GHOSTTY_CURSOR_STYLE_BAR as i32);
    }

    #[test]
    fn momentum_stops_at_each_scrollback_edge() {
        let mut t = Terminal::new(10, 4).unwrap();
        t.write(b"a\r\nb\r\nc\r\nd\r\ne\r\nf");
        assert!(t.scroll(-1).unwrap());
        assert!(!t.scroll(-3).unwrap());
        assert!(t.scroll(1).unwrap());
        assert!(!t.scroll(3).unwrap());
        t.write(b"\x1b[?1049h");
        assert!(!t.scroll(-1).unwrap());
    }

    #[test]
    fn resize_scrollback_and_alternate_screen() {
        let mut t = Terminal::new(10, 4).unwrap();
        t.write(b"a\r\nb\r\nc\r\nd\r\ne");
        assert_eq!(t.frame(true).unwrap()[13], 98);
        t.scroll(-1).unwrap();
        assert_eq!(t.frame(false).unwrap()[13], 97);
        t.scroll(0).unwrap();
        assert_eq!(t.frame(false).unwrap()[13], 98);
        t.write(b"\x1b[?1049h\x1b[H!");
        assert_eq!(t.frame(false).unwrap()[13], 33);
        t.write(b"\x1b[?1049l");
        assert_eq!(t.frame(false).unwrap()[13], 98);
        t.resize(20, 6, 8, 16).unwrap();
        assert_eq!(&t.frame(false).unwrap()[0..2], &[20, 6]);
    }
}
