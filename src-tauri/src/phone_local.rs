//! The phone reading its own notifications (Android).
//!
//! On Android, `FinanceNotificationListener` (Kotlin, in `gen/android`)
//! appends the notifications of the money apps the user picked to an inbox
//! file in the app's private storage, in the same format MacroDroid writes on
//! the desktop setup. `phone_inbox` then reads that file like any other, so
//! the notifications never leave the phone. This module is the bridge to the
//! Kotlin `PhonePlugin`: notification access, and which apps to read.
//! On the desktop there is no local inbox and these commands say so.

use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Runtime};

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct LocalStatus {
    /// The user has granted notification access to the listener.
    pub access: bool,
    /// The inbox file the listener writes.
    pub file: String,
    /// Packages whose notifications are read.
    pub packages: Vec<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct LocalApp {
    pub package: String,
    pub label: String,
    pub picked: bool,
    /// Looks like a bank, card or pay app by its name.
    pub suggested: bool,
}

#[cfg(target_os = "android")]
mod imp {
    use super::*;
    use tauri::plugin::{Builder, PluginHandle, TauriPlugin};
    use tauri::Manager;

    pub struct Bridge<R: Runtime>(pub PluginHandle<R>);

    pub fn init<R: Runtime>() -> TauriPlugin<R> {
        Builder::new("rusidian-phone")
            .setup(|app, api| {
                let handle = api.register_android_plugin("com.rusidian.app", "PhonePlugin")?;
                app.manage(Bridge(handle));
                Ok(())
            })
            .build()
    }

    fn bridge<R: Runtime>(app: &AppHandle<R>) -> Result<tauri::State<'_, Bridge<R>>, String> {
        app.try_state::<Bridge<R>>().ok_or_else(|| "휴대폰 알림 기능을 불러오지 못했습니다.".to_string())
    }

    pub fn status<R: Runtime>(app: &AppHandle<R>) -> Option<LocalStatus> {
        bridge(app).ok()?.0.run_mobile_plugin("status", ()).ok()
    }

    pub fn apps<R: Runtime>(app: &AppHandle<R>) -> Result<Vec<LocalApp>, String> {
        #[derive(Deserialize)]
        struct Apps {
            apps: Vec<LocalApp>,
        }
        let r: Apps = bridge(app)?.0.run_mobile_plugin("apps", ()).map_err(|e| e.to_string())?;
        Ok(r.apps)
    }

    pub fn set_apps<R: Runtime>(app: &AppHandle<R>, packages: Vec<String>) -> Result<(), String> {
        #[derive(Serialize)]
        struct Args {
            packages: Vec<String>,
        }
        bridge(app)?.0.run_mobile_plugin::<()>("setApps", Args { packages }).map_err(|e| e.to_string())
    }

    pub fn open_access<R: Runtime>(app: &AppHandle<R>) -> Result<(), String> {
        bridge(app)?.0.run_mobile_plugin::<()>("openAccess", ()).map_err(|e| e.to_string())
    }
}

#[cfg(not(target_os = "android"))]
mod imp {
    use super::*;

    const NONE: &str = "이 기기에서는 알림을 직접 읽을 수 없습니다 (안드로이드 앱에서만).";

    pub fn init<R: Runtime>() -> tauri::plugin::TauriPlugin<R> {
        tauri::plugin::Builder::new("rusidian-phone").build()
    }
    pub fn status<R: Runtime>(_: &AppHandle<R>) -> Option<LocalStatus> {
        None
    }
    pub fn apps<R: Runtime>(_: &AppHandle<R>) -> Result<Vec<LocalApp>, String> {
        Err(NONE.into())
    }
    pub fn set_apps<R: Runtime>(_: &AppHandle<R>, _: Vec<String>) -> Result<(), String> {
        Err(NONE.into())
    }
    pub fn open_access<R: Runtime>(_: &AppHandle<R>) -> Result<(), String> {
        Err(NONE.into())
    }
}

pub use imp::{init, status};

/// Installed apps to pick from (picked and money-looking ones first).
#[tauri::command]
pub fn phone_local_apps(app: AppHandle) -> Result<Vec<LocalApp>, String> {
    imp::apps(&app)
}

/// Read the notifications of these apps from now on.
#[tauri::command]
pub fn phone_local_set_apps(app: AppHandle, packages: Vec<String>) -> Result<(), String> {
    imp::set_apps(&app, packages)
}

/// Open the system settings screen that grants notification access.
#[tauri::command]
pub fn phone_local_open_access(app: AppHandle) -> Result<(), String> {
    imp::open_access(&app)
}
