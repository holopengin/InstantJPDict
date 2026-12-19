//! Rune-rendered accessibility overlay + ordinary app UI for InstantJPDict.
//!
//! The Rust UI itself lives in the shared `jpdict_ui` crate (PC repo). This
//! crate is only the Android JNI host adapter: it keeps the `RuneView` epoch /
//! mode lifecycle, receives screenshot RGBA / preview PNG uploads and UI state
//! JSON from Kotlin, renders through `jpdict_ui::overlay::overlay_view` /
//! `jpdict_ui::app_ui::app_view`, and queues user actions back to Kotlin with
//! the existing JSON action shape.
//!
//! The overlay state JSON may be either:
//! * the shared `jpdict_core::overlay_session::ViewSnapshot` camelCase JSON
//!   (`lookup.entries` are core `FormattedEntry` nodes), or
//! * an `jpdict_ui::overlay::OverlayModel` camelCase JSON (`readingGroups`
//!   `UiEntry` nodes), or
//! * the pre-shared mobile `RuneUiState` shape (flattened `groups.senses`
//!   strings), which is adapted here so the old Kotlin model keeps working
//!   until Wave 2C moves it onto the shared session snapshot.

use std::cell::{Cell, RefCell};
use std::collections::VecDeque;
use std::ptr;
use std::rc::Rc;
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use jni_sys::{jbyteArray, jint, jlong, jobject, jstring, JNIEnv, JNI_ABORT};
use rune::{
    el, App, AppHandle, AppSpec, Cx, El, Key, KeyEvent, Pixels, TextEdit,
};
use serde_json::{json, Value};

use jpdict_core::models::FormattedEntry;
use jpdict_core::overlay_font::FontFace;

use jpdict_ui::action::{ActionSink, AppAction, OverlayAction};
use jpdict_ui::alternatives::{AlternativesPreview, ManualInput};
use jpdict_ui::app_ui::{app_view, AppUiEnv, AppUiModel};
use jpdict_ui::entry::{
    UiBookmarkCandidate, UiDeinflectionChain, UiEntry, UiExample, UiHeadword, UiNode,
    UiReadingGroup, UiSense, UiSenseGroup,
};
use jpdict_ui::glyph::{CameraState, DragTracker, GlyphFitMode, ZoomMode};
use jpdict_ui::overlay::{
    char_center_y, overlay_view, panel_opens_at_top, sheet_panel_height, OverlayLayout,
    OverlayModel, OverlayResources, PanelKind,
};
use jpdict_ui::theme::{self, typography, InputKind, SheetStyle};
use jpdict_ui::widgets;
use jpdict_ui::fonts;

/// 0 = accessibility/share overlay (default), 1 = ordinary app UI. Set from
/// Kotlin before the RuneView is constructed: `nativeInit` reads it to pick
/// which AppSpec to run. One cdylib, one RuneView host per process.
static APP_MODE: AtomicU8 = AtomicU8::new(0);
/// The host epoch selected by Kotlin for the `RuneView` being constructed.
static PENDING_HOST: AtomicU64 = AtomicU64::new(0);
/// The host epoch that currently owns the process' one Rune host.
pub(crate) static LIVE_HOST: AtomicU64 = AtomicU64::new(0);

const APP_TITLE: &str = "InstantJPDict Overlay";
const DEFAULT_VIEWPORT: (f32, f32) = (411.0, 914.0);

static FONTS: &[&[u8]] = &fonts::FONTS;

// ---------------------------------------------------------------------------
// Shared JNI helpers
// ---------------------------------------------------------------------------

fn queue(action: Value) {
    ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .push_back(action.to_string());
}

fn queue_app(action: Value) {
    APP_ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .push_back(action.to_string());
}

unsafe fn jstring_to_string(env: *mut JNIEnv, value: jstring) -> Option<String> {
    if value.is_null() || env.is_null() {
        return None;
    }
    let get = unsafe { (**env).GetStringChars? };
    let mut is_copy = 0;
    let chars = unsafe { get(env, value, &mut is_copy) };
    if chars.is_null() {
        return None;
    }
    let len = unsafe { (**env).GetStringLength? };
    let len = unsafe { len(env, value) }.max(0) as usize;
    let slice = unsafe { std::slice::from_raw_parts(chars, len) };
    let text = String::from_utf16_lossy(slice);
    if let Some(release) = unsafe { (**env).ReleaseStringChars } {
        unsafe { release(env, value, chars) };
    }
    Some(text)
}

unsafe fn jbytearray_to_vec(env: *mut JNIEnv, array: jbyteArray) -> Option<Vec<u8>> {
    if array.is_null() || env.is_null() {
        return None;
    }
    let len = unsafe { (**env).GetArrayLength.map(|f| f(env, array)) }
        .unwrap_or(0)
        .max(0) as usize;
    if len == 0 {
        return Some(Vec::new());
    }
    let get = unsafe { (**env).GetByteArrayElements? };
    let elems = unsafe { get(env, array, ptr::null_mut()) };
    if elems.is_null() {
        return None;
    }
    let bytes = unsafe { std::slice::from_raw_parts(elems as *const u8, len) }.to_vec();
    if let Some(release) = unsafe { (**env).ReleaseByteArrayElements } {
        unsafe { release(env, array, elems, JNI_ABORT) };
    }
    Some(bytes)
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

fn decode_png(bytes: &[u8]) -> Option<(u32, u32, Pixels)> {
    let decoded = image::load_from_memory(bytes).ok()?;
    let rgba = decoded.to_rgba8();
    let (w, h) = rgba.dimensions();
    if w == 0 || h == 0 {
        return None;
    }
    let pixels = Pixels::new();
    pixels.set(w, h, rgba.into_raw());
    Some((w, h, pixels))
}

// ---------------------------------------------------------------------------
// Overlay state JSON adaptation
// ---------------------------------------------------------------------------

fn parse_legacy_deinflection(label: &str) -> UiDeinflectionChain {
    let mut parts = label.split(" · ");
    let head = parts.next().unwrap_or(label);
    let surface = head.split(" → ").next().unwrap_or(head).to_string();
    let steps = parts.map(str::to_string).collect();
    UiDeinflectionChain { surface, steps }
}

fn parse_bookmark_key(key: &str) -> Option<UiBookmarkCandidate> {
    let mut parts = key.split('｜');
    let kanji = parts.next()?.to_string();
    let reading = parts.next()?.to_string();
    let dictionary_name = parts.next()?.to_string();
    if parts.next().is_some() {
        return None;
    }
    Some(UiBookmarkCandidate {
        kanji,
        reading,
        dictionary_name,
        definitions_text: String::new(),
    })
}

fn strings_from_value(value: Option<&Value>) -> Vec<String> {
    value
        .and_then(Value::as_array)
        .map(|rows| {
            rows.iter()
                .filter_map(Value::as_str)
                .map(str::to_string)
                .collect()
        })
        .unwrap_or_default()
}

/// Convert the old flattened `RuneEntry` (`groups: [{reading, tags, senses:
/// [String], examples: [String]}]`) into a rich `UiEntry`.
fn legacy_entry_to_ui(entry: &Value) -> UiEntry {
    let term = entry
        .get("term")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let dictionary_name = entry
        .get("dictionary")
        .and_then(Value::as_str)
        .map(str::to_string);
    let deinflection = entry
        .get("deinflection")
        .and_then(Value::as_str)
        .map(parse_legacy_deinflection);
    let bookmark = entry
        .get("bookmarkKey")
        .and_then(Value::as_str)
        .and_then(parse_bookmark_key);

    let mut reading_groups = Vec::new();
    let groups = entry
        .get("groups")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    for group in groups {
        let reading = group
            .get("reading")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let tags = strings_from_value(group.get("tags"));
        let senses: Vec<UiSense> = strings_from_value(group.get("senses"))
            .into_iter()
            .enumerate()
            .map(|(index, text)| UiSense {
                index: index + 1,
                nodes: vec![UiNode::Text { text }],
            })
            .collect();
        let mut trailing = Vec::new();
        for example in strings_from_value(group.get("examples")) {
            trailing.push(UiNode::Example {
                example: UiExample {
                    japanese: None,
                    english: None,
                    content: vec![UiNode::Text {
                        text: format!("例: {example}"),
                    }],
                    parts: Vec::new(),
                },
            });
        }
        let headwords = if term.is_empty() {
            Vec::new()
        } else {
            vec![UiHeadword {
                kanji: term.clone(),
                onyomi: None,
                kunyomi: None,
            }]
        };
        reading_groups.push(UiReadingGroup {
            reading,
            headwords,
            sense_groups: vec![UiSenseGroup {
                tags,
                senses,
                is_forms: false,
                header: Vec::new(),
                trailing,
            }],
            is_kanji_entry: false,
            pitch_positions: Vec::new(),
            render_senses: true,
        });
    }
    if reading_groups.is_empty() && !term.is_empty() {
        reading_groups.push(UiReadingGroup {
            reading: term.clone(),
            headwords: vec![UiHeadword {
                kanji: term.clone(),
                onyomi: None,
                kunyomi: None,
            }],
            sense_groups: Vec::new(),
            is_kanji_entry: false,
            pitch_positions: Vec::new(),
            render_senses: true,
        });
    }
    UiEntry {
        term,
        reading_groups,
        deinflection,
        dictionary_name,
        bookmark,
        bookmark_saved: false,
    }
}

fn convert_lookup_entry(entry: Value) -> Result<Value, String> {
    if entry.get("groups").is_some() {
        return serde_json::to_value(legacy_entry_to_ui(&entry)).map_err(|e| e.to_string());
    }
    if entry.get("reading_groups").is_some() {
        // Shared core `FormattedEntry` serde shape (snake_case fields).
        let core: FormattedEntry =
            serde_json::from_value(entry).map_err(|e| format!("bad FormattedEntry: {e}"))?;
        let ui = UiEntry::from(&core);
        return serde_json::to_value(ui).map_err(|e| e.to_string());
    }
    // Already a UiEntry (camelCase `readingGroups`) or an empty default.
    Ok(entry)
}

/// Parse one nativeSetState JSON into the shared model plus the face,
/// pitch-accent, double-tap and camera-reset switches carried at the top level
/// (ViewSnapshot / new state) or defaulted for the legacy mobile state.
fn parse_overlay_state(
    json: &str,
) -> Result<(OverlayModel, Option<FontFace>, bool, bool, u64), String> {
    let mut value: Value = serde_json::from_str(json).map_err(|e| e.to_string())?;
    let face = value
        .get("face")
        .and_then(Value::as_str)
        .map(FontFace::parse);
    let lookup_show_pitch = value
        .get("lookup")
        .and_then(|lookup| lookup.get("showPitch"))
        .and_then(Value::as_bool);
    let top_show_pitch = value.get("showPitch").and_then(Value::as_bool);
    let show_pitch = top_show_pitch.or(lookup_show_pitch).unwrap_or(false);
    let double_tap = value
        .get("doubleTapZoom")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let camera_reset = value
        .get("cameraReset")
        .and_then(Value::as_u64)
        .unwrap_or(0);

    if value.get("progress").is_some_and(Value::is_null) {
        value["progress"] = json!(-1.0);
    }
    if let Some(lookup) = value.get_mut("lookup") {
        if let Some(entries) = lookup.get_mut("entries").and_then(Value::as_array_mut) {
            for entry in entries.iter_mut() {
                let converted = convert_lookup_entry(entry.clone())?;
                *entry = converted;
            }
        }
    }
    let mut model: OverlayModel =
        serde_json::from_value(value).map_err(|e| format!("bad overlay state: {e}"))?;
    if let Some(lookup) = &mut model.lookup {
        lookup.show_pitch = show_pitch;
    }
    // Vertical lines use the shared Unicode vertical presentation forms (the
    // shared glyph layer has no OpenType `vert` switch on Android); neighbour
    // chips use them in landscape like the old overlay.
    for line in &mut model.lines {
        if line.vertical {
            for ch in &mut line.chars {
                let mut chars = ch.chars();
                if let (Some(c), None) = (chars.next(), chars.next()) {
                    *ch = jpdict_core::util::japanese::to_vertical_glyph(c).to_string();
                }
            }
        }
    }
    let (iw, ih) = model.image_points();
    if iw > ih {
        if let Some(neighbors) = &mut model.neighbors {
            for line in &mut neighbors.lines {
                for ch in &mut line.chars {
                    *ch = ch
                        .chars()
                        .map(jpdict_core::util::japanese::to_vertical_glyph)
                        .collect();
                }
            }
        }
    }
    Ok((model, face, show_pitch, double_tap, camera_reset))
}

// ---------------------------------------------------------------------------
// Overlay host state
// ---------------------------------------------------------------------------

struct PendingOverlay {
    model: OverlayModel,
    face: Option<FontFace>,
    show_pitch: bool,
    double_tap: bool,
    camera_reset: u64,
}

#[derive(Clone)]
struct PendingTap {
    action: OverlayAction,
    at: Instant,
}

struct State {
    ui: OverlayModel,
    image: Option<Pixels>,
    /// Raw RGBA of the uploaded screenshot, kept so the diff view can build a
    /// blue-tinted copy without another Kotlin upload.
    source_rgba: Option<(u32, u32, Vec<u8>)>,
    diff_image: Option<Pixels>,
    /// The crop of the character under correction, keyed by `(line, char)`.
    preview: Option<(usize, usize, Pixels)>,
    camera: Rc<Cell<CameraState>>,
    internal: Rc<RefCell<Vec<OverlayAction>>>,
    actions: ActionSink<OverlayAction>,
    manual: TextEdit,
    manual_text: Rc<RefCell<String>>,
    face: FontFace,
    show_pitch: bool,
    double_tap: bool,
    camera_reset: u64,
    pending_tap: Rc<RefCell<Option<PendingTap>>>,
    last_tap: Rc<Cell<Option<(Instant, f32, f32)>>>,
    pending_scroll: i32,
    panel_at_top: Cell<Option<bool>>,
    /// Persistent lock for the landscape side panel edge: (is_landscape, right).
    /// Kept while a panel is open so a new lookup does not flip the column;
    /// reset when the panel closes.
    panel_side: Cell<Option<(bool, bool)>>,
    /// Persistent pan gesture state across Rune view rebuilds.
    drag_tracker: DragTracker,
    last_alt_anchor: Option<(usize, usize)>,
    toast_until: Option<Instant>,
}

impl State {
    fn from_globals() -> Self {
        let pending = PENDING.lock().unwrap_or_else(|e| e.into_inner()).clone();
        let (ui, face, show_pitch, double_tap, camera_reset) = match pending {
            Some(p) => (
                p.model,
                p.face.unwrap_or(FontFace::Sans),
                p.show_pitch,
                p.double_tap,
                p.camera_reset,
            ),
            None => (
                OverlayModel::default(),
                FontFace::Sans,
                false,
                false,
                0,
            ),
        };
        let image = IMAGE
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .map(|entry| entry.2);
        let preview = PREVIEW.lock().unwrap_or_else(|e| e.into_inner()).clone();
        let camera = Rc::new(Cell::new(CameraState::default()));
        let internal = Rc::new(RefCell::new(Vec::new()));
        let actions = {
            let camera = camera.clone();
            let internal = internal.clone();
            ActionSink::new(move |action: OverlayAction| match action {
                OverlayAction::Pan { dx, dy } => {
                    let mut c = camera.get();
                    c.tx += dx;
                    c.ty += dy;
                    camera.set(c);
                }
                OverlayAction::Zoom { factor, x, y } => {
                    let old = camera.get();
                    let new_scale = (old.scale * factor).clamp(0.5, 5.0);
                    if (new_scale - old.scale).abs() > 0.0001 {
                        let ratio = new_scale / old.scale.max(0.01);
                        camera.set(CameraState {
                            scale: new_scale,
                            tx: x - (x - old.tx) * ratio,
                            ty: y - (y - old.ty) * ratio,
                        });
                    }
                }
                OverlayAction::ToggleDiff => internal.borrow_mut().push(OverlayAction::ToggleDiff),
                other => queue_overlay_action(&other),
            })
        };
        let mut last_alt_anchor = ui.alternatives.as_ref().map(|a| (a.line, a.char));
        if ui.panel != Some(PanelKind::Alternatives) {
            last_alt_anchor = None;
        }
        Self {
            ui,
            image,
            source_rgba: None,
            diff_image: None,
            preview,
            camera,
            internal,
            actions,
            manual: TextEdit::new(""),
            manual_text: Rc::new(RefCell::new(String::new())),
            face,
            show_pitch,
            double_tap,
            camera_reset,
            pending_tap: Rc::new(RefCell::new(None)),
            last_tap: Rc::new(Cell::new(None)),
            pending_scroll: 0,
            panel_at_top: Cell::new(None),
            panel_side: Cell::new(None),
            drag_tracker: DragTracker::new(),
            last_alt_anchor,
            toast_until: None,
        }
    }

    fn ensure_diff_image(&mut self) {
        if self.diff_image.is_some() {
            return;
        }
        let Some((w, h, rgba)) = &self.source_rgba else {
            return;
        };
        self.diff_image = Some(jpdict_ui::glyph::diff_pixels(*w, *h, rgba));
    }

    fn apply(
        &mut self,
        model: OverlayModel,
        face: Option<FontFace>,
        show_pitch: bool,
        double_tap: bool,
        camera_reset: u64,
        tx: &mut rune::Tx,
    ) {
        // State arrives through JNI, outside any window input, so ask Rune to
        // animate the commit and wake a frame immediately.
        tx.animated();
        tx.wake_after(Duration::ZERO);
        let previous_generation = self.ui.generation;
        let was_diff = self.ui.diff;
        let incoming_diff = model.diff;

        if model.toast.is_some() {
            self.toast_until = Some(Instant::now() + Duration::from_secs(2));
            tx.wake_after(Duration::from_secs(2));
        } else if self.toast_until.is_some() {
            self.toast_until = None;
        }

        let alternatives_anchor = model
            .alternatives
            .as_ref()
            .filter(|_| model.panel == Some(PanelKind::Alternatives))
            .map(|a| (a.line, a.char));
        self.ui = model;
        self.show_pitch = show_pitch;
        self.double_tap = double_tap;
        if let Some(lookup) = &mut self.ui.lookup {
            lookup.show_pitch = show_pitch;
        }
        if !self.ui.show_diff {
            self.ui.diff = false;
        } else {
            self.ui.diff = incoming_diff || was_diff;
        }
        if self.ui.generation != previous_generation {
            self.camera.set(CameraState::default());
            *self.pending_tap.borrow_mut() = None;
            self.last_tap.set(None);
        } else if camera_reset != self.camera_reset {
            self.camera_reset = camera_reset;
            self.camera.set(CameraState::default());
        } else {
            self.camera_reset = camera_reset;
        }
        if self.ui.panel.is_some() {
            *self.pending_tap.borrow_mut() = None;
        }
        if alternatives_anchor != self.last_alt_anchor {
            self.manual = TextEdit::new("");
            self.manual_text.replace(String::new());
            self.last_alt_anchor = alternatives_anchor;
        }
        if let Some(face) = face {
            if face != self.face {
                self.face = face;
                let (sans, mono) = fonts::families_for(face);
                tx.set_font_families(sans, mono);
            }
        }
    }
}

impl Clone for PendingOverlay {
    fn clone(&self) -> Self {
        Self {
            model: self.model.clone(),
            face: self.face,
            show_pitch: self.show_pitch,
            double_tap: self.double_tap,
            camera_reset: self.camera_reset,
        }
    }
}

fn queue_overlay_action(action: &OverlayAction) {
    match action {
        OverlayAction::Lookup { line, char } => queue(json!({
            "action": "lookup",
            "line": *line,
            "char": *char,
        })),
        OverlayAction::Alternatives { line, char } => queue(json!({
            "action": "alternatives",
            "line": *line,
            "char": *char,
        })),
        OverlayAction::Candidate {
            line,
            char,
            ch,
            source,
        } => queue(json!({
            "action": "candidate",
            "line": *line,
            "char": *char,
            "candidate": ch,
            "source": source,
        })),
        OverlayAction::Manual { line, char, text } => queue(json!({
            "action": "manual",
            "line": *line,
            "char": *char,
            "text": text,
        })),
        OverlayAction::ClosePanel => queue(json!({ "action": "closePanel" })),
        OverlayAction::TapAway => queue(json!({ "action": "tapAway" })),
        OverlayAction::Copy { text, label } => {
            let mut value = json!({ "action": "copy", "text": text });
            if let Some(label) = label {
                value["label"] = json!(label);
            }
            queue(value);
        }
        OverlayAction::ToggleBookmark { term } => queue(json!({
            "action": "bookmark",
            "term": term,
        })),
        OverlayAction::LongPressCopy { line, char } => queue(json!({
            "action": "copyMenu",
            "line": *line,
            "char": *char,
        })),
        // Handled locally in the sink / poll (camera + diff view state).
        OverlayAction::Pan { .. }
        | OverlayAction::Zoom { .. }
        | OverlayAction::ToggleDiff => {}
    }
}

static PENDING: Mutex<Option<PendingOverlay>> = Mutex::new(None);
static IMAGE: Mutex<Option<(u32, u32, Pixels)>> = Mutex::new(None);
static PREVIEW: Mutex<Option<(usize, usize, Pixels)>> = Mutex::new(None);
static HANDLE: Mutex<Option<AppHandle<State>>> = Mutex::new(None);
static ACTIONS: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());

/// Screen x (window points) of the current panel anchor character.
fn panel_anchor_screen_x(s: &State) -> Option<f32> {
    let (line_idx, char_idx) = s.ui.panel_anchor()?;
    let line = s.ui.lines.iter().find(|line| line.index == line_idx)?;
    let b = *line.boxes.get(char_idx)?;
    let pp = s.ui.points_per_px();
    let world_x = (b[0] + b[2]) * 0.5 * pp;
    let camera = s.camera.get();
    Some(camera.tx + camera.scale * world_x)
}

/// Landscape opens the side panel on the edge opposite the anchor character
/// (anchor in the left half -> panel on the right), matching the old overlay's
/// landscape gravity rule.
fn landscape_panel_right(anchor_screen_x: Option<f32>, viewport_w: f32) -> bool {
    anchor_screen_x.is_some_and(|x| x < viewport_w * 0.5)
}

/// Landscape uses a full-height side column (dictionary/alternatives panel
/// with the neighbour column beside it); portrait keeps the bottom/top sheet.
fn overlay_sheet_style(
    landscape: bool,
    panel_open: bool,
    anchor_screen_x: Option<f32>,
    viewport_w: f32,
    cached: Option<(bool, bool)>,
    panel_side: &Cell<Option<(bool, bool)>>,
) -> SheetStyle {
    if !landscape {
        panel_side.set(None);
        return SheetStyle::BottomSheet;
    }
    let right = match cached {
        Some((cached_landscape, right)) if cached_landscape == landscape => right,
        _ => {
            let right = landscape_panel_right(anchor_screen_x, viewport_w);
            if panel_open {
                panel_side.set(Some((landscape, right)));
            }
            right
        }
    };
    SheetStyle::SideColumn { right }
}

fn overlay_view_fn(s: &State, cx: &mut Cx<State>) -> El {
    let t = theme::overlay_theme();
    let safe = cx.safe_area();
    let bottom = safe[2].max(cx.keyboard_inset());
    let (iw, ih) = s.ui.image_points();
    let viewport_w = iw.max(1.0);
    let landscape = iw > ih;
    let panel_open = s.ui.panel.is_some();
    if !panel_open {
        s.panel_at_top.set(None);
        s.panel_side.set(None);
    }
    let sheet_style = overlay_sheet_style(
        landscape,
        panel_open,
        panel_anchor_screen_x(s),
        viewport_w,
        s.panel_side.get(),
        &s.panel_side,
    );
    let at_top = if !panel_open {
        false
    } else if let Some(side) = s.panel_at_top.get() {
        side
    } else {
        let sheet_h = sheet_panel_height(ih);
        let pp = s.ui.points_per_px();
        let anchor_y = s
            .ui
            .panel_anchor()
            .and_then(|(line, char)| char_center_y(&s.ui.lines, line, char, pp));
        let side = panel_opens_at_top(ih, sheet_h, bottom, None, anchor_y);
        s.panel_at_top.set(Some(side));
        side
    };
    let layout = OverlayLayout {
        safe_area: safe,
        keyboard_inset: cx.keyboard_inset(),
        viewport: (iw.max(1.0), ih.max(1.0)),
        camera: s.camera.get(),
        zoom_mode: ZoomMode::CompositedTransform,
        sheet_style,
        input: InputKind::Touch,
        panel_height: None,
        panel_at_top: Some(at_top),
        tap_y: None,
        ui_scale: 1.0,
        allow_manual: true,
        show_bookmark: true,
        long_press_copy: true,
        show_boxes: None,
        fit_mode: GlyphFitMode::Mobile,
        screenshot_alpha: None,
        side_column_width: if landscape {
            viewport_w * 0.3
        } else {
            theme::sheet::SIDE_COLUMN_WIDTH
        },
        drag_tracker: s.drag_tracker.clone(),
    };
    let resources = OverlayResources {
        image: s.image.clone(),
        diff_image: s.diff_image.clone(),
        preview: s.preview.as_ref().map(|(line, char, pixels)| AlternativesPreview {
            line: *line,
            char: *char,
            pixels: pixels.clone(),
        }),
    };
    let manual = if s.ui.panel == Some(PanelKind::Alternatives) {
        let field = rune::text_input(&s.manual, typography::BODY)
            .key("manual")
            .single_line()
            .label("Correct character")
            .placeholder("Type the character", t.text_secondary)
            .color(t.text)
            .on_edit(|s: &mut State| &mut s.manual)
            .on_input_change(|s: &mut State, _tx: &mut rune::Tx| {
                *s.manual_text.borrow_mut() = s.manual.text.clone();
            });
        let field = widgets::field_chrome(field, &t);
        let shared = s.manual_text.clone();
        Some(ManualInput::new(field, move || shared.borrow().clone()))
    } else {
        None
    };
    let content = overlay_view(&s.ui, &layout, &resources, manual, &t, &s.actions);
    if s.double_tap && s.ui.panel.is_none() {
        let top_exclude = if s.ui.show_back || s.ui.show_diff {
            s.ui.status_bar_height.max(8.0) + 56.0
        } else {
            0.0
        };
        el()
            .w_full()
            .h_full()
            .child(content)
            .child(double_tap_catcher(s, iw, ih, top_exclude))
    } else {
        content
    }
}

fn double_tap_catcher(s: &State, _iw: f32, ih: f32, top: f32) -> El {
    let lines = s.ui.lines.clone();
    let pp = s.ui.points_per_px();
    let camera = s.camera.clone();
    let pending_tap = s.pending_tap.clone();
    let last_tap = s.last_tap.clone();
    let actions_sink = s.actions.clone();
    let tracker = s.drag_tracker.clone();
    let move_tracker = tracker.clone();
    let long_tracker = tracker.clone();
    let up_tracker = tracker.clone();
    let lines_drag = lines.clone();
    let camera_move = camera.clone();
    let pending_up = pending_tap.clone();
    let last_up = last_tap.clone();
    let camera_magnify = camera.clone();
    let camera_long = camera.clone();
    let height = (ih - top).max(1.0);
    let catcher = el()
        .key("overlay-double-tap")
        .absolute(0.0, top)
        .w_full()
        .h(height)
        .fill(rune::Color::TRANSPARENT)
        .on_drag_any(move |d: &mut rune::Drag, tx: &mut rune::Tx| {
            match d.phase {
                rune::Phase::Down => {
                    *pending_up.borrow_mut() = None;
                    move_tracker.begin();
                }
                rune::Phase::Move => {
                    if let Some((dx, dy)) = move_tracker.step(8.0, d.dx, d.dy) {
                        let mut c = camera_move.get();
                        c.tx += dx;
                        c.ty += dy;
                        camera_move.set(c);
                        tx.wake_after(Duration::ZERO);
                    }
                }
                rune::Phase::Up => {
                    let end = up_tracker.end();
                    if end.dragged || end.long_pressed || d.cancelled() {
                        return;
                    }
                    let x = d.x;
                    let y = d.y + top;
                    let c = camera.get();
                    let scale = c.scale.max(0.01);
                    let ix = (x - c.tx) / scale;
                    let iy = (y - c.ty) / scale;
                    let glyph = jpdict_ui::glyph::glyph_at(&lines, ix, iy, pp);
                    let now = Instant::now();
                    let double = last_up.get().is_some_and(|(at, lx, ly)| {
                        now.duration_since(at) <= Duration::from_millis(300)
                            && (x - lx).abs() <= 24.0
                            && (y - ly).abs() <= 24.0
                    });
                    if double {
                        last_up.set(None);
                        *pending_up.borrow_mut() = None;
                        let z = jpdict_core::overlay::double_tap::toggle(
                            c.scale, c.tx, c.ty, x, y,
                        );
                        camera.set(CameraState {
                            scale: z.scale,
                            tx: z.trans_x,
                            ty: z.trans_y,
                        });
                        tx.wake_after(Duration::ZERO);
                    } else {
                        last_up.set(Some((now, x, y)));
                        let action = match glyph {
                            Some((line, char)) => OverlayAction::Lookup { line, char },
                            None => OverlayAction::TapAway,
                        };
                        *pending_up.borrow_mut() = Some(PendingTap { action, at: now });
                        tx.wake_after(Duration::from_millis(300));
                    }
                }
            }
        })
        .on_magnify_handler(rune::MagnifyHandler::any({
            let camera = camera_magnify;
            move |e: rune::MagnifyEvent, _tx: &mut rune::Tx| {
                let factor = (1.0 + e.delta).clamp(0.5, 5.0);
                if factor != 1.0 {
                    let old = camera.get();
                    let new_scale = (old.scale * factor).clamp(0.5, 5.0);
                    if (new_scale - old.scale).abs() > 0.0001 {
                        let ratio = new_scale / old.scale.max(0.01);
                        camera.set(CameraState {
                            scale: new_scale,
                            tx: e.x - (e.x - old.tx) * ratio,
                            ty: e.y - (e.y - old.ty) * ratio,
                        });
                    }
                }
                true
            }
        }))
        .on_long_press_handler(rune::PointerHandler::any({
            let lines = lines_drag;
            let camera = camera_long;
            move |p: rune::PointerEvent, _tx: &mut rune::Tx| {
                let x = p.x;
                let y = p.y + top;
                let c = camera.get();
                let scale = c.scale.max(0.01);
                let ix = (x - c.tx) / scale;
                let iy = (y - c.ty) / scale;
                if let Some((line, char)) = jpdict_ui::glyph::glyph_at(&lines, ix, iy, pp) {
                    long_tracker.mark_long_pressed();
                    *pending_tap.borrow_mut() = None;
                    actions_sink.emit(OverlayAction::LongPressCopy { line, char });
                }
            }
        }));
    catcher
}

fn overlay_poll(s: &mut State, _now: f64, tx: &mut rune::Tx) -> bool {
    let mut changed = false;
    let pending: Vec<OverlayAction> = s.internal.borrow_mut().drain(..).collect();
    for action in pending {
        if matches!(action, OverlayAction::ToggleDiff) && s.ui.show_diff {
            s.ui.diff = !s.ui.diff;
            if s.ui.diff {
                s.ensure_diff_image();
            }
            changed = true;
        }
    }
    if s.pending_scroll != 0 {
        let pages = s.pending_scroll;
        s.pending_scroll = 0;
        if s.ui.panel == Some(PanelKind::Lookup) {
            tx.scroll_page("dictionary-scroll", pages);
            changed = true;
        }
    }
    let pending_tap = s.pending_tap.borrow().clone();
    if let Some(tap) = pending_tap {
        if Instant::now().duration_since(tap.at) >= Duration::from_millis(300) {
            *s.pending_tap.borrow_mut() = None;
            queue_overlay_action(&tap.action);
            changed = true;
        } else {
            tx.wake_after(Duration::from_millis(300));
        }
    }
    if let Some(until) = s.toast_until {
        if Instant::now() >= until {
            s.ui.toast = None;
            s.toast_until = None;
            changed = true;
        }
    }
    if changed {
        tx.wake_after(Duration::ZERO);
    }
    changed
}

fn overlay_move_selection(s: &mut State, dx: i32, dy: i32) -> bool {
    if s.ui.lines.is_empty() {
        return false;
    }
    let Some(sel) = s.ui.selection.clone() else {
        return false;
    };
    let mut pos = s
        .ui
        .lines
        .iter()
        .position(|line| line.index == sel.line)
        .unwrap_or(0);
    let mut ch = sel.char as i32;
    match (dx, dy) {
        (1, 0) => ch += 1,
        (-1, 0) => ch -= 1,
        (0, 1) => pos = (pos + 1).min(s.ui.lines.len() - 1),
        (0, -1) => pos = pos.saturating_sub(1),
        _ => {}
    }
    let line = &s.ui.lines[pos];
    let len = line.chars.len();
    if len == 0 {
        return false;
    }
    let line_index = line.index;
    ch = ch.clamp(0, len as i32 - 1);
    s.ui.selection = Some(jpdict_ui::glyph::GlyphSelection {
        line: line_index,
        char: ch as usize,
        length: 1,
    });
    s.ui.panel = Some(PanelKind::Lookup);
    queue(json!({
        "action": "lookup",
        "line": line_index,
        "char": ch as usize,
    }));
    true
}

fn overlay_on_key(s: &mut State, ev: &KeyEvent, _tx: &mut rune::Tx) -> bool {
    match ev.key {
        Key::Escape => {
            queue(json!({ "action": "tapAway" }));
            true
        }
        Key::Left => overlay_move_selection(s, -1, 0),
        Key::Right => overlay_move_selection(s, 1, 0),
        Key::Up => overlay_move_selection(s, 0, -1),
        Key::Down => overlay_move_selection(s, 0, 1),
        Key::Enter => {
            if let Some(sel) = s.ui.selection.clone() {
                s.ui.panel = Some(PanelKind::Lookup);
                queue(json!({
                    "action": "lookup",
                    "line": sel.line,
                    "char": sel.char,
                }));
            }
            true
        }
        Key::Tab => {
            if let Some(sel) = s.ui.selection.clone() {
                s.ui.panel = Some(PanelKind::Alternatives);
                queue(json!({
                    "action": "alternatives",
                    "line": sel.line,
                    "char": sel.char,
                }));
            }
            true
        }
        _ => false,
    }
}

// ---------------------------------------------------------------------------
// App mode host state
// ---------------------------------------------------------------------------

struct AppState {
    ui: AppUiModel,
    manual: TextEdit,
    face: FontFace,
    actions: ActionSink<AppAction>,
}

impl AppState {
    fn from_globals() -> Self {
        let pending = APP_PENDING.lock().unwrap_or_else(|e| e.into_inner()).clone();
        let (ui, face) = match pending {
            Some((ui, face)) => (ui, face.unwrap_or(FontFace::Sans)),
            None => (AppUiModel::default(), FontFace::Sans),
        };
        let manual = TextEdit::new(ui.manual.as_ref().map_or("", |m| m.query.as_str()));
        let actions = ActionSink::new(|action: AppAction| match action {
            AppAction::Click { id } => queue_app(json!({ "action": "click", "id": id })),
            AppAction::ClickValue { id, value } => queue_app(json!({
                "action": "click",
                "id": id,
                "value": value,
            })),
        });
        Self {
            ui,
            manual,
            face,
            actions,
        }
    }

    fn sync_manual(&mut self) {
        if let Some(manual) = &self.ui.manual {
            if manual.query != self.manual.text {
                self.manual = TextEdit::new(&manual.query);
                let end = manual.query.len();
                self.manual.anchor = end;
                self.manual.focus = end;
            }
        }
    }

    fn apply(&mut self, ui: AppUiModel, face: Option<FontFace>, tx: &mut rune::Tx) {
        tx.animated();
        tx.wake_after(Duration::ZERO);
        self.ui = ui;
        self.sync_manual();
        if let Some(face) = face {
            if face != self.face {
                self.face = face;
                let (sans, mono) = fonts::families_for(face);
                tx.set_font_families(sans, mono);
            }
        }
    }
}

static APP_PENDING: Mutex<Option<(AppUiModel, Option<FontFace>)>> = Mutex::new(None);
static APP_ACTIONS: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());
static APP_HANDLE: Mutex<Option<AppHandle<AppState>>> = Mutex::new(None);

fn app_view_fn(s: &AppState, cx: &mut Cx<AppState>) -> El {
    let env = AppUiEnv {
        safe_area: cx.safe_area(),
        keyboard_inset: cx.keyboard_inset(),
    };
    let manual_field = s.ui.manual.as_ref().map(|manual| {
        let t = theme::app_theme(s.ui.dark);
        let field = rune::text_input(&s.manual, typography::BODY)
            .key("manual-query")
            .single_line()
            .placeholder(manual.hint.clone(), t.text_secondary)
            .color(t.text)
            .on_edit(|s: &mut AppState| &mut s.manual)
            .on_input_change(|s: &mut AppState, _tx: &mut rune::Tx| {
                let text = s.manual.text.clone();
                queue_app(json!({
                    "action": "click",
                    "id": "manual:query",
                    "value": text,
                }));
            })
            .on_submit(|_s: &mut AppState, _tx: &mut rune::Tx| {
                queue_app(json!({ "action": "click", "id": "manual:submit" }))
            });
        widgets::field_chrome(field, &t).grow(1.0)
    });
    app_view(&s.ui, &env, manual_field, &s.actions)
}

fn app_poll(_s: &mut AppState, _now: f64, _tx: &mut rune::Tx) -> bool {
    false
}

fn app_on_key(_s: &mut AppState, ev: &KeyEvent, _tx: &mut rune::Tx) -> bool {
    if ev.key == Key::Escape {
        queue_app(json!({ "action": "click", "id": "back" }));
        return true;
    }
    false
}

pub fn start() {
    LIVE_HOST.store(PENDING_HOST.load(Ordering::SeqCst), Ordering::SeqCst);
    // A previous host's queued actions belong to that screen, not this one.
    ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clear();
    if APP_MODE.load(Ordering::SeqCst) == 0 {
        // Overlay-mode statics are shared with the share host; a new session
        // must not paint or retain the previous screenshot/state (F3/H7).
        IMAGE.lock().unwrap_or_else(|e| e.into_inner()).take();
        PREVIEW.lock().unwrap_or_else(|e| e.into_inner()).take();
        PENDING.lock().unwrap_or_else(|e| e.into_inner()).take();
    }
    if APP_MODE.load(Ordering::SeqCst) == 1 {
        app_start();
        return;
    }
    let initial_face = PENDING
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .and_then(|p| p.face)
        .unwrap_or(FontFace::Sans);
    let spec = AppSpec {
        poll: Some(overlay_poll),
        on_key: Some(overlay_on_key),
        fonts: FONTS,
        families: fonts::families_for(initial_face),
        ..AppSpec::new(
            APP_TITLE,
            DEFAULT_VIEWPORT,
            State::from_globals,
            overlay_view_fn,
        )
    };
    let app = App::new(spec)
        .window_options(rune::WindowOptions::default().transparent(true));
    if let Ok(mut slot) = HANDLE.lock() {
        *slot = Some(app.handle());
    }
    app.run();
}

fn app_start() {
    APP_PENDING
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .take();
    APP_ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clear();
    let spec = AppSpec {
        poll: Some(app_poll),
        on_key: Some(app_on_key),
        fonts: FONTS,
        families: fonts::families_for(FontFace::Sans),
        ..AppSpec::new(
            "InstantJPDict",
            (411.0, 914.0),
            AppState::from_globals,
            app_view_fn,
        )
    };
    let app = App::new(spec);
    if let Ok(mut slot) = APP_HANDLE.lock() {
        *slot = Some(app.handle());
    }
    app.run();
}

rune::android_main!(start);

// ---------------------------------------------------------------------------
// Overlay JNI entrypoints
// ---------------------------------------------------------------------------

/// `RuneOverlayBridge.nativeSetImageRgba(width, height, rgba)`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneOverlayBridge_nativeSetImageRgba(
    env: *mut JNIEnv,
    _this: jobject,
    epoch: jlong,
    width: jint,
    height: jint,
    rgba: jobject,
) {
    if env.is_null()
        || rgba.is_null()
        || width <= 0
        || height <= 0
        || epoch.max(0) as u64 != LIVE_HOST.load(Ordering::SeqCst)
    {
        return;
    }
    let address_fn = unsafe { (**env).GetDirectBufferAddress };
    let capacity_fn = unsafe { (**env).GetDirectBufferCapacity };
    let (Some(address_fn), Some(capacity_fn)) = (address_fn, capacity_fn) else {
        return;
    };
    let address = unsafe { address_fn(env, rgba) };
    if address.is_null() {
        return;
    }
    let (w, h) = (width as u32, height as u32);
    let Some(need) = (w as usize)
        .checked_mul(h as usize)
        .and_then(|n| n.checked_mul(4))
    else {
        return;
    };
    let capacity = unsafe { capacity_fn(env, rgba) };
    if capacity < 0 || (capacity as usize) < need {
        return;
    }
    let bytes = unsafe { std::slice::from_raw_parts(address as *const u8, need) }.to_vec();
    let source = bytes.clone();
    let pixels = Pixels::new();
    pixels.set(w, h, bytes);
    {
        let mut slot = IMAGE.lock().unwrap_or_else(|e| e.into_inner());
        *slot = Some((w, h, pixels.clone()));
    }
    let handle = HANDLE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .cloned();
    if let Some(handle) = handle {
        handle.update(move |s, _tx| {
            s.image = Some(pixels);
            s.source_rgba = Some((w, h, source));
            s.diff_image = None;
            if s.ui.diff {
                s.ensure_diff_image();
            }
        });
    }
}

/// `RuneOverlayBridge.nativeReset()` — drop the previous session.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneOverlayBridge_nativeReset(
    _env: *mut JNIEnv,
    _this: jobject,
) {
    IMAGE.lock().unwrap_or_else(|e| e.into_inner()).take();
    PREVIEW.lock().unwrap_or_else(|e| e.into_inner()).take();
    PENDING.lock().unwrap_or_else(|e| e.into_inner()).take();
    ACTIONS.lock().unwrap_or_else(|e| e.into_inner()).clear();
}

/// `RuneOverlayBridge.nativeScroll(direction)` — gamepad L1/R1 lookup scroll.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneOverlayBridge_nativeScroll(
    _env: *mut JNIEnv,
    _this: jobject,
    epoch: jlong,
    direction: jint,
) {
    if epoch.max(0) as u64 != LIVE_HOST.load(Ordering::SeqCst) {
        return;
    }
    let handle = HANDLE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .cloned();
    if let Some(handle) = handle {
        let step = if direction >= 0 { 1 } else { -1 };
        handle.update(move |s, tx| {
            s.pending_scroll = (s.pending_scroll + step).clamp(-4, 4);
            tx.wake_after(Duration::ZERO);
        });
    }
}

/// `RuneOverlayBridge.nativeSetPreview(line, char, png)`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneOverlayBridge_nativeSetPreview(
    env: *mut JNIEnv,
    _this: jobject,
    epoch: jlong,
    line: jint,
    char: jint,
    png: jbyteArray,
) {
    if epoch.max(0) as u64 != LIVE_HOST.load(Ordering::SeqCst) {
        return;
    }
    let Some(bytes) = (unsafe { jbytearray_to_vec(env, png) }) else {
        return;
    };
    let value = if bytes.is_empty() {
        None
    } else {
        match decode_png(&bytes) {
            Some((_, _, pixels)) => Some((line.max(0) as usize, char.max(0) as usize, pixels)),
            None => {
                eprintln!("rune_overlay: preview decode failed");
                return;
            }
        }
    };
    {
        let mut slot = PREVIEW.lock().unwrap_or_else(|e| e.into_inner());
        *slot = value.clone();
    }
    let handle = HANDLE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .cloned();
    if let Some(handle) = handle {
        handle.update(move |s, _tx| {
            s.preview = value;
        });
    }
}

/// `RuneOverlayBridge.nativeSetState(json)`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneOverlayBridge_nativeSetState(
    env: *mut JNIEnv,
    _this: jobject,
    epoch: jlong,
    json: jstring,
) {
    if epoch.max(0) as u64 != LIVE_HOST.load(Ordering::SeqCst) {
        return;
    }
    let Some(json) = (unsafe { jstring_to_string(env, json) }) else {
        return;
    };
    let (model, face, show_pitch, double_tap, camera_reset) = match parse_overlay_state(&json) {
        Ok(parsed) => parsed,
        Err(error) => {
            eprintln!("rune_overlay: bad UI state JSON: {error}");
            queue(json!({
                "action": "debug",
                "error": format!("bad state: {error}"),
            }));
            return;
        }
    };
    {
        let mut slot = PENDING.lock().unwrap_or_else(|e| e.into_inner());
        *slot = Some(PendingOverlay {
            model: model.clone(),
            face,
            show_pitch,
            double_tap,
            camera_reset,
        });
    }
    let handle = HANDLE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .cloned();
    if let Some(handle) = handle {
        handle.update(move |s, tx| {
            s.apply(model, face, show_pitch, double_tap, camera_reset, tx)
        });
    }
}

/// `RuneOverlayBridge.nativeTakeAction()`: next action as JSON, or null.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneOverlayBridge_nativeTakeAction(
    env: *mut JNIEnv,
    _this: jobject,
    epoch: jlong,
) -> jstring {
    if epoch.max(0) as u64 != LIVE_HOST.load(Ordering::SeqCst) {
        return ptr::null_mut();
    }
    let action = ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .pop_front();
    match action {
        Some(action) => new_jstring(env, &action),
        None => ptr::null_mut(),
    }
}

/// `RuneAppBridge.nativeSetState(json)`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneAppBridge_nativeSetState(
    env: *mut JNIEnv,
    _this: jobject,
    epoch: jlong,
    json: jstring,
) {
    if epoch.max(0) as u64 != LIVE_HOST.load(Ordering::SeqCst) {
        return;
    }
    let Some(json) = jstring_to_string(env, json) else {
        return;
    };
    let mut value: Value = match serde_json::from_str(&json) {
        Ok(value) => value,
        Err(error) => {
            queue_app(json!({
                "id": "runeError",
                "error": format!("bad app state: {error}"),
            }));
            return;
        }
    };
    let face = value
        .get("face")
        .and_then(Value::as_str)
        .map(FontFace::parse);
    if let Some(object) = value.as_object_mut() {
        object.remove("face");
    }
    let ui: AppUiModel = match serde_json::from_value(value) {
        Ok(ui) => ui,
        Err(error) => {
            queue_app(json!({
                "id": "runeError",
                "error": format!("bad app state: {error}"),
            }));
            return;
        }
    };
    {
        let mut slot = APP_PENDING.lock().unwrap_or_else(|e| e.into_inner());
        *slot = Some((ui.clone(), face));
    }
    let handle = APP_HANDLE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .cloned();
    if let Some(handle) = handle {
        handle.update(move |s, tx| s.apply(ui, face, tx));
    }
}

/// `RuneAppBridge.nativeTakeAction()`: the next click as JSON, or null.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneAppBridge_nativeTakeAction(
    env: *mut JNIEnv,
    _this: jobject,
    epoch: jlong,
) -> jstring {
    if epoch.max(0) as u64 != LIVE_HOST.load(Ordering::SeqCst) {
        return ptr::null_mut();
    }
    let action = APP_ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .pop_front();
    match action {
        Some(action) => new_jstring(env, &action),
        None => ptr::null_mut(),
    }
}

/// `RuneAppBridge.nativeSetHost(epoch, mode)`: 0 = overlay, 1 = ordinary app
/// UI. Must be called immediately before the host's `nativeInit`.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_holopengin_instantjpdict_RuneAppBridge_nativeSetHost(
    _env: *mut JNIEnv,
    _this: jobject,
    epoch: jlong,
    mode: jint,
) {
    PENDING_HOST.store(epoch.max(0) as u64, Ordering::SeqCst);
    APP_MODE.store(if mode == 1 { 1 } else { 0 }, Ordering::SeqCst);
}

// ---------------------------------------------------------------------------
// Host-side tests (model adaptation + action JSON compatibility)
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    #[test]
    fn landscape_panel_sits_opposite_the_anchor() {
        // Anchor in the left half -> panel on the right; right half -> left.
        assert!(landscape_panel_right(Some(100.0), 800.0));
        assert!(!landscape_panel_right(Some(600.0), 800.0));
        assert!(!landscape_panel_right(None, 800.0));
    }

    #[test]
    fn landscape_sheet_holds_its_edge_while_the_panel_stays_open() {
        let side = Cell::new(None);
        assert_eq!(
            overlay_sheet_style(true, true, Some(100.0), 800.0, None, &side),
            SheetStyle::SideColumn { right: true }
        );
        // A later anchor on the other side keeps the panel edge while open.
        assert_eq!(
            overlay_sheet_style(true, true, Some(700.0), 800.0, side.get(), &side),
            SheetStyle::SideColumn { right: true }
        );
        // Once closed, the next open uses the new anchor.
        assert_eq!(
            overlay_sheet_style(true, false, Some(700.0), 800.0, None, &side),
            SheetStyle::SideColumn { right: false }
        );
        assert_eq!(
            overlay_sheet_style(false, true, Some(700.0), 411.0, side.get(), &side),
            SheetStyle::BottomSheet
        );
    }

    use super::*;

    #[test]
    fn legacy_mobile_overlay_json_is_adapted() {
        let json = r#"{
            "generation": 3, "status": "1 ln | 3 chr | 12ms", "progress": -1.0,
            "loading": false, "density": 2.0, "statusBarHeight": 24.0,
            "imageWidth": 400, "imageHeight": 800,
            "lines": [{"index":0,"text":"食べる","chars":["食","べ","る"],
                "boxes":[[10,100,40,130],[40,100,70,130],[70,100,100,130]],
                "tilt":0.0,"vertical":false,"screenText":false,"glyphScale":1.0,
                "charScales":[],"halfWidth":[false,false,false]}],
            "selection": {"line":0,"char":0,"length":3},
            "lookup": {"line":0,"char":0,"word":"食べる","entries":[{
                "term":"食べる","dictionary":"TestDict","deinflection":"食べた → 食べる · past",
                "bookmarkKey":"食べる｜たべる｜TestDict",
                "groups":[{"reading":"たべる","tags":["v1"],"senses":["to eat"],"examples":["ご飯を食べる"]}]
            }]},
            "alternatives": null,
            "neighbors": {"lines":[{"line":0,"chars":["食","べ","る"]}],"selectedLine":0,"selectedChar":0},
            "toast": null, "panel": "lookup", "showBack": false, "showDiff": false
        }"#;
        let (model, face, show_pitch, double_tap, camera_reset) =
            parse_overlay_state(json).expect("legacy state parses");
        assert!(face.is_none());
        assert!(!show_pitch);
        assert!(!double_tap);
        assert_eq!(camera_reset, 0);
        assert_eq!(model.image_width, 400);
        assert_eq!(model.panel, Some(PanelKind::Lookup));
        let lookup = model.lookup.as_ref().unwrap();
        assert_eq!(lookup.word, "食べる");
        assert!(!lookup.show_pitch);
        let entry = &lookup.entries[0];
        assert_eq!(entry.term, "食べる");
        assert_eq!(entry.dictionary_name.as_deref(), Some("TestDict"));
        assert_eq!(entry.reading_groups[0].reading, "たべる");
        assert_eq!(entry.reading_groups[0].sense_groups[0].tags, vec!["v1"]);
        assert_eq!(entry.bookmark.as_ref().unwrap().kanji, "食べる");
        assert_eq!(entry.deinflection.as_ref().unwrap().surface, "食べた");
        assert_eq!(entry.deinflection.as_ref().unwrap().steps, vec!["past"]);
        assert_eq!(model.neighbors.as_ref().unwrap().selected_line, 0);
    }

    #[test]
    fn shared_session_view_snapshot_json_is_adapted() {
        let json = r#"{
            "generation": 1, "status": "", "progress": null, "loading": false,
            "density": 2.0, "statusBarHeight": 0.0,
            "imageWidth": 400, "imageHeight": 800, "windowWidth": 400.0, "windowHeight": 800.0,
            "lines": [{"index":0,"text":"食べる","chars":["食","べ","る"],
                       "boxes":[[10.0,100.0,40.0,130.0],[40.0,100.0,70.0,130.0],[70.0,100.0,100.0,130.0]],
                       "charBoxes":[],"quad":null,"tilt":0.0,"vertical":false,"screenText":false,
                       "glyphScale":1.0,"charScales":[],"halfWidth":[false,false,false]}],
            "lineBoxes": [], "selection": {"line":0,"char":0,"length":3},
            "highlights": [[0,0],[0,1],[0,2]],
            "lookup": {"line":0,"char":0,"word":"食べる","maxLen":3,"window":"食べる",
                       "entries":[{"term":"食べる","reading_groups":[{"reading":"たべる",
                           "headwords":[{"kanji":"食べる","onyomi":null,"kunyomi":null}],
                           "sense_groups":[{"tags":["v1"],"senses":[{"index":1,"nodes":[{"Text":"to eat"}]}],
                               "is_forms":false,"header":[],"trailing":[]}],
                           "is_kanji_entry":false,"pitch_positions":[],"render_senses":true}],
                           "deinflection":null,"dictionary_name":"TestDict",
                           "bookmark":null,"bookmark_saved":false}],
                       "loading":false,"bookmarked":false,"lookupState":{"state":"ready"}},
            "alternatives": null,
            "neighbors": {"lines":[{"line":0,"chars":["食","べ","る"]}],
                          "selectedLine":0,"selectedChar":0},
            "panel": "lookup", "manualActive": false,
            "toast": null, "showBack": false, "showDiff": false,
            "face": "serif", "showPitch": true,
            "overlayScreenshotAlpha": 0.7, "doubleTapZoom": true,
            "cameraReset": 4
        }"#;
        let (model, face, show_pitch, double_tap, camera_reset) =
            parse_overlay_state(json).expect("snapshot parses");
        assert_eq!(face, Some(FontFace::Serif));
        assert!(show_pitch);
        assert!(double_tap);
        assert_eq!(camera_reset, 4);
        assert!((model.overlay_screenshot_alpha - 0.7).abs() < 1e-6);
        assert_eq!(model.progress, -1.0);
        let lookup = model.lookup.as_ref().unwrap();
        assert!(lookup.show_pitch);
        let entry = &lookup.entries[0];
        assert_eq!(entry.term, "食べる");
        assert_eq!(entry.reading_groups[0].sense_groups[0].senses[0].index, 1);
        assert!(matches!(
            entry.reading_groups[0].sense_groups[0].senses[0].nodes[0],
            UiNode::Text { .. }
        ));
    }

    #[test]
    fn app_state_and_legacy_action_shapes_stay_compatible() {
        let json = r#"{
            "screen":"home","title":"Instant JP Dict","subtitle":"Offline OCR",
            "status":"","toast":null,"dark":true,
            "fab":{"id":"camera","type":"button","title":"Scan with camera"},
            "nodes":[{"id":"sec","type":"section","title":"Settings","children":[
                {"id":"serif","type":"switch","title":"Serif overlay font","checked":false}
            ]}],
            "modal":null,"manual":null
        }"#;
        let model: AppUiModel = serde_json::from_str(json).expect("app state parses");
        assert_eq!(model.title, "Instant JP Dict");
        assert_eq!(model.nodes[0].kind, "section");
        assert_eq!(model.nodes[0].children[0].id, "serif");
    }
}
