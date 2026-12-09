//! Phone notifications → money records.
//!
//! The phone reads its bank, card and pay notifications into an inbox file
//! (`@@` records, see `rusidian_core::phone`):
//!
//! - on the computer, a phone paired for Bluetooth sync hands its new
//!   records over at each sync (`bt_sync.rs`); they are kept in this
//!   computer's app data folder, one inbox per vault, and written into the
//!   vault right away;
//! - on a phone that is not paired with a computer, the app reads its own
//!   inbox while open (a paired phone leaves this to the computer, so a
//!   record is never written on both sides).
//!
//! What was handled, and the setup, stay on the device (app config folder),
//! never in the vault.

use crate::{all_finance, append_to_note, current, load_settings, parse_date, save_settings, vault_key, AppState};
use rusidian_core::index::VaultIndex;
use rusidian_core::phone::{self, LogItem, Rules, Status};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, RwLock};
use tauri::{AppHandle, Manager, State};

/// This computer's setup for one vault.
#[derive(serde::Serialize, serde::Deserialize, Clone, Default)]
#[serde(default)]
pub struct PhoneSetup {
    pub enabled: bool,
    /// The phone's own inbox file (on the phone; unused on a computer,
    /// which keeps what paired phones hand over, see [`bt_inbox`]).
    pub file: String,
    /// The note records go to; `YYYY` and `MM` are the record's year and month.
    pub note: String,
    pub rules: Rules,
}

const STATE_FILE: &str = "phone-inbox.json";
/// Keys remembered per vault (far more than a year of notifications).
const MAX_SEEN: usize = 20_000;
const MAX_LOG: usize = 60;
const MAX_INBOX_BYTES: u64 = 20 * 1024 * 1024;

#[derive(serde::Serialize, serde::Deserialize, Default)]
#[serde(default)]
struct InboxState {
    /// Keys of the records handled, oldest first.
    seen: Vec<String>,
    /// Size and modification time of the file when it was last read.
    stamp: Option<String>,
    /// What happened to recent notifications, newest first.
    log: Vec<LogItem>,
}

/// One run at a time, whichever window asks.
static RUNNING: Mutex<()> = Mutex::new(());

fn state_path(app: &AppHandle) -> Option<PathBuf> {
    app.path().app_config_dir().ok().map(|d| d.join(STATE_FILE))
}

fn load_states(app: &AppHandle) -> HashMap<String, InboxState> {
    state_path(app)
        .and_then(|p| fs::read_to_string(p).ok())
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn save_states(app: &AppHandle, states: &HashMap<String, InboxState>) -> Result<(), String> {
    let p = state_path(app).ok_or("설정 폴더를 찾을 수 없습니다.")?;
    if let Some(dir) = p.parent() {
        fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    let json = serde_json::to_string(states).map_err(|e| e.to_string())?;
    fs::write(p, json).map_err(|e| format!("처리 기록을 저장할 수 없습니다: {e}"))
}

/// Where this computer keeps the notifications paired phones handed over
/// for `root` (appended at each Bluetooth sync).
pub fn bt_inbox(app: &AppHandle, root: &Path) -> Option<PathBuf> {
    let dir = app.path().app_data_dir().ok()?.join("bt-sync").join("inbox");
    Some(dir.join(format!("{:016x}.txt", rusidian_core::history::hash(&vault_key(root)))))
}

/// The inbox read for `root` on this device.
fn inbox_file(app: &AppHandle, root: &Path, setup: &PhoneSetup) -> Option<PathBuf> {
    if cfg!(mobile) {
        (!setup.file.is_empty()).then(|| PathBuf::from(&setup.file))
    } else {
        bt_inbox(app, root)
    }
}

/// The setup used when none was saved: on a computer, notifications from a
/// paired phone are written with the default rules.
fn setup_or_default(app: &AppHandle, root: &Path) -> Option<PhoneSetup> {
    let saved = load_settings(app).phone.get(&vault_key(root)).cloned();
    if cfg!(mobile) {
        return saved;
    }
    Some(saved.unwrap_or_else(|| PhoneSetup {
        enabled: true,
        file: String::new(),
        note: "가계부/YYYY-MM".into(),
        rules: Rules::default(),
    }))
}

/// A phone paired with a computer leaves its notifications to the computer.
fn left_to_pc(app: &AppHandle) -> bool {
    cfg!(mobile) && crate::bt_sync::phone_paired(app)
}

fn stamp(file: &Path) -> Option<String> {
    let meta = fs::metadata(file).ok()?;
    let modified = meta.modified().ok()?.duration_since(std::time::UNIX_EPOCH).ok()?.as_millis();
    Some(format!("{}:{modified}", meta.len()))
}

#[derive(serde::Serialize)]
pub struct PhoneInfo {
    setup: Option<PhoneSetup>,
    /// Recent notifications and what became of them, newest first.
    log: Vec<LogItem>,
    /// On a phone: its own notification inbox (access, file, apps read).
    local: Option<crate::phone_local::LocalStatus>,
    /// On a phone: paired with a computer, which writes the records.
    paired: bool,
}

#[tauri::command]
pub fn phone_get(app: AppHandle, state: State<AppState>, window: tauri::WebviewWindow) -> Result<PhoneInfo, String> {
    let (root, _) = current(&state, window.label())?;
    let key = vault_key(&root);
    let setup = load_settings(&app).phone.get(&key).cloned();
    let log = load_states(&app).remove(&key).map(|s| s.log).unwrap_or_default();
    let local = crate::phone_local::status(&app);
    Ok(PhoneInfo { setup, log, local, paired: left_to_pc(&app) })
}

/// Save this vault's setup (`None` turns it off on this computer).
#[tauri::command]
pub fn phone_set(
    app: AppHandle,
    state: State<AppState>,
    window: tauri::WebviewWindow,
    setup: Option<PhoneSetup>,
) -> Result<(), String> {
    let (root, _) = current(&state, window.label())?;
    let mut settings = load_settings(&app);
    match setup {
        None => {
            settings.phone.remove(&vault_key(&root));
        }
        Some(mut s) => {
            s.file = s.file.trim().to_string();
            if cfg!(desktop) {
                s.file.clear();
            }
            let sample = phone::note_for(&s.note, "2026-01-01");
            for part in sample[..sample.len() - 3].split('/') {
                rusidian_core::fileops::validate_name(part).map_err(|e| format!("기록할 노트 이름: {e}"))?;
            }
            s.note = s.note.trim().to_string();
            s.rules.own = s.rules.own.iter().map(|o| o.trim().to_string()).filter(|o| !o.is_empty()).collect();
            s.rules.settle_below = s.rules.settle_below.max(0);
            settings.phone.insert(vault_key(&root), s);
        }
    }
    save_settings(&app, &settings);
    Ok(())
}

/// The inbox file changed since it was last read (cheap; asked every so often).
#[tauri::command]
pub fn phone_changed(app: AppHandle, state: State<AppState>, window: tauri::WebviewWindow) -> Result<bool, String> {
    let (root, _) = current(&state, window.label())?;
    if left_to_pc(&app) {
        return Ok(false);
    }
    let Some(setup) = setup_or_default(&app, &root).filter(|s| s.enabled) else {
        return Ok(false);
    };
    let Some(file) = inbox_file(&app, &root, &setup) else { return Ok(false) };
    let now = stamp(&file);
    Ok(now.is_some() && now != load_states(&app).remove(&vault_key(&root)).and_then(|s| s.stamp))
}

#[derive(serde::Serialize, Default)]
pub struct PhoneResult {
    /// Records written now.
    pub added: usize,
    /// Notes they went to.
    notes: Vec<String>,
    /// This run's notifications (newest first).
    log: Vec<LogItem>,
}

/// Write the inbox's new notifications into the vault. `today` dates
/// records whose header has no date.
#[tauri::command]
pub fn phone_process(
    app: AppHandle,
    state: State<AppState>,
    window: tauri::WebviewWindow,
    today: String,
) -> Result<PhoneResult, String> {
    let (root, index) = current(&state, window.label())?;
    if left_to_pc(&app) {
        return Err("PC와 연결되어 있어 알림은 PC가 가계부에 적고, 동기화로 이 휴대폰에 돌아옵니다.".into());
    }
    process(&app, &root, &index, parse_date(&today)?)
}

/// Append notifications a paired phone handed over to `root`'s inbox here.
pub fn receive(app: &AppHandle, root: &Path, records: &[u8]) -> Result<(), String> {
    if records.iter().all(u8::is_ascii_whitespace) {
        return Ok(());
    }
    let file = bt_inbox(app, root).ok_or("앱 데이터 폴더를 찾을 수 없습니다.")?;
    if let Some(dir) = file.parent() {
        fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    // Everything handled stays remembered by key, so an old file can start over.
    if fs::metadata(&file).is_ok_and(|m| m.len() > MAX_INBOX_BYTES / 2) {
        let _ = fs::rename(&file, file.with_extension("old.txt"));
    }
    use std::io::Write;
    let mut f = fs::OpenOptions::new().create(true).append(true).open(&file).map_err(|e| e.to_string())?;
    let mut data = records.to_vec();
    if !data.ends_with(b"\n") {
        data.push(b'\n');
    }
    f.write_all(&data).map_err(|e| format!("알림을 저장할 수 없습니다: {e}"))?;
    f.sync_all().map_err(|e| e.to_string())
}

/// Write the inbox's new notifications into `root`'s notes.
pub fn process(app: &AppHandle, root: &Path, index: &RwLock<VaultIndex>, today: rusidian_core::date::Date) -> Result<PhoneResult, String> {
    let _running = RUNNING.lock().unwrap_or_else(|p| p.into_inner());
    let key = vault_key(root);
    let setup = setup_or_default(app, root).ok_or("휴대폰 알림이 설정되어 있지 않습니다.")?;
    if !setup.enabled {
        return Ok(PhoneResult::default());
    }
    let file = inbox_file(app, root, &setup).ok_or("휴대폰 알림이 설정되어 있지 않습니다.")?;
    if !file.exists() && cfg!(desktop) {
        return Ok(PhoneResult::default());
    }
    let before = stamp(&file);
    let meta = fs::metadata(&file).map_err(|_| format!("알림 파일이 없습니다: {}", file.display()))?;
    if meta.len() > MAX_INBOX_BYTES {
        return Err("알림 파일이 너무 큽니다 (20MB까지). 휴대폰에서 파일을 비워 주세요.".into());
    }
    let bytes = fs::read(&file).map_err(|e| format!("알림 파일을 읽을 수 없습니다: {e}"))?;
    let text = String::from_utf8_lossy(&bytes);

    let mut states = load_states(app);
    let inbox = states.entry(key).or_default();
    let seen: HashSet<String> = inbox.seen.iter().cloned().collect();
    let history = all_finance(root, index);
    let batch = phone::process(&text, &seen, &setup.rules, &history, today);

    // Each record to its month's note, in file order.
    let mut by_note: Vec<(String, Vec<String>)> = Vec::new();
    for r in &batch.records {
        let note = phone::note_for(&setup.note, &r.date);
        match by_note.iter_mut().find(|(n, _)| *n == note) {
            Some((_, lines)) => lines.push(r.line()),
            None => by_note.push((note, vec![r.line()])),
        }
    }
    let mut notes = Vec::new();
    for (note, lines) in &by_note {
        // On failure nothing is marked handled; the next run finds the
        // records already written as duplicates.
        notes.push(append_to_note(root, index, note, lines)?);
    }

    inbox.seen.extend(batch.keys.iter().cloned());
    if inbox.seen.len() > MAX_SEEN {
        let extra = inbox.seen.len() - MAX_SEEN;
        inbox.seen.drain(..extra);
    }
    inbox.stamp = before;
    let mut log: Vec<LogItem> = batch.log.iter().rev().cloned().collect();
    log.extend(std::mem::take(&mut inbox.log));
    log.truncate(MAX_LOG);
    inbox.log = log;
    save_states(app, &states)?;

    let added = batch.log.iter().filter(|l| l.status == Status::Added).count();
    Ok(PhoneResult { added, notes, log: batch.log.into_iter().rev().collect() })
}

/// Forget which notifications were handled, so the whole file is read
/// again (records already in the vault are still recognized).
#[tauri::command]
pub fn phone_reset(app: AppHandle, state: State<AppState>, window: tauri::WebviewWindow) -> Result<(), String> {
    let (root, _) = current(&state, window.label())?;
    let mut states = load_states(&app);
    states.remove(&vault_key(&root));
    save_states(&app, &states)
}

/// Apps whose notifications were written for `root` here (as the phone names them).
pub fn logged_apps(app: &AppHandle, root: &Path) -> Vec<String> {
    let mut apps: Vec<String> = load_states(app)
        .remove(&vault_key(root))
        .map(|s| s.log.into_iter().map(|l| l.app).collect())
        .unwrap_or_default();
    apps.sort();
    apps.dedup();
    apps
}

/// The note pattern records go to for `root` (`가계부/YYYY-MM` by default).
pub fn note_pattern(app: &AppHandle, root: &Path) -> String {
    setup_or_default(app, root).map(|s| s.note).filter(|n| !n.trim().is_empty()).unwrap_or_else(|| "가계부/YYYY-MM".into())
}
