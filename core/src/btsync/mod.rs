//! Bluetooth sync between this computer and a paired phone.
//!
//! The phone connects to this computer over Bluetooth (RFCOMM) when it is
//! near: right after pairing, every 15 minutes in the background, when the
//! two connect, and while the app is open. See `docs/BLUETOOTH_SYNC.md`.

pub mod auth;
pub mod engine;
pub mod proto;
pub mod session;
#[cfg(windows)]
pub mod rfcomm;
