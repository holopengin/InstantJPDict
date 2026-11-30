//! Minimal Rune overlay spike for InstantJPDict.
//!
//! The Kotlin accessibility overlay keeps ownership of OCR and dictionary state and pushes a
//! selected word plus a few entry summaries into this cdylib over JNI. Rune renders the panel
//! into the `dev.rune.RuneView` SurfaceView that the service adds to its accessibility-overlay
//! window. This crate deliberately has no SQLite or OCR code: it is a rendering experiment, and
//! the data bridge is the boundary that proves a Rune panel can live inside the existing service.

use std::ffi::CStr;
use std::ptr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

use jni_sys::{
    jboolean, jint, jobject, jobjectArray, jstring, JNIEnv, JNI_FALSE, JNI_TRUE,
};
use rune::tok::{self, type_};
use rune::{el, text, App, AppHandle, AppSpec, Cx, El, col, row};

const PANEL_HEIGHT: f32 = 520.0;
const MAX_ENTRIES: usize = 5;

#[derive(Clone, Default)]
struct PanelData {
    word: String,
    entries: Vec<String>,
}

static PANEL: Mutex<PanelData> = Mutex::new(PanelData {
    word: String::new(),
    entries: Vec::new(),
});
static HANDLE: Mutex<Option<AppHandle<State>>> = Mutex::new(None);
static CLOSE_REQUESTED: AtomicBool = AtomicBool::new(false);

struct State {
    word: String,
    entries: Vec<String>,
}

impl State {
    fn from_panel() -> Self {
        let panel = PANEL.lock().unwrap_or_else(|e| e.into_inner());
        Self {
            word: panel.word.clone(),
            entries: panel.entries.clone(),
        }
    }
}

fn panel_title(s: &State) -> String {
    if s.word.is_empty() {
        "Rune overlay".to_string()
    } else {
        s.word.clone()
    }
}

fn view(s: &State, cx: &mut Cx<State>) -> El {
    let dark = cx.system_dark();
    let t = tok::theme(dark);
    let close = el()
        .key("close")
        .role("button")
        .label("Close")
        .size(36.0, 36.0)
        .radius(18.0)
        .fill(t.control_off)
        .center()
        .on_press(|_s: &mut State| {
            CLOSE_REQUESTED.store(true, Ordering::SeqCst);
        })
        .child(text("\u{00d7}").font(type_::TITLE).color(t.text));

    let header = row()
        .w_full()
        .items_center()
        .gap(8.0)
        .child(
            text(panel_title(s))
                .font(type_::TITLE)
                .color(t.text)
                .grow(1.0),
        )
        .child(close);

    let entries = if s.entries.is_empty() {
        vec![
            text("No lookup yet. Tap a word in the overlay behind this panel.")
                .font(type_::BODY)
                .color(t.text_secondary)
                .w_full()
                .wrap(),
        ]
    } else {
        s.entries
            .iter()
            .take(MAX_ENTRIES)
            .map(|entry| {
                text(entry)
                    .font(type_::BODY)
                    .color(t.text_secondary)
                    .w_full()
                    .wrap()
            })
            .collect()
    };

    col()
        .w_full()
        .h_full()
        .padding(16.0)
        .gap(10.0)
        .fill(t.bg)
        .child(header)
        .children(entries)
}

/// Runs once per `RuneView`, on the Android UI thread, from `nativeInit`.
pub fn start() {
    let spec = AppSpec::new(
        "InstantJPDict Rune Overlay",
        (360.0, PANEL_HEIGHT),
        State::from_panel,
        view,
    );
    let app = App::new(spec);
    if let Ok(mut slot) = HANDLE.lock() {
        *slot = Some(app.handle());
    }
    app.run();
}

rune::android_main!(start);

unsafe fn to_string(env: *mut JNIEnv, value: jstring) -> Option<String> {
    if value.is_null() || env.is_null() {
        return None;
    }
    let get = unsafe { (**env).GetStringUTFChars? };
    let chars = unsafe { get(env, value, ptr::null_mut()) };
    if chars.is_null() {
        return None;
    }
    let text = unsafe { CStr::from_ptr(chars) }
        .to_string_lossy()
        .into_owned();
    if let Some(release) = unsafe { (**env).ReleaseStringUTFChars } {
        unsafe { release(env, value, chars) };
    }
    Some(text)
}

unsafe fn entry_at(env: *mut JNIEnv, entries: jobjectArray, index: jint) -> Option<String> {
    let get = unsafe { (**env).GetObjectArrayElement? };
    let item = unsafe { get(env, entries, index) };
    if item.is_null() {
        return None;
    }
    let value = unsafe { to_string(env, item as jstring) };
    if let Some(delete) = unsafe { (**env).DeleteLocalRef } {
        unsafe { delete(env, item) };
    }
    value
}

/// `RuneOverlayBridge.nativeSetPanel(word, entries)`.
///
/// Called on the UI thread right after the `RuneView` is attached, and again on every lookup.
/// Storing the data before applying it means a call that races the Rune entry point is still
/// picked up by `State::from_panel`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneOverlayBridge_nativeSetPanel(
    env: *mut JNIEnv,
    _this: jobject,
    word: jstring,
    entries: jobjectArray,
) {
    let Some(word) = (unsafe { to_string(env, word) }) else {
        return;
    };
    let mut list = Vec::new();
    if !entries.is_null() {
        let len = unsafe { (**env).GetArrayLength.map(|f| f(env, entries)) }
            .unwrap_or(0)
            .max(0);
        for index in 0..len.min(MAX_ENTRIES as jint) {
            if let Some(entry) = unsafe { entry_at(env, entries, index) } {
                if !entry.is_empty() {
                    list.push(entry);
                }
            }
        }
    }

    let data = PanelData {
        word,
        entries: list,
    };
    {
        let mut panel = PANEL.lock().unwrap_or_else(|e| e.into_inner());
        *panel = data.clone();
    }
    if let Ok(handle) = HANDLE.lock() {
        if let Some(handle) = handle.as_ref() {
            handle.update(move |s, _tx| {
                s.word = data.word.clone();
                s.entries = data.entries.clone();
            });
        }
    }
}

/// `RuneOverlayBridge.nativeTakeCloseRequest()`: true once, after the Rune close target was
/// pressed. Polled by the Kotlin overlay host, which owns removal of the window.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneOverlayBridge_nativeTakeCloseRequest(
    _env: *mut JNIEnv,
    _this: jobject,
) -> jboolean {
    if CLOSE_REQUESTED.swap(false, Ordering::SeqCst) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}
