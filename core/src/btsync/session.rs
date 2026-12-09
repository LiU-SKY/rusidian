//! This computer's side of one connection from a phone: the handshake,
//! then the phone as a [`Peer`] driven over the connection.

use super::auth;
use super::engine::Peer;
use super::proto::{self, Entry, Mode, Msg, Summary, VERSION};
use std::io::{Read, Write};

/// Shown to the phone (and returned here) when its proof doesn't match.
pub const BAD_PROOF: &str = "코드가 맞지 않습니다.";

/// Who this computer is, as the phone will show it.
pub struct Me {
    pub id: String,
    pub name: String,
}

/// A phone that passed the handshake.
pub struct Accepted {
    pub device: String,
    pub name: String,
    pub mode: Mode,
    key: Vec<u8>,
    phone_nonce: String,
    pc_nonce: String,
}

/// Read the phone's `hello`, ask `key_for` which key it must prove (an
/// error there is sent to the phone), and check its proof. A wrong proof
/// fails with [`BAD_PROOF`].
pub fn accept<S: Read + Write>(
    s: &mut S,
    me: &Me,
    key_for: &mut dyn FnMut(&str, Mode) -> Result<Vec<u8>, String>,
) -> Result<Accepted, String> {
    let (device, name, mode, phone_nonce) = match proto::recv::<Msg>(s)? {
        Msg::Hello { v, device, name, mode, nonce } if v == VERSION => (device, name, mode, nonce),
        Msg::Hello { .. } => return refuse(s, "PC와 휴대폰의 Rusidian 버전을 맞춰 주세요.".into()),
        other => return Err(format!("예상하지 못한 메시지: {other:?}")),
    };
    if device.is_empty() || phone_nonce.len() < 16 {
        return refuse(s, "잘못된 요청입니다.".into());
    }
    let key = match key_for(&device, mode) {
        Ok(k) => k,
        Err(e) => return refuse(s, e),
    };
    let pc_nonce = auth::random_hex(16)?;
    proto::send(s, &Msg::Challenge { nonce: pc_nonce.clone(), pc: me.id.clone(), name: me.name.clone() })?;
    let mac = match proto::recv::<Msg>(s)? {
        Msg::Proof { mac } => mac,
        Msg::Error { msg } => return Err(msg),
        other => return Err(format!("예상하지 못한 메시지: {other:?}")),
    };
    if !auth::same(&mac, &auth::mac(&key, auth::PHONE, &pc_nonce, &phone_nonce)) {
        let msg = match mode {
            Mode::Pair => BAD_PROOF.to_string(),
            Mode::Sync => "이 PC와 짝지은 정보가 맞지 않습니다. 휴대폰에서 다시 연결하세요.".to_string(),
        };
        let _ = proto::send(s, &Msg::Error { msg });
        return Err(BAD_PROOF.into());
    }
    Ok(Accepted { device, name, mode, key, phone_nonce, pc_nonce })
}

fn refuse<S: Write, T>(s: &mut S, msg: String) -> Result<T, String> {
    let _ = proto::send(s, &Msg::Error { msg: msg.clone() });
    Err(msg)
}

impl Accepted {
    /// Prove this computer knows the key too; when pairing, hand over the
    /// long-term `secret`.
    pub fn confirm<S: Write>(&self, s: &mut S, secret: Option<String>, vault: &str) -> Result<(), String> {
        let mac = auth::mac(&self.key, auth::PC, &self.phone_nonce, &self.pc_nonce);
        proto::send(s, &Msg::Ok { mac, secret, vault: vault.to_string() })
    }
}

/// The phone at the other end of the connection.
pub struct Remote<'a, S: Read + Write>(pub &'a mut S);

impl<S: Read + Write> Remote<'_, S> {
    fn reply(&mut self) -> Result<Msg, String> {
        match proto::recv::<Msg>(self.0)? {
            Msg::Error { msg } => Err(format!("휴대폰: {msg}")),
            m => Ok(m),
        }
    }

    fn done(&mut self) -> Result<(), String> {
        match self.reply()? {
            Msg::Done => Ok(()),
            other => Err(format!("예상하지 못한 메시지: {other:?}")),
        }
    }

    pub fn bye(&mut self, summary: &Summary) -> Result<(), String> {
        proto::send(self.0, &Msg::Bye { summary: summary.clone() })
    }

    /// Tell the phone why the sync stopped.
    pub fn fail(&mut self, msg: &str) {
        let _ = proto::send(self.0, &Msg::Error { msg: msg.to_string() });
    }
}

impl<S: Read + Write> Peer for Remote<'_, S> {
    fn list(&mut self) -> Result<Vec<Entry>, String> {
        proto::send(self.0, &Msg::List)?;
        match self.reply()? {
            Msg::Files { files } => Ok(files),
            other => Err(format!("예상하지 못한 메시지: {other:?}")),
        }
    }

    fn get(&mut self, path: &str) -> Result<Vec<u8>, String> {
        proto::send(self.0, &Msg::Get { p: path.into() })?;
        match self.reply()? {
            Msg::Data { p } if p == path => proto::recv_bytes(self.0),
            other => Err(format!("예상하지 못한 메시지: {other:?}")),
        }
    }

    fn put(&mut self, path: &str, data: &[u8]) -> Result<(), String> {
        proto::send(self.0, &Msg::Put { p: path.into() })?;
        proto::send_bytes(self.0, data)?;
        self.done()
    }

    fn del(&mut self, path: &str) -> Result<(), String> {
        proto::send(self.0, &Msg::Del { p: path.into() })?;
        self.done()
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::super::engine::{self, NoHooks, Peer, State};
    use super::*;
    use std::os::unix::net::UnixStream;
    use std::path::Path;

    /// A phone written the way `BtSync.kt` works, over a real socket pair.
    fn fake_phone(mut s: UnixStream, mode: Mode, key: Vec<u8>, dir: &Path) -> Result<(Option<String>, Summary), String> {
        let nonce = auth::random_hex(16)?;
        proto::send(&mut s, &Msg::Hello { v: VERSION, device: "phone-1".into(), name: "갤럭시".into(), mode, nonce: nonce.clone() })?;
        let pc_nonce = match proto::recv::<Msg>(&mut s)? {
            Msg::Challenge { nonce, .. } => nonce,
            Msg::Error { msg } => return Err(msg),
            m => return Err(format!("{m:?}")),
        };
        proto::send(&mut s, &Msg::Proof { mac: auth::mac(&key, auth::PHONE, &pc_nonce, &nonce) })?;
        let secret = match proto::recv::<Msg>(&mut s)? {
            Msg::Ok { mac, secret, .. } => {
                assert!(auth::same(&mac, &auth::mac(&key, auth::PC, &nonce, &pc_nonce)));
                secret
            }
            Msg::Error { msg } => return Err(msg),
            m => return Err(format!("{m:?}")),
        };
        let mut files = engine::tests::DirPeer(dir.to_path_buf());
        loop {
            match proto::recv::<Msg>(&mut s)? {
                Msg::List => proto::send(&mut s, &Msg::Files { files: files.list()? })?,
                Msg::Get { p } => {
                    let data = files.get(&p)?;
                    proto::send(&mut s, &Msg::Data { p })?;
                    proto::send_bytes(&mut s, &data)?;
                }
                Msg::Put { p } => {
                    let data = proto::recv_bytes(&mut s)?;
                    files.put(&p, &data)?;
                    proto::send(&mut s, &Msg::Done)?;
                }
                Msg::Del { p } => {
                    files.del(&p)?;
                    proto::send(&mut s, &Msg::Done)?;
                }
                Msg::Bye { summary } => return Ok((secret, summary)),
                m => return Err(format!("{m:?}")),
            }
        }
    }

    fn me() -> Me {
        Me { id: "pc-1".into(), name: "PAKA-PC".into() }
    }

    #[test]
    fn pair_then_sync_over_a_socket() {
        let dir = tempfile::tempdir().unwrap();
        let (pc, phone) = (dir.path().join("pc"), dir.path().join("phone"));
        engine::tests::write(&pc, "Daily/a.md", "from pc");
        engine::tests::write(&phone, "Daily/b.md", "from phone");
        let folders = vec!["Daily".to_string()];

        let (mut server, client) = UnixStream::pair().unwrap();
        let phone_dir = phone.clone();
        let t = std::thread::spawn(move || fake_phone(client, Mode::Pair, auth::pair_key("123456"), &phone_dir));
        let acc = accept(&mut server, &me(), &mut |device, mode| {
            assert_eq!((device, mode), ("phone-1", Mode::Pair));
            Ok(auth::pair_key("123456"))
        })
        .unwrap();
        assert_eq!(acc.name, "갤럭시");
        let secret = auth::random_hex(32).unwrap();
        acc.confirm(&mut server, Some(secret.clone()), "vault").unwrap();
        let mut state = State::default();
        let mut remote = Remote(&mut server);
        let summary = engine::run(&pc, &folders, &mut state, &mut remote, &NoHooks, "s").unwrap();
        remote.bye(&summary).unwrap();
        let (got_secret, phone_summary) = t.join().unwrap().unwrap();
        assert_eq!(got_secret, Some(secret.clone()));
        assert_eq!(phone_summary, summary);
        assert_eq!((summary.sent, summary.received), (1, 1));
        assert_eq!(engine::tests::read(&phone, "Daily/a.md").unwrap(), "from pc");
        assert_eq!(engine::tests::read(&pc, "Daily/b.md").unwrap(), "from phone");

        // A later sync proves the secret instead of the code.
        let (mut server, client) = UnixStream::pair().unwrap();
        let key = auth::unhex(&secret).unwrap();
        let k2 = key.clone();
        let t = std::thread::spawn(move || fake_phone(client, Mode::Sync, k2, &phone));
        let acc = accept(&mut server, &me(), &mut |_, _| Ok(key.clone())).unwrap();
        acc.confirm(&mut server, None, "vault").unwrap();
        Remote(&mut server).bye(&Summary::default()).unwrap();
        assert_eq!(t.join().unwrap().unwrap().0, None);
    }

    #[test]
    fn wrong_code_is_refused_on_both_sides() {
        let dir = tempfile::tempdir().unwrap();
        let (mut server, client) = UnixStream::pair().unwrap();
        let d = dir.path().to_path_buf();
        let t = std::thread::spawn(move || fake_phone(client, Mode::Pair, auth::pair_key("000000"), &d));
        let err = accept(&mut server, &me(), &mut |_, _| Ok(auth::pair_key("123456"))).err().unwrap();
        assert_eq!(err, BAD_PROOF);
        assert_eq!(t.join().unwrap().unwrap_err(), BAD_PROOF);
    }

    #[test]
    fn unknown_phone_hears_why() {
        let dir = tempfile::tempdir().unwrap();
        let (mut server, client) = UnixStream::pair().unwrap();
        let d = dir.path().to_path_buf();
        let t = std::thread::spawn(move || fake_phone(client, Mode::Sync, vec![1], &d));
        let err = accept(&mut server, &me(), &mut |_, _| Err("짝지은 적 없는 휴대폰입니다.".into())).err().unwrap();
        assert_eq!(err, "짝지은 적 없는 휴대폰입니다.");
        assert_eq!(t.join().unwrap().unwrap_err(), "짝지은 적 없는 휴대폰입니다.");
    }
}
