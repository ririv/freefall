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

/// Transfer a Rust-owned byte buffer to a C caller; release only via ff_brain_free.
fn owned_bytes(bytes: Vec<u8>, size: *mut usize) -> *mut u8 {
    let mut boxed = bytes.into_boxed_slice();
    let pointer = boxed.as_mut_ptr();
    unsafe { *size = boxed.len(); }
    std::mem::forget(boxed);
    pointer
}

/// # Safety
/// input must be readable for len bytes; size must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ff_brain_json(input: *const u8,len:usize,size:*mut usize)->*mut u8 {
    if input.is_null() || size.is_null() || len==0 || len>20*1024*1024 {return std::ptr::null_mut();}
    let bytes=unsafe{std::slice::from_raw_parts(input,len)};
    let result=serde_json::from_slice(bytes).map_err(|_|"invalid Brain request".to_owned())
        .and_then(|v|freefall_brain_runtime::invoke(&v));
    let value=match result{
        Ok(v)=>serde_json::json!({"ok":true,"value":v}),
        Err(e)=>serde_json::json!({"ok":false,"error":e}),
    };
    match serde_json::to_vec(&value){Ok(bytes)=>owned_bytes(bytes,size),Err(_)=>std::ptr::null_mut()}
}

/// # Safety
/// input must be readable for len bytes, unless len is zero; size must be writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ff_brain_wav(input:*const u8,len:usize,size:*mut usize)->*mut u8{
    if size.is_null()||(input.is_null()&&len!=0)||len>1_440_000{return std::ptr::null_mut();}
    let bytes=if len==0{&[]}else{unsafe{std::slice::from_raw_parts(input,len)}};
    match freefall_brain_runtime::model::pcm16_wav(bytes){Ok(w)=>owned_bytes(w,size),Err(_)=>std::ptr::null_mut()}
}

/// # Safety
/// pointer and size must be the exact pair returned by ff_brain_json or
/// ff_brain_wav, not yet freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ff_brain_free(pointer:*mut u8,size:usize){
    if !pointer.is_null(){unsafe{drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(pointer,size)));}}
}
