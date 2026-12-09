//! Keys and proofs for pairing and sync.
//!
//! Pairing: this computer shows a one-time 6-digit code; both sides derive
//! a key from it and prove to each other that they know it (HMAC over both
//! sides' fresh nonces), so the code itself never travels. The computer
//! then hands the phone a random 32-byte secret, the key of every later
//! sync. The Bluetooth link of paired (bonded) devices is encrypted, and
//! the code can be tried only a few times before it is thrown away.

use hmac::{Hmac, KeyInit, Mac};
use sha2::{Digest, Sha256};

/// Labels so a proof made by one side can't be replayed as the other's.
pub const PHONE: &str = "rusidian-phone";
pub const PC: &str = "rusidian-pc";

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn unhex(s: &str) -> Option<Vec<u8>> {
    if !s.len().is_multiple_of(2) {
        return None;
    }
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(s.get(i..i + 2)?, 16).ok()).collect()
}

pub fn sha256_hex(data: &[u8]) -> String {
    hex(&Sha256::digest(data))
}

/// `n` random bytes from the OS.
pub fn random(n: usize) -> Result<Vec<u8>, String> {
    let mut buf = vec![0u8; n];
    getrandom::fill(&mut buf).map_err(|e| format!("난수를 만들 수 없습니다: {e}"))?;
    Ok(buf)
}

pub fn random_hex(n: usize) -> Result<String, String> {
    Ok(hex(&random(n)?))
}

/// A 6-digit one-time code.
pub fn new_code() -> Result<String, String> {
    let b = random(4)?;
    Ok(format!("{:06}", u32::from_be_bytes([b[0], b[1], b[2], b[3]]) % 1_000_000))
}

/// The key both sides derive from the code while pairing.
pub fn pair_key(code: &str) -> Vec<u8> {
    let digits: String = code.chars().filter(char::is_ascii_digit).collect();
    Sha256::digest(format!("rusidian-pair:{digits}").as_bytes()).to_vec()
}

/// `HMAC-SHA256(key, "label|a|b")` as hex.
pub fn mac(key: &[u8], label: &str, a: &str, b: &str) -> String {
    let mut m = <Hmac<Sha256> as KeyInit>::new_from_slice(key).expect("HMAC takes any key length");
    m.update(format!("{label}|{a}|{b}").as_bytes());
    hex(&m.finalize().into_bytes())
}

/// Compare two proofs without leaking where they differ.
pub fn same(a: &str, b: &str) -> bool {
    a.len() == b.len() && a.bytes().zip(b.bytes()).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hex_round_trip() {
        assert_eq!(hex(&[0, 15, 255]), "000fff");
        assert_eq!(unhex("000fff").unwrap(), [0, 15, 255]);
        assert!(unhex("0").is_none());
        assert!(unhex("zz").is_none());
    }

    /// Fixed values the Kotlin side must reproduce (`BtSync.kt`).
    #[test]
    fn known_values() {
        assert_eq!(sha256_hex(b"abc"), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        let key = pair_key("012 345");
        assert_eq!(key, pair_key("012345"));
        assert_eq!(hex(&key), sha256_hex(b"rusidian-pair:012345"));
        // RFC 4231 test case 2.
        let mut m = <Hmac<Sha256> as KeyInit>::new_from_slice(b"Jefe").unwrap();
        m.update(b"what do ya want for nothing?");
        assert_eq!(hex(&m.finalize().into_bytes()), "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
    }

    #[test]
    fn codes_and_comparison() {
        let c = new_code().unwrap();
        assert_eq!(c.len(), 6);
        assert!(c.chars().all(|ch| ch.is_ascii_digit()));
        assert!(same("abc", "abc"));
        assert!(!same("abc", "abd"));
        assert!(!same("abc", "ab"));
        assert_ne!(mac(b"k", PHONE, "a", "b"), mac(b"k", PC, "a", "b"));
    }
}
