use super::*;
use std::{io::Cursor, sync::Once};

// Fields per placement in the array returned by take_images.
pub const PLACEMENT_LEN: usize = 14;
pub const STORAGE_LIMIT: u64 = 32_000_000;

pub fn install_decoder() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| unsafe {
        ghostty_sys_set(GHOSTTY_SYS_OPT_DECODE_PNG, decode_png as *const c_void);
    });
}

unsafe extern "C" fn decode_png(
    _: *mut c_void,
    allocator: *const GhosttyAllocator,
    data: *const u8,
    len: usize,
    out: *mut GhosttySysImage,
) -> bool {
    if data.is_null() || len == 0 {
        return false;
    }
    let bytes = unsafe { std::slice::from_raw_parts(data, len) };
    let Some((width, height, rgba)) = png_rgba(bytes) else {
        return false;
    };
    unsafe {
        let buf = ghostty_alloc(allocator, rgba.len());
        if buf.is_null() {
            return false;
        }
        buf.copy_from_nonoverlapping(rgba.as_ptr(), rgba.len());
        *out = GhosttySysImage {
            width,
            height,
            data: buf,
            data_len: rgba.len(),
        };
    }
    true
}

fn png_rgba(bytes: &[u8]) -> Option<(u32, u32, Vec<u8>)> {
    let mut decoder = png::Decoder::new(Cursor::new(bytes));
    decoder.set_transformations(png::Transformations::normalize_to_color8());
    let mut reader = decoder.read_info().ok()?;
    let header = reader.info();
    let decoded = u64::from(header.width) * u64::from(header.height) * 4;
    // Reject images the storage would refuse before decoding them.
    if decoded > STORAGE_LIMIT {
        return None;
    }
    let mut buf = vec![0; reader.output_buffer_size()?];
    let info = reader.next_frame(&mut buf).ok()?;
    if info.color_type == png::ColorType::Rgba && info.line_size == info.width as usize * 4 {
        buf.truncate(decoded as usize);
        return Some((info.width, info.height, buf));
    }
    let channels = match info.color_type {
        png::ColorType::Grayscale => 1,
        png::ColorType::GrayscaleAlpha => 2,
        png::ColorType::Rgb => 3,
        png::ColorType::Rgba => 4,
        png::ColorType::Indexed => return None,
    };
    let (width, height) = (info.width as usize, info.height as usize);
    let mut rgba = Vec::with_capacity(width * height * 4);
    for row in buf.chunks(info.line_size).take(height) {
        for px in row[..width * channels].chunks_exact(channels) {
            rgba.extend_from_slice(&to_rgba(px));
        }
    }
    Some((info.width, info.height, rgba))
}

// Gray, gray+alpha, RGB or RGBA samples of one pixel.
fn to_rgba(px: &[u8]) -> [u8; 4] {
    match *px {
        [g] => [g, g, g, 255],
        [g, a] => [g, g, g, a],
        [r, g, b] => [r, g, b, 255],
        [r, g, b, a] => [r, g, b, a],
        _ => unreachable!(),
    }
}

impl Terminal {
    // Placements sorted in drawing order, collected only when they change.
    pub(super) fn collect_images(&mut self, full: bool) -> Result<()> {
        let mut generation = 0u64;
        unsafe {
            check(ghostty_render_state_get(
                self.state,
                GHOSTTY_RENDER_STATE_DATA_IMAGE_PLACEMENTS_GENERATION,
                from_mut(&mut generation).cast(),
            ))?;
        }
        if !full && generation == self.placements {
            return Ok(());
        }
        self.placements = generation;
        let mut found = Vec::new();
        unsafe {
            check(ghostty_render_state_get(
                self.state,
                GHOSTTY_RENDER_STATE_DATA_IMAGE_ITERATOR,
                from_mut(&mut self.images).cast(),
            ))?;
            while ghostty_render_state_image_iterator_next(self.images) {
                let get = |kind, out: *mut c_void| {
                    check(ghostty_render_state_image_get(self.images, kind, out))
                };
                let mut protocol = GHOSTTY_IMAGE_PROTOCOL_KITTY;
                get(
                    GHOSTTY_RENDER_STATE_IMAGE_DATA_PROTOCOL,
                    from_mut(&mut protocol).cast(),
                )?;
                if protocol != GHOSTTY_IMAGE_PROTOCOL_KITTY {
                    continue;
                }
                let (mut image, mut layer, mut z) = (0u64, GHOSTTY_IMAGE_LAYER_ABOVE_TEXT, 0i32);
                get(
                    GHOSTTY_RENDER_STATE_IMAGE_DATA_IMAGE_GENERATION,
                    from_mut(&mut image).cast(),
                )?;
                get(
                    GHOSTTY_RENDER_STATE_IMAGE_DATA_LAYER,
                    from_mut(&mut layer).cast(),
                )?;
                get(GHOSTTY_RENDER_STATE_IMAGE_DATA_Z, from_mut(&mut z).cast())?;
                let mut fields = [0i32; PLACEMENT_LEN];
                fields[0] = (image >> 32) as i32;
                fields[1] = image as i32;
                fields[3] = layer as i32;
                // Every field here is 32-bit; ids and sizes stay below i32::MAX.
                for (slot, kind) in [
                    (2, GHOSTTY_RENDER_STATE_IMAGE_DATA_IMAGE_ID),
                    (4, GHOSTTY_RENDER_STATE_IMAGE_DATA_VIEWPORT_COL),
                    (5, GHOSTTY_RENDER_STATE_IMAGE_DATA_VIEWPORT_ROW),
                    (6, GHOSTTY_RENDER_STATE_IMAGE_DATA_CELL_OFFSET_X),
                    (7, GHOSTTY_RENDER_STATE_IMAGE_DATA_CELL_OFFSET_Y),
                    (8, GHOSTTY_RENDER_STATE_IMAGE_DATA_PIXEL_WIDTH),
                    (9, GHOSTTY_RENDER_STATE_IMAGE_DATA_PIXEL_HEIGHT),
                    (10, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_X),
                    (11, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_Y),
                    (12, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_WIDTH),
                    (13, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_HEIGHT),
                ] {
                    get(kind, from_mut(&mut fields[slot]).cast())?;
                }
                found.push((layer, z, fields));
            }
        }
        found.sort_by_key(|&(layer, z, _)| (layer, z));
        self.pending_images = Some(found.into_iter().flat_map(|(_, _, f)| f).collect());
        Ok(())
    }

    pub fn take_images(&mut self) -> Option<Vec<i32>> {
        self.pending_images.take()
    }

    // Width, height, then one non-premultiplied ARGB value per pixel.
    pub fn image_pixels(&self, id: u32) -> Result<Option<Vec<i32>>> {
        let mut graphics: GhosttyKittyGraphics = null_mut();
        let (mut width, mut height) = (0u32, 0u32);
        let mut format = GHOSTTY_KITTY_IMAGE_FORMAT_RGBA;
        let mut pixels = GhosttyString::default();
        unsafe {
            check(ghostty_terminal_get(
                self.term,
                GHOSTTY_TERMINAL_DATA_KITTY_GRAPHICS,
                from_mut(&mut graphics).cast(),
            ))?;
            let image = ghostty_kitty_graphics_image(graphics, id);
            if image.is_null() {
                return Ok(None);
            }
            let get = |kind, out: *mut c_void| ghostty_kitty_graphics_image_get(image, kind, out);
            check(get(
                GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_WIDTH,
                from_mut(&mut width).cast(),
            ))?;
            check(get(
                GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_HEIGHT,
                from_mut(&mut height).cast(),
            ))?;
            check(get(
                GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_FORMAT,
                from_mut(&mut format).cast(),
            ))?;
            let status = get(
                GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_PIXELS,
                from_mut(&mut pixels).cast(),
            );
            if status == GHOSTTY_NO_VALUE {
                return Ok(None);
            }
            check(status)?;
        }
        let channels = match format {
            GHOSTTY_KITTY_IMAGE_FORMAT_GRAY => 1,
            GHOSTTY_KITTY_IMAGE_FORMAT_GRAY_ALPHA => 2,
            GHOSTTY_KITTY_IMAGE_FORMAT_RGB => 3,
            GHOSTTY_KITTY_IMAGE_FORMAT_RGBA => 4,
            _ => return Ok(None),
        };
        let bytes = unsafe { std::slice::from_raw_parts(pixels.ptr, pixels.len) };
        let mut out = Vec::with_capacity(2 + bytes.len() / channels);
        out.extend([width as i32, height as i32]);
        out.extend(bytes.chunks_exact(channels).map(|px| {
            let [r, g, b, a] = to_rgba(px);
            i32::from_be_bytes([a, r, g, b])
        }));
        Ok(Some(out))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn raw_image_placement_and_pixels() {
        let mut t = Terminal::new(10, 4).unwrap();
        t.resize(10, 4, 8, 16).unwrap();
        t.frame(true).unwrap();
        assert!(t.take_images().unwrap().is_empty());
        t.write(b"\r\n\x1b_Ga=T,f=32,s=2,v=1,i=7,c=2,r=1,q=2;/wAA/wAA/4A=\x1b\\");
        t.frame(false).unwrap();
        let p = t.take_images().unwrap();
        assert_eq!(p.len(), PLACEMENT_LEN);
        assert_eq!(p[2], 7);
        assert_eq!(p[3], GHOSTTY_IMAGE_LAYER_ABOVE_TEXT as i32);
        assert_eq!(&p[4..10], &[0, 1, 0, 0, 16, 16]);
        assert_eq!(&p[10..14], &[0, 0, 2, 1]);
        assert_eq!(
            t.image_pixels(7).unwrap().unwrap(),
            [2, 1, 0xffff0000u32 as i32, 0x800000ffu32 as i32]
        );
        t.frame(false).unwrap();
        assert!(t.take_images().is_none());
        t.scroll(0).unwrap();
        t.write(b"\x1b_Ga=d,d=A,q=2\x1b\\");
        t.frame(false).unwrap();
        assert!(t.take_images().unwrap().is_empty());
    }

    #[test]
    fn png_images_are_decoded() {
        let mut t = Terminal::new(10, 4).unwrap();
        t.resize(10, 4, 8, 16).unwrap();
        t.write(b"\x1b_Ga=T,f=100,i=3,q=2;iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGPgEpHTMLIBAAI3ANNbVlHYAAAAAElFTkSuQmCC\x1b\\");
        t.frame(true).unwrap();
        assert_eq!(t.take_images().unwrap().len(), PLACEMENT_LEN);
        assert_eq!(
            t.image_pixels(3).unwrap().unwrap(),
            [2, 1, 0xff0a141eu32 as i32, 0xff28323cu32 as i32]
        );
    }

    #[test]
    fn placeholder_cells_are_blank() {
        let mut t = Terminal::new(10, 4).unwrap();
        t.write("\u{10EEEE}\u{305}\u{305}x".as_bytes());
        let f = t.frame(true).unwrap();
        assert_eq!(&f[8..12][3..], &[0]);
        assert_eq!(&f[12..17][3..], &[1, 'x' as i32]);
    }
}
