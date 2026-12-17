//! UniFFI surface over the shared data layer, settings, pure helpers and
//! ScreenText layout in `jpdict_core`.
//!
//! This module is the Android-side replacement for the deleted Room /
//! `DictionaryImporter` / `GlossIndexer` / `BookmarkStore` / `ScreenTextPlan`
//! Kotlin code. It owns no algorithms: every method delegates to
//! `jpdict_core`, converting between the core types and UniFFI records.
//!
//! Conventions (same as the older shims in this crate):
//! * `char` crosses as `i32` code point (U+FFFD for invalid code points);
//! * `usize` crosses as `i64`;
//! * complex nested serde types (`FormattedEntry` lists) cross as JSON
//!   strings (`*_json`), in the exact shape `jpdict_core::models` serialises
//!   (snake_case fields, externally tagged `DefinitionNode` variants).

use std::collections::HashMap;
use std::path::Path;
use std::sync::Arc;

use jpdict_core::app_settings::{AppSettings, GamepadSettings, OcrTuning};
use jpdict_core::data::bookmarks::{self, Bookmark};
use jpdict_core::data::db::DictionaryDatabase;
use jpdict_core::data::gloss;
use jpdict_core::data::importer::{DictionaryImporter, ImportOptions, ImportProgress};
use jpdict_core::overlay_font::FontFace;
use jpdict_core::screen_text::{
    self, ScreenTextInk, ScreenTextInkProfile, ScreenTextNode, ScreenTextPlan, ScreenTextRoute,
    ScreenTextBox,
};
use jpdict_core::util::oov_suggestions::Source as CoreSource;

use crate::data_models::{DictionaryEntryRow, DictionaryMetaRow};
use crate::deinflector::Deinflector;
use crate::oov_suggestions::SuggestionSource;
use crate::rotated_geometry::{
    from_core_box, to_core_box, RotatedGeometryQuad,
};
use crate::BoundingBox;

// ---------------------------------------------------------------------------
// Flat error type
// ---------------------------------------------------------------------------

/// One flat error crossing the UniFFI boundary for the shared core surface.
#[derive(Debug, uniffi::Error)]
pub enum CoreError {
    Database { reason: String },
    Import { reason: String },
    Download { reason: String },
    InvalidInput { reason: String },
    Io { reason: String },
    Unavailable { reason: String },
}

impl std::fmt::Display for CoreError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Database { reason }
            | Self::Import { reason }
            | Self::Download { reason }
            | Self::InvalidInput { reason }
            | Self::Io { reason }
            | Self::Unavailable { reason } => formatter.write_str(reason),
        }
    }
}

impl std::error::Error for CoreError {}

fn db_err(error: impl std::fmt::Display) -> CoreError {
    CoreError::Database {
        reason: format!("{error:#}"),
    }
}

// ---------------------------------------------------------------------------
// Small boundary helpers
// ---------------------------------------------------------------------------

fn char_from_codepoint(cp: i32) -> char {
    u32::try_from(cp)
        .ok()
        .and_then(char::from_u32)
        .unwrap_or('\u{FFFD}')
}

fn to_bbox(box_: &jpdict_core::models::BoundingBox) -> BoundingBox {
    BoundingBox {
        x: box_.x,
        y: box_.y,
        w: box_.w,
        h: box_.h,
    }
}

fn from_bbox(box_: &BoundingBox) -> jpdict_core::models::BoundingBox {
    jpdict_core::models::BoundingBox::new(box_.x, box_.y, box_.w, box_.h, 1.0)
}

// ---------------------------------------------------------------------------
// Dictionary handle
// ---------------------------------------------------------------------------

/// Progress state reported during a dictionary import or gloss build.
#[derive(Clone, Debug, uniffi::Record)]
pub struct ImportProgressRecord {
    pub entries_imported: i64,
    pub banks_done: i64,
    pub banks_total: i64,
    pub current_file: String,
}

impl From<ImportProgress> for ImportProgressRecord {
    fn from(p: ImportProgress) -> Self {
        Self {
            entries_imported: p.entries_imported as i64,
            banks_done: p.banks_done as i64,
            banks_total: p.banks_total as i64,
            current_file: p.current_file,
        }
    }
}

/// Host callback invoked synchronously from the import worker thread.
#[uniffi::export(with_foreign)]
pub trait ImportProgressCallback: Send + Sync {
    fn on_progress(&self, progress: ImportProgressRecord);
}

/// One dictionary's `(id, name)` pair, keyed by row id.
#[derive(Clone, Debug, uniffi::Record)]
pub struct DictionaryNameRow {
    pub id: i64,
    pub name: String,
}

/// One saved bookmark row.
#[derive(Clone, Debug, uniffi::Record)]
pub struct BookmarkRow {
    pub id: i64,
    pub kanji: String,
    pub reading: String,
    pub dictionary_name: String,
    pub definitions_text: String,
    pub created_at: i64,
}

impl From<Bookmark> for BookmarkRow {
    fn from(row: Bookmark) -> Self {
        Self {
            id: row.id,
            kanji: row.kanji,
            reading: row.reading,
            dictionary_name: row.dictionary_name,
            definitions_text: row.definitions_text,
            created_at: row.created_at,
        }
    }
}

/// The bookmark payload: natural identity plus the definition snapshot.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct BookmarkCandidateRecord {
    pub kanji: String,
    pub reading: String,
    pub dictionary_name: String,
    pub definitions_text: String,
}

impl From<jpdict_core::models::BookmarkCandidate> for BookmarkCandidateRecord {
    fn from(candidate: jpdict_core::models::BookmarkCandidate) -> Self {
        Self {
            kanji: candidate.kanji,
            reading: candidate.reading,
            dictionary_name: candidate.dictionary_name,
            definitions_text: candidate.definitions_text,
        }
    }
}

impl From<BookmarkCandidateRecord> for jpdict_core::models::BookmarkCandidate {
    fn from(record: BookmarkCandidateRecord) -> Self {
        Self {
            kanji: record.kanji,
            reading: record.reading,
            dictionary_name: record.dictionary_name,
            definitions_text: record.definitions_text,
        }
    }
}

/// Result of a shared lookup. `matches_json` is a JSON array of
/// `jpdict_core::models::FormattedEntry` (the shared node model, serde shape).
#[derive(Clone, Debug, uniffi::Record)]
pub struct LookupOutcomeRecord {
    pub max_len: i64,
    pub matches_json: String,
}

impl From<jpdict_core::lookup_core::LookupOutcome> for LookupOutcomeRecord {
    fn from(outcome: jpdict_core::lookup_core::LookupOutcome) -> Self {
        Self {
            max_len: outcome.max_len as i64,
            matches_json: serde_json::to_string(&outcome.matches)
                .unwrap_or_else(|_| "[]".to_string()),
        }
    }
}

impl LookupOutcomeRecord {
    pub(crate) fn to_core(&self) -> jpdict_core::lookup_core::LookupOutcome {
        let matches: Vec<jpdict_core::models::FormattedEntry> =
            serde_json::from_str(&self.matches_json).unwrap_or_default();
        jpdict_core::lookup_core::LookupOutcome {
            matches,
            max_len: usize::try_from(self.max_len.max(0)).unwrap_or(0),
        }
    }
}

/// Shared dictionary database handle (SQLite via `rusqlite` bundled).
///
/// Replaces Android Room + `DictionaryImporter` + `GlossIndexer` +
/// `BookmarkStore` DB logic. All methods are thread-safe; long imports/gloss
/// builds should run on a background thread.
#[derive(uniffi::Object)]
pub struct DictionaryHandle {
    inner: DictionaryDatabase,
}

impl DictionaryHandle {
    /// Borrow the shared database (crate-internal only).
    pub(crate) fn inner(&self) -> &DictionaryDatabase {
        &self.inner
    }
}

#[uniffi::export]
impl DictionaryHandle {
    /// Open (or create) the single shared schema at `path`.
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, CoreError> {
        DictionaryDatabase::open(path)
            .map(|inner| Arc::new(Self { inner }))
            .map_err(db_err)
    }

    /// Open an ephemeral in-memory database (tests / previews).
    #[uniffi::constructor]
    pub fn open_in_memory() -> Result<Arc<Self>, CoreError> {
        DictionaryDatabase::open_in_memory()
            .map(|inner| Arc::new(Self { inner }))
            .map_err(db_err)
    }

    // ── Dictionary list / manager ──────────────────────────────────────────

    pub fn all_dictionaries(&self) -> Result<Vec<DictionaryMetaRow>, CoreError> {
        self.inner
            .all_dictionaries()
            .map(|rows| rows.into_iter().map(DictionaryMetaRow::from).collect())
            .map_err(db_err)
    }

    pub fn dictionary_names(&self) -> Result<Vec<DictionaryNameRow>, CoreError> {
        self.inner
            .dictionary_names()
            .map(|names: HashMap<i64, String>| {
                let mut rows: Vec<DictionaryNameRow> = names
                    .into_iter()
                    .map(|(id, name)| DictionaryNameRow { id, name })
                    .collect();
                rows.sort_by_key(|row| row.id);
                rows
            })
            .map_err(db_err)
    }

    pub fn find_dictionary_by_name(
        &self,
        name: String,
    ) -> Result<Option<DictionaryMetaRow>, CoreError> {
        self.inner
            .find_dictionary_by_name(&name)
            .map(|row| row.map(DictionaryMetaRow::from))
            .map_err(db_err)
    }

    pub fn insert_dictionary(
        &self,
        name: String,
        priority: i32,
        built_in: bool,
        catalog_id: Option<String>,
    ) -> Result<i64, CoreError> {
        self.inner
            .insert_dictionary_with(&name, priority, built_in, catalog_id.as_deref())
            .map_err(db_err)
    }

    pub fn delete_dictionary(&self, dictionary_id: i64) -> Result<(), CoreError> {
        self.inner.delete_dictionary(dictionary_id).map_err(db_err)
    }

    pub fn delete_dictionary_by_name(&self, name: String) -> Result<(), CoreError> {
        self.inner.delete_dictionary_by_name(&name).map_err(db_err)
    }

    pub fn update_dictionary_name(
        &self,
        dictionary_id: i64,
        name: String,
    ) -> Result<(), CoreError> {
        self.inner
            .update_dictionary_name(dictionary_id, &name)
            .map_err(db_err)
    }

    pub fn update_dictionary_priority(
        &self,
        dictionary_id: i64,
        priority: i32,
    ) -> Result<(), CoreError> {
        self.inner
            .update_dictionary_priority(dictionary_id, priority)
            .map_err(db_err)
    }

    pub fn set_dictionary_enabled(
        &self,
        dictionary_id: i64,
        enabled: bool,
    ) -> Result<(), CoreError> {
        self.inner
            .set_dictionary_enabled(dictionary_id, enabled)
            .map_err(db_err)
    }

    pub fn set_dictionary_built_in(
        &self,
        dictionary_id: i64,
        built_in: bool,
    ) -> Result<(), CoreError> {
        self.inner
            .set_dictionary_built_in(dictionary_id, built_in)
            .map_err(db_err)
    }

    pub fn set_dictionary_gloss_indexed(
        &self,
        dictionary_id: i64,
        indexed: bool,
    ) -> Result<(), CoreError> {
        self.inner
            .set_dictionary_gloss_indexed(dictionary_id, indexed)
            .map_err(db_err)
    }

    pub fn has_built_in(&self) -> Result<bool, CoreError> {
        self.inner.has_built_in().map_err(db_err)
    }

    pub fn get_max_priority(&self) -> Result<Option<i32>, CoreError> {
        self.inner.get_max_priority().map_err(db_err)
    }

    pub fn entry_count(&self) -> Result<i64, CoreError> {
        self.inner.get_entry_count().map_err(db_err)
    }

    pub fn find_by_texts(&self, texts: Vec<String>) -> Result<Vec<DictionaryEntryRow>, CoreError> {
        self.inner
            .find_by_texts(&texts)
            .map(|rows| rows.into_iter().map(DictionaryEntryRow::from).collect())
            .map_err(db_err)
    }

    // ── Import / bundled / download verify ─────────────────────────────────

    /// Import a Yomitan ZIP already copied to a local path (Android copies the
    /// SAF stream to `cacheDir` first). `built_in` is stamped only after all
    /// banks land; `catalog_id` is provenance for catalog installs.
    pub fn import_zip(
        &self,
        path: String,
        built_in: bool,
        catalog_id: Option<String>,
        progress: Option<Arc<dyn ImportProgressCallback>>,
    ) -> Result<i64, CoreError> {
        let callback = progress.map(|cb| -> jpdict_core::data::importer::ImportProgressFn {
            Box::new(move |p: ImportProgress| {
                cb.on_progress(ImportProgressRecord::from(p));
            })
        });
        DictionaryImporter::new(&self.inner)
            .import_zip_with(
                &path,
                callback,
                ImportOptions {
                    built_in,
                    catalog_id,
                },
            )
            .map(|count| count as i64)
            .map_err(|error| CoreError::Import {
                reason: format!("{error:#}"),
            })
    }

    /// Install the bundled dictionaries found in `dictionaries_dir` (the
    /// host materialises the bundled zip files from `assets/dictionaries/` there). Never replaces a
    /// user-installed copy of the same family. Returns the number imported.
    pub fn ensure_bundled_dictionaries(
        &self,
        dictionaries_dir: String,
    ) -> Result<i64, CoreError> {
        jpdict_core::data::bundled::ensure_bundled_dictionaries(
            &self.inner,
            Path::new(&dictionaries_dir),
            jpdict_core::data::bundled::BUNDLED_DICTIONARIES,
        )
        .map(|count| count as i64)
        .map_err(|error| CoreError::Import {
            reason: format!("{error:#}"),
        })
    }

    // ── Lookup (JP→EN + manual + EN→JP gloss search) ────────────────────────

    /// Tap-path lookup with the per-kanji second pass, on a prepared window.
    pub fn lookup_term_with_kanji(
        &self,
        active_all_chars: Vec<String>,
        global_idx: i64,
        following_text: String,
        deinflector: Arc<Deinflector>,
    ) -> Result<Option<LookupOutcomeRecord>, CoreError> {
        let Ok(global_idx) = usize::try_from(global_idx) else {
            return Ok(None);
        };
        Ok(jpdict_core::lookup::lookup_term_with_kanji(
            &active_all_chars,
            global_idx,
            &following_text,
            &self.inner,
            deinflector.core_inner(),
        )
        .map(LookupOutcomeRecord::from))
    }

    /// Tap-path lookup without the per-kanji second pass.
    pub fn lookup_term(
        &self,
        active_all_chars: Vec<String>,
        global_idx: i64,
        following_text: String,
        deinflector: Arc<Deinflector>,
    ) -> Result<Option<LookupOutcomeRecord>, CoreError> {
        let Ok(global_idx) = usize::try_from(global_idx) else {
            return Ok(None);
        };
        Ok(jpdict_core::lookup::lookup_term(
            &active_all_chars,
            global_idx,
            &following_text,
            &self.inner,
            deinflector.core_inner(),
        )
        .map(LookupOutcomeRecord::from))
    }

    /// Run the worker lookup for an `OverlaySession::prepare_lookup` plan.
    pub fn lookup_for_session(
        &self,
        active_all_chars: Vec<String>,
        global_idx: i64,
        window: String,
        deinflector: Arc<Deinflector>,
    ) -> Result<Option<LookupOutcomeRecord>, CoreError> {
        self.lookup_term_with_kanji(active_all_chars, global_idx, window, deinflector)
    }

    /// Manual JP→EN lookup (the typed text becomes the 20-char window).
    pub fn lookup_text(
        &self,
        deinflector: Arc<Deinflector>,
        text: String,
    ) -> Result<Option<LookupOutcomeRecord>, CoreError> {
        Ok(
            jpdict_core::lookup::lookup_text(&self.inner, deinflector.core_inner(), &text)
                .map(LookupOutcomeRecord::from),
        )
    }

    /// Manual Japanese-mode lookup (romaji → kana fallbacks included).
    pub fn lookup_japanese_text(
        &self,
        deinflector: Arc<Deinflector>,
        text: String,
    ) -> Result<Option<LookupOutcomeRecord>, CoreError> {
        Ok(jpdict_core::lookup::lookup_japanese_text(
            &self.inner,
            deinflector.core_inner(),
            &text,
        )
        .map(LookupOutcomeRecord::from))
    }

    /// EN→JP gloss search; returns a JSON array of `FormattedEntry`.
    pub fn search_definitions(
        &self,
        query: String,
        limit: i64,
    ) -> Result<String, CoreError> {
        let limit = if limit > 0 {
            limit as usize
        } else {
            jpdict_core::data::gloss::RESULT_LIMIT
        };
        let entries = jpdict_core::lookup::search_definitions(&self.inner, &query, limit)
            .map_err(db_err)?;
        serde_json::to_string(&entries).map_err(|error| CoreError::InvalidInput {
            reason: error.to_string(),
        })
    }

    /// Manual EN→JP lookup with the standard result cap (JSON array of
    /// `FormattedEntry`).
    pub fn lookup_definition_text(&self, query: String) -> Result<String, CoreError> {
        let entries = jpdict_core::lookup::lookup_definition_text(&self.inner, &query)
            .map_err(db_err)?;
        serde_json::to_string(&entries).map_err(|error| CoreError::InvalidInput {
            reason: error.to_string(),
        })
    }

    // ── Gloss index ────────────────────────────────────────────────────────

    pub fn gloss_index_pending(&self) -> Result<bool, CoreError> {
        gloss::gloss_index_pending(&self.inner).map_err(db_err)
    }

    /// Build gloss rows for every dictionary still waiting. Progress fires at
    /// the start and end of the pass (the core builds dictionary by
    /// dictionary internally; returns the number of pending dictionaries).
    pub fn ensure_gloss_indexed(
        &self,
        progress: Option<Arc<dyn ImportProgressCallback>>,
    ) -> Result<i64, CoreError> {
        let pending = self
            .inner
            .dictionaries_pending_gloss_index()
            .map_err(db_err)?;
        let total = pending.len() as i64;
        if let Some(cb) = &progress {
            cb.on_progress(ImportProgressRecord {
                entries_imported: 0,
                banks_done: 0,
                banks_total: total,
                current_file: pending.first().map(|d| d.name.clone()).unwrap_or_default(),
            });
        }
        gloss::ensure_gloss_indexed(&self.inner).map_err(db_err)?;
        if let Some(cb) = &progress {
            cb.on_progress(ImportProgressRecord {
                entries_imported: 0,
                banks_done: total,
                banks_total: total,
                current_file: String::new(),
            });
        }
        Ok(total)
    }

    pub fn rebuild_gloss_index(&self) -> Result<(), CoreError> {
        gloss::rebuild_gloss_index(&self.inner).map_err(db_err)
    }

    // ── Bookmarks ──────────────────────────────────────────────────────────

    pub fn list_bookmarks(&self, newest_first: bool) -> Result<Vec<BookmarkRow>, CoreError> {
        let rows = bookmarks::list_bookmarks(&self.inner).map_err(db_err)?;
        let sorted = bookmarks::sort_bookmarks(&rows, newest_first);
        Ok(sorted.into_iter().map(BookmarkRow::from).collect())
    }

    pub fn toggle_bookmark(
        &self,
        candidate: BookmarkCandidateRecord,
    ) -> Result<bool, CoreError> {
        let candidate: jpdict_core::models::BookmarkCandidate = candidate.into();
        bookmarks::toggle_bookmark(&self.inner, &candidate).map_err(db_err)
    }

    pub fn is_bookmarked(
        &self,
        kanji: String,
        reading: String,
        dictionary_name: String,
    ) -> Result<bool, CoreError> {
        let key = jpdict_core::models::BookmarkKey {
            kanji,
            reading,
            dictionary_name,
        };
        bookmarks::is_bookmarked(&self.inner, &key).map_err(db_err)
    }

    pub fn remove_bookmark(
        &self,
        kanji: String,
        reading: String,
        dictionary_name: String,
    ) -> Result<bool, CoreError> {
        let key = jpdict_core::models::BookmarkKey {
            kanji,
            reading,
            dictionary_name,
        };
        bookmarks::remove_bookmark(&self.inner, &key).map_err(db_err)
    }

    pub fn bookmarks_csv(&self, newest_first: bool) -> Result<String, CoreError> {
        bookmarks::export_bookmarks_csv(&self.inner, newest_first).map_err(db_err)
    }
}

/// Verify an already-downloaded catalogue file against its pinned size and
/// SHA-256; deletes the file on mismatch. Free function so it needs no DB
/// handle (Android's HTTP transport stays on `HttpURLConnection`).
#[uniffi::export]
pub fn verify_file(
    path: String,
    expected_bytes: i64,
    expected_sha256: String,
) -> Result<(), CoreError> {
    if expected_bytes < 0 {
        return Err(CoreError::InvalidInput {
            reason: format!("negative expected byte count: {expected_bytes}"),
        });
    }
    jpdict_core::data::download::verify_file(
        Path::new(&path),
        expected_bytes as u64,
        &expected_sha256,
    )
    .map_err(|error| CoreError::Download {
        reason: format!("{error:#}"),
    })
}

#[uniffi::export]
pub fn bookmark_csv_file_name(epoch_millis: i64) -> String {
    bookmarks::bookmark_csv_file_name(epoch_millis)
}

#[uniffi::export]
pub fn bookmark_csv_timestamp(epoch_millis: i64) -> String {
    bookmarks::timestamp_utc(epoch_millis)
}

#[uniffi::export]
pub fn bookmark_csv_escape(field: String) -> String {
    bookmarks::escape_csv_field(&field)
}

#[uniffi::export]
pub fn bookmark_csv_render(rows: Vec<BookmarkRow>) -> String {
    let rows: Vec<Bookmark> = rows
        .into_iter()
        .map(|row| Bookmark {
            id: row.id,
            kanji: row.kanji,
            reading: row.reading,
            dictionary_name: row.dictionary_name,
            definitions_text: row.definitions_text,
            created_at: row.created_at,
        })
        .collect();
    bookmarks::bookmarks_csv(&rows)
}

// ---------------------------------------------------------------------------
// Shared settings
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct OcrTuningRecord {
    pub det_thresh: f32,
    pub det_unclip: f32,
    pub x_overlap: f32,
    pub rec_squish: f32,
    pub det_rotated: bool,
    pub box_placement_cap: bool,
    pub det_long_side: i32,
    pub crosshair_gap: f32,
}

impl From<OcrTuning> for OcrTuningRecord {
    fn from(tuning: OcrTuning) -> Self {
        Self {
            det_thresh: tuning.det_thresh,
            det_unclip: tuning.det_unclip,
            x_overlap: tuning.x_overlap,
            rec_squish: tuning.rec_squish,
            det_rotated: tuning.det_rotated,
            box_placement_cap: tuning.box_placement_cap,
            det_long_side: tuning.det_long_side,
            crosshair_gap: tuning.crosshair_gap,
        }
    }
}

impl From<OcrTuningRecord> for OcrTuning {
    fn from(record: OcrTuningRecord) -> Self {
        Self {
            det_thresh: record.det_thresh,
            det_unclip: record.det_unclip,
            x_overlap: record.x_overlap,
            rec_squish: record.rec_squish,
            det_rotated: record.det_rotated,
            box_placement_cap: record.box_placement_cap,
            det_long_side: record.det_long_side,
            crosshair_gap: record.crosshair_gap,
        }
    }
}

#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct GamepadSettingsRecord {
    pub layout_swap: bool,
    pub global_shortcut_enabled: bool,
    pub delay_ms: i32,
    pub rate_hz: i32,
}

impl From<GamepadSettings> for GamepadSettingsRecord {
    fn from(gamepad: GamepadSettings) -> Self {
        Self {
            layout_swap: gamepad.layout_swap,
            global_shortcut_enabled: gamepad.global_shortcut_enabled,
            delay_ms: gamepad.delay_ms,
            rate_hz: gamepad.rate_hz,
        }
    }
}

impl From<GamepadSettingsRecord> for GamepadSettings {
    fn from(record: GamepadSettingsRecord) -> Self {
        Self {
            layout_swap: record.layout_swap,
            global_shortcut_enabled: record.global_shortcut_enabled,
            delay_ms: record.delay_ms,
            rate_hz: record.rate_hz,
        }
    }
}

/// Full shared settings schema (mirrors `jpdict_core::app_settings::AppSettings`).
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct AppSettingsRecord {
    /// `"sans"` or `"serif"`.
    pub overlay_font: String,
    pub furigana_filter: bool,
    pub furigana_filter_camera: bool,
    pub pitch_accent: bool,
    pub first_run_complete: bool,
    pub show_overlay_diff_button: bool,
    pub double_tap_zoom: bool,
    pub blank_gaps: bool,
    pub overlay_screenshot_alpha: f32,
    pub screen_text_mode: String,
    pub manual_lookup_mode: String,
    pub ocr_tuning: OcrTuningRecord,
    pub gamepad: GamepadSettingsRecord,
}

impl From<AppSettings> for AppSettingsRecord {
    fn from(settings: AppSettings) -> Self {
        Self {
            overlay_font: settings.overlay_font.as_str().to_string(),
            furigana_filter: settings.furigana_filter,
            furigana_filter_camera: settings.furigana_filter_camera,
            pitch_accent: settings.pitch_accent,
            first_run_complete: settings.first_run_complete,
            show_overlay_diff_button: settings.show_overlay_diff_button,
            double_tap_zoom: settings.double_tap_zoom,
            blank_gaps: settings.blank_gaps,
            overlay_screenshot_alpha: settings.overlay_screenshot_alpha,
            screen_text_mode: settings.screen_text_mode,
            manual_lookup_mode: settings.manual_lookup_mode,
            ocr_tuning: settings.ocr_tuning.into(),
            gamepad: settings.gamepad.into(),
        }
    }
}

impl From<AppSettingsRecord> for AppSettings {
    fn from(record: AppSettingsRecord) -> Self {
        Self {
            overlay_font: FontFace::parse(&record.overlay_font),
            furigana_filter: record.furigana_filter,
            furigana_filter_camera: record.furigana_filter_camera,
            pitch_accent: record.pitch_accent,
            first_run_complete: record.first_run_complete,
            show_overlay_diff_button: record.show_overlay_diff_button,
            double_tap_zoom: record.double_tap_zoom,
            blank_gaps: record.blank_gaps,
            overlay_screenshot_alpha: record.overlay_screenshot_alpha,
            screen_text_mode: record.screen_text_mode,
            manual_lookup_mode: record.manual_lookup_mode,
            ocr_tuning: record.ocr_tuning.into(),
            gamepad: record.gamepad.into(),
        }
    }
}

#[uniffi::export]
pub fn app_settings_default() -> AppSettingsRecord {
    AppSettings::default().into()
}

/// Load `data_dir/settings.json`; a missing/corrupt file yields the defaults.
#[uniffi::export]
pub fn app_settings_load(data_dir: String) -> AppSettingsRecord {
    AppSettings::load(Path::new(&data_dir)).into()
}

/// Write `data_dir/settings.json` atomically (temp + rename).
#[uniffi::export]
pub fn app_settings_save(
    data_dir: String,
    settings: AppSettingsRecord,
) -> Result<(), CoreError> {
    let settings: AppSettings = settings.into();
    settings.save(Path::new(&data_dir)).map_err(|error| CoreError::Io {
        reason: error.to_string(),
    })
}

#[uniffi::export]
pub fn app_settings_to_json(settings: AppSettingsRecord) -> String {
    let settings: AppSettings = settings.into();
    serde_json::to_string_pretty(&settings).unwrap_or_else(|_| "{}".to_string())
}

#[uniffi::export]
pub fn app_settings_from_json(json: String) -> AppSettingsRecord {
    serde_json::from_str::<AppSettings>(&json)
        .unwrap_or_default()
        .into()
}

/// Raw settings file JSON (defaults serialized when the file is absent/corrupt).
#[uniffi::export]
pub fn app_settings_load_json(data_dir: String) -> String {
    app_settings_to_json(AppSettings::load(Path::new(&data_dir)).into())
}

/// Save raw settings JSON through the shared serde schema.
#[uniffi::export]
pub fn app_settings_save_json(data_dir: String, json: String) -> Result<(), CoreError> {
    let settings: AppSettings = serde_json::from_str(&json).unwrap_or_default();
    settings.save(Path::new(&data_dir)).map_err(|error| CoreError::Io {
        reason: error.to_string(),
    })
}

/// Normalize an overlay font face string to `"sans"` / `"serif"`.
#[uniffi::export]
pub fn overlay_font_face_normalize(raw: String) -> String {
    FontFace::parse(&raw).as_str().to_string()
}

/// Registered Rune/font family name for a face (`"sans"`/`"serif"` input).
#[uniffi::export]
pub fn overlay_font_family(face: String) -> String {
    FontFace::parse(&face).family_name().to_string()
}

/// Bundled asset file name for a face.
#[uniffi::export]
pub fn overlay_font_asset_name(face: String) -> String {
    FontFace::parse(&face).asset_name().to_string()
}

// ---------------------------------------------------------------------------
// Gamepad / double-tap / refit / rotation helpers
// ---------------------------------------------------------------------------

/// Abstract overlay action shared with the session state machine.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum OverlayGamepadAction {
    NavigateLeft,
    NavigateRight,
    NavigateUp,
    NavigateDown,
    Confirm,
    Back,
    ScrollUp,
    ScrollDown,
}

impl From<OverlayGamepadAction> for jpdict_core::models::GamepadAction {
    fn from(action: OverlayGamepadAction) -> Self {
        match action {
            OverlayGamepadAction::NavigateLeft => Self::NavigateLeft,
            OverlayGamepadAction::NavigateRight => Self::NavigateRight,
            OverlayGamepadAction::NavigateUp => Self::NavigateUp,
            OverlayGamepadAction::NavigateDown => Self::NavigateDown,
            OverlayGamepadAction::Confirm => Self::Confirm,
            OverlayGamepadAction::Back => Self::Back,
            OverlayGamepadAction::ScrollUp => Self::ScrollUp,
            OverlayGamepadAction::ScrollDown => Self::ScrollDown,
        }
    }
}

impl From<jpdict_core::models::GamepadAction> for OverlayGamepadAction {
    fn from(action: jpdict_core::models::GamepadAction) -> Self {
        match action {
            jpdict_core::models::GamepadAction::NavigateLeft => Self::NavigateLeft,
            jpdict_core::models::GamepadAction::NavigateRight => Self::NavigateRight,
            jpdict_core::models::GamepadAction::NavigateUp => Self::NavigateUp,
            jpdict_core::models::GamepadAction::NavigateDown => Self::NavigateDown,
            jpdict_core::models::GamepadAction::Confirm => Self::Confirm,
            jpdict_core::models::GamepadAction::Back => Self::Back,
            jpdict_core::models::GamepadAction::ScrollUp => Self::ScrollUp,
            jpdict_core::models::GamepadAction::ScrollDown => Self::ScrollDown,
        }
    }
}

/// Resolve an Android `KEYCODE_*` name (or short name) with the layout-swap
/// preference. `None` is the old `GamepadAction.NONE`.
#[uniffi::export]
pub fn gamepad_resolve_action(key_name: String, layout_swap: bool) -> Option<OverlayGamepadAction> {
    jpdict_core::overlay::gamepad::resolve_gamepad_action_name(&key_name, layout_swap)
        .map(OverlayGamepadAction::from)
}

#[uniffi::export]
pub fn gamepad_is_handled_key(key_name: String) -> bool {
    jpdict_core::overlay::gamepad::is_handled_key_name(&key_name)
}

/// Hold-to-repeat interval in milliseconds: `max(16, 1000 / rate)`.
#[uniffi::export]
pub fn gamepad_repeat_interval_ms(rate_hz: i32) -> i64 {
    jpdict_core::overlay::gamepad::repeat_interval_ms(rate_hz) as i64
}

#[uniffi::export]
pub fn gamepad_settings_repeat_interval_ms(gamepad: GamepadSettingsRecord) -> i64 {
    let settings: GamepadSettings = gamepad.into();
    settings.repeat_interval_ms() as i64
}

/// Navigation direction index for nav graph (`0=N, 1=S, 2=E, 3=W`).
#[uniffi::export]
pub fn gamepad_navigate_direction(action: OverlayGamepadAction) -> Option<i32> {
    jpdict_core::overlay::gamepad::navigate_direction(action.into()).map(|d| d as i32)
}

/// Alternatives grid navigation delta (`landscape` swaps the axis).
#[uniffi::export]
pub fn gamepad_alternatives_delta(action: OverlayGamepadAction, landscape: bool) -> i32 {
    jpdict_core::overlay::gamepad::alternatives_delta(action.into(), landscape)
}

#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct ZoomStateRecord {
    pub scale: f32,
    pub trans_x: f32,
    pub trans_y: f32,
}

impl From<jpdict_core::overlay::double_tap::ZoomState> for ZoomStateRecord {
    fn from(state: jpdict_core::overlay::double_tap::ZoomState) -> Self {
        Self {
            scale: state.scale,
            trans_x: state.trans_x,
            trans_y: state.trans_y,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct DoubleTapZoomConfigRecord {
    pub zoomed_scale: f32,
    pub min_scale: f32,
    pub rest_scale: f32,
    pub max_scale: f32,
    pub anim_duration_ms: i64,
    pub rest_threshold: f32,
}

#[uniffi::export]
pub fn double_tap_zoom_config() -> DoubleTapZoomConfigRecord {
    use jpdict_core::overlay::double_tap as dt;
    DoubleTapZoomConfigRecord {
        zoomed_scale: dt::ZOOMED_SCALE,
        min_scale: dt::MIN_SCALE,
        rest_scale: dt::REST_SCALE,
        max_scale: dt::MAX_SCALE,
        anim_duration_ms: dt::ANIM_DURATION_MS as i64,
        rest_threshold: dt::REST_THRESHOLD,
    }
}

#[uniffi::export]
pub fn double_tap_zoom_toggle(
    current_scale: f32,
    current_trans_x: f32,
    current_trans_y: f32,
    focus_x: f32,
    focus_y: f32,
) -> ZoomStateRecord {
    jpdict_core::overlay::double_tap::toggle(
        current_scale,
        current_trans_x,
        current_trans_y,
        focus_x,
        focus_y,
    )
    .into()
}

#[uniffi::export]
pub fn double_tap_zoom_toggle_to(
    current_scale: f32,
    current_trans_x: f32,
    current_trans_y: f32,
    focus_x: f32,
    focus_y: f32,
    zoomed_scale: f32,
) -> ZoomStateRecord {
    jpdict_core::overlay::double_tap::toggle_to(
        current_scale,
        current_trans_x,
        current_trans_y,
        focus_x,
        focus_y,
        zoomed_scale,
    )
    .into()
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct PlacementRecord {
    pub left: i32,
    pub top: i32,
    pub width: i32,
    pub height: i32,
}

impl From<jpdict_core::overlay::image_refit::Placement> for PlacementRecord {
    fn from(p: jpdict_core::overlay::image_refit::Placement) -> Self {
        Self {
            left: p.left,
            top: p.top,
            width: p.width,
            height: p.height,
        }
    }
}

impl From<PlacementRecord> for jpdict_core::overlay::image_refit::Placement {
    fn from(p: PlacementRecord) -> Self {
        Self {
            left: p.left,
            top: p.top,
            width: p.width,
            height: p.height,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, uniffi::Record)]
pub struct RefitRecord {
    pub scale_x: f32,
    pub scale_y: f32,
    pub offset_x: f32,
    pub offset_y: f32,
}

impl From<jpdict_core::overlay::image_refit::Refit> for RefitRecord {
    fn from(r: jpdict_core::overlay::image_refit::Refit) -> Self {
        Self {
            scale_x: r.scale_x,
            scale_y: r.scale_y,
            offset_x: r.offset_x,
            offset_y: r.offset_y,
        }
    }
}

impl From<RefitRecord> for jpdict_core::overlay::image_refit::Refit {
    fn from(r: RefitRecord) -> Self {
        Self {
            scale_x: r.scale_x,
            scale_y: r.scale_y,
            offset_x: r.offset_x,
            offset_y: r.offset_y,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct SizeRecord {
    pub width: i32,
    pub height: i32,
}

#[uniffi::export]
pub fn image_share_fit_sample_size(width: i32, height: i32, max_side: i32) -> i32 {
    jpdict_core::overlay::image_refit::ImageShareFit::sample_size(width, height, max_side)
}

#[uniffi::export]
pub fn image_share_fit_fit_center(
    src_w: i32,
    src_h: i32,
    target_w: i32,
    target_h: i32,
) -> PlacementRecord {
    jpdict_core::overlay::image_refit::ImageShareFit::fit_center(src_w, src_h, target_w, target_h)
        .into()
}

#[uniffi::export]
pub fn image_share_fit_refit(before: PlacementRecord, after: PlacementRecord) -> RefitRecord {
    let before = before.into();
    let after = after.into();
    jpdict_core::overlay::image_refit::ImageShareFit::refit(&before, &after).into()
}

#[uniffi::export]
pub fn image_refit_is_identity(refit: RefitRecord) -> bool {
    jpdict_core::overlay::image_refit::Refit::from(refit).is_identity()
}

#[uniffi::export]
pub fn image_rotation_turn(current_turns: i32, clockwise: bool) -> i32 {
    jpdict_core::overlay::image_refit::ImageRotation::turn(current_turns, clockwise)
}

#[uniffi::export]
pub fn image_rotation_degrees(turns: i32) -> f32 {
    jpdict_core::overlay::image_refit::ImageRotation::degrees(turns)
}

#[uniffi::export]
pub fn image_rotation_rotated_size(width: i32, height: i32, turns: i32) -> SizeRecord {
    let (width, height) =
        jpdict_core::overlay::image_refit::ImageRotation::rotated_size(width, height, turns);
    SizeRecord { width, height }
}

#[uniffi::export]
pub fn image_rotation_fit_rotated(
    src_w: i32,
    src_h: i32,
    target_w: i32,
    target_h: i32,
    turns: i32,
) -> PlacementRecord {
    jpdict_core::overlay::image_refit::ImageRotation::fit_rotated(
        src_w, src_h, target_w, target_h, turns,
    )
    .into()
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct ExifCorrectionRecord {
    pub rotation_degrees: i32,
    pub flip_horizontal: bool,
    pub flip_vertical: bool,
}

#[uniffi::export]
pub fn exif_orientation_correction(orientation: i32) -> ExifCorrectionRecord {
    let correction = jpdict_core::overlay::image_refit::ExifOrientation::correction(orientation);
    ExifCorrectionRecord {
        rotation_degrees: correction.rotation_degrees,
        flip_horizontal: correction.flip_horizontal,
        flip_vertical: correction.flip_vertical,
    }
}

// ---------------------------------------------------------------------------
// Copy / vertical text / manual lookup helpers
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct CopyTargetRecord {
    pub label: String,
    pub clip_label: String,
    pub value: String,
}

impl From<jpdict_core::overlay::copy_targets::CopyTarget> for CopyTargetRecord {
    fn from(target: jpdict_core::overlay::copy_targets::CopyTarget) -> Self {
        Self {
            label: target.label,
            clip_label: target.clip_label,
            value: target.value,
        }
    }
}

impl From<CopyTargetRecord> for jpdict_core::overlay::copy_targets::CopyTarget {
    fn from(target: CopyTargetRecord) -> Self {
        Self {
            label: target.label,
            clip_label: target.clip_label,
            value: target.value,
        }
    }
}

fn entries_from_json(entries_json: &str) -> Vec<jpdict_core::models::FormattedEntry> {
    serde_json::from_str(entries_json).unwrap_or_default()
}

#[uniffi::export]
pub fn copy_confirmation(value: String) -> String {
    jpdict_core::overlay::copy_targets::copied_confirmation(&value)
}

#[uniffi::export]
pub fn copy_targets_for_entries(
    surface_run: String,
    max_len: i64,
    entries_json: String,
) -> Vec<CopyTargetRecord> {
    let entries = entries_from_json(&entries_json);
    let max_len = usize::try_from(max_len.max(0)).unwrap_or(0);
    jpdict_core::overlay::copy_targets::targets(&surface_run, max_len, &entries)
        .into_iter()
        .map(CopyTargetRecord::from)
        .collect()
}

#[uniffi::export]
pub fn headword_target_for_entries(entries_json: String) -> Option<CopyTargetRecord> {
    let entries = entries_from_json(&entries_json);
    jpdict_core::overlay::copy_targets::headword_target(&entries).map(CopyTargetRecord::from)
}

#[uniffi::export]
pub fn neighbour_copy_menu_for_entries(
    surface_run: String,
    max_len: i64,
    character: String,
    entries_json: String,
) -> Vec<CopyTargetRecord> {
    let entries = entries_from_json(&entries_json);
    let max_len = usize::try_from(max_len.max(0)).unwrap_or(0);
    jpdict_core::overlay::copy_targets::neighbour_menu(&surface_run, max_len, &character, &entries)
        .into_iter()
        .map(CopyTargetRecord::from)
        .collect()
}

#[uniffi::export]
pub fn vertical_glyph(ch: i32) -> i32 {
    jpdict_core::overlay::glyph::vertical_glyph(char_from_codepoint(ch)) as i32
}

#[uniffi::export]
pub fn vertical_text(text: String) -> String {
    jpdict_core::overlay::glyph::vertical_text(&text)
}

#[uniffi::export]
pub fn chip_text(text: String, is_landscape: bool) -> String {
    jpdict_core::overlay::glyph::chip_text(&text, is_landscape)
}

#[uniffi::export]
pub fn is_half_width_char(ch: i32) -> bool {
    jpdict_core::overlay::glyph::is_halfwidth(char_from_codepoint(ch))
}

#[uniffi::export]
pub fn manual_lookup_input_scope(text: String) -> String {
    jpdict_core::manual_lookup::input_scope(&text)
}

#[uniffi::export]
pub fn manual_lookup_has_japanese(text: String) -> bool {
    jpdict_core::manual_lookup::has_japanese(&text)
}

#[uniffi::export]
pub fn manual_lookup_primary_query(text: String) -> Option<String> {
    jpdict_core::manual_lookup::primary_query(&text)
}

#[uniffi::export]
pub fn manual_lookup_katakana_fallbacks(primary: String) -> Vec<String> {
    jpdict_core::manual_lookup::katakana_fallbacks(&primary)
}

// ---------------------------------------------------------------------------
// ScreenText (#106) pure layout / routing / ink profile
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct ScreenTextNodeRecord {
    pub text: String,
    pub rect: BoundingBox,
}

impl From<ScreenTextNodeRecord> for ScreenTextNode {
    fn from(node: ScreenTextNodeRecord) -> Self {
        ScreenTextNode {
            text: node.text,
            rect: from_bbox(&node.rect),
        }
    }
}

#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct ScreenTextBoxRecord {
    pub rect: BoundingBox,
    pub quad: Option<RotatedGeometryQuad>,
}

impl From<ScreenTextBoxRecord> for ScreenTextBox {
    fn from(box_: ScreenTextBoxRecord) -> Self {
        ScreenTextBox {
            rect: from_bbox(&box_.rect),
            quad: box_.quad.as_ref().map(to_core_box),
        }
    }
}

impl From<&ScreenTextBox> for ScreenTextBoxRecord {
    fn from(box_: &ScreenTextBox) -> Self {
        Self {
            rect: to_bbox(&box_.rect),
            quad: box_.quad.as_ref().map(from_core_box),
        }
    }
}

/// Index pair for UniFFI (no maps cross).
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct IndexPairRecord {
    pub first: i64,
    pub second: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct ScreenTextRoutingRecord {
    /// Box index -> node index (for each box the tree pays for).
    pub node_paid: Vec<IndexPairRecord>,
    /// Node indices no box covered.
    pub recovered: Vec<i64>,
    /// Box indices still routed to OCR.
    pub recognise: Vec<i64>,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct NodeRowsRecord {
    pub node_idx: i64,
    pub box_indices: Vec<i64>,
}

#[derive(Clone, Debug, Default, PartialEq, uniffi::Record)]
pub struct ScreenTextRouteResultRecord {
    pub boxes: Vec<ScreenTextBoxRecord>,
    pub recognise: Vec<i64>,
    /// Augmented page box index -> caller's node index.
    pub node_at: Vec<IndexPairRecord>,
    pub detected: i64,
    pub node_paid: i64,
    pub recovered: i64,
    pub rows_by_node: Vec<NodeRowsRecord>,
    pub elided: i64,
}

/// Exclusive character range `[start, end_exclusive)` into the node's text
/// (Kotlin's `IntRange` is inclusive: pass `end_exclusive = last + 1`).
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct ScreenTextLineRangeRecord {
    pub start: i64,
    pub end_exclusive: i64,
}

fn ranges_from_records(
    ranges: Option<Vec<ScreenTextLineRangeRecord>>,
) -> Option<Vec<std::ops::Range<usize>>> {
    ranges.map(|rows| {
        rows.into_iter()
            .map(|row| {
                let start = usize::try_from(row.start.max(0)).unwrap_or(0);
                let end = usize::try_from(row.end_exclusive.max(0)).unwrap_or(0).max(start);
                start..end
            })
            .collect()
    })
}

/// Host font measurement seam for ScreenText layout: the Android host
/// measures with its typeface (`Paint`) and passes the values in.
#[uniffi::export(with_foreign)]
pub trait ScreenTextMeasurer: Send + Sync {
    /// Advance of `ch` (code point) in pixels at the current layout size.
    fn advance_of(&self, ch: i32) -> f32;
    /// Measured ink height of `text` in pixels at the current layout size.
    fn ink_height_of(&self, text: String) -> f32;
}

/// Host ink-sample guard for recovered tree nodes (Android samples the
/// screenshot at the node's rect).
#[uniffi::export(with_foreign)]
pub trait ScreenTextInkSampler: Send + Sync {
    fn has_ink(&self, node_rect: BoundingBox) -> bool;
}

#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct LargerRunRecord {
    pub start: i64,
    pub end_exclusive: i64,
    pub scale: f32,
}

#[uniffi::export]
pub fn screen_text_is_full_width(ch: i32) -> bool {
    ScreenTextPlan::is_full_width(char_from_codepoint(ch))
}

#[uniffi::export]
pub fn screen_text_plan(
    boxes: Vec<BoundingBox>,
    nodes: Vec<ScreenTextNodeRecord>,
    window: BoundingBox,
) -> ScreenTextRoutingRecord {
    let core_boxes: Vec<_> = boxes.iter().map(from_bbox).collect();
    let core_nodes: Vec<_> = nodes.into_iter().map(ScreenTextNode::from).collect();
    let routing = ScreenTextPlan::plan(&core_boxes, &core_nodes, &from_bbox(&window));
    ScreenTextRoutingRecord {
        node_paid: routing
            .node_paid
            .into_iter()
            .map(|(box_idx, node_idx)| IndexPairRecord {
                first: box_idx as i64,
                second: node_idx as i64,
            })
            .collect(),
        recovered: routing.recovered.into_iter().map(|i| i as i64).collect(),
        recognise: routing.recognise.into_iter().map(|i| i as i64).collect(),
    }
}

#[uniffi::export]
pub fn screen_text_visual_rows(
    node_rect: BoundingBox,
    line_boxes: Vec<BoundingBox>,
) -> Vec<BoundingBox> {
    let rows: Vec<_> = line_boxes.iter().map(from_bbox).collect();
    ScreenTextPlan::visual_rows(&from_bbox(&node_rect), &rows)
        .iter()
        .map(to_bbox)
        .collect()
}

#[uniffi::export]
pub fn screen_text_text_rows(
    node_rect: BoundingBox,
    line_boxes: Vec<BoundingBox>,
) -> Vec<BoundingBox> {
    let rows: Vec<_> = line_boxes.iter().map(from_bbox).collect();
    ScreenTextPlan::text_rows(&from_bbox(&node_rect), &rows)
        .iter()
        .map(to_bbox)
        .collect()
}

/// Extent-model char boxes with no whitespace gaps (mobile `ScreenTextPlan.charBoxes`).
#[uniffi::export]
pub fn screen_text_char_boxes(
    text: String,
    node_rect: BoundingBox,
    line_boxes: Vec<BoundingBox>,
) -> Vec<BoundingBox> {
    let rows: Vec<_> = line_boxes.iter().map(from_bbox).collect();
    ScreenTextPlan::char_boxes(&text, &from_bbox(&node_rect), &rows)
        .iter()
        .map(to_bbox)
        .collect()
}

/// Positional char boxes (`None` for whitespace), optionally measured with the
/// host font and platform line ranges.
#[uniffi::export]
#[allow(clippy::too_many_arguments)]
pub fn screen_text_char_boxes_at(
    text: String,
    node_rect: BoundingBox,
    line_boxes: Vec<BoundingBox>,
    measurer: Option<Arc<dyn ScreenTextMeasurer>>,
    line_ranges: Option<Vec<ScreenTextLineRangeRecord>>,
    char_scales: Option<Vec<f32>>,
) -> Vec<Option<BoundingBox>> {
    let rows: Vec<_> = line_boxes.iter().map(from_bbox).collect();
    let ranges = ranges_from_records(line_ranges);
    let advance_closure = |ch: char| measurer.as_ref().map(|m| m.advance_of(ch as i32));
    let ink_closure = |s: &str| measurer.as_ref().map(|m| m.ink_height_of(s.to_string()));
    let advance_ref: Option<&dyn Fn(char) -> f32> = if measurer.is_some() {
        Some(&|ch: char| advance_closure(ch).unwrap_or(0.0))
    } else {
        None
    };
    let ink_ref: Option<&dyn Fn(&str) -> f32> = if measurer.is_some() {
        Some(&|s: &str| ink_closure(s).unwrap_or(0.0))
    } else {
        None
    };
    ScreenTextPlan::char_boxes_at_full(
        &text,
        &from_bbox(&node_rect),
        &rows,
        None,
        advance_ref,
        ranges.as_deref(),
        ink_ref,
        char_scales.as_deref(),
    )
    .into_iter()
    .map(|box_| box_.as_ref().map(to_bbox))
    .collect()
}

/// Filled positional char boxes for a node-backed `LineResult`: every
/// whitespace character gets a zero-width box on its neighbour's edge
/// (`ScreenTextRoute.charBoxes`).
#[uniffi::export]
#[allow(clippy::too_many_arguments)]
pub fn screen_text_route_char_boxes(
    text: String,
    node_rect: BoundingBox,
    boxes: Vec<BoundingBox>,
    measurer: Option<Arc<dyn ScreenTextMeasurer>>,
    line_ranges: Option<Vec<ScreenTextLineRangeRecord>>,
    char_scales: Option<Vec<f32>>,
) -> Vec<BoundingBox> {
    let rows: Vec<_> = boxes.iter().map(from_bbox).collect();
    let ranges = ranges_from_records(line_ranges);
    let advance = |ch: char| {
        measurer
            .as_ref()
            .map(|m| m.advance_of(ch as i32))
            .unwrap_or(0.0)
    };
    let ink = |s: &str| {
        measurer
            .as_ref()
            .map(|m| m.ink_height_of(s.to_string()))
            .unwrap_or(0.0)
    };
    let advance_ref: Option<&dyn Fn(char) -> f32> = measurer.as_ref().map(|_| &advance as &dyn Fn(char) -> f32);
    let ink_ref: Option<&dyn Fn(&str) -> f32> = measurer.as_ref().map(|_| &ink as &dyn Fn(&str) -> f32);
    ScreenTextRoute::char_boxes(
        &text,
        &from_bbox(&node_rect),
        &rows,
        None,
        advance_ref,
        ranges.as_deref(),
        ink_ref,
        char_scales.as_deref(),
    )
    .iter()
    .map(to_bbox)
    .collect()
}

/// Route one capture (mobile `ScreenTextRoute.route`). Vertical/fullwidth
/// rules are the shared defaults; `ink_sampler` guards recovered nodes.
#[uniffi::export]
pub fn screen_text_route(
    boxes: Vec<ScreenTextBoxRecord>,
    nodes: Vec<ScreenTextNodeRecord>,
    window: BoundingBox,
    recognise_boxes: bool,
    ink_sampler: Arc<dyn ScreenTextInkSampler>,
) -> ScreenTextRouteResultRecord {
    let core_boxes: Vec<ScreenTextBox> = boxes.into_iter().map(ScreenTextBox::from).collect();
    let core_nodes: Vec<ScreenTextNode> = nodes.into_iter().map(ScreenTextNode::from).collect();
    let result = ScreenTextRoute::route(
        &core_boxes,
        &core_nodes,
        &from_bbox(&window),
        recognise_boxes,
        screen_text::is_vertical_box,
        |node| ink_sampler.has_ink(to_bbox(&node.rect)),
        ScreenTextPlan::is_full_width,
    );
    ScreenTextRouteResultRecord {
        boxes: result.boxes.iter().map(ScreenTextBoxRecord::from).collect(),
        recognise: result.recognise.into_iter().map(|i| i as i64).collect(),
        node_at: result
            .node_at
            .into_iter()
            .map(|(box_idx, node_idx)| IndexPairRecord {
                first: box_idx as i64,
                second: node_idx as i64,
            })
            .collect(),
        detected: result.detected as i64,
        node_paid: result.node_paid as i64,
        recovered: result.recovered as i64,
        rows_by_node: result
            .rows_by_node
            .into_iter()
            .map(|(node_idx, box_indices)| NodeRowsRecord {
                node_idx: node_idx as i64,
                box_indices: box_indices.into_iter().map(|i| i as i64).collect(),
            })
            .collect(),
        elided: result.elided as i64,
    }
}

#[uniffi::export]
pub fn screen_text_measured_scale(
    text: String,
    rows: Vec<BoundingBox>,
    measurer: Arc<dyn ScreenTextMeasurer>,
    line_ranges: Option<Vec<ScreenTextLineRangeRecord>>,
) -> f32 {
    let core_rows: Vec<_> = rows.iter().map(from_bbox).collect();
    let ranges = ranges_from_records(line_ranges);
    let advance = |ch: char| measurer.advance_of(ch as i32);
    let ink = |s: &str| measurer.ink_height_of(s.to_string());
    ScreenTextPlan::measured_scale(
        &text,
        &core_rows,
        &advance,
        ranges.as_deref(),
        Some(&ink),
    )
}

#[uniffi::export]
pub fn screen_text_ink_height_fit(
    text: String,
    rows: Vec<BoundingBox>,
    measurer: Arc<dyn ScreenTextMeasurer>,
) -> f32 {
    let core_rows: Vec<_> = rows.iter().map(from_bbox).collect();
    let ink = |s: &str| measurer.ink_height_of(s.to_string());
    ScreenTextPlan::ink_height_fit(&text, &core_rows, &ink)
}

#[uniffi::export]
pub fn screen_text_visible_prefix(
    text: String,
    node_rect: BoundingBox,
    line_boxes: Vec<BoundingBox>,
) -> String {
    let rows: Vec<_> = line_boxes.iter().map(from_bbox).collect();
    ScreenTextPlan::visible_prefix(
        &text,
        &from_bbox(&node_rect),
        &rows,
        &ScreenTextPlan::is_full_width,
    )
}

#[uniffi::export]
pub fn screen_text_fits(
    text: String,
    node_rect: BoundingBox,
    line_boxes: Vec<BoundingBox>,
) -> bool {
    let rows: Vec<_> = line_boxes.iter().map(from_bbox).collect();
    ScreenTextPlan::fits_default(&text, &from_bbox(&node_rect), &rows)
}

#[uniffi::export]
pub fn screen_text_overlap_share(box_: BoundingBox, rect: BoundingBox) -> f32 {
    ScreenTextPlan::overlap_share(&from_bbox(&box_), &from_bbox(&rect))
}

#[uniffi::export]
pub fn screen_text_well_formed(text: String) -> String {
    ScreenTextPlan::well_formed(&text)
}

#[uniffi::export]
pub fn screen_text_ink_has_ink(luminances: Vec<i32>) -> bool {
    ScreenTextInk::has_ink(&luminances)
}

#[uniffi::export]
pub fn screen_text_ink_constants() -> ScreenTextInkConstantsRecord {
    ScreenTextInkConstantsRecord {
        columns: ScreenTextInk::COLUMNS as i32,
        rows: ScreenTextInk::ROWS as i32,
        spread_min: ScreenTextInk::SPREAD_MIN,
        dark_floor: ScreenTextInk::DARK_FLOOR,
        baseline_mode_bucket: ScreenTextInkProfile::BASELINE_MODE_BUCKET,
        grow_ratio: ScreenTextInkProfile::GROW_RATIO,
        run_min_chars: ScreenTextInkProfile::RUN_MIN_CHARS as i32,
        span_trim: ScreenTextInkProfile::SPAN_TRIM,
        max_scale: ScreenTextInkProfile::MAX_SCALE,
    }
}

#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct ScreenTextInkConstantsRecord {
    pub columns: i32,
    pub rows: i32,
    pub spread_min: i32,
    pub dark_floor: i32,
    pub baseline_mode_bucket: f32,
    pub grow_ratio: f32,
    pub run_min_chars: i32,
    pub span_trim: f32,
    pub max_scale: f32,
}

#[uniffi::export]
pub fn screen_text_ink_larger_runs(
    profile: Vec<i32>,
    text: String,
    measurer: Arc<dyn ScreenTextMeasurer>,
    row_height: i32,
) -> Vec<LargerRunRecord> {
    let advance = |ch: char| measurer.advance_of(ch as i32);
    ScreenTextInkProfile::larger_runs(&profile, &text, &advance, row_height)
        .into_iter()
        .map(|run| LargerRunRecord {
            start: run.start as i64,
            end_exclusive: run.end_exclusive as i64,
            scale: run.scale,
        })
        .collect()
}

#[uniffi::export]
pub fn screen_text_ink_scales(
    profile: Vec<i32>,
    text: String,
    measurer: Arc<dyn ScreenTextMeasurer>,
    row_height: i32,
) -> Vec<f32> {
    let advance = |ch: char| measurer.advance_of(ch as i32);
    ScreenTextInkProfile::scales(&profile, &text, &advance, row_height)
}

// Keep `CoreSource` referenced so future source mapping can be added without
// an unused import warning in builds that don't touch suggestions.
#[allow(dead_code)]
fn suggestion_source_from_core(source: CoreSource) -> SuggestionSource {
    match source {
        CoreSource::Head => SuggestionSource::Head,
        CoreSource::Components => SuggestionSource::Components,
        CoreSource::Variant => SuggestionSource::Variant,
        CoreSource::Lm => SuggestionSource::Lm,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    struct Collector(Mutex<Vec<ImportProgressRecord>>);

    impl ImportProgressCallback for Collector {
        fn on_progress(&self, progress: ImportProgressRecord) {
            self.0.lock().unwrap().push(progress);
        }
    }

    fn temp_dir(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "ijd_nav_shared_test_{}_{name}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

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

    fn stored_zip(files: &[(&str, &str)]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut central = Vec::new();
        for (name, content) in files {
            let offset = out.len() as u32;
            let name_bytes = name.as_bytes();
            let data = content.as_bytes();
            let crc = crc32(data);
            out.extend_from_slice(&0x0403_4b50u32.to_le_bytes());
            out.extend_from_slice(&20u16.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&crc.to_le_bytes());
            out.extend_from_slice(&(data.len() as u32).to_le_bytes());
            out.extend_from_slice(&(data.len() as u32).to_le_bytes());
            out.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(name_bytes);
            out.extend_from_slice(data);

            central.extend_from_slice(&0x0201_4b50u32.to_le_bytes());
            central.extend_from_slice(&20u16.to_le_bytes());
            central.extend_from_slice(&20u16.to_le_bytes());
            central.extend_from_slice(&0u16.to_le_bytes());
            central.extend_from_slice(&0u16.to_le_bytes());
            central.extend_from_slice(&0u16.to_le_bytes());
            central.extend_from_slice(&0u16.to_le_bytes());
            central.extend_from_slice(&crc.to_le_bytes());
            central.extend_from_slice(&(data.len() as u32).to_le_bytes());
            central.extend_from_slice(&(data.len() as u32).to_le_bytes());
            central.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
            central.extend_from_slice(&0u16.to_le_bytes());
            central.extend_from_slice(&0u16.to_le_bytes());
            central.extend_from_slice(&0u16.to_le_bytes());
            central.extend_from_slice(&0u16.to_le_bytes());
            central.extend_from_slice(&0u32.to_le_bytes());
            central.extend_from_slice(&offset.to_le_bytes());
            central.extend_from_slice(name_bytes);
        }
        let cd_offset = out.len() as u32;
        let cd_size = central.len() as u32;
        out.extend_from_slice(&central);
        out.extend_from_slice(&0x0605_4b50u32.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&(files.len() as u16).to_le_bytes());
        out.extend_from_slice(&(files.len() as u16).to_le_bytes());
        out.extend_from_slice(&cd_size.to_le_bytes());
        out.extend_from_slice(&cd_offset.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out
    }

    fn test_db_with_word(dir: &std::path::Path) -> Arc<DictionaryHandle> {
        let zip_path = dir.join("testdict.zip");
        std::fs::write(
            &zip_path,
            stored_zip(&[
                ("index.json", r#"{"title":"TestDict"}"#),
                (
                    "term_bank_1.json",
                    r#"[["食べる","たべる","","",0,["to eat"],1,""]]"#,
                ),
            ]),
        )
        .unwrap();
        let db = DictionaryHandle::open(dir.join("dict.sqlite").to_string_lossy().to_string())
            .expect("open db");
        let collector = Arc::new(Collector(Mutex::new(Vec::new())));
        let progress: Arc<dyn ImportProgressCallback> = collector.clone();
        let count = db
            .import_zip(zip_path.to_string_lossy().to_string(), false, None, Some(progress))
            .expect("import zip");
        assert_eq!(count, 1);
        assert!(!collector.0.lock().unwrap().is_empty());
        db
    }

    #[test]
    fn dictionary_handle_imports_looks_up_and_searches() {
        let dir = temp_dir("db");
        let db = test_db_with_word(&dir);
        let dicts = db.all_dictionaries().unwrap();
        assert_eq!(dicts.len(), 1);
        assert_eq!(dicts[0].name, "TestDict");
        assert!(dicts[0].gloss_indexed);

        let deinflector = crate::deinflector::Deinflector::empty();
        let outcome = db
            .lookup_text(deinflector.clone(), "食べる".to_string())
            .unwrap()
            .expect("match");
        assert!(outcome.matches_json.contains("食べる"));
        let entries: Vec<jpdict_core::models::FormattedEntry> =
            serde_json::from_str(&outcome.matches_json).unwrap();
        assert_eq!(entries[0].term, "食べる");

        // Gloss search (EN -> JP) works on the same database.
        let gloss = db.search_definitions("eat".to_string(), 10).unwrap();
        assert!(gloss.contains("食べる"));
        assert!(!db.gloss_index_pending().unwrap());
        assert!(db.ensure_gloss_indexed(None).unwrap() == 0);

        // Dictionary manager mutations.
        db.set_dictionary_enabled(dicts[0].id, false).unwrap();
        assert!(db
            .lookup_text(deinflector, "食べる".to_string())
            .unwrap()
            .is_none());
        db.delete_dictionary(dicts[0].id).unwrap();
        assert_eq!(db.entry_count().unwrap(), 0);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn bookmarks_round_trip_and_export_csv() {
        let dir = temp_dir("bookmarks");
        let db = test_db_with_word(&dir);
        assert!(!db
            .is_bookmarked("食べる".into(), "たべる".into(), "TestDict".into())
            .unwrap());
        let saved = db
            .toggle_bookmark(BookmarkCandidateRecord {
                kanji: "食べる".into(),
                reading: "たべる".into(),
                dictionary_name: "TestDict".into(),
                definitions_text: "to eat".into(),
            })
            .unwrap();
        assert!(saved);
        assert!(db
            .is_bookmarked("食べる".into(), "たべる".into(), "TestDict".into())
            .unwrap());
        let rows = db.list_bookmarks(false).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].kanji, "食べる");
        let csv = db.bookmarks_csv(false).unwrap();
        assert!(csv.starts_with("kanji,reading,dictionary,definitions,added_at\n"));
        assert!(csv.contains("食べる,たべる,TestDict,to eat,"));
        assert!(db
            .remove_bookmark("食べる".into(), "たべる".into(), "TestDict".into())
            .unwrap());
        assert!(db.list_bookmarks(false).unwrap().is_empty());
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn settings_records_round_trip_all_fields() {
        let dir = temp_dir("settings");
        let defaults = app_settings_default();
        assert_eq!(defaults.overlay_font, "sans");
        assert!(!defaults.pitch_accent);
        assert!(defaults.blank_gaps);
        assert_eq!(defaults.overlay_screenshot_alpha, 0.7);
        assert_eq!(defaults.gamepad.rate_hz, 20);
        assert_eq!(defaults.ocr_tuning.det_long_side, 960);
        assert_eq!(app_settings_load(dir.to_string_lossy().to_string()), defaults);

        let mut settings = defaults.clone();
        settings.overlay_font = "serif".into();
        settings.pitch_accent = true;
        settings.furigana_filter_camera = true;
        settings.double_tap_zoom = true;
        settings.screen_text_mode = "auto".into();
        settings.ocr_tuning.det_thresh = 0.4;
        settings.gamepad.layout_swap = true;
        settings.gamepad.rate_hz = 30;
        app_settings_save(dir.to_string_lossy().to_string(), settings.clone()).unwrap();
        let loaded = app_settings_load(dir.to_string_lossy().to_string());
        assert_eq!(loaded, settings);
        assert_eq!(loaded.overlay_font, "serif");
        assert_eq!(loaded.ocr_tuning.det_thresh, 0.4);
        assert_eq!(loaded.gamepad.rate_hz, 30);

        let json = app_settings_to_json(settings.clone());
        assert_eq!(app_settings_from_json(json), settings);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn helper_exports_match_mobile_rules() {
        assert_eq!(overlay_font_face_normalize("serif".into()), "serif");
        assert_eq!(overlay_font_face_normalize("comic".into()), "sans");
        assert_eq!(overlay_font_family("serif".into()), "Noto Serif JP");
        assert_eq!(overlay_font_asset_name("sans".into()), "NotoSansJP-Regular.ttf");

        assert_eq!(
            gamepad_resolve_action("KEYCODE_BUTTON_A".into(), false),
            Some(OverlayGamepadAction::Confirm)
        );
        assert_eq!(
            gamepad_resolve_action("KEYCODE_BUTTON_A".into(), true),
            Some(OverlayGamepadAction::Back)
        );
        assert!(gamepad_is_handled_key("KEYCODE_DPAD_LEFT".into()));
        assert_eq!(gamepad_repeat_interval_ms(20), 50);
        assert_eq!(gamepad_alternatives_delta(OverlayGamepadAction::NavigateDown, true), 1);
        assert_eq!(gamepad_navigate_direction(OverlayGamepadAction::NavigateLeft), Some(3));

        let zoomed = double_tap_zoom_toggle(1.0, 0.0, 0.0, 100.0, 200.0);
        assert_eq!(zoomed.scale, 2.5);
        assert!((100.0 - (100.0 * zoomed.scale + zoomed.trans_x)).abs() < 1e-3);
        assert_eq!(double_tap_zoom_toggle(2.5, 10.0, 20.0, 1.0, 2.0).scale, 1.0);
        let zero = double_tap_zoom_config();
        assert_eq!(zero.min_scale, 0.5);
        assert_eq!(zero.max_scale, 5.0);

        let before = PlacementRecord { left: 10, top: 20, width: 100, height: 200 };
        let after = PlacementRecord { left: 0, top: 0, width: 200, height: 400 };
        let refit = image_share_fit_refit(before, after);
        assert_eq!(refit.scale_x, 2.0);
        assert_eq!(refit.offset_x, -20.0);
        assert!(!image_refit_is_identity(refit));
        assert_eq!(image_share_fit_sample_size(4000, 1000, 1000), 4);
        assert_eq!(image_rotation_turn(0, true), 1);
        assert_eq!(image_rotation_degrees(1), 90.0);
        assert_eq!(image_rotation_rotated_size(100, 50, 1).width, 50);
        let exif = exif_orientation_correction(6);
        assert_eq!(exif.rotation_degrees, 90);

        assert_eq!(vertical_text("ー".into()).is_empty(), false);
        assert_ne!(vertical_glyph('ー' as i32), 'ー' as i32);
        assert_eq!(chip_text("あ".into(), false), "あ");
        assert!(is_half_width_char('a' as i32));
        assert_eq!(copy_confirmation("食べる".into()), "食べる copied");

        let entries_json = r#"[{"term":"食べる","reading_groups":[],"deinflection":null,"dictionary_name":null,"bookmark":null,"bookmark_saved":false}]"#;
        let targets = copy_targets_for_entries("食べた".into(), 2, entries_json.into());
        assert_eq!(targets.len(), 2);
        assert_eq!(targets[0].value, "食べ");
        assert_eq!(targets[1].value, "食べる");
        let menu = neighbour_copy_menu_for_entries(
            "食べた".into(),
            2,
            "食".into(),
            entries_json.into(),
        );
        assert_eq!(
            menu.iter().map(|t| t.label.as_str()).collect::<Vec<_>>(),
            vec!["Copy highlight", "Copy character", "Copy word"]
        );
        assert_eq!(headword_target_for_entries(entries_json.into()).unwrap().value, "食べる");
    }

    #[test]
    fn screen_text_exports_route_and_lay_out() {
        assert!(screen_text_is_full_width('あ' as i32));
        assert!(!screen_text_is_full_width('a' as i32));

        let node = ScreenTextNodeRecord {
            text: "食べる".into(),
            rect: BoundingBox { x: 10, y: 10, w: 90, h: 30 },
        };
        let boxes = vec![BoundingBox { x: 10, y: 10, w: 90, h: 30 }];
        let window = BoundingBox { x: 0, y: 0, w: 200, h: 200 };
        struct Ink(bool);
        impl ScreenTextInkSampler for Ink {
            fn has_ink(&self, _node_rect: BoundingBox) -> bool {
                self.0
            }
        }
        let routed = screen_text_route(
            vec![ScreenTextBoxRecord {
                rect: boxes[0].clone(),
                quad: None,
            }],
            vec![node.clone()],
            window.clone(),
            true,
            Arc::new(Ink(true)),
        );
        assert_eq!(routed.detected, 1);
        assert_eq!(routed.node_paid, 1);
        assert_eq!(routed.recovered, 0);
        assert_eq!(routed.recognise.len(), 0);
        assert_eq!(routed.node_at.len(), 1);
        assert_eq!(routed.rows_by_node.len(), 1);

        // A node with no covering box is recovered when ink says it is drawn.
        let routed = screen_text_route(
            vec![],
            vec![node.clone()],
            window.clone(),
            true,
            Arc::new(Ink(true)),
        );
        assert_eq!(routed.recovered, 1);
        assert_eq!(routed.boxes.len(), 1);
        assert_eq!(routed.recognise.len(), 0);

        let plan = screen_text_plan(
            vec![boxes[0].clone()],
            vec![node.clone()],
            window,
        );
        assert_eq!(plan.node_paid.len(), 1);
        assert_eq!(plan.recognise.len(), 0);

        let fallback = screen_text_char_boxes(
            "食べる".into(),
            node.rect.clone(),
            vec![boxes[0].clone()],
        );
        assert_eq!(fallback.len(), 3);

        struct Measure;
        impl ScreenTextMeasurer for Measure {
            fn advance_of(&self, ch: i32) -> f32 {
                if (ch as u32) <= 0x7F { 10.0 } else { 20.0 }
            }
            fn ink_height_of(&self, _text: String) -> f32 {
                24.0
            }
        }
        let filled = screen_text_route_char_boxes(
            "食 べ".into(),
            node.rect.clone(),
            vec![boxes[0].clone()],
            Some(Arc::new(Measure)),
            None,
            None,
        );
        // Whitespace is filled with a zero-width placeholder box.
        assert_eq!(filled.len(), 3);
        assert_eq!(filled[1].w, 0);

        assert!(screen_text_ink_has_ink(vec![0, 255]));
        assert!(!screen_text_ink_has_ink(vec![128, 130]));
        let larger = screen_text_ink_larger_runs(
            vec![10; 60],
            "あいう".into(),
            Arc::new(Measure),
            40,
        );
        assert!(larger.is_empty());
    }
}
