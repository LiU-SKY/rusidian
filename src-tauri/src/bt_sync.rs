//! Bluetooth sync with a phone (see `rusidian_core::btsync`).
//!
//! On the computer (Windows), a background thread waits for paired phones
//! on Bluetooth and syncs the vault each was paired with. Pairing: this
//! computer shows a 6-digit code for a few minutes, the phone sends it.
//! On the phone (Android), the Kotlin `BtPlugin` connects to the computer;
//! the `bt_phone` command passes the screen's requests to it.

// Most of this serves phones only on Windows.
#![cfg_attr(not(windows), allow(dead_code, unused_imports))]

use rusidian_core::btsync::engine::{self, Hooks};
use rusidian_core::btsync::auth;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter, Manager, Runtime, State};

/// Emitted (no payload needed by the screen beyond a refresh) when a phone
/// pairs, syncs, or the server's state changes.
pub const EVENT: &str = "bt-sync";
/// How long a pairing code stays valid, and how many wrong tries it takes.
const CODE_TTL: Duration = Duration::from_secs(5 * 60);
const CODE_TRIES: u32 = 5;

#[derive(Default)]
pub struct BtState {
    pending: Mutex<Option<Pending>>,
    server: Mutex<ServerStatus>,
    started: std::sync::atomic::AtomicBool,
    /// Serializes reads and writes of the pairings file.
    store: Mutex<()>,
}

struct Pending {
    code: String,
    vault: PathBuf,
    expires: Instant,
    tries: u32,
}

#[derive(Serialize, Clone, Default)]
struct ServerStatus {
    listening: bool,
    error: Option<String>,
}

/// One phone paired with this computer.
#[derive(Serialize, Deserialize, Clone)]
struct Pairing {
    phone: String,
    name: String,
    secret: String,
    vault: String,
    paired_at: i64,
    #[serde(default)]
    last_sync: Option<i64>,
    #[serde(default)]
    last_result: Option<String>,
    #[serde(default)]
    last_ok: bool,
}

#[derive(Serialize, Deserialize, Default)]
struct Store {
    /// This computer's id, as phones know it.
    pc_id: String,
    #[serde(default)]
    phones: Vec<Pairing>,
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn dir<R: Runtime>(app: &AppHandle<R>) -> Result<PathBuf, String> {
    Ok(app.path().app_data_dir().map_err(|e| e.to_string())?.join("bt-sync"))
}

fn load_store<R: Runtime>(app: &AppHandle<R>) -> Result<Store, String> {
    let file = dir(app)?.join("pairings.json");
    let mut store: Store =
        std::fs::read_to_string(&file).ok().and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default();
    if store.pc_id.is_empty() {
        store.pc_id = auth::random_hex(8)?;
        save_store(app, &store)?;
    }
    Ok(store)
}

fn save_store<R: Runtime>(app: &AppHandle<R>, store: &Store) -> Result<(), String> {
    let dir = dir(app)?;
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let json = serde_json::to_string_pretty(store).map_err(|e| e.to_string())?;
    std::fs::write(dir.join("pairings.json"), json).map_err(|e| e.to_string())
}

/// Change the stored pairings under the lock.
fn update_store<R: Runtime>(app: &AppHandle<R>, f: impl FnOnce(&mut Store)) -> Result<(), String> {
    let state = app.state::<BtState>();
    let _guard = state.store.lock().map_err(|_| "state poisoned")?;
    let mut store = load_store(app)?;
    f(&mut store);
    save_store(app, &store)
}

fn state_file<R: Runtime>(app: &AppHandle<R>, phone: &str) -> Result<PathBuf, String> {
    let safe: String = phone.chars().filter(char::is_ascii_alphanumeric).collect();
    Ok(dir(app)?.join(format!("{safe}.json")))
}

/// File history and the system trash for what sync changes here.
struct PcHooks;

impl Hooks for PcHooks {
    fn before_write(&self, root: &Path, path: &str) {
        crate::file_history::before_overwrite(root, path);
    }

    fn remove(&self, root: &Path, path: &str) -> Result<(), String> {
        let full = engine::join(root, path)?;
        crate::file_history::before_delete(root, path);
        #[cfg(desktop)]
        return trash::delete(&full).map_err(|e| format!("{path}을(를) 휴지통으로 옮기지 못했습니다: {e}"));
        #[cfg(mobile)]
        return std::fs::remove_file(&full).map_err(|e| e.to_string());
    }
}

// ------------------------------------------------------------ the server

#[cfg(windows)]
mod server {
    use super::*;
    use rusidian_core::btsync::proto::Mode;
    use rusidian_core::btsync::rfcomm::{self, Listener, Stream};
    use rusidian_core::btsync::session::{self, Me, Remote, BAD_PROOF};
    use rusidian_core::btsync::proto::Summary;
    use std::sync::atomic::Ordering;

    pub const SUPPORTED: bool = true;

    pub fn radio_on() -> bool {
        rfcomm::radio_on()
    }

    fn set_status(app: &AppHandle, listening: bool, error: Option<String>) {
        let state = app.state::<BtState>();
        if let Ok(mut s) = state.server.lock() {
            if s.listening == listening && s.error == error {
                return;
            }
            *s = ServerStatus { listening, error };
        }
        let _ = app.emit(EVENT, ());
    }

    /// Start waiting for phones (once per run of the app).
    pub fn start(app: &AppHandle) {
        let state = app.state::<BtState>();
        if state.started.swap(true, Ordering::SeqCst) {
            return;
        }
        let app = app.clone();
        std::thread::spawn(move || loop {
            if !rfcomm::radio_on() {
                set_status(&app, false, Some("블루투스가 꺼져 있습니다. 켜면 자동으로 이어집니다.".into()));
                std::thread::sleep(Duration::from_secs(15));
                continue;
            }
            match Listener::bind() {
                Err(e) => {
                    set_status(&app, false, Some(e));
                    std::thread::sleep(Duration::from_secs(15));
                }
                Ok(listener) => {
                    set_status(&app, true, None);
                    loop {
                        match listener.accept() {
                            Ok(stream) => handle(&app, stream),
                            Err(e) => {
                                set_status(&app, false, Some(e));
                                std::thread::sleep(Duration::from_secs(5));
                                break;
                            }
                        }
                    }
                }
            }
        });
    }

    fn handle(app: &AppHandle, mut s: Stream) {
        let bt = app.state::<BtState>();
        let Ok(store) = load_store(app) else { return };
        let me = Me { id: store.pc_id.clone(), name: std::env::var("COMPUTERNAME").unwrap_or_else(|_| "PC".into()) };
        let mut pair_vault: Option<PathBuf> = None;
        let mut known: Option<Pairing> = None;
        let accepted = session::accept(&mut s, &me, &mut |device, mode| match mode {
            Mode::Pair => {
                let pending = bt.pending.lock().map_err(|_| "state poisoned")?;
                match pending.as_ref() {
                    Some(p) if p.expires > Instant::now() => {
                        pair_vault = Some(p.vault.clone());
                        Ok(auth::pair_key(&p.code))
                    }
                    _ => Err("PC의 Rusidian에서 '휴대폰 연결'을 눌러 코드를 먼저 띄우세요.".into()),
                }
            }
            Mode::Sync => {
                let p = store.phones.iter().find(|p| p.phone == device).cloned();
                let key = p.as_ref().and_then(|p| auth::unhex(&p.secret));
                known = p;
                key.ok_or_else(|| "이 PC와 짝지어진 휴대폰이 아닙니다. 휴대폰에서 다시 연결하세요.".to_string())
            }
        });
        let acc = match accepted {
            Ok(a) => a,
            Err(e) => {
                if e == BAD_PROOF && pair_vault.is_some() {
                    if let Ok(mut pending) = bt.pending.lock() {
                        if let Some(p) = pending.as_mut() {
                            p.tries += 1;
                            if p.tries >= CODE_TRIES {
                                *pending = None;
                            }
                        }
                    }
                    let _ = app.emit(EVENT, ());
                }
                return;
            }
        };
        let (vault, secret) = match acc.mode {
            Mode::Pair => {
                let Some(vault) = pair_vault else { return };
                let Ok(secret) = auth::random_hex(32) else { return };
                let pairing = Pairing {
                    phone: acc.device.clone(),
                    name: acc.name.clone(),
                    secret: secret.clone(),
                    vault: vault.to_string_lossy().into_owned(),
                    paired_at: now_ms(),
                    last_sync: None,
                    last_result: None,
                    last_ok: true,
                };
                if update_store(app, |st| {
                    st.phones.retain(|p| p.phone != pairing.phone);
                    st.phones.push(pairing);
                })
                .is_err()
                {
                    return;
                }
                if let Ok(mut pending) = bt.pending.lock() {
                    *pending = None;
                }
                let _ = app.emit(EVENT, ());
                (vault, Some(secret))
            }
            Mode::Sync => match known {
                Some(p) => (PathBuf::from(p.vault), None),
                None => return,
            },
        };
        let vault_name = vault.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
        if acc.confirm(&mut s, secret, &vault_name).is_err() {
            return;
        }
        let result = sync_vault(app, &acc.device, &vault, &mut s);
        let (ok, text) = match &result {
            Ok(summary) => (true, summary.describe()),
            Err(e) => (false, e.clone()),
        };
        let recorded = result.as_ref().map(|s| s.recorded).unwrap_or(0);
        let _ = update_store(app, |st| {
            if let Some(p) = st.phones.iter_mut().find(|p| p.phone == acc.device) {
                p.name = acc.name.clone();
                p.last_sync = Some(now_ms());
                p.last_result = Some(text.clone());
                p.last_ok = ok;
            }
        });
        let _ = app.emit(EVENT, serde_json::json!({ "name": acc.name, "ok": ok, "text": text, "recorded": recorded }));
    }

    /// One session after the handshake: the phone's setup, a first sync
    /// (so the phone's own notes are here), the phone's new notifications
    /// written into the vault, a second sync bringing those records back.
    fn sync_vault(app: &AppHandle, phone: &str, vault: &Path, s: &mut Stream) -> Result<Summary, String> {
        let state = app.state::<crate::AppState>();
        let mut remote = Remote::new(s);
        if !vault.is_dir() {
            let msg = "PC에서 이 휴대폰과 짝지은 vault 폴더를 찾을 수 없습니다.".to_string();
            remote.fail(&msg);
            return Err(msg);
        }
        {
            let mut busy = state.syncing.lock().map_err(|_| "state poisoned")?;
            if !busy.insert(vault.to_path_buf()) {
                let msg = "PC가 지금 다른 동기화를 하는 중입니다. 잠시 뒤에 다시 합니다.".to_string();
                remote.fail(&msg);
                return Err(msg);
            }
        }
        let result = session(app, phone, vault, &mut remote);
        if let Ok(mut busy) = state.syncing.lock() {
            busy.remove(vault);
        }
        match result {
            Ok(summary) => {
                remote.bye(&summary)?;
                Ok(summary)
            }
            Err(e) => {
                remote.fail(&e);
                Err(e)
            }
        }
    }

    fn session(app: &AppHandle, phone: &str, vault: &Path, remote: &mut Remote<'_, Stream>) -> Result<Summary, String> {
        let index = vault_index(app, vault)?;
        remote.setup(money_names(app, vault, &index))?;

        let file = state_file(app, phone)?;
        let stamp = rfcomm::local_stamp();
        let mut summary = sync_once(app, vault, &index, &file, remote, &stamp)?;

        let records = remote.inbox()?;
        crate::phone_inbox::receive(app, vault, &records)?;
        remote.inbox_ok()?;
        let today = rusidian_core::date::Date::parse(&stamp[..10]).ok_or("날짜를 알 수 없습니다.")?;
        let written = crate::phone_inbox::process(app, vault, &index, today)?;
        summary.recorded = written.added as u32;
        if written.added > 0 {
            let more = sync_once(app, vault, &index, &file, remote, &stamp)?;
            summary.sent += more.sent;
            summary.received += more.received;
            summary.deleted_here += more.deleted_here;
            summary.deleted_there += more.deleted_there;
            summary.conflicts.extend(more.conflicts);
        }
        Ok(summary)
    }

    fn sync_once(
        app: &AppHandle,
        vault: &Path,
        index: &std::sync::RwLock<rusidian_core::index::VaultIndex>,
        file: &Path,
        remote: &mut Remote<'_, Stream>,
        stamp: &str,
    ) -> Result<Summary, String> {
        let mut st = engine::State::load(file);
        let scope = phone_scope(app, vault, index);
        match engine::run(vault, &scope, &mut st, remote, &PcHooks, stamp) {
            Ok(summary) => {
                st.save(file)?;
                Ok(summary)
            }
            Err(e) => {
                // Keep the old base (see `engine::run`), but not the hashing work.
                let mut old = engine::State::load(file);
                old.cache = st.cache;
                let _ = old.save(file);
                Err(e)
            }
        }
    }
}

#[cfg(not(windows))]
mod server {
    use super::*;

    pub const SUPPORTED: bool = false;

    pub fn radio_on() -> bool {
        false
    }

    pub fn start<R: Runtime>(_: &AppHandle<R>) {}
}

/// The open window's index of `vault`, or a fresh one.
fn vault_index<R: Runtime>(app: &AppHandle<R>, vault: &Path) -> Result<std::sync::Arc<std::sync::RwLock<rusidian_core::index::VaultIndex>>, String> {
    let state = app.state::<crate::AppState>();
    if let Ok(vaults) = state.vaults.lock() {
        if let Some(open) = vaults.values().find(|v| v.root == vault) {
            return Ok(open.index.clone());
        }
    }
    let index = rusidian_core::index::VaultIndex::build(vault).map_err(|e| format!("vault 색인을 만들 수 없습니다: {e}"))?;
    Ok(std::sync::Arc::new(std::sync::RwLock::new(index)))
}

/// What goes to the phone: Git sync's folders, plus everything the money
/// views need — the notes holding money and balance records, the folder
/// phone notifications are written to, and the daily notes folder.
fn phone_scope(app: &AppHandle, vault: &Path, index: &std::sync::RwLock<rusidian_core::index::VaultIndex>) -> engine::Scope {
    let mut folders = rusidian_core::sync::load_shared(vault).folders;
    let note = rusidian_core::phone::note_for(&crate::phone_inbox::note_pattern(app, vault), "2026-01-01");
    if let Some((dir, _)) = note.rsplit_once('/') {
        folders.push(dir.to_string());
    }
    let daily = rusidian_core::daily::load_config(vault);
    if !daily.folder.trim().is_empty() {
        folders.push(daily.folder.trim().to_string());
    }
    let mut files: Vec<String> = crate::all_finance(vault, index).into_iter().map(|e| e.path).collect();
    let matcher = daily.matcher();
    files.extend(crate::read_index(index).balances(matcher.as_ref()).into_iter().map(|b| b.path));
    engine::Scope::new(&folders, files)
}

/// Banks, cards and pay apps this computer knows of, for the phone to pick
/// the apps whose notifications it reads.
fn money_names(app: &AppHandle, vault: &Path, index: &std::sync::RwLock<rusidian_core::index::VaultIndex>) -> Vec<String> {
    let mut names = crate::phone_inbox::logged_apps(app, vault);
    for card in rusidian_core::forecast::load_cards(vault) {
        names.push(card.name);
        names.push(card.keyword.trim_matches(['[', ']']).to_string());
    }
    let matcher = rusidian_core::daily::load_config(vault).matcher();
    names.extend(crate::read_index(index).balances(matcher.as_ref()).into_iter().map(|b| b.account));
    names.retain(|n| n.trim().chars().count() >= 2);
    names.sort();
    names.dedup();
    names
}

/// Start the server at launch when a phone is paired already.
pub fn init(app: &AppHandle) {
    if server::SUPPORTED && load_store(app).is_ok_and(|s| !s.phones.is_empty()) {
        server::start(app);
    }
}

// ------------------------------------------------------- computer screen

#[derive(Serialize)]
pub struct PhoneView {
    phone: String,
    name: String,
    vault: String,
    paired_at: i64,
    last_sync: Option<i64>,
    last_result: Option<String>,
    last_ok: bool,
}

#[derive(Serialize)]
pub struct CodeView {
    code: String,
    seconds_left: u64,
    tries_left: u32,
    vault: String,
}

#[derive(Serialize)]
pub struct PcStatus {
    /// This computer can serve phones (Windows).
    supported: bool,
    radio: bool,
    listening: bool,
    error: Option<String>,
    phones: Vec<PhoneView>,
    code: Option<CodeView>,
}

#[tauri::command]
pub fn bt_pc_status(app: AppHandle, bt: State<BtState>) -> Result<PcStatus, String> {
    let store = load_store(&app)?;
    let server = bt.server.lock().map_err(|_| "state poisoned")?.clone();
    let code = bt.pending.lock().map_err(|_| "state poisoned")?.as_ref().and_then(|p| {
        let left = p.expires.checked_duration_since(Instant::now())?;
        Some(CodeView {
            code: p.code.clone(),
            seconds_left: left.as_secs(),
            tries_left: CODE_TRIES.saturating_sub(p.tries),
            vault: p.vault.to_string_lossy().into_owned(),
        })
    });
    let phones = store
        .phones
        .into_iter()
        .map(|p| PhoneView {
            phone: p.phone,
            name: p.name,
            vault: p.vault,
            paired_at: p.paired_at,
            last_sync: p.last_sync,
            last_result: p.last_result,
            last_ok: p.last_ok,
        })
        .collect();
    Ok(PcStatus {
        supported: server::SUPPORTED,
        radio: server::radio_on(),
        listening: server.listening,
        error: server.error,
        phones,
        code,
    })
}

/// Show a new one-time code that pairs a phone with this window's vault.
#[tauri::command]
pub fn bt_pc_pair(
    app: AppHandle,
    state: State<crate::AppState>,
    bt: State<BtState>,
    window: tauri::WebviewWindow,
) -> Result<(), String> {
    if !server::SUPPORTED {
        return Err("블루투스 동기화는 Windows PC에서만 됩니다.".into());
    }
    let (root, _) = crate::current(&state, window.label())?;
    let code = auth::new_code()?;
    *bt.pending.lock().map_err(|_| "state poisoned")? =
        Some(Pending { code, vault: root, expires: Instant::now() + CODE_TTL, tries: 0 });
    server::start(&app);
    Ok(())
}

#[tauri::command]
pub fn bt_pc_cancel(bt: State<BtState>) -> Result<(), String> {
    *bt.pending.lock().map_err(|_| "state poisoned")? = None;
    Ok(())
}

/// Forget a phone; it has to pair again to sync.
#[tauri::command]
pub fn bt_pc_unpair(app: AppHandle, phone: String) -> Result<(), String> {
    update_store(&app, |st| st.phones.retain(|p| p.phone != phone))?;
    if let Ok(file) = state_file(&app, &phone) {
        let _ = std::fs::remove_file(file);
    }
    Ok(())
}

/// Save which note folders sync (shared with Git sync; the settings folder
/// always does).
#[tauri::command]
pub fn set_sync_folders(state: State<crate::AppState>, window: tauri::WebviewWindow, folders: Vec<String>) -> Result<(), String> {
    let (root, _) = crate::current(&state, window.label())?;
    let mut shared = rusidian_core::sync::load_shared(&root);
    shared.folders = folders;
    rusidian_core::sync::save_shared(&root, &shared)
}

// --------------------------------------------------------- phone bridge

#[cfg(target_os = "android")]
mod phone {
    use super::*;
    use tauri::plugin::{Builder, PluginHandle, TauriPlugin};

    pub struct Bridge<R: Runtime>(pub PluginHandle<R>);

    pub fn init<R: Runtime>() -> TauriPlugin<R> {
        Builder::new("rusidian-bt")
            .setup(|app, api| {
                let handle = api.register_android_plugin("com.rusidian.app", "BtPlugin")?;
                app.manage(Bridge(handle));
                Ok(())
            })
            .build()
    }

    pub fn call<R: Runtime>(app: &AppHandle<R>, cmd: &str, args: serde_json::Value) -> Result<serde_json::Value, String> {
        let bridge = app.try_state::<Bridge<R>>().ok_or("블루투스 기능을 불러오지 못했습니다.")?;
        bridge.0.run_mobile_plugin(cmd, args).map_err(|e| e.to_string())
    }
}

#[cfg(not(target_os = "android"))]
mod phone {
    use super::*;

    pub fn init<R: Runtime>() -> tauri::plugin::TauriPlugin<R> {
        tauri::plugin::Builder::new("rusidian-bt").build()
    }

    pub fn call<R: Runtime>(_: &AppHandle<R>, _: &str, _: serde_json::Value) -> Result<serde_json::Value, String> {
        Err("휴대폰 앱에서만 쓰는 기능입니다.".into())
    }
}

pub use phone::init as plugin;

/// This phone is paired with a computer (which then writes the records of
/// its notifications).
pub fn phone_paired<R: Runtime>(app: &AppHandle<R>) -> bool {
    phone::call(app, "status", serde_json::json!({}))
        .ok()
        .and_then(|v| v.get("paired").and_then(|p| p.as_bool()))
        .unwrap_or(false)
}

/// The phone screen's requests to the Kotlin side: `status`, `devices`,
/// `permission`, `pair` (address, code), `sync`, `unpair`, `setAuto` (on).
#[tauri::command]
pub async fn bt_phone(app: AppHandle, cmd: String, args: Option<serde_json::Value>) -> Result<serde_json::Value, String> {
    const ALLOWED: &[&str] = &["status", "devices", "permission", "pair", "sync", "unpair", "setAuto"];
    if !ALLOWED.contains(&cmd.as_str()) {
        return Err(format!("알 수 없는 명령: {cmd}"));
    }
    let args = args.unwrap_or_else(|| serde_json::json!({}));
    tauri::async_runtime::spawn_blocking(move || phone::call(&app, &cmd, args)).await.map_err(|e| e.to_string())?
}
