//! Thin C ABI around the upstream, OS-neutral client core.
use freefall_client_core::{lines::{self, Button, Line}, media::{self, MediaKind}};

fn accepts(line: &str) -> bool {
    match lines::parse(line) {
        Ok(Line::Click { button: Button::Left, count: 1, .. }) => true,
        Ok(Line::Press { keys }) => keys.len() == 1 && matches!(keys[0].as_str(), "escape" | "home"),
        Ok(Line::NoInput { verb }) => matches!(verb.as_str(), "say" | "done" | "note" | "inspect"),
        Ok(Line::Move { .. } | Line::Double { .. } | Line::Drag { .. } |
           Line::Scroll { .. } | Line::Type { .. } | Line::Wait { .. } |
           Line::PressElement { .. } | Line::TypeElement { .. } |
           Line::FocusElement { .. } | Line::Open { .. }) => true,
        _ => false,
    }
}

/// # Safety
/// input must point to len readable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ff_android_accepts(input: *const u8, len: usize) -> bool {
    if input.is_null() || len == 0 || len > 65_536 { return false; }
    let bytes = unsafe { std::slice::from_raw_parts(input, len) };
    std::str::from_utf8(bytes).is_ok_and(accepts)
}

/// # Safety
/// input must point to len readable bytes (or len is zero); output must point
/// to at least len + HEADER_BYTES writable bytes, disjoint from input.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ff_android_media(
    kind: u8, ts: f64, seq: u32, input: *const u8, len: usize, output: *mut u8,
) -> bool {
    let Some(kind) = MediaKind::from_byte(kind) else { return false; };
    if !ts.is_finite() || ts < 0.0 || output.is_null() || len > 16 * 1024 * 1024 ||
        (len != 0 && input.is_null()) { return false; }
    let payload = if len == 0 { &[] } else { unsafe { std::slice::from_raw_parts(input, len) } };
    let encoded = media::encode(kind, ts, seq, payload);
    unsafe { std::ptr::copy_nonoverlapping(encoded.as_ptr(), output, encoded.len()) };
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn supported_commands() {
        for line in ["click 1 2 left", "press home", "type #2 \"你好\"", "open \"com.example.app\"", "inspect 1 2 3 4"] {
            assert!(accepts(line), "{line}");
        }
        for line in ["click 1 2 right", "press cmd+q", "hold mouse", "wait 10001", "press #0"] {
            assert!(!accepts(line), "{line}");
        }
    }
    #[test]
    fn media_matches_core() {
        let input = [8, 9];
        let mut out = [0; 15];
        assert!(unsafe { ff_android_media(1, 1.5, 7, input.as_ptr(), input.len(), out.as_mut_ptr()) });
        assert_eq!(out.as_slice(), media::encode(MediaKind::ScreenFrame, 1.5, 7, &input));
        assert!(!unsafe { ff_android_media(9, 1.5, 7, input.as_ptr(), input.len(), out.as_mut_ptr()) });
    }
}
