use super::*;

impl Terminal {
    // None leaves the gesture to Android or local scrollback.
    pub fn mouse(&mut self, x: i32, y: i32, lines: i32) -> Result<Option<Vec<u8>>> {
        let mut enabled = false;
        unsafe {
            for field in [
                GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING,
                GHOSTTY_TERMINAL_DATA_VIEWPORT_ACTIVE,
            ] {
                check(ghostty_terminal_get(
                    self.term,
                    field,
                    from_mut(&mut enabled).cast(),
                ))?;
                if !enabled {
                    return Ok(None);
                }
            }
            check(ghostty_mouse_encoder_set_from_terminal(
                self.mouse, self.term,
            ))?;
            check(ghostty_mouse_event_set_position(
                self.pointer,
                GhosttyMousePosition {
                    x: x as f32,
                    y: y as f32,
                },
            ))?;
            let button = match lines.cmp(&0) {
                std::cmp::Ordering::Less => GHOSTTY_MOUSE_BUTTON_FOUR,
                std::cmp::Ordering::Greater => GHOSTTY_MOUSE_BUTTON_FIVE,
                std::cmp::Ordering::Equal => GHOSTTY_MOUSE_BUTTON_LEFT,
            };
            check(ghostty_mouse_event_set_button(self.pointer, button))?;
            let mut out = Vec::new();
            for action in [GHOSTTY_MOUSE_ACTION_PRESS, GHOSTTY_MOUSE_ACTION_RELEASE] {
                check(ghostty_mouse_event_set_action(self.pointer, action))?;
                let mut buf = [0; 64];
                let mut len = 0;
                check(ghostty_mouse_encoder_encode(
                    self.mouse,
                    self.pointer,
                    buf.as_mut_ptr(),
                    buf.len(),
                    &mut len,
                ))?;
                out.extend_from_slice(&buf[..len]);
                if lines != 0 {
                    return Ok(Some(out.repeat(lines.unsigned_abs().min(64) as usize)));
                }
            }
            Ok(Some(out))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn tap_and_vertical_wheel_follow_program_modes() {
        let mut t = Terminal::new(80, 24).unwrap();
        t.resize(80, 24, 10, 20).unwrap();
        assert_eq!(t.mouse(25, 65, 0).unwrap(), None);
        t.write(b"\x1b[?1002h\x1b[?1006h");
        assert_eq!(
            t.mouse(25, 65, 0).unwrap().unwrap(),
            b"\x1b[<0;3;4M\x1b[<0;3;4m"
        );
        assert_eq!(
            t.mouse(25, 65, -2).unwrap().unwrap(),
            b"\x1b[<64;3;4M\x1b[<64;3;4M"
        );
        assert_eq!(t.mouse(25, 65, 1).unwrap().unwrap(), b"\x1b[<65;3;4M");
        t.write(b"\x1b[?1002l");
        assert_eq!(t.mouse(25, 65, 0).unwrap(), None);
    }
}
