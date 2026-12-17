//! UniFFI object wrapping the shared pure overlay session state machine
//! (`jpdict_core::overlay_session::OverlaySession`).
//!
//! All state lives in the shared core behind one `Mutex`. Hosts (Kotlin /
//! Rune) call these methods and perform the platform-side effects returned as
//! [`OverlayEffect`] values (lookup worker, clipboard, toast, bookmark write,
//! preview crop). Camera and panel pixel geometry stay host-local; the session
//! receives the camera for fit/gravity/hit math and returns snapshot JSON.

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard};

use jpdict_core::overlay_session::{self as core, CameraState, OverlaySession};
use jpdict_core::overlay::copy_targets::CopyTarget;

use crate::blank_gaps::{GapCell, GapOverride};
use crate::char_lm::CharLm;
use crate::deinflector::Deinflector;
use crate::kanji_variants::KanjiVariantTable;
use crate::oov_candidates::OovCandidates;
use crate::oov_suggestions::SuggestionSource;
use crate::rotated_geometry::{to_core_box, RotatedGeometryQuad};
use crate::shared::{
    BookmarkCandidateRecord, CopyTargetRecord, DictionaryHandle, LookupOutcomeRecord,
    OverlayGamepadAction,
};
use crate::BoundingBox;

// ---------------------------------------------------------------------------
// Records
// ---------------------------------------------------------------------------

/// `(line_idx, char_idx)` position (0-based scalar indices).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct CursorRecord {
    pub line_idx: i32,
    pub char_idx: i32,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, uniffi::Record)]
pub struct OverlayPointRecord {
    pub x: f32,
    pub y: f32,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, uniffi::Record)]
pub struct CameraRecord {
    pub scale: f32,
    pub tx: f32,
    pub ty: f32,
}

impl From<CameraRecord> for CameraState {
    fn from(camera: CameraRecord) -> Self {
        CameraState {
            scale: camera.scale,
            tx: camera.tx,
            ty: camera.ty,
        }
    }
}

impl From<CameraState> for CameraRecord {
    fn from(camera: CameraState) -> Self {
        Self {
            scale: camera.scale,
            tx: camera.tx,
            ty: camera.ty,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, uniffi::Record)]
pub struct ImageFitRecord {
    pub scale: f32,
    pub offset_x: f32,
    pub offset_y: f32,
}

/// Full line geometry carried into the session (mirrors
/// `jpdict_core::models::LineResult`; `char` codes cross as `i32`).
#[derive(Clone, Debug, uniffi::Record)]
pub struct OverlayLineRecord {
    pub text: String,
    pub char_boxes: Vec<BoundingBox>,
    pub alternatives: Vec<Vec<GapCell>>,
    pub raw_alternatives: Vec<Vec<GapCell>>,
    pub sample_txt: Option<String>,
    pub is_vertical: bool,
    pub chunk_boxes: Vec<BoundingBox>,
    pub char_cols: Vec<f32>,
    pub overrides: Vec<GapOverride>,
    pub crop_w: i32,
    pub crop_h: i32,
    pub crop_x: i32,
    pub crop_y: i32,
    pub seq_len_total: i32,
    pub quad: Option<RotatedGeometryQuad>,
    pub from_screen_text: bool,
    pub glyph_scale: f32,
    pub char_scales: Option<Vec<f32>>,
}

fn char_from_code(code: i32) -> char {
    u32::try_from(code)
        .ok()
        .and_then(char::from_u32)
        .unwrap_or('\u{FFFD}')
}

fn to_core_bbox(box_: &BoundingBox) -> jpdict_core::models::BoundingBox {
    jpdict_core::models::BoundingBox::new(box_.x, box_.y, box_.w, box_.h, 1.0)
}

fn to_core_cells(cells: &[GapCell]) -> Vec<(char, f32)> {
    cells
        .iter()
        .map(|cell| (char_from_code(cell.ch), cell.score))
        .collect()
}

impl From<&OverlayLineRecord> for jpdict_core::models::LineResult {
    fn from(line: &OverlayLineRecord) -> Self {
        let overrides: BTreeMap<i32, (char, f32)> = line
            .overrides
            .iter()
            .map(|o| (o.index, (char_from_code(o.ch), o.score)))
            .collect();
        jpdict_core::models::LineResult {
            text: line.text.clone(),
            char_boxes: line.char_boxes.iter().map(to_core_bbox).collect(),
            alternatives: line.alternatives.iter().map(|c| to_core_cells(c)).collect(),
            raw_alternatives: line
                .raw_alternatives
                .iter()
                .map(|c| to_core_cells(c))
                .collect(),
            sample_txt: line.sample_txt.as_ref().map(PathBuf::from),
            is_vertical: line.is_vertical,
            chunk_boxes: line.chunk_boxes.iter().map(to_core_bbox).collect(),
            char_cols: line.char_cols.clone(),
            overrides,
            crop_w: line.crop_w,
            crop_h: line.crop_h,
            crop_x: line.crop_x,
            crop_y: line.crop_y,
            seq_len_total: line.seq_len_total,
            quad: line.quad.as_ref().map(to_core_box),
            from_screen_text: line.from_screen_text,
            glyph_scale: line.glyph_scale,
            char_scales: line.char_scales.clone(),
        }
    }
}

/// Two-phase lookup plan from `OverlaySession::prepare_lookup`.
#[derive(Clone, Debug, uniffi::Record)]
pub struct LookupPlanRecord {
    pub token: i64,
    pub line_idx: i32,
    pub char_idx: i32,
    /// Filtered 20-char lookup window (U+3000 removed).
    pub window: String,
    pub global_idx: i64,
    /// Snapshot of the page-wide character stream for the worker thread.
    pub active_all_chars: Vec<String>,
    /// When `Some`, the session already applied this cached outcome.
    pub cached: Option<LookupOutcomeRecord>,
}

/// Bookmark toggle result: the candidate payload + the new saved state.
#[derive(Clone, Debug, uniffi::Record)]
pub struct BookmarkToggleRecord {
    pub candidate: BookmarkCandidateRecord,
    pub saved: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct OverlayEffectRecord {
    pub kind: String,
    pub line_idx: Option<i32>,
    pub char_idx: Option<i32>,
    pub token: Option<i64>,
    pub window: Option<String>,
    pub global_idx: Option<i64>,
    pub value: Option<String>,
    pub label: Option<String>,
    pub text: Option<String>,
    pub candidate: Option<BookmarkCandidateRecord>,
    pub saved: Option<bool>,
}

/// Host-facing effects emitted by session transitions. The session never
/// touches the clipboard, DB, bitmaps or UI itself.
#[derive(Clone, Debug, PartialEq, uniffi::Enum)]
pub enum OverlayEffect {
    /// No panel/layer left: close the whole overlay.
    CloseOverlay,
    /// Run a worker lookup for this anchor with `token` and the filtered
    /// `window`, then call `apply_lookup` / `lookup_failed`.
    RequestLookup {
        line_idx: i32,
        char_idx: i32,
        token: i64,
        window: String,
        global_idx: i64,
    },
    /// Crop a preview around the anchor for the alternatives/manual panel.
    RequestPreview { line_idx: i32, char_idx: i32 },
    /// Put `value` on the clipboard (clip description `label`).
    Clipboard { value: String, label: String },
    /// Show a transient in-overlay toast.
    Toast { text: String },
    /// Persist a bookmark toggle in the database.
    PersistBookmark {
        candidate: BookmarkCandidateRecord,
        saved: bool,
    },
}

impl OverlayEffect {
    /// Flat record form for hosts that prefer a single record type.
    pub fn to_record(&self) -> OverlayEffectRecord {
        match self {
            Self::CloseOverlay => OverlayEffectRecord {
                kind: "closeOverlay".into(),
                line_idx: None,
                char_idx: None,
                token: None,
                window: None,
                global_idx: None,
                value: None,
                label: None,
                text: None,
                candidate: None,
                saved: None,
            },
            Self::RequestLookup {
                line_idx,
                char_idx,
                token,
                window,
                global_idx,
            } => OverlayEffectRecord {
                kind: "requestLookup".into(),
                line_idx: Some(*line_idx),
                char_idx: Some(*char_idx),
                token: Some(*token),
                window: Some(window.clone()),
                global_idx: Some(*global_idx),
                value: None,
                label: None,
                text: None,
                candidate: None,
                saved: None,
            },
            Self::RequestPreview { line_idx, char_idx } => OverlayEffectRecord {
                kind: "requestPreview".into(),
                line_idx: Some(*line_idx),
                char_idx: Some(*char_idx),
                token: None,
                window: None,
                global_idx: None,
                value: None,
                label: None,
                text: None,
                candidate: None,
                saved: None,
            },
            Self::Clipboard { value, label } => OverlayEffectRecord {
                kind: "clipboard".into(),
                line_idx: None,
                char_idx: None,
                token: None,
                window: None,
                global_idx: None,
                value: Some(value.clone()),
                label: Some(label.clone()),
                text: None,
                candidate: None,
                saved: None,
            },
            Self::Toast { text } => OverlayEffectRecord {
                kind: "toast".into(),
                line_idx: None,
                char_idx: None,
                token: None,
                window: None,
                global_idx: None,
                value: None,
                label: None,
                text: Some(text.clone()),
                candidate: None,
                saved: None,
            },
            Self::PersistBookmark { candidate, saved } => OverlayEffectRecord {
                kind: "persistBookmark".into(),
                line_idx: None,
                char_idx: None,
                token: None,
                window: None,
                global_idx: None,
                value: None,
                label: None,
                text: None,
                candidate: Some(candidate.clone()),
                saved: Some(*saved),
            },
        }
    }
}

fn from_core_effect(effect: core::Effect) -> OverlayEffect {
    match effect {
        core::Effect::CloseOverlay => OverlayEffect::CloseOverlay,
        core::Effect::RequestLookup {
            line,
            char_idx,
            token,
            window,
            global_idx,
        } => OverlayEffect::RequestLookup {
            line_idx: line as i32,
            char_idx: char_idx as i32,
            token: token as i64,
            window,
            global_idx: global_idx as i64,
        },
        core::Effect::RequestPreview { line, char_idx } => OverlayEffect::RequestPreview {
            line_idx: line as i32,
            char_idx: char_idx as i32,
        },
        core::Effect::Clipboard { value, label } => OverlayEffect::Clipboard { value, label },
        core::Effect::Toast { text } => OverlayEffect::Toast { text },
        core::Effect::PersistBookmark { candidate, saved } => OverlayEffect::PersistBookmark {
            candidate: candidate.into(),
            saved,
        },
    }
}

fn effects(effects: Vec<core::Effect>) -> Vec<OverlayEffect> {
    effects.into_iter().map(from_core_effect).collect()
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct AlternativeCandidateRecord {
    /// Character as an `i32` code point.
    pub ch: i32,
    pub is_selected: bool,
    pub source: SuggestionSource,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct AlternativesUiRecord {
    pub candidates: Vec<AlternativeCandidateRecord>,
    pub show_manual_input: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct NeighborCharRecord {
    pub text: String,
    pub is_selected: bool,
    pub line_idx: i32,
    pub char_idx: i32,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct NeighborLineRecord {
    pub chars: Vec<NeighborCharRecord>,
    pub line_idx: i32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum OverlayGravity {
    Start,
    End,
    Top,
    Bottom,
}

impl From<jpdict_core::models::Gravity> for OverlayGravity {
    fn from(gravity: jpdict_core::models::Gravity) -> Self {
        match gravity {
            jpdict_core::models::Gravity::Start => Self::Start,
            jpdict_core::models::Gravity::End => Self::End,
            jpdict_core::models::Gravity::Top => Self::Top,
            jpdict_core::models::Gravity::Bottom => Self::Bottom,
        }
    }
}

fn source_from_core(source: jpdict_core::util::oov_suggestions::Source) -> SuggestionSource {
    use jpdict_core::util::oov_suggestions::Source as S;
    match source {
        S::Head => SuggestionSource::Head,
        S::Components => SuggestionSource::Components,
        S::Variant => SuggestionSource::Variant,
        S::Lm => SuggestionSource::Lm,
    }
}

fn to_idx(value: i32) -> Option<usize> {
    usize::try_from(value).ok()
}

fn to_code_idx(value: usize) -> i32 {
    i32::try_from(value).unwrap_or(i32::MAX)
}

fn outcome_record(outcome: jpdict_core::lookup_core::LookupOutcome) -> LookupOutcomeRecord {
    outcome.into()
}

// ---------------------------------------------------------------------------
// Object
// ---------------------------------------------------------------------------

fn resolve_bookmark_term(session: &OverlaySession, term_or_key: &str) -> String {
    let Some(lookup) = session.current_lookup.as_ref() else {
        return term_or_key.to_string();
    };
    if let Some(entry) = lookup.entries.iter().find(|entry| entry.term == term_or_key) {
        return entry.term.clone();
    }
    for entry in &lookup.entries {
        if let Some(candidate) = &entry.bookmark {
            let key = format!(
                "{}｜{}｜{}",
                candidate.kanji, candidate.reading, candidate.dictionary_name
            );
            if key == term_or_key {
                return entry.term.clone();
            }
        }
    }
    term_or_key.to_string()
}


/// Shared pure overlay session (see `jpdict_core::overlay_session`).
#[derive(uniffi::Object)]
pub struct OverlaySessionHandle {
    inner: Mutex<OverlaySession>,
}

impl OverlaySessionHandle {
    fn lock(&self) -> MutexGuard<'_, OverlaySession> {
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }
}

#[uniffi::export]
impl OverlaySessionHandle {
    /// Create an empty session for an `img_w` × `img_h` image in a
    /// `window_w` × `window_h` window (points).
    #[uniffi::constructor]
    pub fn new(img_w: i32, img_h: i32, window_w: f32, window_h: f32) -> Arc<Self> {
        let img_w = u32::try_from(img_w.max(0)).unwrap_or(0);
        let img_h = u32::try_from(img_h.max(0)).unwrap_or(0);
        Arc::new(Self {
            inner: Mutex::new(OverlaySession::new(img_w, img_h, window_w, window_h)),
        })
    }

    // ── Configuration / install ───────────────────────────────────────────

    pub fn set_window(&self, width: f32, height: f32) {
        self.lock().set_window(width, height);
    }

    pub fn set_image_size(&self, width: i32, height: i32) {
        let width = u32::try_from(width.max(0)).unwrap_or(0);
        let height = u32::try_from(height.max(0)).unwrap_or(0);
        self.lock().set_image_size(width, height);
    }

    pub fn install_char_lm(&self, lm: Option<Arc<CharLm>>) {
        self.lock().install_char_lm(lm.map(|lm| lm.inner_arc()));
    }

    pub fn install_oov_candidates(&self, oov: Option<Arc<OovCandidates>>) {
        self.lock()
            .install_oov_candidates(oov.map(|oov| oov.inner_arc()));
    }

    pub fn install_kanji_variants(&self, variants: Option<Arc<KanjiVariantTable>>) {
        self.lock()
            .install_kanji_variants(variants.map(|v| v.inner_arc()));
    }

    pub fn install_deinflector(&self, deinflector: Option<Arc<Deinflector>>) {
        self.lock()
            .install_deinflector(deinflector.map(|d| d.inner_arc()));
    }

    /// Install a complete page (clears cursor/panel/cache, bumps generation).
    pub fn set_lines(&self, lines: Vec<OverlayLineRecord>, line_boxes: Vec<BoundingBox>) {
        let core_lines: Vec<jpdict_core::models::LineResult> = lines
            .iter()
            .map(jpdict_core::models::LineResult::from)
            .collect();
        let boxes: Vec<jpdict_core::models::BoundingBox> = line_boxes
            .iter()
            .map(to_core_bbox)
            .collect();
        self.lock().set_lines(core_lines, boxes);
    }

    /// Rebuild page-wide streams and mark the nav graph dirty.
    pub fn update_global_data(&self) {
        self.lock().update_global_data();
    }

    // ── Status / view settings ────────────────────────────────────────────

    pub fn set_status(&self, status: String, progress: Option<f32>, loading: bool) {
        let mut session = self.lock();
        session.status = status;
        session.progress = progress;
        session.loading = loading;
    }

    pub fn set_progress(&self, progress: Option<f32>) {
        self.lock().progress = progress;
    }

    pub fn set_loading(&self, loading: bool) {
        self.lock().loading = loading;
    }

    pub fn set_toast(&self, toast: Option<String>) {
        self.lock().toast = toast;
    }

    pub fn set_show_back(&self, show_back: bool) {
        self.lock().show_back = show_back;
    }

    pub fn set_show_diff(&self, show_diff: bool) {
        self.lock().show_diff = show_diff;
    }

    /// `"sans"` or `"serif"`.
    pub fn set_face(&self, face: String) {
        self.lock().face = jpdict_core::overlay_font::FontFace::parse(&face);
    }

    pub fn set_show_pitch(&self, show_pitch: bool) {
        self.lock().show_pitch = show_pitch;
    }

    pub fn set_density(&self, density: f32) {
        self.lock().density = density.max(0.1);
    }

    pub fn set_status_bar_height(&self, height: f32) {
        self.lock().status_bar_height = height;
    }

    // ── Cursor / selection ────────────────────────────────────────────────

    pub fn current_cursor(&self) -> Option<CursorRecord> {
        self.lock().current_cursor().map(|(line, ch)| CursorRecord {
            line_idx: to_code_idx(line),
            char_idx: to_code_idx(ch),
        })
    }

    pub fn set_cursor(&self, line_idx: i32, char_idx: i32) -> bool {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return false;
        };
        self.lock().set_cursor(line, ch)
    }

    pub fn ensure_cursor_position(&self) {
        self.lock().ensure_cursor_position();
    }

    /// Highlight coordinates in page order.
    pub fn highlight_coords(&self) -> Vec<CursorRecord> {
        self.lock()
            .highlight_coords()
            .iter()
            .map(|&(line, ch)| CursorRecord {
                line_idx: to_code_idx(line),
                char_idx: to_code_idx(ch),
            })
            .collect()
    }

    // ── Taps / panels ─────────────────────────────────────────────────────

    pub fn is_blank_at(&self, line_idx: i32, char_idx: i32) -> bool {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return false;
        };
        self.lock().is_blank_at(line, ch)
    }

    pub fn tap_glyph(&self, line_idx: i32, char_idx: i32) -> Vec<OverlayEffect> {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return Vec::new();
        };
        effects(self.lock().tap_glyph(line, ch))
    }

    pub fn tap_outside(&self) -> Vec<OverlayEffect> {
        effects(self.lock().tap_outside())
    }

    pub fn close_layer(&self) -> Vec<OverlayEffect> {
        effects(self.lock().close_layer())
    }

    pub fn close_panel(&self) -> Vec<OverlayEffect> {
        effects(self.lock().close_panel())
    }

    pub fn open_alternatives(&self, line_idx: i32, char_idx: i32) -> Vec<OverlayEffect> {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return Vec::new();
        };
        effects(self.lock().open_alternatives(line, ch))
    }

    pub fn open_manual(&self) -> Vec<OverlayEffect> {
        effects(self.lock().open_manual())
    }

    pub fn close_manual(&self) -> Vec<OverlayEffect> {
        effects(self.lock().close_manual())
    }

    pub fn set_manual_active(&self, active: bool) {
        self.lock().set_manual_active(active);
    }

    /// Keyboard/Rune simple cursor movement, then tap semantics.
    pub fn move_selection(&self, dx: i32, dy: i32) -> Vec<OverlayEffect> {
        effects(self.lock().move_selection(dx, dy))
    }

    pub fn alternatives_ui_state(
        &self,
        line_idx: Option<i32>,
        char_idx: Option<i32>,
    ) -> Option<AlternativesUiRecord> {
        let line = match line_idx {
            Some(v) => Some(to_idx(v)?),
            None => None,
        };
        let char_index = match char_idx {
            Some(v) => Some(to_idx(v)?),
            None => None,
        };
        self.lock()
            .alternatives_ui_state(line, char_index)
            .map(|ui| AlternativesUiRecord {
                candidates: ui
                    .candidates
                    .into_iter()
                    .map(|candidate| AlternativeCandidateRecord {
                        ch: candidate.char as i32,
                        is_selected: candidate.is_selected,
                        source: source_from_core(candidate.source),
                    })
                    .collect(),
                show_manual_input: ui.show_manual_input,
            })
    }

    pub fn neighbor_ui_state(&self) -> Vec<NeighborLineRecord> {
        self.lock()
            .neighbor_ui_state()
            .into_iter()
            .map(|line| NeighborLineRecord {
                line_idx: to_code_idx(line.line_idx),
                chars: line
                    .chars
                    .into_iter()
                    .map(|ch| NeighborCharRecord {
                        text: ch.text,
                        is_selected: ch.is_selected,
                        line_idx: to_code_idx(line.line_idx),
                        char_idx: to_code_idx(ch.char_idx),
                    })
                    .collect(),
            })
            .collect()
    }

    // ── Editing / alternatives ────────────────────────────────────────────

    pub fn update_character(
        &self,
        line_idx: i32,
        char_idx: i32,
        ch: i32,
    ) -> Vec<OverlayEffect> {
        let (Some(line), Some(index)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return Vec::new();
        };
        effects(self.lock().update_character(line, index, char_from_code(ch)))
    }

    pub fn select_alternative(&self, ch: i32) -> Vec<OverlayEffect> {
        effects(self.lock().select_alternative(char_from_code(ch)))
    }

    pub fn navigate_alternatives(
        &self,
        dir: OverlayGamepadAction,
        landscape: bool,
    ) -> Option<i32> {
        self.lock()
            .navigate_alternatives(dir.into(), landscape)
            .map(|ch| ch as i32)
    }

    pub fn navigate_alternatives_apply(
        &self,
        dir: OverlayGamepadAction,
        landscape: bool,
    ) -> Vec<OverlayEffect> {
        effects(self.lock().navigate_alternatives_apply(dir.into(), landscape))
    }

    // ── Two-phase lookup / cache ──────────────────────────────────────────

    pub fn prepare_lookup(&self, line_idx: i32, char_idx: i32) -> Option<LookupPlanRecord> {
        let line = to_idx(line_idx)?;
        let ch = to_idx(char_idx)?;
        self.lock()
            .prepare_lookup(line, ch)
            .map(|plan| LookupPlanRecord {
                token: plan.token as i64,
                line_idx: to_code_idx(plan.line),
                char_idx: to_code_idx(plan.char_idx),
                window: plan.window,
                global_idx: plan.global_idx as i64,
                active_all_chars: plan.active_all_chars,
                cached: plan.cached.map(outcome_record),
            })
    }

    /// Apply a worker lookup outcome if `token` is still current.
    pub fn apply_lookup(
        &self,
        line_idx: i32,
        char_idx: i32,
        token: i64,
        outcome: LookupOutcomeRecord,
    ) -> Vec<OverlayEffect> {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return Vec::new();
        };
        let token = u64::try_from(token).unwrap_or(0);
        effects(
            self.lock()
                .apply_lookup(line, ch, token, outcome.to_core()),
        )
    }

    /// Worker failed / returned no matches: cache a negative outcome.
    pub fn lookup_failed(
        &self,
        line_idx: i32,
        char_idx: i32,
        token: i64,
    ) -> Vec<OverlayEffect> {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return Vec::new();
        };
        let token = u64::try_from(token).unwrap_or(0);
        effects(self.lock().lookup_failed(line, ch, token))
    }

    /// Synchronous convenience: window -> cache -> DB -> apply.
    pub fn lookup_now(
        &self,
        line_idx: i32,
        char_idx: i32,
        db: Arc<DictionaryHandle>,
        deinflector: Arc<Deinflector>,
    ) -> Vec<OverlayEffect> {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return Vec::new();
        };
        let mut session = self.lock();
        effects(session.lookup_now(line, ch, db.inner(), deinflector.core_inner()))
    }

    pub fn lookup_cache_peek(&self, window: String) -> Option<LookupOutcomeRecord> {
        self.lock().lookup_cache_peek(&window).map(outcome_record)
    }

    pub fn lookup_cache_put(&self, window: String, outcome: LookupOutcomeRecord) {
        self.lock().lookup_cache_put(window, outcome.to_core());
    }

    pub fn lookup_cache_len(&self) -> i64 {
        self.lock().lookup_cache_len() as i64
    }

    pub fn invalidate_lookup_cache(&self) {
        self.lock().invalidate_lookup_cache();
    }

    // ── Navigation ────────────────────────────────────────────────────────

    pub fn navigate(&self, action: OverlayGamepadAction) -> bool {
        self.lock().navigate(action.into())
    }

    pub fn rebuild_nav_if_dirty(&self) -> bool {
        self.lock().rebuild_nav_if_dirty()
    }

    pub fn mark_nav_dirty(&self) {
        self.lock().mark_nav_dirty();
    }

    pub fn active_chars(&self) -> Vec<String> {
        self.lock().active_chars().to_vec()
    }

    pub fn get_global_idx(&self, line_idx: i32, char_idx: i32) -> i64 {
        match (to_idx(line_idx), to_idx(char_idx)) {
            (Some(line), Some(ch)) => self.lock().get_global_idx(line, ch) as i64,
            _ => 0,
        }
    }

    pub fn get_coords_from_global_idx(&self, global_idx: i64) -> Option<CursorRecord> {
        let global = usize::try_from(global_idx).ok()?;
        self.lock()
            .get_coords_from_global_idx(global)
            .map(|(line, ch)| CursorRecord {
                line_idx: to_code_idx(line),
                char_idx: to_code_idx(ch),
            })
    }

    // ── Bookmarks / copy ──────────────────────────────────────────────────

    /// Toggle bookmark for the current lookup entry matching `term_or_key`
    /// (an entry `term` or its `kanji｜reading｜dictionary` candidate key) and
    /// optimistically update saved flags + invalidate the lookup cache.
    pub fn toggle_bookmark(&self, term_or_key: String) -> Option<BookmarkToggleRecord> {
        let mut session = self.lock();
        let term = resolve_bookmark_term(&session, &term_or_key);
        session.toggle_bookmark(&term).map(|toggle| BookmarkToggleRecord {
            candidate: toggle.candidate.into(),
            saved: toggle.saved,
        })
    }

    pub fn toggle_bookmark_effects(&self, term_or_key: String) -> Vec<OverlayEffect> {
        let mut session = self.lock();
        let term = resolve_bookmark_term(&session, &term_or_key);
        effects(session.toggle_bookmark_effects(&term))
    }

    pub fn copy_targets(&self, line_idx: i32, char_idx: i32) -> Vec<CopyTargetRecord> {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return Vec::new();
        };
        self.lock()
            .copy_targets(line, ch)
            .into_iter()
            .map(CopyTargetRecord::from)
            .collect()
    }

    pub fn neighbour_copy_menu(&self, line_idx: i32, char_idx: i32) -> Vec<CopyTargetRecord> {
        let (Some(line), Some(ch)) = (to_idx(line_idx), to_idx(char_idx)) else {
            return Vec::new();
        };
        self.lock()
            .neighbour_copy_menu(line, ch)
            .into_iter()
            .map(CopyTargetRecord::from)
            .collect()
    }

    // ── Geometry / gravity / refit / hit test ─────────────────────────────

    pub fn image_fit(&self) -> ImageFitRecord {
        let (scale, offset_x, offset_y) = self.lock().image_fit();
        ImageFitRecord {
            scale,
            offset_x,
            offset_y,
        }
    }

    pub fn screen_from_image(
        &self,
        x: f32,
        y: f32,
        camera: CameraRecord,
    ) -> OverlayPointRecord {
        let (x, y) = self.lock().screen_from_image(x, y, &camera.into());
        OverlayPointRecord { x, y }
    }

    pub fn image_from_screen(
        &self,
        x: f32,
        y: f32,
        camera: CameraRecord,
    ) -> OverlayPointRecord {
        let (x, y) = self.lock().image_from_screen(x, y, &camera.into());
        OverlayPointRecord { x, y }
    }

    pub fn update_gravity(
        &self,
        tapped_box: BoundingBox,
        camera: CameraRecord,
    ) -> OverlayGravity {
        let box_ = to_core_bbox(&tapped_box);
        self.lock().update_gravity(&box_, &camera.into()).into()
    }

    pub fn active_gravity(&self) -> OverlayGravity {
        self.lock().active_gravity().into()
    }

    pub fn dictionary_top_inset(&self, gravity: OverlayGravity, status_bar_px: i32) -> i32 {
        let gravity = match gravity {
            OverlayGravity::Start => jpdict_core::models::Gravity::Start,
            OverlayGravity::End => jpdict_core::models::Gravity::End,
            OverlayGravity::Top => jpdict_core::models::Gravity::Top,
            OverlayGravity::Bottom => jpdict_core::models::Gravity::Bottom,
        };
        self.lock().dictionary_top_inset(gravity, status_bar_px)
    }

    pub fn nearest_glyph(
        &self,
        img_x: f32,
        img_y: f32,
        density: f32,
    ) -> Option<CursorRecord> {
        self.lock()
            .nearest_glyph(img_x, img_y, density)
            .map(|(line, ch)| CursorRecord {
                line_idx: to_code_idx(line),
                char_idx: to_code_idx(ch),
            })
    }

    /// Apply a container re-fit (`ImageShareFit::refit`) to boxes/quads,
    /// keeping OCR text, overrides and the lookup cache.
    pub fn refit(&self, refit: crate::shared::RefitRecord) -> Vec<OverlayEffect> {
        let refit: jpdict_core::overlay::image_refit::Refit = refit.into();
        effects(self.lock().refit(&refit))
    }

    // ── Snapshot ──────────────────────────────────────────────────────────

    /// camelCase JSON snapshot (`jpdict_core::overlay_session::ViewSnapshot`);
    /// `lookup.entries` are the shared `FormattedEntry` node model.
    pub fn view_snapshot_json(&self) -> String {
        self.lock().view_snapshot_json()
    }
}

/// Flat record projection of one [`OverlayEffect`] (for hosts that prefer a
/// single record with optional fields over the sealed enum).
#[uniffi::export]
pub fn overlay_effect_to_record(effect: OverlayEffect) -> OverlayEffectRecord {
    effect.to_record()
}

#[uniffi::export]
pub fn overlay_effects_to_records(effects: Vec<OverlayEffect>) -> Vec<OverlayEffectRecord> {
    effects.iter().map(OverlayEffect::to_record).collect()
}

/// Clipboard + confirmation toast effects for one copy target.
#[uniffi::export]
pub fn overlay_copy_target_effects(target: CopyTargetRecord) -> Vec<OverlayEffect> {
    let target: CopyTarget = target.into();
    core::copy_target_effects(&target)
        .into_iter()
        .map(from_core_effect)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::deinflector::Deinflector;
    use crate::shared::{DictionaryHandle, RefitRecord};
    use std::sync::Arc;

    fn line(text: &str, boxes: &[(i32, i32, i32, i32)]) -> OverlayLineRecord {
        OverlayLineRecord {
            text: text.to_string(),
            char_boxes: boxes
                .iter()
                .map(|&(x, y, w, h)| BoundingBox { x, y, w, h })
                .collect(),
            alternatives: text
                .chars()
                .map(|ch| vec![GapCell { ch: ch as i32, score: 1.0 }])
                .collect(),
            raw_alternatives: Vec::new(),
            sample_txt: None,
            is_vertical: false,
            chunk_boxes: Vec::new(),
            char_cols: Vec::new(),
            overrides: Vec::new(),
            crop_w: 0,
            crop_h: 0,
            crop_x: 0,
            crop_y: 0,
            seq_len_total: 0,
            quad: None,
            from_screen_text: false,
            glyph_scale: 1.0,
            char_scales: None,
        }
    }

    fn sample_session() -> Arc<OverlaySessionHandle> {
        let session = OverlaySessionHandle::new(400, 800, 400.0, 800.0);
        session.set_lines(
            vec![line(
                "食べる",
                &[(10, 100, 30, 30), (40, 100, 30, 30), (70, 100, 30, 30)],
            )],
            vec![BoundingBox { x: 10, y: 100, w: 90, h: 30 }],
        );
        session
    }

    #[test]
    fn session_two_phase_lookup_copy_bookmark_and_snapshot() {
        let dir = std::env::temp_dir().join(format!(
            "ijd_nav_session_test_{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let zip = dir.join("dict.zip");
        // Minimal stored zip with a single term bank.
        fn crc32(bytes: &[u8]) -> u32 {
            let mut crc = 0xFFFF_FFFFu32;
            for &b in bytes {
                crc ^= b as u32;
                for _ in 0..8 {
                    crc = if crc & 1 != 0 {
                        (crc >> 1) ^ 0xEDB8_8320
                    } else {
                        crc >> 1
                    };
                }
            }
            !crc
        }
        let files = [
            ("index.json", r#"{"title":"TestDict"}"#),
            ("term_bank_1.json", r#"[["食べる","たべる","","",0,["to eat"],1,""]]"#),
        ];
        let mut bytes = Vec::new();
        let mut central = Vec::new();
        for (name, content) in files {
            let offset = bytes.len() as u32;
            let nb = name.as_bytes();
            let data = content.as_bytes();
            let crc = crc32(data);
            bytes.extend_from_slice(&0x0403_4b50u32.to_le_bytes());
            bytes.extend_from_slice(&20u16.to_le_bytes());
            bytes.extend_from_slice(&[0u8; 8]);
            bytes.extend_from_slice(&crc.to_le_bytes());
            bytes.extend_from_slice(&(data.len() as u32).to_le_bytes());
            bytes.extend_from_slice(&(data.len() as u32).to_le_bytes());
            bytes.extend_from_slice(&(nb.len() as u16).to_le_bytes());
            bytes.extend_from_slice(&0u16.to_le_bytes());
            bytes.extend_from_slice(nb);
            bytes.extend_from_slice(data);
            central.extend_from_slice(&0x0201_4b50u32.to_le_bytes());
            central.extend_from_slice(&20u16.to_le_bytes());
            central.extend_from_slice(&20u16.to_le_bytes());
            central.extend_from_slice(&[0u8; 8]);
            central.extend_from_slice(&crc.to_le_bytes());
            central.extend_from_slice(&(data.len() as u32).to_le_bytes());
            central.extend_from_slice(&(data.len() as u32).to_le_bytes());
            central.extend_from_slice(&(nb.len() as u16).to_le_bytes());
            central.extend_from_slice(&[0u8; 12]);
            central.extend_from_slice(&offset.to_le_bytes());
            central.extend_from_slice(nb);
        }
        let cd_offset = bytes.len() as u32;
        let cd_size = central.len() as u32;
        bytes.extend_from_slice(&central);
        bytes.extend_from_slice(&0x0605_4b50u32.to_le_bytes());
        bytes.extend_from_slice(&[0u8; 4]);
        bytes.extend_from_slice(&(files.len() as u16).to_le_bytes());
        bytes.extend_from_slice(&(files.len() as u16).to_le_bytes());
        bytes.extend_from_slice(&cd_size.to_le_bytes());
        bytes.extend_from_slice(&cd_offset.to_le_bytes());
        bytes.extend_from_slice(&0u16.to_le_bytes());
        std::fs::write(&zip, bytes).unwrap();
        let db = DictionaryHandle::open(dir.join("dict.sqlite").to_string_lossy().to_string())
            .unwrap();
        db.import_zip(zip.to_string_lossy().to_string(), false, None, None)
            .unwrap();
        let deinflector = Deinflector::empty();

        let session = sample_session();
        // Tapping a glyph emits RequestLookup with the filtered window.
        let effects = session.tap_glyph(0, 0);
        assert_eq!(effects.len(), 1);
        let (token, global_idx, window) = match &effects[0] {
            OverlayEffect::RequestLookup {
                line_idx,
                char_idx,
                token,
                window,
                global_idx,
            } => {
                assert_eq!((*line_idx, *char_idx), (0, 0));
                (*token, *global_idx, window.clone())
            }
            other => panic!("unexpected effect: {other:?}"),
        };
        assert_eq!(window, "食べる");
        let active = session.active_chars();
        let outcome = db
            .lookup_for_session(active, global_idx, window, deinflector.clone())
            .unwrap()
            .expect("outcome");
        session.apply_lookup(0, 0, token, outcome);

        let snapshot: serde_json::Value =
            serde_json::from_str(&session.view_snapshot_json()).unwrap();
        assert_eq!(snapshot["panel"], "lookup");
        assert_eq!(snapshot["lookup"]["word"], "食べる");
        assert_eq!(snapshot["lookup"]["entries"][0]["term"], "食べる");
        assert_eq!(snapshot["selection"]["length"], 3);

        // Copy targets: a direct match offers only the highlight.
        let targets = session.copy_targets(0, 0);
        assert_eq!(targets.len(), 1);
        assert_eq!(targets[0].value, "食べる");
        let effects = overlay_copy_target_effects(targets[0].clone());
        assert!(matches!(effects[0], OverlayEffect::Clipboard { .. }));
        assert!(matches!(effects[1], OverlayEffect::Toast { .. }));

        // Bookmark toggle resolves the candidate key as well as the term.
        let effects = session.toggle_bookmark_effects("食べる｜たべる｜TestDict".into());
        let candidate = match &effects[0] {
            OverlayEffect::PersistBookmark { candidate, saved } => {
                assert!(*saved);
                candidate.clone()
            }
            other => panic!("unexpected effect: {other:?}"),
        };
        assert_eq!(candidate.kanji, "食べる");
        assert!(db.toggle_bookmark(candidate).unwrap());
        assert!(db
            .is_bookmarked("食べる".into(), "たべる".into(), "TestDict".into())
            .unwrap());
        // The lookup cache was invalidated by the toggle.
        assert_eq!(session.lookup_cache_len(), 0);

        // Alternatives / manual correction.
        let alt = session.alternatives_ui_state(Some(0), Some(1)).unwrap();
        assert!(alt.show_manual_input);
        assert_eq!(char::from_u32(alt.candidates[0].ch as u32), Some('べ'));
        assert!(session.navigate_alternatives(OverlayGamepadAction::NavigateRight, false).is_none());
        let _ = session.update_character(0, 1, 'び' as i32);
        let snapshot: serde_json::Value =
            serde_json::from_str(&session.view_snapshot_json()).unwrap();
        assert_eq!(snapshot["lines"][0]["text"], "食びる");

        // Geometry helpers and refit.
        let camera = CameraRecord { scale: 1.0, tx: 0.0, ty: 0.0 };
        let gravity = session.update_gravity(
            BoundingBox { x: 10, y: 100, w: 30, h: 30 },
            camera,
        );
        assert!(matches!(gravity, OverlayGravity::Bottom));
        let fit = session.image_fit();
        assert_eq!(fit.scale, 1.0);
        let screen = session.screen_from_image(100.0, 100.0, camera);
        assert_eq!(screen.x, 100.0);
        assert_eq!(session.nearest_glyph(20.0, 110.0, 2.0), Some(CursorRecord { line_idx: 0, char_idx: 0 }));

        let effects = session.refit(RefitRecord {
            scale_x: 2.0,
            scale_y: 2.0,
            offset_x: 0.0,
            offset_y: 0.0,
        });
        assert!(effects.is_empty());
        let snapshot: serde_json::Value =
            serde_json::from_str(&session.view_snapshot_json()).unwrap();
        assert_eq!(snapshot["lines"][0]["charBoxes"][0]["x"], 20);
        assert_eq!(snapshot["panel"], serde_json::Value::Null);

        // Synchronous lookup path works too.
        let session2 = sample_session();
        session2.lookup_now(0, 0, db, deinflector);
        let snapshot: serde_json::Value =
            serde_json::from_str(&session2.view_snapshot_json()).unwrap();
        assert_eq!(snapshot["lookup"]["entries"][0]["term"], "食べる");

        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn blank_glyph_routes_to_alternatives_and_copy_menu() {
        let session = OverlaySessionHandle::new(200, 200, 200.0, 200.0);
        let line = line(
            "食\u{25CC}る",
            &[(10, 10, 20, 20), (30, 10, 20, 20), (50, 10, 20, 20)],
        );
        session.set_lines(vec![line], Vec::new());
        let effects = session.tap_glyph(0, 1);
        assert!(matches!(effects[0], OverlayEffect::RequestPreview { .. }));
        let ui = session.alternatives_ui_state(Some(0), Some(1)).unwrap();
        assert_eq!(char::from_u32(ui.candidates[0].ch as u32), Some('\u{25CC}'));

        // Neighbour copy menu on a chip without lookup offers its character.
        let menu = session.neighbour_copy_menu(0, 0);
        assert_eq!(menu.len(), 1);
        assert_eq!(menu[0].value, "食");
        let lines = session.neighbor_ui_state();
        assert_eq!(lines[0].chars.len(), 3);
        assert!(lines[0].chars[1].is_selected);
    }
}
