//! Rune-rendered accessibility overlay for InstantJPDict.
//!
//! Kotlin owns OCR, the dictionary and the controller. It pushes a JSON UI state plus the
//! captured screenshot here; this crate draws the screenshot, the recognised glyphs and the
//! dictionary/alternatives panels, and queues user actions back to Kotlin.
//!
//! The old Android `OcrOverlayView` / `LineOverlayView` are deliberately not used: every
//! visible pixel in the accessibility overlay is Rune.

use std::cell::Cell;
use std::collections::VecDeque;
use std::ptr;
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use jni_sys::{jbyteArray, jint, jlong, jobject, jstring, JNIEnv, JNI_ABORT};
use rune::tok::{self, type_};
use rune::{
    el, text, Align, App, AppHandle, AppSpec, Curve, Cx, Drag, El, Key, KeyEvent, MagnifyEvent,
    Phase, Pixels, ScrollSpec, SurfaceFit, TextEdit, TextStyle, Transition, WheelEvent, col, row,
    text_input,
};
use serde::Deserialize;

mod app_ui;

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
const OCR_RED: f32 = 25.0;
const SCREEN_ORANGE: f32 = 65.0;
const HIGHLIGHT_YELLOW: f32 = 100.0;

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct UiState {
    generation: u64,
    status: String,
    progress: f32,
    loading: bool,
    density: f32,
    status_bar_height: f32,
    image_width: u32,
    image_height: u32,
    lines: Vec<Line>,
    selection: Option<Selection>,
    lookup: Option<Lookup>,
    alternatives: Option<Alternatives>,
    neighbors: Option<Neighbors>,
    toast: Option<String>,
    panel: Option<String>,
    show_back: bool,
    show_diff: bool,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Line {
    index: usize,
    text: String,
    chars: Vec<String>,
    boxes: Vec<[f32; 4]>,
    tilt: f32,
    vertical: bool,
    screen_text: bool,
    glyph_scale: f32,
    char_scales: Vec<f32>,
    half_width: Vec<bool>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Selection {
    line: usize,
    char: usize,
    length: usize,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Lookup {
    line: usize,
    char: usize,
    word: String,
    entries: Vec<Entry>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Entry {
    term: String,
    dictionary: Option<String>,
    deinflection: Option<String>,
    bookmark_key: Option<String>,
    groups: Vec<ReadingGroup>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct ReadingGroup {
    reading: String,
    tags: Vec<String>,
    senses: Vec<String>,
    examples: Vec<String>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Alternatives {
    line: usize,
    char: usize,
    manual: bool,
    candidates: Vec<Candidate>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Candidate {
    #[serde(rename = "char")]
    ch: String,
    selected: bool,
    source: String,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Neighbors {
    lines: Vec<NeighborLine>,
    selected_line: usize,
    selected_char: usize,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct NeighborLine {
    line: usize,
    chars: Vec<String>,
}

struct Camera {
    scale: f32,
    tx: f32,
    ty: f32,
}

impl Default for Camera {
    fn default() -> Self {
        Self {
            scale: 1.0,
            tx: 0.0,
            ty: 0.0,
        }
    }
}

struct State {
    ui: UiState,
    image: Option<Pixels>,
    /// Raw RGBA of the uploaded screenshot, kept so the diff view can build a
    /// blue-tinted copy without another Kotlin upload.
    source_rgba: Option<(u32, u32, Vec<u8>)>,
    /// Blue-ink-on-white copy of the screenshot for the OCR error-spotting
    /// view; built lazily the first time the mode is switched on.
    diff_image: Option<Pixels>,
    diff: bool,
    /// The crop of the character under correction, keyed by the (line, char) it
    /// belongs to. Stored keyed so a late crop from an earlier tap is ignored by
    /// the panel rather than overwriting the current character's preview.
    preview: Option<(usize, usize, Pixels)>,
    camera: Camera,
    manual: TextEdit,
    pan_start: Option<(f32, f32)>,
    dragged: bool,
    /// The last glyph press, in points; the dictionary panel picks its side
    /// from this once, when it opens, and keeps it while open.
    tap_y: Cell<Option<f32>>,
    panel_at_top: Cell<Option<bool>>,
    toast_until: Option<Instant>,
}

impl State {
    fn from_globals() -> Self {
        let ui = PENDING
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .unwrap_or_default();
        let image = IMAGE
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .map(|entry| entry.2);
        let preview = PREVIEW
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        Self {
            ui,
            image,
            source_rgba: None,
            diff_image: None,
            diff: false,
            preview,
            camera: Camera::default(),
            manual: TextEdit::new(""),
            pan_start: None,
            dragged: false,
            tap_y: Cell::new(None),
            panel_at_top: Cell::new(None),
            toast_until: None,
        }
    }

    fn apply(&mut self, ui: UiState, tx: &mut rune::Tx) {
        // State arrives through JNI, outside any window input, so without this
        // Rune applies it as an instant commit and the panels' presence
        // transitions never play: the sheet would pop in and out instead of
        // sliding/fading. Every push is meant to animate.
        tx.animated();
        // An animated JNI commit only starts a spring; ask for the first frame
        // so it does not wait for the next touch before the update shows.
        tx.wake_after(Duration::ZERO);
        let reset_camera = ui.generation != self.ui.generation;
        if let Some(toast) = ui.toast.clone() {
            self.toast_until = Some(Instant::now() + Duration::from_secs(2));
            tx.wake_after(Duration::from_secs(2));
            self.ui.toast = Some(toast);
        } else if self.toast_until.is_some() {
            self.toast_until = None;
            self.ui.toast = None;
        }
        let alternatives_changed = ui.alternatives.as_ref().map(|a| (a.line, a.char))
            != self.ui.alternatives.as_ref().map(|a| (a.line, a.char));
        let diff_button = ui.show_diff;
        self.ui = ui;
        // Turning the setting off hides the button and leaves the diff view.
        if !diff_button {
            self.diff = false;
        }
        if reset_camera {
            self.camera = Camera::default();
            self.pan_start = None;
        }
        if alternatives_changed {
            self.manual = TextEdit::new("");
        }
    }

    fn ensure_diff_image(&mut self) {
        if self.diff_image.is_some() {
            return;
        }
        let Some((w, h, rgba)) = &self.source_rgba else {
            return;
        };
        let tinted = blue_scan(rgba);
        let pixels = Pixels::new();
        pixels.set(*w, *h, tinted);
        self.diff_image = Some(pixels);
    }

    fn toggle_diff(&mut self) {
        self.diff = !self.diff;
        if self.diff {
            self.ensure_diff_image();
        }
    }

    fn points_per_px(&self) -> f32 {
        1.0 / self.ui.density.max(0.1)
    }

    fn image_points(&self) -> (f32, f32) {
        let d = self.ui.density.max(0.1);
        (
            self.ui.image_width as f32 / d,
            self.ui.image_height as f32 / d,
        )
    }

    /// The glyph whose padded hit box contains the image point `(x, y)` and
    /// whose box centre is nearest it. Empty characters and lines the glyph
    /// layer does not draw never hit, matching the drawn set.
    fn glyph_at(&self, x: f32, y: f32) -> Option<(usize, usize)> {
        let pp = self.points_per_px();
        let mut candidates = Vec::new();
        for line in &self.ui.lines {
            if line.text.is_empty() || line.boxes.is_empty() {
                continue;
            }
            for (char_idx, b) in line.boxes.iter().enumerate() {
                match line.chars.get(char_idx) {
                    Some(ch) if !ch.is_empty() => {
                        candidates.push((line.index, char_idx, glyph_rect(*b, pp)));
                    }
                    _ => {}
                }
            }
        }
        nearest_glyph(candidates, x, y)
    }

    fn selected(&self, line: usize, ch: usize) -> bool {
        let Some(sel) = &self.ui.selection else {
            return false;
        };
        sel.line == line && ch >= sel.char && ch < sel.char + sel.length.max(1)
    }

    fn move_selection(&mut self, dx: i32, dy: i32) {
        let Some(sel) = self.ui.selection.clone() else {
            return;
        };
        if self.ui.lines.is_empty() {
            return;
        }
        let mut pos = self
            .ui
            .lines
            .iter()
            .position(|l| l.index == sel.line)
            .unwrap_or(0);
        let mut ch = sel.char as i32;
        match (dx, dy) {
            (1, 0) => ch += 1,
            (-1, 0) => ch -= 1,
            (0, 1) => pos = (pos + 1).min(self.ui.lines.len() - 1),
            (0, -1) => pos = pos.saturating_sub(1),
            _ => {}
        }
        let line = &self.ui.lines[pos];
        let len = line.boxes.len();
        if len == 0 {
            return;
        }
        let line_index = line.index;
        ch = ch.clamp(0, len as i32 - 1);
        self.ui.selection = Some(Selection {
            line: line_index,
            char: ch as usize,
            length: 1,
        });
        self.ui.panel = Some("lookup".to_string());
        queue(serde_json::json!({
            "action": "lookup",
            "line": line_index,
            "char": ch as usize,
        }));
    }

    fn copy_text(&self) -> String {
        self.ui
            .lookup
            .as_ref()
            .map(|l| {
                if l.word.is_empty() {
                    l.entries.first().map(|e| e.term.clone()).unwrap_or_default()
                } else {
                    l.word.clone()
                }
            })
            .unwrap_or_default()
    }
}

static PENDING: Mutex<Option<UiState>> = Mutex::new(None);
static IMAGE: Mutex<Option<(u32, u32, Pixels)>> = Mutex::new(None);
static PREVIEW: Mutex<Option<(usize, usize, Pixels)>> = Mutex::new(None);
static HANDLE: Mutex<Option<AppHandle<State>>> = Mutex::new(None);
static ACTIONS: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());

fn queue(action: serde_json::Value) {
    ACTIONS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .push_back(action.to_string());
}

fn ocr_color() -> rune::Color {
    rune::oklch(0.66, 0.19, OCR_RED)
}
fn screen_text_color() -> rune::Color {
    rune::oklch(0.76, 0.16, SCREEN_ORANGE)
}
fn highlight_color() -> rune::Color {
    rune::oklch(0.92, 0.17, HIGHLIGHT_YELLOW)
}
/// Pure red for the OCR transcription in the diff view: multiplied over the
/// blue scan it cancels to black where the two agree, leaving only mismatches.
fn diff_red() -> rune::Color {
    rune::Color::srgb_u8(255, 0, 0)
}

/// Turn a screenshot into the "scan" half of the OCR diff view: blue ink on
/// white paper. A light page keeps its dark ink blue; a dark screen (light
/// text on a dark background) is inverted so its text becomes the blue ink.
/// Output is white where there is no ink and (0, 0, 255) at full ink, so pure
/// red OCR glyphs multiplied over it go black on agreement and show pure red
/// (only OCR ink) or blue (only scan ink) where the two differ.
fn blue_scan(rgba: &[u8]) -> Vec<u8> {
    let pixels = rgba.len() / 4;
    if pixels == 0 {
        return Vec::new();
    }
    let luma = |p: &[u8]| -> f32 {
        (0.2126 * p[0] as f32 + 0.7152 * p[1] as f32 + 0.0722 * p[2] as f32) / 255.0
    };
    let mut sum = 0.0f64;
    for px in rgba.chunks_exact(4) {
        sum += luma(px) as f64;
    }
    let light_page = sum / pixels as f64 >= 0.5;
    let mut out = Vec::with_capacity(pixels * 4);
    for px in rgba.chunks_exact(4) {
        let l = luma(px).clamp(0.0, 1.0);
        let ink = if light_page { 1.0 - l } else { l };
        let paper = ((1.0 - ink) * 255.0).round() as u8;
        out.extend_from_slice(&[paper, paper, 255, 255]);
    }
    out
}

fn pan_camera(s: &mut State, d: &mut Drag) {
    match d.phase {
        Phase::Down => {
            s.pan_start = Some((s.camera.tx, s.camera.ty));
            s.dragged = false;
        }
        Phase::Move => {
            if d.dx.abs() > 8.0 || d.dy.abs() > 8.0 {
                s.dragged = true;
            }
            if s.dragged {
                if let Some((tx0, ty0)) = s.pan_start {
                    s.camera.tx = tx0 + d.dx;
                    s.camera.ty = ty0 + d.dy;
                }
            }
        }
        Phase::Up => {
            s.pan_start = None;
            s.dragged = false;
        }
    }
}

/// A glyph's padded hit box `(x, y, w, h)` in image points. The old overlay's
/// per-character press target was deliberately larger than the glyph: a
/// fingertip is wider than a text box, and a tap near a character should still
/// select it. The drawn glyph stays on the original box; this padded box is
/// what both the drawn element's size and hit testing use.
fn glyph_rect(b: [f32; 4], points_per_px: f32) -> (f32, f32, f32, f32) {
    let box_x = b[0] * points_per_px;
    let box_y = b[1] * points_per_px;
    let box_w = ((b[2] - b[0]) * points_per_px).max(1.0);
    let box_h = ((b[3] - b[1]) * points_per_px).max(1.0);
    let pad = (box_h * 0.15).clamp(2.0, 8.0);
    (
        box_x - pad,
        box_y - pad,
        box_w + pad * 2.0,
        box_h + pad * 2.0,
    )
}

/// The drawn glyph's font size for its unpadded box height.
fn glyph_font_size(line: &Line, char_idx: usize, box_h: f32) -> f32 {
    let mut size = box_h * 0.90 * line.glyph_scale.max(0.1);
    if line.half_width.get(char_idx).copied().unwrap_or(false) {
        size *= 0.9;
    }
    if let Some(scale) = line.char_scales.get(char_idx) {
        size *= scale.clamp(0.1, 2.0);
    }
    size.max(6.0)
}

/// Choose the candidate whose padded rect contains `(x, y)` and whose rect
/// centre is nearest the point (squared distance). Ties prefer the smaller
/// rect, then the earliest candidate in iteration order. Pure so the rule
/// can be tested without the UI.
fn nearest_glyph(
    candidates: impl IntoIterator<Item = (usize, usize, (f32, f32, f32, f32))>,
    x: f32,
    y: f32,
) -> Option<(usize, usize)> {
    let mut best: Option<(usize, usize, f32, f32)> = None;
    for (line, char, (rx, ry, rw, rh)) in candidates {
        if x < rx || x > rx + rw || y < ry || y > ry + rh {
            continue;
        }
        let dx = x - (rx + rw * 0.5);
        let dy = y - (ry + rh * 0.5);
        let dist2 = dx * dx + dy * dy;
        let area = rw * rh;
        let better = match &best {
            None => true,
            Some((_, _, best_dist2, best_area)) => {
                dist2 < *best_dist2 || (dist2 == *best_dist2 && area < *best_area)
            }
        };
        if better {
            best = Some((line, char, dist2, area));
        }
    }
    best.map(|(line, char, _, _)| (line, char))
}

/// Select a glyph for lookup: the selection (extended over the looked-up word
/// when this char is already the lookup anchor), the lookup panel, and the
/// queued lookup action. Shared by the glyph layer's tap handling and its
/// delegated accessibility activation.
fn select_glyph(s: &mut State, line_index: usize, char_idx: usize) {
    let length = s
        .ui
        .lookup
        .as_ref()
        .filter(|l| l.line == line_index && l.char == char_idx)
        .map(|l| l.word.chars().count().max(1))
        .unwrap_or(1);
    s.ui.selection = Some(Selection {
        line: line_index,
        char: char_idx,
        length,
    });
    s.ui.panel = Some("lookup".to_string());
    queue(serde_json::json!({
        "action": "lookup",
        "line": line_index,
        "char": char_idx,
    }));
}

/// Parse a glyph element's key, `glyph-{line}-{char}` (see `glyph`).
fn parse_glyph_key(key: &str) -> Option<(usize, usize)> {
    let rest = key.strip_prefix("glyph-")?;
    let (line, char) = rest.split_once('-')?;
    Some((line.parse().ok()?, char.parse().ok()?))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn glyph_rect_pads_the_box() {
        // 40x80 px box at 0.5 pt/px -> 20x40 pt, pad (40*0.15).clamp(2, 8) = 6.
        assert_eq!(
            glyph_rect([100.0, 100.0, 140.0, 180.0], 0.5),
            (44.0, 44.0, 32.0, 52.0)
        );
    }

    #[test]
    fn nearest_prefers_nearest_centre_over_last_drawn() {
        // Adjacent glyphs whose padded rects overlap in x[16, 20]; the later
        // candidate is on top in paint order and would have won a per-glyph
        // press. Centres: (10, 10) and (26, 10).
        let candidates = [
            (0, 0, (0.0, 0.0, 20.0, 20.0)),
            (0, 1, (16.0, 0.0, 20.0, 20.0)),
        ];
        assert_eq!(nearest_glyph(candidates, 17.0, 10.0), Some((0, 0)));
        assert_eq!(nearest_glyph(candidates, 19.0, 10.0), Some((0, 1)));
    }

    #[test]
    fn nearest_misses_outside_every_rect() {
        let candidates = [(0, 0, (0.0, 0.0, 20.0, 20.0))];
        assert_eq!(nearest_glyph(candidates, 30.0, 10.0), None);
        assert_eq!(nearest_glyph(candidates, 10.0, 30.0), None);
        assert_eq!(nearest_glyph([], 10.0, 10.0), None);
    }

    #[test]
    fn nearest_tie_prefers_smaller_rect_then_earlier() {
        // Same centre and distance: the smaller rect wins even when later.
        let candidates = [
            (0, 0, (0.0, 0.0, 40.0, 40.0)),
            (0, 1, (10.0, 10.0, 20.0, 20.0)),
        ];
        assert_eq!(nearest_glyph(candidates, 20.0, 20.0), Some((0, 1)));
        // Same centre, distance and area: the earlier candidate wins.
        let candidates = [
            (0, 0, (0.0, 0.0, 40.0, 40.0)),
            (0, 1, (0.0, 0.0, 40.0, 40.0)),
        ];
        assert_eq!(nearest_glyph(candidates, 20.0, 20.0), Some((0, 0)));
    }

    #[test]
    fn blue_scan_tints_ink_blue_on_white_paper() {
        // Light page: white paper stays white, black ink becomes blue.
        let mut page = Vec::new();
        for _ in 0..3 {
            page.extend_from_slice(&[255, 255, 255, 255]);
        }
        page.extend_from_slice(&[0, 0, 0, 255]);
        let out = blue_scan(&page);
        assert_eq!(&out[0..4], &[255, 255, 255, 255]);
        assert_eq!(&out[12..16], &[0, 0, 255, 255]);
        // Dark screen: the light text is the ink, the dark background the paper.
        let mut screen = Vec::new();
        for _ in 0..3 {
            screen.extend_from_slice(&[0, 0, 0, 255]);
        }
        screen.extend_from_slice(&[255, 255, 255, 255]);
        let out = blue_scan(&screen);
        assert_eq!(&out[0..4], &[255, 255, 255, 255]);
        assert_eq!(&out[12..16], &[0, 0, 255, 255]);
    }

    #[test]
    fn parse_glyph_key_round_trips() {
        assert_eq!(parse_glyph_key("glyph-3-17"), Some((3, 17)));
        assert_eq!(parse_glyph_key("glyph-3"), None);
        assert_eq!(parse_glyph_key("neighbor-3-17"), None);
    }
}

fn glyph(
    s: &State,
    line: &Line,
    char_idx: usize,
    b: [f32; 4],
) -> Option<El> {
    let ch = line.chars.get(char_idx)?;
    if ch.is_empty() {
        return None;
    }
    let pp = s.points_per_px();
    let box_h = ((b[3] - b[1]) * pp).max(1.0);
    let (x, y, w, h) = glyph_rect(b, pp);
    let size = glyph_font_size(line, char_idx, box_h);
    let selected = s.selected(line.index, char_idx);
    // In the diff view every transcribed glyph is plain red ink of normal
    // weight so the multiplied overlap with the blue scan cancels cleanly.
    let style = TextStyle::new(size, if selected && !s.diff { 700.0 } else { 400.0 });
    let color = if s.diff {
        diff_red()
    } else if selected {
        highlight_color()
    } else if line.screen_text {
        screen_text_color()
    } else {
        ocr_color()
    };
    let line_index = line.index;
    // No pointer handlers on the glyph itself: the glyph layer owns taps and
    // pans (see `glyph_layer`), so overlapping padded boxes resolve to the
    // nearest centre instead of the last-drawn glyph. The key and composite
    // `cell` role keep the glyph individually reachable by accessibility:
    // the layer's delegated `on_a11y_action` receives its Click with this key.
    let mut e = text(ch.clone())
        .key(format!("glyph-{line_index}-{char_idx}"))
        .role("cell")
        .font(style)
        .absolute(x, y)
        .size(w, h)
        .align(Align::Center)
        .align_y(Align::Center)
        .color(color);
    if line.tilt != 0.0 {
        e = e.rotate(line.tilt.to_radians());
    }
    Some(e)
}

fn glyph_layer(s: &State) -> El {
    let (iw, ih) = s.image_points();
    let iw = iw.max(1.0);
    let ih = ih.max(1.0);
    // One visual transform for the screenshot and one for the glyphs. Layout,
    // positions and text sizes stay at 1x; the pinch only changes these two
    // transforms, so Rune does not re-lay-out (or re-rasterize) every glyph on
    // each magnify event. `Curve::Instant` keeps the zoom under the fingers
    // instead of animating a spring toward each event.
    let transform = |e: El| {
        e.origin(0.0, 0.0)
            .scale(s.camera.scale)
            .scale_motion(Curve::Instant)
            .offset(s.camera.tx, s.camera.ty)
            .offset_motion(Curve::Instant)
    };

    // The viewport is unscaled and clipped: a zoomed image/glyph cannot paint
    // over the fixed close button or the panels, and cannot take their presses.
    let mut viewport = el()
        .absolute(0.0, 0.0)
        .size(iw, ih)
        .clip_soft(0.0);

    let mut image_layer = transform(el().absolute(0.0, 0.0).size(iw, ih));
    if s.diff {
        if let Some(img) = s.diff_image.as_ref().or(s.image.as_ref()) {
            image_layer = image_layer.child(
                el()
                    .absolute(0.0, 0.0)
                    .size(iw, ih)
                    .pixels_fit(img, SurfaceFit::Fill),
            );
        } else {
            image_layer = image_layer.child(
                el()
                    .absolute(0.0, 0.0)
                    .size(iw, ih)
                    .fill(rune::Color::WHITE),
            );
        }
    } else if let Some(img) = &s.image {
        image_layer = image_layer.child(
            el()
                .absolute(0.0, 0.0)
                .size(iw, ih)
                .pixels_fit(img, SurfaceFit::Fill)
                .opacity(0.86),
        );
        // The pre-Rune overlay's scrim: the live app stays visible, the glyphs
        // stay readable. It moves with the screenshot, not with the viewport.
        image_layer = image_layer.child(
            el()
                .absolute(0.0, 0.0)
                .size(iw, ih)
                .fill(rune::oklcha(0.0, 0.0, 0.0, 0.22)),
        );
    } else {
        image_layer = image_layer.child(
            el()
                .absolute(0.0, 0.0)
                .size(iw, ih)
                .fill(rune::oklch(0.08, 0.0, 0.0).alpha(0.82)),
        );
    }
    viewport = viewport.child(image_layer);

    // Tap-away / pan: one layer at a time, exactly like the old overlay. It is
    // above the screenshot but below the glyphs; the panel is outside this
    // viewport and takes its own presses first.
    viewport = viewport.child(
        el()
            .absolute(0.0, 0.0)
            .w_full()
            .h_full()
            .fill(rune::Color::TRANSPARENT)
            .on_drag(|s: &mut State, d: &mut Drag, _tx: &mut rune::Tx| {
                let was_dragged = s.dragged;
                pan_camera(s, d);
                if d.phase == Phase::Up && !was_dragged && !d.cancelled() {
                    queue(serde_json::json!({ "action": "tapAway" }));
                }
            }),
    );

    let mut glyphs = transform(el().absolute(0.0, 0.0).size(iw, ih));
    if s.diff {
        // Red OCR ink multiplied over the blue scan cancels to black where the
        // two agree; transparent glyph gaps leave the scan untouched, so a
        // missed character stays blue and a wrong one shows red beside blue.
        glyphs = glyphs.blend_mode(rune::BlendMode::Multiply);
    }
    for line in s.ui.lines.iter() {
        if line.text.is_empty() || line.boxes.is_empty() {
            continue;
        }
        for (char_idx, b) in line.boxes.iter().enumerate() {
            if let Some(e) = glyph(s, line, char_idx, *b) {
                glyphs = glyphs.child(e);
            }
        }
    }
    // One handler for the whole glyph layer. The drag point arrives in this
    // element's layout points (image points, the camera scale already divided
    // out), so hit testing works in the same space as the padded glyph rects.
    // A release that did not drag selects the glyph whose padded box centre is
    // nearest the tap; a miss queues the same tapAway as the layer below.
    glyphs = glyphs
        .on_drag(|s: &mut State, d: &mut Drag, _tx: &mut rune::Tx| {
            if d.phase == Phase::Down {
                s.tap_y.set(Some(d.y));
            }
            let was_dragged = s.dragged;
            pan_camera(s, d);
            if d.phase == Phase::Up && !was_dragged && !d.cancelled() {
                match s.glyph_at(d.x, d.y) {
                    Some((line, char)) => select_glyph(s, line, char),
                    None => queue(serde_json::json!({ "action": "tapAway" })),
                }
            }
        })
        .on_a11y_action(
            |s: &mut State, key: &str, action: rune::accesskit::Action, _tx: &mut rune::Tx| {
                if action != rune::accesskit::Action::Click {
                    return false;
                }
                let Some((line, char)) = parse_glyph_key(key) else {
                    return false;
                };
                select_glyph(s, line, char);
                true
            },
        );
    viewport = viewport.child(glyphs);
    viewport
}

fn tag_chip(tag: &str, t: &tok::Theme) -> El {
    text(tag.to_string())
        .font(type_::SECTION)
        .color(t.text)
        .padding(4.0)
        .fill(t.control_off)
        .radius(4.0)
}

fn entry_card(entry: &Entry, t: &tok::Theme) -> El {
    let mut card = col()
        .w_full()
        .gap(5.0)
        .padding(10.0)
        .fill(t.bg)
        .radius(10.0);

    let mut head = row().w_full().items_center().gap(8.0);
    let mut title = col().grow(1.0).gap(1.0);
    title = title.child(
        text(entry.term.clone())
            .font(TextStyle::new(20.0, 600.0))
            .color(t.text)
            .wrap(),
    );
    if let Some(first) = entry.groups.first() {
        if !first.reading.is_empty() && first.reading != entry.term {
            title = title.child(
                text(first.reading.clone())
                    .font(type_::BODY)
                    .color(t.text_secondary)
                    .wrap(),
            );
        }
    }
    head = head.child(title);
    if let Some(key) = &entry.bookmark_key {
        let key = key.clone();
        head = head.child(
            el()
                .key(format!("bookmark-{}", key))
                .role("button")
                .label("Bookmark")
                .size(30.0, 30.0)
                .radius(15.0)
                .fill(t.control_off)
                .center()
                .on_press(move |_s: &mut State| {
                    queue(serde_json::json!({
                        "action": "bookmark",
                        "term": key,
                    }));
                })
                .child(text("☆").font(TextStyle::new(16.0, 500.0)).color(t.text)),
        );
    }
    card = card.child(head);

    if let Some(deinflection) = &entry.deinflection {
        card = card.child(
            text(deinflection.clone())
                .font(type_::SECTION)
                .color(t.text_secondary)
                .wrap(),
        );
    }

    for group in &entry.groups {
        if !group.tags.is_empty() {
            for chunk in group.tags.chunks(3) {
                card = card.child(
                    row()
                        .w_full()
                        .gap(4.0)
                        .children(chunk.iter().map(|tag| tag_chip(tag, t))),
                );
            }
        }
        for (index, sense) in group.senses.iter().enumerate() {
            card = card.child(
                row()
                    .w_full()
                    .items_start()
                    .gap(6.0)
                    .child(
                        text(format!("{}.", index + 1))
                            .font(type_::BODY)
                            .color(t.text_secondary),
                    )
                    .child(
                        text(sense.clone())
                            .font(type_::BODY)
                            .color(t.text)
                            .grow(1.0)
                            .wrap(),
                    ),
            );
        }
        for example in &group.examples {
            card = card.child(
                text(format!("例: {}", example))
                    .font(type_::BODY)
                    .color(t.text_secondary)
                    .w_full()
                    .wrap(),
            );
        }
    }

    if let Some(dictionary) = &entry.dictionary {
        card = card.child(
            text(dictionary.clone())
                .font(type_::SECTION)
                .color(t.text_secondary)
                .w_full()
                .wrap(),
        );
    }
    card
}

fn lookup_panel(
    s: &State,
    t: &tok::Theme,
    panel_h: f32,
    top_pin: Option<f32>,
    bottom_pin: Option<f32>,
    at_top: bool,
) -> El {
    let word = s
        .ui
        .lookup
        .as_ref()
        .map(|l| l.word.clone())
        .unwrap_or_default();
    // The caption sits in the header, so it never mounts/unmounts a row in the
    // scrolling content below. With no word the title already says the same
    // thing, so the caption only accompanies an actual searched term. Its
    // SECTION size is well under the 32 pt header buttons, so the header
    // height does not change when it appears or disappears.
    let show_loading_caption = s.ui.loading && !word.is_empty();
    let title = if word.is_empty() {
        if s.ui.loading {
            "Looking up…".to_string()
        } else {
            "No results".to_string()
        }
    } else {
        word
    };
    // Key the sheet by the character it was opened for: switching to a
    // neighbour remounts it and replays the enter transition instead of
    // swapping the contents instantly under the same key.
    let panel_key = if let Some(sel) = &s.ui.selection {
        format!("dictionary-panel-{}-{}", sel.line, sel.char)
    } else if let Some(lookup) = &s.ui.lookup {
        format!("dictionary-panel-{}-{}", lookup.line, lookup.char)
    } else {
        "dictionary-panel".to_string()
    };
    let copy_text = s.copy_text();
    let mut header = row().w_full().items_center().gap(8.0);
    if let Some(lookup) = &s.ui.lookup {
        let line = lookup.line;
        let char = lookup.char;
        header = header.child(
            el()
                .role("button")
                .label("Alternatives")
                .size(32.0, 32.0)
                .radius(16.0)
                .fill(t.control_off)
                .center()
                .on_press(move |_s: &mut State| {
                    queue(serde_json::json!({
                        "action": "alternatives",
                        "line": line,
                        "char": char,
                    }));
                })
                .child(text("候").font(TextStyle::new(14.0, 500.0)).color(t.text)),
        );
    }
    header = header.child(
        text(title)
            .font(TextStyle::new(18.0, 600.0))
            .color(t.text)
            .grow(1.0)
            .wrap(),
    );
    if show_loading_caption {
        header = header.child(
            text("Looking up…")
                .font(type_::SECTION)
                .color(t.text_secondary),
        );
    }
    header = header.child(
        el()
            .role("button")
            .label("Copy")
            .size(32.0, 32.0)
            .radius(16.0)
            .fill(t.control_off)
            .center()
            .on_press(move |_s: &mut State| {
                queue(serde_json::json!({
                    "action": "copy",
                    "text": copy_text.clone(),
                }));
            })
            .child(text("⧉").font(TextStyle::new(15.0, 500.0)).color(t.text)),
    );
    header = header.child(
        el()
            .role("button")
            .label("Close")
            .size(32.0, 32.0)
            .radius(16.0)
            .fill(t.control_off)
            .center()
            .on_press(|_s: &mut State| {
                queue(serde_json::json!({ "action": "closePanel" }));
            })
            .child(text("×").font(TextStyle::new(18.0, 500.0)).color(t.text)),
    );

    let mut content = col().w_full().gap(8.0);
    if let Some(lookup) = &s.ui.lookup {
        if lookup.entries.is_empty() {
            if !s.ui.loading {
                content = content.child(
                    text("No results found")
                        .font(type_::BODY)
                        .color(t.text_secondary)
                        .w_full()
                        .wrap(),
                );
            }
        } else {
            for entry in &lookup.entries {
                content = content.child(entry_card(entry, t));
            }
        }
    } else if !s.ui.loading {
        content = content.child(
            text("No results found")
                .font(type_::BODY)
                .color(t.text_secondary)
                .w_full()
                .wrap(),
        );
    }

    let panel = col()
        .key(panel_key)
        .pin(None, top_pin, None, bottom_pin)
        .w_full()
        .h(panel_h)
        .padding(12.0)
        .gap(8.0)
        .fill(t.card)
        .radius(16.0)
        .transition(
            Transition::offset(0.0, if at_top { -28.0 } else { 28.0 })
                .combined(Transition::opacity()),
        )
        .instant_changes()
        .on_press(|_: &mut State| {})
        .child(header)
        .child(
            col()
                .w_full()
                .grow(1.0)
                .min_h(0.0)
                .scroll(ScrollSpec::default())
                .child(content),
        );
    panel
}

fn alternatives_panel(
    s: &State,
    t: &tok::Theme,
    panel_h: f32,
    top_pin: Option<f32>,
    bottom_pin: Option<f32>,
    at_top: bool,
) -> El {
    let Some(alt) = &s.ui.alternatives else {
        return el();
    };
    let line = alt.line;
    let char = alt.char;
    // Only the crop for the alternatives that are actually open; a late crop
    // from an earlier tap is ignored instead of overwriting this one.
    let preview = s
        .preview
        .as_ref()
        .filter(|(p_line, p_char, _)| *p_line == line && *p_char == char)
        .map(|(_, _, pixels)| pixels);

    // The preview sits in the column beside the candidate grid (the space the
    // right-aligned rows leave empty), outside the grid's scroll so it stays
    // visible while the candidates scroll: 96 pt wide and as tall as the
    // candidate area. The crop fills it when one is available for this
    // character, otherwise the recognised glyph itself stands in, so the
    // space is never empty.
    let fallback_glyph = s
        .ui
        .lines
        .iter()
        .find(|l| l.index == line)
        .and_then(|l| l.chars.get(char))
        .filter(|ch| !ch.trim().is_empty())
        .cloned()
        .or_else(|| {
            alt.candidates
                .iter()
                .find(|c| c.selected)
                .map(|c| c.ch.clone())
                .or_else(|| alt.candidates.first().map(|c| c.ch.clone()))
        })
        .unwrap_or_else(|| "?".to_string());
    let preview_box = if let Some(pixels) = preview {
        el()
            .w(96.0)
            .h_full()
            .radius(12.0)
            .fill(t.bg)
            .pixels_fit(pixels, SurfaceFit::Fit)
    } else {
        el()
            .w(96.0)
            .h_full()
            .radius(12.0)
            .fill(t.bg)
            .center()
            .child(
                text(fallback_glyph)
                    .font(TextStyle::new(56.0, 500.0))
                    .color(t.text),
            )
    };

    let mut header = row().w_full().items_center().gap(10.0);
    header = header.child(
        text("Alternatives")
            .font(TextStyle::new(18.0, 600.0))
            .color(t.text)
            .grow(1.0),
    );
    header = header.child(
        el()
            .role("button")
            .label("Close")
            .size(32.0, 32.0)
            .radius(16.0)
            .fill(t.control_off)
            .center()
            .on_press(|_s: &mut State| {
                queue(serde_json::json!({ "action": "closePanel" }));
            })
            .child(text("×").font(TextStyle::new(18.0, 500.0)).color(t.text)),
    );

    // The manual field sits above the candidate grid, not below it: the IME
    // covers the bottom of the panel, and typing must stay visible.
    let manual_row = if alt.manual {
        Some(
            row()
                .w_full()
                .gap(8.0)
                .items_center()
                .child(
                    text_input(&s.manual, type_::BODY)
                        .key("manual")
                        .label("Correct character")
                        .placeholder("Type the character", t.text_secondary)
                        .color(t.text)
                        .grow(1.0)
                        .h(42.0)
                        .padding(10.0)
                        .radius(8.0)
                        .fill(t.bg)
                        .on_edit(|s: &mut State| &mut s.manual),
                )
                .child(
                    el()
                        .role("button")
                        .label("Apply")
                        .size(64.0, 42.0)
                        .radius(8.0)
                        .fill(t.indicator)
                        .center()
                        .on_press(move |s: &mut State| {
                            let text = s.manual.text.trim().chars().next().map(String::from);
                            if let Some(text) = text {
                                queue(serde_json::json!({
                                    "action": "manual",
                                    "line": line,
                                    "char": char,
                                    "text": text,
                                }));
                            }
                        })
                        .child(text("Set").font(type_::BODY).color(t.text)),
                ),
        )
    } else {
        None
    };

    let mut body = col().w_full().gap(8.0);
    // The old panel packed the candidates from the left edge of the sheet; the
    // buttons belong on the right, so every row starts with a spacer that eats
    // the leftover width and the partial last row keeps the same right edge.
    // The preview column now takes 96 pt (+ the 10 pt gap) of the panel width,
    // so a row holds only as many 46 pt cells as the rest fits — 6 across was
    // the full-width count, and on a narrow panel it clipped the last cell.
    let per_row = {
        let iw = s.image_points().0;
        if iw > 0.0 {
            let avail = iw - 24.0 - 96.0 - 10.0;
            (((avail + 6.0) / 52.0).floor() as usize).clamp(1, 6)
        } else {
            6
        }
    };
    let mut grid_row = row().w_full().gap(6.0).child(el().grow(1.0));
    let mut in_row = 0;
    for candidate in &alt.candidates {
        let ch = candidate.ch.clone();
        let label = ch.clone();
        let source = candidate.source.clone();
        let cell = el()
            .role("button")
            .label(ch.clone())
            .size(46.0, 46.0)
            .radius(8.0)
            .fill(if candidate.selected {
                t.indicator
            } else {
                t.control_off
            })
            .center()
            .on_press(move |_s: &mut State| {
                queue(serde_json::json!({
                    "action": "candidate",
                    "line": line,
                    "char": char,
                    "candidate": ch,
                    "source": source,
                }));
            })
            .child(text(label).font(TextStyle::new(20.0, 500.0)).color(t.text));
        grid_row = grid_row.child(cell);
        in_row += 1;
        if in_row == per_row {
            body = body.child(grid_row);
            grid_row = row().w_full().gap(6.0).child(el().grow(1.0));
            in_row = 0;
        }
    }
    if in_row > 0 {
        body = body.child(grid_row);
    }

    // Distinct from the lookup sheet's key and keyed by the character, for
    // the same reason: switching characters (or panels) remounts the sheet
    // and replays the transition instead of swapping contents in place.
    let mut panel = col()
        .key(format!("alternatives-panel-{line}-{char}"))
        .pin(None, top_pin, None, bottom_pin)
        .w_full()
        .h(panel_h)
        .padding(12.0)
        .gap(8.0)
        .fill(t.card)
        .radius(16.0)
        .transition(
            Transition::offset(0.0, if at_top { -28.0 } else { 28.0 })
                .combined(Transition::opacity()),
        )
        .instant_changes()
        .on_press(|_: &mut State| {})
        .child(header);
    if let Some(manual_row) = manual_row {
        panel = panel.child(manual_row);
    }
    panel.child(
        row()
            .w_full()
            .grow(1.0)
            .min_h(0.0)
            .gap(10.0)
            .child(preview_box)
            .child(
                col()
                    .w_full()
                    .grow(1.0)
                    .min_h(0.0)
                    .scroll(ScrollSpec::default())
                    .child(body),
            ),
    )
}

fn neighbors_strip(s: &State, t: &tok::Theme, top_pin: Option<f32>, bottom_pin: Option<f32>) -> El {
    let Some(neighbors) = &s.ui.neighbors else {
        return el();
    };
    let mut strip = row().gap(4.0).items_center().padding(4.0);
    // The strip is pinned 8 pt from each edge; the scroll target is the chip's
    // centre minus half the viewport, so the selected character lands mid-strip.
    let viewport_w = (s.image_points().0 - 16.0).max(1.0);
    let mut cursor = 4.0f32;
    let mut rendered_lines = 0usize;
    for line in neighbors.lines.iter().filter(|line| !line.chars.is_empty()) {
        if rendered_lines > 0 {
            strip = strip.child(el().w(1.0).h(24.0).fill(t.separator));
            cursor += 1.0 + 4.0;
        }
        rendered_lines += 1;
        let line_no = line.line;
        for (idx, ch) in line.chars.iter().enumerate() {
            let text_value = ch.clone();
            let selected = line_no == neighbors.selected_line && idx == neighbors.selected_char;
            // The selected chip's key changes with the selection, so it remounts
            // and its on_mount centres it in the strip. Without that the strip
            // stays parked at the line's first character and the tapped one can
            // sit off-screen.
            let chip_key = if selected {
                format!("neighbor-selected-{line_no}-{idx}")
            } else {
                format!("neighbor-{line_no}-{idx}")
            };
            let mut chip = el()
                .key(chip_key)
                .role("button")
                .label(text_value.clone())
                .size(34.0, 34.0)
                .radius(6.0)
                .fill(if selected {
                    t.indicator
                } else {
                    t.control_off
                })
                .center()
                .on_press(move |_s: &mut State| {
                    if selected {
                        queue(serde_json::json!({
                            "action": "alternatives",
                            "line": line_no,
                            "char": idx,
                        }));
                    } else {
                        queue(serde_json::json!({
                            "action": "lookup",
                            "line": line_no,
                            "char": idx,
                        }));
                    }
                })
                .child(
                    text(text_value)
                        .font(TextStyle::new(16.0, 500.0))
                        .color(t.text),
                );
            if selected {
                let target_x = (cursor + 17.0 - viewport_w * 0.5).max(0.0);
                chip = chip.on_mount(move |_s: &mut State, tx: &mut rune::Tx| {
                    // scroll_center_in only works for direct rows of the viewport;
                    // these chips sit in one row, so name the offset explicitly.
                    tx.scroll_to_x("neighbor-strip", target_x);
                });
            }
            strip = strip.child(chip);
            cursor += 34.0 + 4.0;
        }
    }
    if rendered_lines == 0 {
        return el();
    }
    el()
        .key("neighbor-strip")
        .pin(Some(8.0), top_pin, Some(8.0), bottom_pin)
        .h(46.0)
        .scroll_x()
        .child(strip)
        .fill(t.card)
        .radius(8.0)
        .on_press(|_: &mut State| {})
}

fn panel_anchor(s: &State) -> Option<(usize, usize)> {
    match s.ui.panel.as_deref() {
        Some("lookup") => s.ui.lookup.as_ref().map(|l| (l.line, l.char)),
        Some("alternatives") => s.ui.alternatives.as_ref().map(|a| (a.line, a.char)),
        _ => s.ui.selection.as_ref().map(|sel| (sel.line, sel.char)),
    }
}

fn char_center_y(s: &State, line: usize, char: usize) -> Option<f32> {
    let line = s.ui.lines.iter().find(|l| l.index == line)?;
    let b = line.boxes.get(char)?;
    Some((b[1] + b[3]) * 0.5 * s.points_per_px())
}

fn view(s: &State, cx: &mut Cx<State>) -> El {
    // The overlay is always dark, independent of the app or system theme.
    let t = tok::theme(true);
    let (_iw, ih) = s.image_points();
    let panel_h = (ih * 0.42).clamp(180.0, 440.0);
    let safe = cx.safe_area();
    let top = s.ui.status_bar_height.max(8.0);
    // A bottom panel follows the on-screen keyboard, not just the nav bar. On
    // Android the IME inset is reported separately from the safe area; without
    // this the manual field is covered by the keyboard.
    let bottom = safe[2].max(cx.keyboard_inset());

    // Keep the panel off the tapped character. The side is chosen once, from
    // the press point (or the character's box when a non-pointer action opened
    // the panel), and held while it stays open: a lookup result arriving later
    // must not make the sheet jump from one edge to the other.
    let panel_open = s.ui.panel.is_some();
    if !panel_open {
        s.panel_at_top.set(None);
        s.tap_y.set(None);
    }
    let at_top = if !panel_open {
        false
    } else if let Some(side) = s.panel_at_top.get() {
        side
    } else {
        let anchor = s
            .tap_y
            .get()
            .or_else(|| {
                panel_anchor(s)
                    .and_then(|(line, char)| char_center_y(s, line, char))
            });
        let side = anchor.is_some_and(|y| y > ih - panel_h - bottom - 58.0);
        s.panel_at_top.set(Some(side));
        side
    };
    let panel_top = if at_top { top } else { ih - panel_h - bottom };
    let panel_bottom = panel_top + panel_h;
    let (top_pin, bottom_pin) = if at_top {
        (Some(top), None)
    } else {
        (None, Some(bottom))
    };

    let mut root = el()
        .w_full()
        .h_full()
        .on_drag(move |s: &mut State, d: &mut Drag, _tx: &mut rune::Tx| {
            let (guard_top, guard_bottom) = if at_top {
                (top, panel_bottom + 58.0)
            } else {
                (panel_top - 58.0, ih)
            };
            if s.ui.panel.is_some() && d.start_y >= guard_top && d.start_y <= guard_bottom {
                return;
            }
            pan_camera(s, d);
        })
        .on_wheel(|s: &mut State, e: WheelEvent, _tx: &mut rune::Tx| {
            s.camera.tx += e.dx;
            s.camera.ty += e.dy;
            true
        })
        .on_magnify(|s: &mut State, e: MagnifyEvent, _tx: &mut rune::Tx| {
            let old = s.camera.scale;
            // The old overlay's pinch floor is 0.5x (DoubleTapZoom.MIN_SCALE): a
            // long line can be shrunk until it fits above the dictionary panel.
            let new = (old * (1.0 + e.delta)).clamp(0.5, 5.0);
            if (new - old).abs() > 0.0001 {
                let fx = e.x;
                let fy = e.y;
                s.camera.tx = fx - (fx - s.camera.tx) * (new / old);
                s.camera.ty = fy - (fy - s.camera.ty) * (new / old);
                s.camera.scale = new;
            }
            true
        })
        .child(glyph_layer(s));

    // Back / close control, above the glyphs. The accessibility screenshot
    // overlay has no back control; the camera/share Rune overlay keeps it.
    if s.ui.show_back {
        root = root.child(
            el()
                .role("button")
                .label("Close overlay")
                .absolute(12.0 + safe[3].max(0.0), top + 6.0)
                .size(40.0, 40.0)
                .radius(20.0)
                .fill(t.card)
                .on_press(|_s: &mut State| {
                    queue(serde_json::json!({ "action": "tapAway" }));
                })
                .center()
                .child(text("←").font(TextStyle::new(20.0, 500.0)).color(t.text)),
        );
    }

    // OCR error-spotting view: the scan in blue ink with the red transcription
    // multiplied over it, so where they agree the colour cancels to black and
    // a disagreement stands out as red (OCR) or blue (scan).
    if s.ui.show_diff {
        root = root.child(
            el()
                .role("button")
                .label("Toggle OCR diff view")
                .pin(
                    None,
                    Some(top + 6.0),
                    Some(12.0 + safe[1].max(0.0)),
                    None,
                )
                .size(58.0, 40.0)
                .radius(20.0)
                .fill(if s.diff { t.indicator } else { t.card })
                .center()
                .on_press(|s: &mut State, tx: &mut rune::Tx| {
                    s.toggle_diff();
                    tx.wake_after(Duration::ZERO);
                })
                .child(
                    text("Diff")
                        .font(TextStyle::new(13.0, 600.0))
                        .color(if s.diff { rune::Color::WHITE } else { t.text }),
                ),
        );
    }

    if !s.ui.status.is_empty() {
        let status_y = if at_top {
            (ih - bottom - 34.0).max(top + 52.0)
        } else if s.ui.panel.is_some() {
            (panel_top - 34.0).max(top + 52.0)
        } else {
            (ih - bottom - 34.0).max(top + 52.0)
        };
        root = root.child(
            row()
                .absolute(0.0, status_y)
                .w_full()
                .justify_center()
                .child(
                    text(s.ui.status.clone())
                        .font(type_::SECTION)
                        .color(t.text)
                        .padding(6.0)
                        .fill(t.card)
                        .radius(12.0),
                ),
        );
    }

    if s.ui.panel.as_deref() == Some("alternatives") {
        root = root.child(alternatives_panel(s, &t, panel_h, top_pin, bottom_pin, at_top));
        root = root.child(if at_top {
            neighbors_strip(s, &t, Some(panel_bottom + 6.0), None)
        } else {
            neighbors_strip(s, &t, None, Some(panel_h + bottom + 6.0))
        });
    } else if s.ui.panel.as_deref() == Some("lookup") {
        root = root.child(lookup_panel(s, &t, panel_h, top_pin, bottom_pin, at_top));
        root = root.child(if at_top {
            neighbors_strip(s, &t, Some(panel_bottom + 6.0), None)
        } else {
            neighbors_strip(s, &t, None, Some(panel_h + bottom + 6.0))
        });
    }

    if let Some(toast) = &s.ui.toast {
        root = root.child(
            row()
                .absolute(0.0, if at_top {
                    (ih - bottom - 64.0).max(top + 60.0)
                } else {
                    (panel_top - 64.0).max(top + 60.0)
                })
                .w_full()
                .justify_center()
                .child(
                    text(toast.clone())
                        .font(type_::BODY)
                        .color(t.text)
                        .padding(10.0)
                        .fill(t.card)
                        .radius(12.0)
                        .wrap(),
                ),
        );
    }
    root
}

fn poll(s: &mut State, now: f64, _tx: &mut rune::Tx) -> bool {
    let mut changed = false;
    if let Some(until) = s.toast_until {
        if Instant::now() >= until {
            s.ui.toast = None;
            s.toast_until = None;
            changed = true;
        }
    }
    let _ = now;
    changed
}

fn on_key(s: &mut State, ev: &KeyEvent, tx: &mut rune::Tx) -> bool {
    match ev.key {
        Key::Escape => {
            queue(serde_json::json!({ "action": "tapAway" }));
            true
        }
        Key::Left => {
            s.move_selection(-1, 0);
            true
        }
        Key::Right => {
            s.move_selection(1, 0);
            true
        }
        Key::Up => {
            s.move_selection(0, -1);
            true
        }
        Key::Down => {
            s.move_selection(0, 1);
            true
        }
        Key::Enter => {
            if let Some(sel) = s.ui.selection.clone() {
                s.ui.panel = Some("lookup".to_string());
                queue(serde_json::json!({
                    "action": "lookup",
                    "line": sel.line,
                    "char": sel.char,
                }));
            }
            true
        }
        Key::Tab => {
            if let Some(sel) = s.ui.selection.clone() {
                s.ui.panel = Some("alternatives".to_string());
                queue(serde_json::json!({
                    "action": "alternatives",
                    "line": sel.line,
                    "char": sel.char,
                }));
            }
            true
        }
        _ => {
            let _ = tx;
            false
        }
    }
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
        app_ui::start();
        return;
    }
    let spec = AppSpec {
        poll: Some(poll),
        on_key: Some(on_key),
        ..AppSpec::new(
            APP_TITLE,
            DEFAULT_VIEWPORT,
            State::from_globals,
            view,
        )
    };
    let app = App::new(spec)
        .window_options(rune::WindowOptions::default().transparent(true));
    if let Ok(mut slot) = HANDLE.lock() {
        *slot = Some(app.handle());
    }
    app.run();
}

rune::android_main!(start);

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
    let len = unsafe { (**env).GetArrayLength.map(|f| f(env, array)) }.unwrap_or(0).max(0) as usize;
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

/// `RuneOverlayBridge.nativeSetImageRgba(width, height, rgba)` — the screenshot
/// as tightly packed RGBA rows. The host fills a direct `ByteBuffer` with
/// `Bitmap.copyPixelsToBuffer`, so this skips the PNG encode/decode round trip
/// that dominated the activation path (138 ms encode on the emulator).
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
            if s.diff {
                s.ensure_diff_image();
            }
        });
    }
}

/// `RuneOverlayBridge.nativeReset()` — drop the previous session before a new view.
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

/// `RuneOverlayBridge.nativeSetPreview(line, char, png)` — the alternatives crop.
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
    let ui = match serde_json::from_str::<UiState>(&json) {
        Ok(ui) => ui,
        Err(error) => {
            eprintln!("rune_overlay: bad UI state JSON: {error}");
            queue(serde_json::json!({
                "action": "debug",
                "error": format!("bad state: {error}"),
            }));
            return;
        }
    };
    {
        let mut slot = PENDING.lock().unwrap_or_else(|e| e.into_inner());
        *slot = Some(ui.clone());
    }
    let handle = HANDLE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .cloned();
    if let Some(handle) = handle {
        handle.update(move |s, tx| s.apply(ui, tx));
    }
}

/// `RuneOverlayBridge.nativeTakeAction()`: the next user action as JSON, or null.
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

/// `RuneAppBridge.nativeSetHost(epoch, mode)`: 0 = overlay, 1 = ordinary app
/// UI. Must be called immediately before the host's `nativeInit` (the
/// `RuneView` constructor); `start()` captures both for that host.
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
