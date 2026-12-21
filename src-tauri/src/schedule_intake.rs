//! The vault's "received schedules" folder (docs/SCHEDULE_API.md, path 2).
//!
//! Other apps drop `*.json`/`*.jsonl` files into `.rusidian/inbox/` in the
//! vault; the phone app's watch listener (`WatchScheduleService.kt`) does,
//! for what was said to the Galaxy Watch. Whichever device has the vault
//! open (phone or PC, the folder travels with sync) writes the items into
//! the received-schedules note and moves each file to `done/`, or to
//! `error/` with the reason next to it. Ids make writing it twice harmless.

use crate::{current, file_history, read_index, write_index, AppState};
use rusidian_core::index::VaultIndex;
use rusidian_core::intake::{self, Outcome, DEFAULT_NOTE, INBOX_DIR};
use rusidian_core::vault;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, RwLock};
use tauri::State;

#[derive(serde::Serialize, Default)]
pub struct IntakeResult {
    /// Items newly written (added, updated or cancelled).
    pub changed: usize,
    /// Notes that changed (for open editors).
    pub notes: Vec<String>,
    pub results: Vec<Outcome>,
}

/// A file bigger than this is not an item list.
const MAX_BYTES: u64 = 1024 * 1024;

static RUNNING: Mutex<()> = Mutex::new(());

/// Files waiting in the inbox, oldest name first. Hidden files are still
/// being written (sync and the phone write a dot-file, then rename it).
fn waiting(dir: &Path) -> Vec<PathBuf> {
    let Ok(entries) = fs::read_dir(dir) else { return Vec::new() };
    let mut files: Vec<PathBuf> = entries
        .filter_map(|e| e.ok())
        .filter(|e| e.file_type().is_ok_and(|t| t.is_file()))
        .map(|e| e.path())
        .filter(|p| {
            let name = p.file_name().unwrap_or_default().to_string_lossy();
            !name.starts_with('.') && (name.ends_with(".json") || name.ends_with(".jsonl"))
        })
        .collect();
    files.sort();
    files
}

/// Move `file` into `dir`, not over another file of the same name.
fn move_into(file: &Path, dir: &Path) -> Result<PathBuf, String> {
    fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let name = file.file_name().unwrap_or_default().to_string_lossy().into_owned();
    let mut target = dir.join(&name);
    let mut n = 1;
    while target.exists() {
        target = dir.join(format!("{n}-{name}"));
        n += 1;
    }
    fs::rename(file, &target).map_err(|e| e.to_string())?;
    Ok(target)
}

pub fn run(root: &Path, index: &RwLock<VaultIndex>) -> Result<IntakeResult, String> {
    let _running = RUNNING.lock().unwrap_or_else(|p| p.into_inner());
    let dir = root.join(INBOX_DIR);
    let files = waiting(&dir);
    if files.is_empty() {
        return Ok(IntakeResult::default());
    }
    let path = read_index(index).file_path(DEFAULT_NOTE).map(str::to_string).unwrap_or(DEFAULT_NOTE.to_string());
    let before = if vault::resolve(root, &path)?.exists() {
        vault::read_text(root, &path)?
    } else {
        "# 받은 일정\n\n워치·다른 앱이 보낸 일정과 할 일이 여기에 쌓입니다.\n\n".to_string()
    };
    let mut text = before.clone();
    let mut result = IntakeResult::default();
    for file in files {
        let read = fs::metadata(&file)
            .map_err(|e| e.to_string())
            .and_then(|m| if m.len() > MAX_BYTES { Err("파일이 너무 큽니다 (1MB까지).".into()) } else { Ok(()) })
            .and_then(|_| fs::read(&file).map_err(|e| e.to_string()));
        let payload = match read {
            Ok(bytes) => String::from_utf8_lossy(&bytes).into_owned(),
            Err(e) => {
                if let Ok(moved) = move_into(&file, &dir.join("error")) {
                    let _ = fs::write(moved.with_extension("error.txt"), e);
                }
                continue;
            }
        };
        let (next, outcomes) = intake::apply_all(&text, &payload);
        text = next;
        let errors: Vec<String> = outcomes
            .iter()
            .filter_map(|o| o.error.as_ref().map(|e| format!("{}: {e}", o.id)))
            .collect();
        let any_ok = outcomes.iter().any(|o| o.status != "invalid");
        let to = if any_ok || outcomes.is_empty() { "done" } else { "error" };
        if let Ok(moved) = move_into(&file, &dir.join(to)) {
            if !errors.is_empty() {
                let _ = fs::write(moved.with_extension("error.txt"), errors.join("\n"));
            }
        }
        result.changed += outcomes.iter().filter(|o| matches!(o.status, "added" | "updated" | "cancelled")).count();
        result.results.extend(outcomes);
    }
    if text != before {
        file_history::save_text(root, &path, &text)?;
        write_index(index).upsert_note(&path, text);
        result.notes.push(path);
    }
    Ok(result)
}

/// Write the schedules and to-dos waiting in the vault's inbox folder.
#[tauri::command]
pub fn schedule_intake(state: State<AppState>, window: tauri::WebviewWindow) -> Result<IntakeResult, String> {
    let (root, index) = current(&state, window.label())?;
    run(&root, &index)
}
