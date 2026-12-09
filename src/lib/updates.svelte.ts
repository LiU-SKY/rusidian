// App updates from the GitHub releases. The Tauri updater reads
// `latest.json` there (`plugins.updater` in tauri.conf.json), checks the
// installer's signature against the public key and runs it. The installer
// ends this process, so every window saves its notes first.
//
// The Android app can't use the Tauri updater: it asks the `rusidian-phone`
// plugin (AppUpdate.kt) for the latest release's APK, which Android installs
// over itself (only when it is signed with the same key).

import { getVersion } from "@tauri-apps/api/app";
import { invoke } from "@tauri-apps/api/core";
import { onPhone } from "./mobile.svelte";
import { emit, listen } from "@tauri-apps/api/event";
import { getAllWindows } from "@tauri-apps/api/window";
import { relaunch } from "@tauri-apps/plugin-process";
import { check, type Update } from "@tauri-apps/plugin-updater";

const FLUSH = "rusidian://update-flush";
const FLUSHED = "rusidian://update-flushed";

const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

type Status = "idle" | "checking" | "latest" | "available" | "installing" | "error";

/** The phone app's version and a newer release's APK (see phone_local.rs). */
interface PhoneUpdate {
  current: string;
  latest?: string | null;
  url?: string | null;
}

/** Android's answer until "allow from this source" is on for Rusidian. */
export const NEEDS_PERMISSION = "PERMISSION";

class Updates {
  /** The running version. */
  version = $state("");
  status = $state<Status>("idle");
  update = $state.raw<Update | null>(null);
  /** On the phone: the newer release found by `check`. */
  phone = $state.raw<PhoneUpdate | null>(null);
  /** The newer version found, on either platform. */
  get newVersion(): string | null {
    return this.update?.version ?? this.phone?.latest ?? null;
  }
  /** The phone needs the user to allow installing apps from Rusidian. */
  needsPermission = $state(false);
  /** Share downloaded while installing, 0..1 (null while the size is unknown). */
  progress = $state<number | null>(null);
  error = $state<string | null>(null);

  async loadVersion() {
    if (!this.version) this.version = await getVersion().catch(() => "");
  }

  /** Ask GitHub for a newer version (its number, or null). */
  async check(): Promise<string | null> {
    if (this.status === "checking" || this.status === "installing") return this.newVersion;
    this.status = "checking";
    this.error = null;
    if (onPhone) {
      try {
        const p = await invoke<PhoneUpdate>("phone_update_check");
        if (p.current) this.version = p.current;
        this.phone = p.latest && p.url ? p : null;
        this.status = this.phone ? "available" : "latest";
        return this.newVersion;
      } catch (e) {
        this.status = "error";
        this.error = String(e);
        return null;
      }
    }
    try {
      const u = await check();
      this.update = u;
      this.status = u ? "available" : "latest";
      return u?.version ?? null;
    } catch (e) {
      this.status = "error";
      this.error = String(e);
      return null;
    }
  }

  /** The new version is downloaded and waits for `install` (desktop). */
  ready = $state(false);

  /**
   * Desktop: download the new version in the background, so `install` only
   * has to restart. Downloads once; true when it is ready.
   */
  async download(): Promise<boolean> {
    const u = this.update;
    if (onPhone || !u) return false;
    if (this.ready) return true;
    if (this.downloading) return this.downloading;
    this.progress = null;
    this.downloading = (async () => {
      try {
        let total = 0;
        let done = 0;
        await u.download((ev) => {
          if (ev.event === "Started") total = ev.data.contentLength ?? 0;
          else if (ev.event === "Progress") {
            done += ev.data.chunkLength;
            this.progress = total ? Math.min(1, done / total) : null;
          }
        });
        this.ready = true;
      } catch (e) {
        this.error = String(e);
      }
      this.downloading = null;
      return this.ready;
    })();
    return this.downloading;
  }
  private downloading: Promise<boolean> | null = null;

  /**
   * Download (if not yet), save every window's notes, install and restart.
   * On Windows the installer runs without a window (`installMode: quiet`)
   * and starts the new version itself.
   */
  async install() {
    if (onPhone) return this.installPhone();
    const u = this.update;
    if (!u || this.status === "installing") return;
    this.status = "installing";
    this.error = null;
    try {
      if (!(await this.download())) throw new Error(this.error ?? "download failed");
      // Saved after the download, so what was typed meanwhile is kept too.
      await flushEveryWindow();
      await u.install();
      await relaunch();
    } catch (e) {
      this.status = "error";
      this.error = String(e);
    }
  }

  /**
   * Phone: save the notes, then download the APK and hand it to Android,
   * which replaces the app (asking first only on the first update, or when
   * the phone's Android is older than 12).
   */
  private async installPhone() {
    const p = this.phone;
    if (!p?.url || this.status === "installing") return;
    this.status = "installing";
    this.progress = null;
    this.error = null;
    this.needsPermission = false;
    try {
      await flushEveryWindow();
      await invoke("phone_update_install", { url: p.url });
      // Android takes it from here; the app closes as the new version installs
      // and the user opens it again.
    } catch (e) {
      const msg = String(e);
      this.needsPermission = msg.includes(NEEDS_PERMISSION);
      this.status = this.needsPermission ? "available" : "error";
      this.error = this.needsPermission ? null : msg;
    }
  }

  /**
   * Phone: open the system screen that allows Rusidian to install updates,
   * and when the user comes back from it, run `then` (by default: install).
   */
  async allowInstall(then: () => unknown = () => this.install()) {
    await invoke("phone_update_allow");
    const back = () => {
      if (document.visibilityState !== "visible") return;
      document.removeEventListener("visibilitychange", back);
      then();
    };
    document.addEventListener("visibilitychange", back);
  }
}

export const updates = new Updates();

/** Every window saves (see `onUpdateFlush`); bounded, so an update never hangs on it. */
async function flushEveryWindow() {
  const count = (await getAllWindows()).length;
  let acked = 0;
  let allDone!: () => void;
  const all = new Promise<void>((r) => (allDone = r));
  const unlisten = await listen(FLUSHED, () => {
    if (++acked >= count) allDone();
  });
  try {
    await emit(FLUSH);
    await Promise.race([all, sleep(5000)]);
  } finally {
    unlisten();
  }
}

/** In each window: save its notes when an update is about to install. */
export function onUpdateFlush(flush: () => Promise<void>): Promise<() => void> {
  return listen(FLUSH, async () => {
    try {
      await Promise.race([flush(), sleep(4000)]);
    } catch {
      // Answer anyway: the installer will not wait.
    }
    await emit(FLUSHED);
  });
}
