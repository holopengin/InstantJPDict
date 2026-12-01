//! Rune-rendered *ordinary* app UI (experiment/rune-app-port).
//!
//! This is a second mode of the same cdylib as the accessibility overlay. It has
//! its own state and action queue, selected by `RuneAppBridge.setMode(1)` before
//! the `RuneView` is constructed. Sharing the library is deliberate: Rune
//! registers `dev.rune.RuneView`'s JNI natives per library and the Android host
//! keeps one live view, so two Rune cdylibs in one process cannot coexist.
//!
//! Kotlin owns every decision; this module only lays out a JSON node tree and
//! queues `{"action":"click","id":...}` events back to the Kotlin model.

use std::collections::VecDeque;
use std::ptr;
use std::sync::Mutex;

use jni_sys::{jint, jstring, jobject, JNIEnv};
use rune::tok::{self, type_};
use rune::{
    col, el, row, text, App, AppHandle, AppSpec, Cx, El, ScrollSpec, TextStyle,
};
use serde::Deserialize;

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct AppUiState {
    screen: String,
    title: String,
    subtitle: String,
    status: String,
    toast: Option<String>,
    dark: bool,
    fab: Option<AppNode>,
    nodes: Vec<AppNode>,
    modal: Option<AppNode>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct AppNode {
    id: String,
    #[serde(rename = "type")]
    kind: String,
    title: String,
    subtitle: String,
    value: String,
    checked: bool,
    disabled: bool,
    selected: bool,
    trailing: String,
    style: String,
    progress: f32,
    compact: bool,
    children: Vec<AppNode>,
}

struct AppState {
    ui: AppUiState,
}

impl AppState {
    fn from_globals() -> Self {
        let ui = APP_PENDING
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .unwrap_or_default();
        Self { ui }
    }
}

static APP_PENDING: Mutex<Option<AppUiState>> = Mutex::new(None);
static APP_ACTIONS: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());
static APP_HANDLE: Mutex<Option<AppHandle<AppState>>> = Mutex::new(None);

fn queue(action: serde_json::Value) {
    APP_ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .push_back(action.to_string());
}

fn click(id: String) {
    queue(serde_json::json!({ "action": "click", "id": id }));
}

fn font_for(style: &str) -> TextStyle {
    match style {
        "title" => TextStyle::new(21.0, 650.0),
        "headline" => TextStyle::new(26.0, 700.0),
        "caption" | "meta" => type_::SECTION,
        "label" => TextStyle::new(13.0, 600.0),
        _ => type_::BODY,
    }
}

/// One declarative node. Every interactive node queues its `id`; Kotlin decides
/// what that id means, so no behaviour lives in Rust.
fn node_view(n: &AppNode, t: &tok::Theme, accent: rune::Color) -> El {
    match n.kind.as_str() {
        "section" | "card" => {
            let mut card = col()
                .w_full()
                .gap(10.0)
                .padding(14.0)
                .fill(t.card)
                .radius(16.0)
                .border(1.0, t.card_border);
            if n.kind == "section" && !n.title.is_empty() {
                card = card.child(
                    text(n.title.clone())
                        .font(TextStyle::new(16.0, 650.0))
                        .color(t.text)
                        .w_full()
                        .wrap(),
                );
            }
            card.children(n.children.iter().map(|c| node_view(c, t, accent)))
        }
        "text" => text(if n.value.is_empty() { &n.title } else { &n.value }.clone())
            .font(font_for(&n.style))
            .color(if n.style == "error" {
                rune::oklch(0.66, 0.19, 25.0)
            } else {
                t.text_secondary
            })
            .w_full()
            .wrap(),
        "button" => {
            let primary = n.style == "filled" || n.style == "tonal";
            let outlined = n.style == "outlined";
            let fill = match n.style.as_str() {
                "filled" => accent,
                "tonal" => t.control_off,
                "outlined" | "text" => rune::oklcha(0.0, 0.0, 0.0, 0.0),
                _ => t.control_off,
            };
            let label_color = if primary && n.style == "filled" {
                t.knob
            } else if outlined {
                accent
            } else {
                t.text
            };
            let mut e = el()
                .role("button")
                .label(n.title.clone())
                .key(n.id.clone())
                .w_full()
                .h(46.0)
                .center()
                .padding(12.0)
                .radius(12.0)
                .fill(fill);
            if outlined {
                e = e.border(1.0, accent);
            }
            if !n.disabled {
                let id = n.id.clone();
                e = e.on_press(move |_s: &mut AppState| click(id.clone()));
            } else {
                e = e.opacity(0.45);
            }
            e.child(
                text(if n.value.is_empty() { &n.title } else { &n.value }.clone())
                    .font(TextStyle::new(14.0, 600.0))
                    .color(label_color),
            )
        }
        "row" | "switch" => {
            let is_switch = n.kind == "switch";
            let mut e = el()
                .role(if is_switch { "switch" } else { "button" })
                .label(n.title.clone())
                .key(n.id.clone())
                .w_full()
                .min_h(52.0)
                .items_center()
                .gap(10.0)
                .padding(10.0)
                .fill(rune::oklcha(0.0, 0.0, 0.0, 0.0));
            if !n.disabled {
                let id = n.id.clone();
                e = e.on_press(move |_s: &mut AppState| click(id.clone()));
            } else {
                e = e.opacity(0.45);
            }
            let mut labels = col().grow(1.0).gap(2.0).child(
                text(n.title.clone())
                    .font(type_::BODY)
                    .color(t.text)
                    .wrap(),
            );
            if !n.subtitle.is_empty() {
                labels = labels.child(
                    text(n.subtitle.clone())
                        .font(type_::SECTION)
                        .color(t.text_secondary)
                        .wrap(),
                );
            }
            e = e.child(labels);
            if is_switch {
                let track = if n.checked { accent } else { t.control_off };
                let knob_x = if n.checked { 20.0 } else { 2.0 };
                e = e.child(
                    el()
                        .w(38.0)
                        .h(22.0)
                        .radius(11.0)
                        .fill(track)
                        .child(
                            el()
                                .absolute(knob_x, 2.0)
                                .size(18.0, 18.0)
                                .radius(9.0)
                                .fill(t.knob),
                        ),
                );
            } else if n.trailing == "chevron" {
                e = e.child(
                    text("›".to_string())
                        .font(TextStyle::new(22.0, 500.0))
                        .color(t.text_secondary),
                );
            } else if !n.trailing.is_empty() {
                e = e.child(
                    text(n.trailing.clone())
                        .font(type_::SECTION)
                        .color(accent),
                );
            }
            e
        }
        "chip" => text(n.value.clone())
            .font(type_::SECTION)
            .color(if n.selected { t.knob } else { t.text })
            .padding(6.0)
            .radius(6.0)
            .fill(if n.selected { accent } else { t.control_off }),
        "progress" => {
            let p = n.progress.clamp(0.0, 1.0);
            let mut bar = col().w_full().gap(4.0);
            if !n.title.is_empty() {
                bar = bar.child(
                    text(n.title.clone())
                        .font(type_::SECTION)
                        .color(t.text_secondary)
                        .wrap(),
                );
            }
            bar.child(
                el()
                    .w_full()
                    .h(6.0)
                    .radius(3.0)
                    .fill(t.control_off)
                    .child(
                        el()
                            .w((p * 100.0).max(2.0))
                            .h(6.0)
                            .radius(3.0)
                            .fill(accent),
                    ),
            )
        }
        "spacer" => el().h(if n.value.is_empty() { 8.0 } else {
            n.value.parse::<f32>().unwrap_or(8.0)
        }),
        "divider" => el().w_full().h(1.0).fill(t.separator),
        "disclosure" => {
            let mut e = el()
                .w_full()
                .key(n.id.clone())
                .role("button")
                .label(n.title.clone())
                .padding(4.0)
                .on_press({
                    let id = n.id.clone();
                    move |_s: &mut AppState| click(id.clone())
                })
                .child(
                    text(n.title.clone())
                        .font(type_::SECTION)
                        .color(accent),
                );
            if n.checked {
                e = e.child(col().w_full().gap(4.0).children(
                    n.children.iter().map(|c| node_view(c, t, accent)),
                ));
            }
            e
        }
        _ => el(),
    }
}

fn modal_view(n: &AppNode, t: &tok::Theme, accent: rune::Color, safe: [f32; 4]) -> El {
    let mut body = col().w_full().gap(10.0).padding(16.0).fill(t.card).radius(20.0)
        .border(1.0, t.card_border);
    body = body.child(
        row()
            .w_full()
            .items_center()
            .gap(8.0)
            .child(
                text(n.title.clone())
                    .font(TextStyle::new(19.0, 650.0))
                    .color(t.text)
                    .grow(1.0)
                    .wrap(),
            )
            .child(
                el()
                    .role("button")
                    .label("Close")
                    .size(34.0, 34.0)
                    .radius(17.0)
                    .fill(t.control_off)
                    .center()
                    .on_press({
                        let id = n.id.clone();
                        move |_s: &mut AppState| click(id.clone())
                    })
                    .child(text("×".to_string()).font(TextStyle::new(18.0, 500.0)).color(t.text)),
            ),
    );
    // A confirm dialog is small: size it to its content and centre it. A list
    // (catalog, manager) fills the available height and scrolls.
    let body = if n.compact {
        body.children(n.children.iter().map(|c| node_view(c, t, accent)))
            .w_full()
            .max_w(560.0)
    } else {
        body.child(
            col()
                .w_full()
                .grow(1.0)
                .min_h(0.0)
                .scroll(ScrollSpec::default())
                .children(n.children.iter().map(|c| node_view(c, t, accent))),
        )
        .w_full()
        .h_full()
        .max_w(560.0)
    };
    // The scrim is its own sibling, not the card container's fill: a
    // translucent fill on the container would blend the card and its text with
    // the home screen behind it.
    let scrim = el()
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .fill(rune::oklcha(0.0, 0.0, 0.0, 0.62));
    // Margins plus the safe-area insets, instead of a fixed 480x680 card: on a
    // phone the dialog fits the width it has, and in landscape it shrinks to
    // the screen height rather than clipping. Without the insets the header
    // (and its close control) sits under the status bar.
    let content = el()
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .pt(12.0 + safe[0].max(0.0))
        .pb(12.0 + safe[2].max(0.0))
        .pl(12.0 + safe[3].max(0.0))
        .pr(12.0 + safe[1].max(0.0))
        .center()
        .child(body);
    el()
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .child(scrim)
        .child(content)
}

fn view(s: &AppState, cx: &mut Cx<AppState>) -> El {
    let t = tok::theme(s.ui.dark);
    let accent = tok::accent(0, s.ui.dark);
    let safe = cx.safe_area();
    let top = safe[0].max(0.0);
    let bottom = safe[2].max(0.0);

    let mut content = col().w_full().gap(12.0);
    content = content.child(
        text(s.ui.title.clone())
            .font(TextStyle::new(25.0, 700.0))
            .color(t.text)
            .w_full()
            .wrap(),
    );
    if !s.ui.subtitle.is_empty() {
        content = content.child(
            text(s.ui.subtitle.clone())
                .font(type_::BODY)
                .color(t.text_secondary)
                .w_full()
                .wrap(),
        );
    }
    if !s.ui.status.is_empty() {
        content = content.child(
            text(s.ui.status.clone())
                .font(type_::SECTION)
                .color(t.text)
                .padding(10.0)
                .radius(10.0)
                .fill(t.control_off)
                .w_full()
                .wrap(),
        );
    }
    content = content.child(
        col()
            .w_full()
            .grow(1.0)
            .min_h(0.0)
            .gap(10.0)
            .scroll(ScrollSpec::default())
            .children(s.ui.nodes.iter().map(|n| node_view(n, &t, accent))),
    );

    // The pinned FAB sits above the scroll column; reserve its height at the
    // bottom so the last card can scroll clear of it, as the Harbour FAB did.
    let fab_pad = if s.ui.fab.is_some() { 78.0 } else { 10.0 };
    let mut root = el()
        .w_full()
        .h_full()
        .fill(t.bg)
        .pl(14.0 + safe[3].max(0.0))
        .pr(14.0 + safe[1].max(0.0))
        .pt(top + 10.0)
        .pb(bottom + fab_pad)
        .child(content);

    if let Some(fab) = &s.ui.fab {
        let id = fab.id.clone();
        root = root.child(
            el()
                .role("button")
                .label(fab.title.clone())
                .pin(None, None, Some(16.0 + safe[1].max(0.0)), Some(16.0 + bottom))
                .h(50.0)
                .padding(16.0)
                .radius(25.0)
                .fill(accent)
                .center()
                .on_press(move |_s: &mut AppState| click(id.clone()))
                .child(
                    text(fab.title.clone())
                        .font(TextStyle::new(14.0, 650.0))
                        .color(t.knob),
                ),
        );
    }

    if let Some(toast) = &s.ui.toast {
        root = root.child(
            row()
                .pin(None, Some(top + 8.0), None, None)
                .w_full()
                .justify_center()
                .child(
                    text(toast.clone())
                        .font(type_::BODY)
                        .color(t.text)
                        .padding(10.0)
                        .radius(12.0)
                        .fill(t.card)
                        .wrap(),
                ),
        );
    }

    if let Some(modal) = &s.ui.modal {
        root = root.child(modal_view(modal, &t, accent, safe));
    }
    root
}

/// App mode has no timers of its own; Kotlin drives every state change.
fn poll(_s: &mut AppState, _now: f64, _tx: &mut rune::Tx) -> bool {
    false
}

fn on_key(_s: &mut AppState, ev: &rune::KeyEvent, _tx: &mut rune::Tx) -> bool {
    if ev.key == rune::Key::Escape {
        click("back".to_string());
        return true;
    }
    false
}

pub fn start() {
    let spec = AppSpec {
        poll: Some(poll),
        on_key: Some(on_key),
        ..AppSpec::new(
            "InstantJPDict",
            (411.0, 914.0),
            AppState::from_globals,
            view,
        )
    };
    let app = App::new(spec);
    if let Ok(mut slot) = APP_HANDLE.lock() {
        *slot = Some(app.handle());
    }
    app.run();
}

fn jstring_to_string(env: *mut JNIEnv, value: jstring) -> Option<String> {
    if value.is_null() || env.is_null() {
        return None;
    }
    unsafe {
        let get = (**env).GetStringChars?;
        let mut is_copy = 0;
        let chars = get(env, value, &mut is_copy);
        if chars.is_null() {
            return None;
        }
        let len_fn = (**env).GetStringLength?;
        let len = len_fn(env, value).max(0) as usize;
        let slice = std::slice::from_raw_parts(chars, len);
        let text = String::from_utf16_lossy(slice);
        if let Some(release) = (**env).ReleaseStringChars {
            release(env, value, chars);
        }
        Some(text)
    }
}

fn new_jstring(env: *mut JNIEnv, text: &str) -> jstring {
    if env.is_null() {
        return ptr::null_mut();
    }
    let units: Vec<u16> = text.encode_utf16().collect();
    let Some(new_string) = (unsafe { (**env).NewString }) else {
        return ptr::null_mut();
    };
    unsafe { new_string(env, units.as_ptr(), units.len() as jint) }
}

/// `RuneAppBridge.nativeSetState(json)`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneAppBridge_nativeSetState(
    env: *mut JNIEnv,
    _this: jobject,
    json: jstring,
) {
    let Some(json) = jstring_to_string(env, json) else {
        return;
    };
    let Ok(ui) = serde_json::from_str::<AppUiState>(&json) else {
        eprintln!("rune_app: bad app UI state JSON");
        return;
    };
    {
        let mut slot = APP_PENDING.lock().unwrap_or_else(|e| e.into_inner());
        *slot = Some(ui.clone());
    }
    if let Ok(handle) = APP_HANDLE.lock() {
        if let Some(handle) = handle.as_ref() {
            handle.update(move |s, _tx| s.ui = ui);
        }
    }
}

/// `RuneAppBridge.nativeTakeAction()`: the next click as JSON, or null.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneAppBridge_nativeTakeAction(
    env: *mut JNIEnv,
    _this: jobject,
) -> jstring {
    let action = APP_ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .pop_front();
    match action {
        Some(action) => new_jstring(env, &action),
        None => ptr::null_mut(),
    }
}
