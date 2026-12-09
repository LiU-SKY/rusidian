//! The wire format between the phone and this computer.
//!
//! Every message is a frame: a 4-byte big-endian length, then that many
//! bytes. Control messages are JSON objects tagged by `t`; file contents
//! travel as a raw frame right after the message that announces them
//! (`data`, `put`). The phone side (Kotlin, `BtSync.kt`) speaks the same.
//!
//! A session: the phone connects and says `hello` (pairing or sync), this
//! computer answers with a `challenge`, the phone proves it knows the key
//! (`proof`), and this computer proves it too (`ok`). Then this computer
//! sends the phone's `setup` (which money apps to read), takes the phone's
//! new bank and card notifications (`inbox`), drives the sync with `list` /
//! `get` / `put` / `del`, and ends with `bye`.
//!
//! Raw frames marked `z` are zlib-compressed (Bluetooth is slow; notes
//! shrink to a third or less).

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use std::io::{self, Read, Write};

/// The RFCOMM service both sides look for (SDP).
pub const SERVICE_UUID: &str = "8d3f2a61-4b7e-4c59-9a1e-52757369646e";
pub const SERVICE_NAME: &str = "Rusidian 동기화";
pub const VERSION: u32 = 2;
/// No frame is larger (files over `sync::LARGE_BYTES` are not synced).
pub const MAX_FRAME: usize = 64 << 20;

#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum Mode {
    /// First contact, with the one-time code shown on this computer.
    Pair,
    /// A phone paired before, with the secret it got then.
    Sync,
}

/// One file on the phone.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct Entry {
    /// Vault-relative, `/`-separated.
    pub p: String,
    /// Size in bytes.
    pub s: u64,
    /// SHA-256 of the contents, lowercase hex.
    pub h: String,
    /// A note holding money or balance records (💸 💰 🏦): it syncs wherever
    /// it is, like the money notes this computer knows.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub m: bool,
}

/// What one sync did, as told to the phone and shown on both sides.
#[derive(Serialize, Deserialize, Debug, Clone, Default, PartialEq, Eq)]
pub struct Summary {
    /// Files this computer sent to the phone.
    pub sent: u32,
    /// Files this computer took from the phone.
    pub received: u32,
    /// Files deleted on the phone because they were deleted here.
    pub deleted_there: u32,
    /// Files deleted here because they were deleted on the phone.
    pub deleted_here: u32,
    /// Conflict copies made (both sides changed a file).
    #[serde(default)]
    pub conflicts: Vec<String>,
    /// Money records written from the phone's notifications.
    #[serde(default)]
    pub recorded: u32,
}

impl Summary {
    pub fn changed(&self) -> bool {
        self.sent + self.received + self.deleted_there + self.deleted_here + self.recorded > 0 || !self.conflicts.is_empty()
    }

    /// One line for the user.
    pub fn describe(&self) -> String {
        if !self.changed() {
            return "바뀐 파일 없음".into();
        }
        let mut parts = Vec::new();
        if self.recorded > 0 {
            parts.push(format!("알림 {}건 가계부에 기록", self.recorded));
        }
        if self.received > 0 {
            parts.push(format!("휴대폰에서 {}개 받음", self.received));
        }
        if self.sent > 0 {
            parts.push(format!("휴대폰으로 {}개 보냄", self.sent));
        }
        let deleted = self.deleted_here + self.deleted_there;
        if deleted > 0 {
            parts.push(format!("{deleted}개 삭제"));
        }
        if !self.conflicts.is_empty() {
            parts.push(format!("충돌 사본 {}개", self.conflicts.len()));
        }
        parts.join(", ")
    }
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Msg {
    Hello { v: u32, device: String, name: String, mode: Mode, nonce: String },
    Challenge { nonce: String, pc: String, name: String },
    Proof { mac: String },
    Ok {
        mac: String,
        /// The long-term secret, only when pairing.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        secret: Option<String>,
        /// The vault's folder name on this computer, for the phone to show.
        vault: String,
    },
    Error { msg: String },
    /// What the phone should set up by itself: names of the banks, cards
    /// and pay apps this computer knows, to pick the apps whose
    /// notifications are read (only when none are picked yet).
    Setup { apps: Vec<String> },
    /// Ask for the notifications the phone has not handed over yet.
    Inbox,
    /// They are stored here: the phone may forget them.
    InboxOk,
    List,
    /// `files`, or with `z` a compressed raw frame holding the JSON array.
    Files {
        #[serde(default)]
        files: Vec<Entry>,
        #[serde(default, skip_serializing_if = "is_false")]
        z: bool,
    },
    Get { p: String },
    /// Followed by a raw frame with the contents.
    Data {
        p: String,
        #[serde(default, skip_serializing_if = "is_false")]
        z: bool,
    },
    /// Followed by a raw frame with the contents.
    Put {
        p: String,
        #[serde(default, skip_serializing_if = "is_false")]
        z: bool,
    },
    Del { p: String },
    Done,
    Bye { summary: Summary },
}

fn is_false(b: &bool) -> bool {
    !*b
}

/// Compress `data` when that saves something worth it: `(bytes, z)`.
pub fn pack(data: &[u8]) -> (Vec<u8>, bool) {
    use flate2::{Compression, write::ZlibEncoder};
    if data.len() < 256 {
        return (data.to_vec(), false);
    }
    let mut enc = ZlibEncoder::new(Vec::with_capacity(data.len() / 2), Compression::new(6));
    if enc.write_all(data).is_err() {
        return (data.to_vec(), false);
    }
    match enc.finish() {
        Ok(z) if z.len() < data.len() - data.len() / 10 => (z, true),
        _ => (data.to_vec(), false),
    }
}

/// Undo [`pack`].
pub fn unpack(data: Vec<u8>, z: bool) -> Result<Vec<u8>, String> {
    if !z {
        return Ok(data);
    }
    let mut out = Vec::with_capacity(data.len() * 3);
    flate2::read::ZlibDecoder::new(&data[..])
        .take(MAX_FRAME as u64 + 1)
        .read_to_end(&mut out)
        .map_err(|e| format!("압축을 풀 수 없습니다: {e}"))?;
    if out.len() > MAX_FRAME {
        return Err("받은 데이터가 너무 큽니다.".into());
    }
    Ok(out)
}

pub fn write_frame(w: &mut impl Write, data: &[u8]) -> io::Result<()> {
    if data.len() > MAX_FRAME {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "frame too large"));
    }
    w.write_all(&(data.len() as u32).to_be_bytes())?;
    w.write_all(data)?;
    w.flush()
}

pub fn read_frame(r: &mut impl Read) -> io::Result<Vec<u8>> {
    let mut len = [0u8; 4];
    r.read_exact(&mut len)?;
    let len = u32::from_be_bytes(len) as usize;
    if len > MAX_FRAME {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "frame too large"));
    }
    let mut buf = vec![0u8; len];
    r.read_exact(&mut buf)?;
    Ok(buf)
}

fn io_err(e: io::Error) -> String {
    match e.kind() {
        io::ErrorKind::UnexpectedEof | io::ErrorKind::ConnectionReset | io::ErrorKind::ConnectionAborted => {
            "연결이 끊겼습니다.".into()
        }
        io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock => "응답이 없어 연결을 끊었습니다.".into(),
        _ => format!("통신 오류: {e}"),
    }
}

pub fn send<T: Serialize>(w: &mut impl Write, msg: &T) -> Result<(), String> {
    let json = serde_json::to_vec(msg).map_err(|e| e.to_string())?;
    write_frame(w, &json).map_err(io_err)
}

pub fn send_bytes(w: &mut impl Write, data: &[u8]) -> Result<(), String> {
    write_frame(w, data).map_err(io_err)
}

pub fn recv_bytes(r: &mut impl Read) -> Result<Vec<u8>, String> {
    read_frame(r).map_err(io_err)
}

pub fn recv<T: DeserializeOwned>(r: &mut impl Read) -> Result<T, String> {
    let frame = recv_bytes(r)?;
    serde_json::from_slice(&frame).map_err(|e| format!("알 수 없는 메시지: {e}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn messages_round_trip_as_tagged_json() {
        let msg = Msg::Hello { v: 1, device: "d".into(), name: "폰".into(), mode: Mode::Pair, nonce: "ab".into() };
        let json = serde_json::to_string(&msg).unwrap();
        assert_eq!(json, r#"{"t":"hello","v":1,"device":"d","name":"폰","mode":"pair","nonce":"ab"}"#);
        assert_eq!(serde_json::to_string(&Msg::List).unwrap(), r#"{"t":"list"}"#);
        let ok = Msg::Ok { mac: "m".into(), secret: None, vault: "v".into() };
        assert_eq!(serde_json::to_string(&ok).unwrap(), r#"{"t":"ok","mac":"m","vault":"v"}"#);

        let mut buf = Vec::new();
        send(&mut buf, &msg).unwrap();
        send_bytes(&mut buf, b"raw").unwrap();
        assert_eq!(&buf[..4], &((buf.len() - 4 - 7) as u32).to_be_bytes());
        let mut r = &buf[..];
        assert_eq!(recv::<Msg>(&mut r).unwrap(), msg);
        assert_eq!(recv_bytes(&mut r).unwrap(), b"raw");
        assert_eq!(recv_bytes(&mut r).unwrap_err(), "연결이 끊겼습니다.");
    }

    #[test]
    fn oversized_frames_are_refused() {
        let mut r = &[0xff, 0xff, 0xff, 0xff][..];
        assert!(read_frame(&mut r).is_err());
    }

    #[test]
    fn packing_only_when_it_pays() {
        let text = "- 💸 12,000 점심 #식비\n".repeat(100);
        let (z, packed) = pack(text.as_bytes());
        assert!(packed && z.len() < text.len() / 5);
        assert_eq!(unpack(z, true).unwrap(), text.as_bytes());
        assert_eq!(pack(b"short"), (b"short".to_vec(), false));
        // Already compressed data (random bytes) is sent as it is.
        let noise = crate::btsync::auth::random(4096).unwrap();
        assert_eq!(pack(&noise), (noise.clone(), false));
        assert!(unpack(b"not zlib".to_vec(), true).is_err());
        assert_eq!(serde_json::to_string(&Msg::Put { p: "a".into(), z: false }).unwrap(), r#"{"t":"put","p":"a"}"#);
    }
}
