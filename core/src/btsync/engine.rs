//! Two-way sync of this computer's vault with a phone's.
//!
//! This computer decides everything; the phone only lists, sends, stores and
//! deletes files when asked (see [`Peer`]). For each file the content hash
//! on both sides is compared with the hash both had after the last sync
//! (the base, kept on this computer per phone):
//!
//! - same on both sides: nothing to do;
//! - changed on one side only: copied (or deleted) to the other side;
//! - changed on both: this computer's version stays, the phone's is kept
//!   next to it as `name (충돌 …).ext` on both sides (as Git sync does);
//!   a file edited on one side and deleted on the other is kept.
//!
//! What takes part is a [`Scope`]: what Git sync would upload (the settings
//! folder and the chosen note folders, `sync.rs`) plus the notes the phone
//! needs for the money views, files up to [`sync::LARGE_BYTES`]. Settings
//! and money notes go first, so a phone is usable even if the first sync of
//! a big vault is cut short.

use super::auth::sha256_hex;
use super::proto::{Entry, Summary};
use crate::sync::{self, DEVICE_FILES, JUNK, LARGE_BYTES, SETTINGS_DIR};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

/// The phone's side of a sync.
pub trait Peer {
    fn list(&mut self) -> Result<Vec<Entry>, String>;
    fn get(&mut self, path: &str) -> Result<Vec<u8>, String>;
    /// May return before the phone confirms; [`Peer::flush`] waits.
    fn put(&mut self, path: &str, data: &[u8]) -> Result<(), String>;
    fn del(&mut self, path: &str) -> Result<(), String>;
    /// Wait until everything sent was stored.
    fn flush(&mut self) -> Result<(), String> {
        Ok(())
    }
}

/// How this computer changes its own files (file history, system trash).
pub trait Hooks {
    /// `path` is about to be overwritten.
    fn before_write(&self, _root: &Path, _path: &str) {}
    /// Delete `path` (a file).
    fn remove(&self, root: &Path, path: &str) -> Result<(), String> {
        fs::remove_file(join(root, path)?).map_err(|e| format!("{path}을(를) 지우지 못했습니다: {e}"))
    }
}

/// Plain file operations, for tests and tools.
pub struct NoHooks;
impl Hooks for NoHooks {}

/// What this computer remembers about one phone.
#[derive(Serialize, Deserialize, Debug, Clone, Default, PartialEq)]
pub struct State {
    /// Content hash of each file as both sides had it after the last sync.
    #[serde(default)]
    pub base: BTreeMap<String, String>,
    /// Hashes of this computer's files by size and modification time, so
    /// unchanged files aren't read again.
    #[serde(default)]
    pub cache: BTreeMap<String, Cached>,
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct Cached {
    pub size: u64,
    pub mtime: i64,
    pub hash: String,
}

impl State {
    pub fn load(file: &Path) -> State {
        fs::read_to_string(file).ok().and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default()
    }

    pub fn save(&self, file: &Path) -> Result<(), String> {
        if let Some(dir) = file.parent() {
            fs::create_dir_all(dir).map_err(|e| e.to_string())?;
        }
        let json = serde_json::to_string(self).map_err(|e| e.to_string())?;
        let tmp = file.with_extension("tmp");
        fs::write(&tmp, json).map_err(|e| e.to_string())?;
        fs::rename(&tmp, file).map_err(|e| e.to_string())
    }
}

/// What takes part in the sync with a phone.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Scope {
    /// Note folders, whole (normalized).
    pub folders: Vec<String>,
    /// Single files besides (the money notes outside those folders).
    pub files: BTreeSet<String>,
}

impl Scope {
    pub fn new(folders: &[String], files: impl IntoIterator<Item = String>) -> Scope {
        Scope { folders: sync::normalize_folders(folders), files: files.into_iter().collect() }
    }

    /// Just the folders (Git sync's choice).
    pub fn folders(folders: &[String]) -> Scope {
        Scope::new(folders, [])
    }

    /// A vault-relative path that is safe to use and takes part in sync.
    pub fn allows(&self, path: &str) -> bool {
        let parts: Vec<&str> = path.split('/').collect();
        if parts.iter().any(|p| p.is_empty() || *p == "." || *p == ".." || p.contains(['\\', ':', '\0'])) {
            return false;
        }
        let name = parts[parts.len() - 1];
        // Half-written files of a cut sync (see `write_local`) never travel.
        if JUNK.contains(&name) || parts.contains(&".git") || name.ends_with(".rusidian-sync") {
            return false;
        }
        if parts[0] == SETTINGS_DIR {
            return parts.len() > 1 && !(parts.len() == 2 && DEVICE_FILES.contains(&name));
        }
        if parts[0] == ".trash" {
            return false;
        }
        self.files.contains(path) || (parts.len() > 1 && self.folders.iter().any(|f| path.starts_with(&format!("{f}/"))))
    }

    /// Order of transfer: settings, then the money notes, then the rest.
    fn rank(&self, path: &str) -> u8 {
        if path.starts_with(&format!("{SETTINGS_DIR}/")) {
            0
        } else if self.files.contains(path) {
            1
        } else {
            2
        }
    }
}

/// `root/path`, refusing anything that would leave the vault.
pub fn join(root: &Path, path: &str) -> Result<PathBuf, String> {
    if path.split('/').any(|p| p.is_empty() || p == "." || p == ".." || p.contains(['\\', ':', '\0'])) {
        return Err(format!("잘못된 경로: {path}"));
    }
    Ok(root.join(path))
}

/// Every file of this computer that takes part, with its hash.
pub fn local_files(root: &Path, scope: &Scope, cache: &mut BTreeMap<String, Cached>) -> BTreeMap<String, String> {
    let mut found = BTreeMap::new();
    let mut tops = vec![SETTINGS_DIR.to_string()];
    tops.extend(scope.folders.iter().cloned());
    let mut stack: Vec<(PathBuf, String)> = tops.into_iter().map(|t| (root.join(&t), t)).collect();
    let mut add = |path: String, full: &Path, found: &mut BTreeMap<String, String>| {
        let Ok(meta) = fs::metadata(full) else { return };
        if !meta.is_file() || meta.len() > LARGE_BYTES {
            return;
        }
        let mtime = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        let hash = match cache.get(&path) {
            Some(c) if c.size == meta.len() && c.mtime == mtime && mtime != 0 => c.hash.clone(),
            _ => {
                let Ok(data) = fs::read(full) else { return };
                let hash = sha256_hex(&data);
                cache.insert(path.clone(), Cached { size: meta.len(), mtime, hash: hash.clone() });
                hash
            }
        };
        found.insert(path, hash);
    };
    while let Some((dir, rel)) = stack.pop() {
        let Ok(entries) = fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let Ok(ft) = entry.file_type() else { continue };
            let name = entry.file_name().to_string_lossy().into_owned();
            let path = format!("{rel}/{name}");
            if ft.is_dir() {
                if name != ".git" {
                    stack.push((entry.path(), path));
                }
            } else if ft.is_file() && scope.allows(&path) {
                add(path, &entry.path(), &mut found);
            }
        }
    }
    for f in &scope.files {
        if !found.contains_key(f) && scope.allows(f) {
            add(f.clone(), &root.join(f), &mut found);
        }
    }
    cache.retain(|p, _| found.contains_key(p));
    found
}

fn write_local(root: &Path, path: &str, data: &[u8], hooks: &dyn Hooks) -> Result<(), String> {
    let full = join(root, path)?;
    if full.exists() {
        hooks.before_write(root, path);
    }
    if let Some(dir) = full.parent() {
        fs::create_dir_all(dir).map_err(|e| format!("폴더를 만들 수 없습니다 ({path}): {e}"))?;
    }
    // Write next to it, then swap, so a cut connection never leaves half a file.
    let tmp = full.with_file_name(format!(".{}.rusidian-sync", full.file_name().unwrap_or_default().to_string_lossy()));
    fs::write(&tmp, data).map_err(|e| format!("{path}을(를) 저장하지 못했습니다: {e}"))?;
    fs::rename(&tmp, &full).map_err(|e| {
        let _ = fs::remove_file(&tmp);
        format!("{path}을(를) 저장하지 못했습니다: {e}")
    })
}

fn read_local(root: &Path, path: &str) -> Result<Vec<u8>, String> {
    fs::read(join(root, path)?).map_err(|e| format!("{path}을(를) 읽지 못했습니다: {e}"))
}

/// A conflict copy name not used on either side yet.
fn free_conflict_name(path: &str, stamp: &str, taken: &dyn Fn(&str) -> bool) -> String {
    let first = sync::conflict_name(path, stamp);
    if !taken(&first) {
        return first;
    }
    (2..).map(|n| sync::conflict_name(path, &format!("{stamp} {n}"))).find(|c| !taken(c)).unwrap()
}

/// Sync `root` with the phone. `stamp` names conflict copies
/// (`2026-12-09 1130`).
///
/// Save `state` only when this succeeds: after a cut connection the old
/// base is still right (every file moved so far is simply the same on both
/// sides next time), while a base claiming a file the phone never got would
/// read as "deleted on the phone". The hash cache is worth keeping anyway.
pub fn run(
    root: &Path,
    scope: &Scope,
    state: &mut State,
    peer: &mut dyn Peer,
    hooks: &dyn Hooks,
    stamp: &str,
) -> Result<Summary, String> {
    let listed = peer.list()?;
    // Money notes the phone made (a daily note with a record typed on the
    // phone, say) travel too, wherever they are.
    let mut scope = scope.clone();
    scope.files.extend(listed.iter().filter(|e| e.m && e.p.ends_with(".md")).map(|e| e.p.clone()));
    let scope = &scope;
    let local = local_files(root, scope, &mut state.cache);
    let remote: BTreeMap<String, String> = listed
        .into_iter()
        .filter(|e| scope.allows(&e.p) && e.s <= LARGE_BYTES)
        .map(|e| (e.p, e.h))
        .collect();
    // A folder taken off the list leaves sync; its files stay on both sides.
    state.base.retain(|p, _| scope.allows(p));

    let mut paths: Vec<String> = local
        .keys()
        .chain(remote.keys())
        .chain(state.base.keys())
        .cloned()
        .collect::<BTreeSet<String>>()
        .into_iter()
        .collect();
    paths.sort_by_key(|p| scope.rank(p));
    let mut summary = Summary::default();
    for path in paths {
        let (l, r) = (local.get(&path), remote.get(&path));
        let b = state.base.get(&path).cloned();
        if l == r {
            match l {
                Some(h) => state.base.insert(path, h.clone()),
                None => state.base.remove(&path),
            };
            continue;
        }
        if r == b.as_ref() {
            // Changed only here.
            match l {
                Some(h) => {
                    peer.put(&path, &read_local(root, &path)?)?;
                    summary.sent += 1;
                    state.base.insert(path, h.clone());
                }
                None => {
                    peer.del(&path)?;
                    summary.deleted_there += 1;
                    state.base.remove(&path);
                }
            }
        } else if l == b.as_ref() {
            // Changed only on the phone.
            match r {
                Some(_) => {
                    let data = peer.get(&path)?;
                    write_local(root, &path, &data, hooks)?;
                    summary.received += 1;
                    state.base.insert(path, sha256_hex(&data));
                }
                None => {
                    hooks.remove(root, &path)?;
                    summary.deleted_here += 1;
                    state.base.remove(&path);
                }
            }
        } else {
            match l {
                // Deleted here, edited on the phone: keep the phone's.
                None => {
                    let data = peer.get(&path)?;
                    write_local(root, &path, &data, hooks)?;
                    summary.received += 1;
                    state.base.insert(path, sha256_hex(&data));
                }
                Some(h) => {
                    if r.is_some() {
                        // Both edited: the phone's version becomes a conflict copy.
                        let data = peer.get(&path)?;
                        let taken = |c: &str| local.contains_key(c) || remote.contains_key(c) || join(root, c).is_ok_and(|p| p.exists());
                        let copy = free_conflict_name(&path, stamp, &taken);
                        write_local(root, &copy, &data, hooks)?;
                        peer.put(&copy, &data)?;
                        state.base.insert(copy.clone(), sha256_hex(&data));
                        summary.conflicts.push(copy);
                    }
                    // Edited here (and deleted or edited there): send ours.
                    peer.put(&path, &read_local(root, &path)?)?;
                    summary.sent += 1;
                    state.base.insert(path, h.clone());
                }
            }
        }
    }
    peer.flush()?;
    Ok(summary)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    /// A phone that is just another folder.
    pub struct DirPeer(pub PathBuf);

    impl Peer for DirPeer {
        fn list(&mut self) -> Result<Vec<Entry>, String> {
            let mut out = Vec::new();
            let mut stack = vec![(self.0.clone(), String::new())];
            while let Some((dir, rel)) = stack.pop() {
                for e in fs::read_dir(&dir).unwrap().flatten() {
                    let name = e.file_name().to_string_lossy().into_owned();
                    let path = if rel.is_empty() { name.clone() } else { format!("{rel}/{name}") };
                    if e.file_type().unwrap().is_dir() {
                        if name != ".trash" {
                            stack.push((e.path(), path));
                        }
                    } else {
                        let data = fs::read(e.path()).unwrap();
                        let m = ["💸", "💰", "🏦"].iter().any(|k| String::from_utf8_lossy(&data).contains(k));
                        out.push(Entry { p: path, s: data.len() as u64, h: sha256_hex(&data), m });
                    }
                }
            }
            Ok(out)
        }
        fn get(&mut self, path: &str) -> Result<Vec<u8>, String> {
            fs::read(join(&self.0, path)?).map_err(|e| e.to_string())
        }
        fn put(&mut self, path: &str, data: &[u8]) -> Result<(), String> {
            write_local(&self.0, path, data, &NoHooks)
        }
        fn del(&mut self, path: &str) -> Result<(), String> {
            fs::remove_file(join(&self.0, path)?).map_err(|e| e.to_string())
        }
    }

    pub fn write(root: &Path, path: &str, text: &str) {
        let full = root.join(path);
        fs::create_dir_all(full.parent().unwrap()).unwrap();
        fs::write(full, text).unwrap();
    }

    pub fn read(root: &Path, path: &str) -> Option<String> {
        fs::read_to_string(root.join(path)).ok()
    }

    fn folders() -> Scope {
        Scope::folders(&["Daily".into(), "가계부".into()])
    }

    #[test]
    fn scope() {
        let f = Scope::new(&["Daily".into(), "가계부".into()], ["자산.md".to_string(), "Projects/돈.md".to_string()]);
        assert!(f.allows("Daily/a.md"));
        assert!(f.allows("Daily/sub/a.md"));
        assert!(f.allows(".obsidian/app.json"));
        assert!(f.allows(".obsidian/plugins/x/main.js"));
        assert!(!f.allows(".obsidian/workspace.json"));
        assert!(!f.allows("Secret/a.md"));
        assert!(!f.allows("root.md"));
        assert!(f.allows("자산.md"));
        assert!(f.allows("Projects/돈.md"));
        assert!(!f.allows("Projects/other.md"));
        assert!(!f.allows("Daily/../Secret/a.md"));
        assert!(!f.allows("Daily//a.md"));
        assert!(!f.allows("Daily\\a.md"));
        assert!(!f.allows("Daily/Thumbs.db"));
        assert!(!f.allows("Daily/.git/config"));
        assert!(!f.allows(".trash/a.md"));
        assert!(!f.allows("Daily/.a.md.rusidian-sync"));
        assert!(join(Path::new("/v"), "../x").is_err());
        assert!(f.rank(".obsidian/app.json") < f.rank("자산.md") && f.rank("자산.md") < f.rank("Daily/a.md"));
    }

    #[test]
    fn money_notes_outside_the_folders_travel_first() {
        let dir = tempfile::tempdir().unwrap();
        let (pc, phone) = (dir.path().join("pc"), dir.path().join("phone"));
        write(&pc, "자산.md", "- 🏦 1,000,000 국민은행");
        write(&pc, "Projects/예산.md", "- 💸 5,000 커피");
        write(&pc, "Projects/plan.md", "private");
        write(&pc, "Daily/a.md", "a");
        fs::create_dir_all(&phone).unwrap();
        let scope = Scope::new(&["Daily".into()], ["자산.md".to_string(), "Projects/예산.md".to_string()]);
        let mut peer = Recorder(DirPeer(phone.clone()), Vec::new());
        run(&pc, &scope, &mut State::default(), &mut peer, &NoHooks, "s").unwrap();
        assert_eq!(peer.1, ["Projects/예산.md", "자산.md", "Daily/a.md"]);
        assert!(read(&phone, "Projects/plan.md").is_none());
    }

    #[test]
    fn money_notes_made_on_the_phone_come_over() {
        let dir = tempfile::tempdir().unwrap();
        let (pc, phone) = (dir.path().join("pc"), dir.path().join("phone"));
        fs::create_dir_all(&pc).unwrap();
        // Daily notes at the vault root (no daily folder): not in any folder.
        write(&phone, "2026-12-09.md", "- 💸 4,500 커피 #식비");
        write(&phone, "2026-12-08.md", "그냥 메모");
        write(&phone, "Secret/돈.md", "- 💰 10,000 용돈");
        let mut state = State::default();
        let mut peer = DirPeer(phone.clone());
        let s = run(&pc, &Scope::folders(&[]), &mut state, &mut peer, &NoHooks, "s").unwrap();
        assert_eq!(s.received, 2);
        assert_eq!(read(&pc, "2026-12-09.md").unwrap(), "- 💸 4,500 커피 #식비");
        assert_eq!(read(&pc, "Secret/돈.md").unwrap(), "- 💰 10,000 용돈");
        assert!(read(&pc, "2026-12-08.md").is_none());

        // Edited on the PC: goes back to the phone.
        write(&pc, "2026-12-09.md", "- 💸 4,500 커피 #식비\n- 💸 9,000 점심 #식비");
        let s = run(&pc, &Scope::folders(&[]), &mut state, &mut peer, &NoHooks, "s").unwrap();
        assert_eq!(s.sent, 1);
        assert!(read(&phone, "2026-12-09.md").unwrap().contains("점심"));
    }

    /// Notes the order of what was sent.
    struct Recorder(DirPeer, Vec<String>);
    impl Peer for Recorder {
        fn list(&mut self) -> Result<Vec<Entry>, String> {
            self.0.list()
        }
        fn get(&mut self, path: &str) -> Result<Vec<u8>, String> {
            self.0.get(path)
        }
        fn put(&mut self, path: &str, data: &[u8]) -> Result<(), String> {
            self.1.push(path.to_string());
            self.0.put(path, data)
        }
        fn del(&mut self, path: &str) -> Result<(), String> {
            self.0.del(path)
        }
    }

    #[test]
    fn first_sync_merges_both_sides_then_follows_changes() {
        let dir = tempfile::tempdir().unwrap();
        let (pc, phone) = (dir.path().join("pc"), dir.path().join("phone"));
        write(&pc, "Daily/pc.md", "from pc");
        write(&pc, "Secret/contract.md", "private");
        write(&pc, ".obsidian/app.json", "{}");
        write(&pc, ".obsidian/workspace.json", "layout");
        write(&phone, "가계부/2026-12.md", "- 💸 12,000 점심 #식비 #자동");
        write(&phone, "Daily/same.md", "same");
        write(&pc, "Daily/same.md", "same");
        fs::create_dir_all(&phone).unwrap();
        let mut state = State::default();
        let mut peer = DirPeer(phone.clone());

        let s = run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "2026-12-09 1130").unwrap();
        assert_eq!((s.sent, s.received, s.conflicts.len()), (2, 1, 0));
        assert_eq!(read(&phone, "Daily/pc.md").unwrap(), "from pc");
        assert_eq!(read(&phone, ".obsidian/app.json").unwrap(), "{}");
        assert!(read(&phone, "Secret/contract.md").is_none());
        assert!(read(&phone, ".obsidian/workspace.json").is_none());
        assert_eq!(read(&pc, "가계부/2026-12.md").unwrap(), "- 💸 12,000 점심 #식비 #자동");

        // Nothing changed: nothing travels.
        let s = run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "x").unwrap();
        assert!(!s.changed());

        // One side edits, the other deletes another file.
        write(&phone, "Daily/pc.md", "edited on phone");
        fs::remove_file(pc.join("Daily/same.md")).unwrap();
        let s = run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "x").unwrap();
        assert_eq!((s.received, s.deleted_there), (1, 1));
        assert_eq!(read(&pc, "Daily/pc.md").unwrap(), "edited on phone");
        assert!(read(&phone, "Daily/same.md").is_none());

        // Deleted on the phone.
        fs::remove_file(phone.join("가계부/2026-12.md")).unwrap();
        let s = run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "x").unwrap();
        assert_eq!(s.deleted_here, 1);
        assert!(read(&pc, "가계부/2026-12.md").is_none());
        assert!(!state.base.contains_key("가계부/2026-12.md"));
    }

    #[test]
    fn both_sides_edited_keeps_both_versions_everywhere() {
        let dir = tempfile::tempdir().unwrap();
        let (pc, phone) = (dir.path().join("pc"), dir.path().join("phone"));
        write(&pc, "Daily/n.md", "base");
        fs::create_dir_all(&phone).unwrap();
        let mut state = State::default();
        let mut peer = DirPeer(phone.clone());
        run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "s").unwrap();

        write(&pc, "Daily/n.md", "pc edit");
        write(&phone, "Daily/n.md", "phone edit");
        // A copy of that name already exists: the next number is used.
        write(&pc, "Daily/n (충돌 2026-12-09 1130).md", "older copy");
        let s = run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "2026-12-09 1130").unwrap();
        let copy = "Daily/n (충돌 2026-12-09 1130 2).md";
        assert_eq!(s.conflicts, [copy]);
        for side in [&pc, &phone] {
            assert_eq!(read(side, "Daily/n.md").unwrap(), "pc edit");
            assert_eq!(read(side, copy).unwrap(), "phone edit");
        }
        let s = run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "s").unwrap();
        assert!(!s.changed(), "{s:?}");
    }

    #[test]
    fn edit_beats_delete() {
        let dir = tempfile::tempdir().unwrap();
        let (pc, phone) = (dir.path().join("pc"), dir.path().join("phone"));
        write(&pc, "Daily/a.md", "a");
        write(&pc, "Daily/b.md", "b");
        fs::create_dir_all(&phone).unwrap();
        let mut state = State::default();
        let mut peer = DirPeer(phone.clone());
        run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "s").unwrap();

        // a: edited here, deleted there. b: deleted here, edited there.
        write(&pc, "Daily/a.md", "a2");
        fs::remove_file(phone.join("Daily/a.md")).unwrap();
        fs::remove_file(pc.join("Daily/b.md")).unwrap();
        write(&phone, "Daily/b.md", "b2");
        run(&pc, &folders(), &mut state, &mut peer, &NoHooks, "s").unwrap();
        for side in [&pc, &phone] {
            assert_eq!(read(side, "Daily/a.md").unwrap(), "a2");
            assert_eq!(read(side, "Daily/b.md").unwrap(), "b2");
        }
    }

    #[test]
    fn state_survives_a_round_trip_to_disk() {
        let dir = tempfile::tempdir().unwrap();
        let mut s = State::default();
        s.base.insert("Daily/a.md".into(), "h".into());
        let file = dir.path().join("bt/phone.json");
        s.save(&file).unwrap();
        assert_eq!(State::load(&file), s);
        assert_eq!(State::load(&dir.path().join("none.json")), State::default());
    }
}
