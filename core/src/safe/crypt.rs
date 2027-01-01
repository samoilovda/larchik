//! Keys and sealing. See docs/safe-format.md, part "Keys".

use super::{Result, damaged, failed};
use crate::proto::{Fail, available_memory_kb};
use argon2::{Algorithm, Argon2, Params, Version};
use chacha20poly1305::aead::AeadInOut;
use chacha20poly1305::{KeyInit, XChaCha20Poly1305, XNonce};
use sha2::{Digest, Sha256};
use zeroize::{Zeroize, Zeroizing};

pub const NONCE: usize = 24;
pub const TAG: usize = 16;

pub type Key = Zeroizing<[u8; 32]>;

pub fn random<const N: usize>() -> Result<[u8; N]> {
    let mut bytes = [0; N];
    getrandom::fill(&mut bytes).map_err(|error| failed(format!("no random numbers: {error}")))?;
    Ok(bytes)
}

pub fn sha256(data: &[u8]) -> [u8; 32] {
    Sha256::digest(data).into()
}

/// HMAC-SHA-256 of the parts as one message.
pub fn hmac(key: &[u8; 32], parts: &[&[u8]]) -> [u8; 32] {
    let mut pad = Zeroizing::new([0u8; 64]);
    pad[..32].copy_from_slice(key);
    pad.iter_mut().for_each(|byte| *byte ^= 0x36);
    let mut inner = Sha256::new();
    inner.update(&pad[..]);
    parts.iter().for_each(|part| inner.update(part));
    // 0x36 back off, 0x5C on.
    pad.iter_mut().for_each(|byte| *byte ^= 0x36 ^ 0x5C);
    let mut outer = Sha256::new();
    outer.update(&pad[..]);
    outer.update(inner.finalize());
    outer.finalize().into()
}

/// Looks at every byte whatever it finds, so that the time says nothing.
pub fn same(a: &[u8; 32], b: &[u8; 32]) -> bool {
    a.iter().zip(b).fold(0, |all, (a, b)| all | (a ^ b)) == 0
}

fn derive(key: &[u8; 32], label: &str, safe: &[u8; 16]) -> Key {
    Zeroizing::new(hmac(key, &[b"larchik-safe/1/", label.as_bytes(), &[0], safe]))
}

pub struct Keys {
    pub header: Key,
    pub index: Key,
    pub chunk: Key,
    pub name: Key,
    pub cut: Key,
}

impl Keys {
    pub fn new(master: &Key, safe: &[u8; 16]) -> Self {
        let key = |label| derive(master, label, safe);
        Self { header: key("header"), index: key("index"), chunk: key("chunk"), name: key("name"), cut: key("cut") }
    }
}

/// Adds the tag at the end.
pub fn seal(key: &[u8; 32], nonce: &[u8; NONCE], aad: &[u8], data: &mut Vec<u8>) -> Result<()> {
    // Or the tag would move the plain text and leave a copy behind.
    data.reserve_exact(TAG);
    XChaCha20Poly1305::new(key.into()).encrypt_in_place(&XNonce::from(*nonce), aad, data).map_err(|_| failed("too much to seal"))
}

/// Takes the tag off. What does not fit is an error, and the data is not to be used.
pub fn unseal(key: &[u8; 32], nonce: &[u8; NONCE], aad: &[u8], data: &mut Vec<u8>) -> Result<()> {
    XChaCha20Poly1305::new(key.into()).decrypt_in_place(&XNonce::from(*nonce), aad, data).map_err(|_| damaged("the seal does not match"))
}

/// What Argon2id costs.
#[derive(Clone, Copy, PartialEq, Debug)]
pub struct Cost {
    pub memory_kib: u32,
    pub passes: u32,
}

const LEAST_KIB: u32 = 64 << 10;
const MOST_KIB: u32 = 1 << 20;

impl Cost {
    /// Less memory is made up for with passes.
    pub fn usual() -> Self {
        let free = available_memory_kb().unwrap_or(usize::MAX);
        let (memory_kib, passes) = if free / 2 >= 256 << 10 {
            (256 << 10, 3)
        } else if free / 2 >= 128 << 10 {
            (128 << 10, 6)
        } else {
            (LEAST_KIB, 12)
        };
        Self { memory_kib, passes }
    }

    /// The file says how much work to do, and it may have been written to stop the phone, or to make guessing cheap.
    pub fn allowed(&self) -> bool {
        (LEAST_KIB..=MOST_KIB).contains(&self.memory_kib) && (3..=16).contains(&self.passes) && self.memory_kib as u64 * self.passes as u64 <= 4 << 20
    }
}

fn stretch(password: &[u8], salt: &[u8; 16], cost: Cost) -> Result<Key> {
    if !cost.allowed() {
        return Err(Fail::Safe(25, "the file asks for an unreasonable amount of work".into()));
    }
    let memory = || Fail::Safe(25, format!("not enough memory: {} MB needed", cost.memory_kib >> 10));
    // Past this Android kills the app instead of refusing.
    if available_memory_kb().is_some_and(|free| free < cost.memory_kib as usize) {
        return Err(memory());
    }
    let params = Params::new(cost.memory_kib, cost.passes, 1, Some(32)).map_err(|error| failed(error.to_string()))?;
    let mut blocks = Vec::new();
    blocks.try_reserve_exact(params.block_count()).map_err(|_| memory())?;
    blocks.resize(params.block_count(), argon2::Block::new());
    let mut out = Zeroizing::new([0; 32]);
    let done = Argon2::new(Algorithm::Argon2id, Version::V0x13, params).hash_password_into_with_memory(password, salt, &mut out[..], &mut blocks[..]);
    blocks.iter_mut().for_each(Zeroize::zeroize);
    done.map_err(|error| failed(error.to_string()))?;
    Ok(out)
}

pub const SLOT: usize = 128;

/// One password's way to the master key, as it is in the file.
pub type Slot = [u8; SLOT];

fn wrapping(password: &[u8], safe: &[u8; 16], head: &[u8]) -> Result<(Key, Vec<u8>)> {
    let number = |at: usize| u32::from_le_bytes([head[at], head[at + 1], head[at + 2], head[at + 3]]);
    if number(12) != 1 {
        return Err(Fail::Safe(25, "the file asks for an unreasonable amount of work".into()));
    }
    let mut salt = [0; 16];
    salt.copy_from_slice(&head[16..32]);
    let stretched = stretch(password, &salt, Cost { memory_kib: number(4), passes: number(8) })?;
    let key = derive(&stretched, "wrap", safe);
    Ok((key, [b"larchik-safe/1/wrap\0", &safe[..], head].concat()))
}

pub fn wrap(master: &Key, password: &[u8], safe: &[u8; 16], cost: Cost) -> Result<Slot> {
    let mut slot = [0; SLOT];
    for (at, number) in [(0, 1), (4, cost.memory_kib), (8, cost.passes), (12, 1)] {
        slot[at..at + 4].copy_from_slice(&number.to_le_bytes());
    }
    slot[16..32].copy_from_slice(&random::<16>()?);
    let nonce = random()?;
    slot[32..56].copy_from_slice(&nonce);
    let (key, aad) = wrapping(password, safe, &slot[..32])?;
    let mut sealed = Vec::with_capacity(32 + TAG);
    sealed.extend_from_slice(&master[..]);
    seal(&key, &nonce, &aad, &mut sealed)?;
    slot[56..104].copy_from_slice(&sealed);
    Ok(slot)
}

/// None when the slot is empty or the password is not its password.
pub fn unwrap(slot: &Slot, password: &[u8], safe: &[u8; 16]) -> Result<Option<Key>> {
    match slot[..4] {
        [0, 0, 0, 0] => return Ok(None),
        [1, 0, 0, 0] => {}
        _ => return Err(Fail::Foreign("made by a newer version".into())),
    }
    let (key, aad) = wrapping(password, safe, &slot[..32])?;
    let mut nonce = [0; NONCE];
    nonce.copy_from_slice(&slot[32..56]);
    let mut data = slot[56..104].to_vec();
    if unseal(&key, &nonce, &aad, &mut data).is_err() {
        return Ok(None);
    }
    let mut master = Zeroizing::new([0; 32]);
    master.copy_from_slice(&data);
    data.zeroize();
    Ok(Some(master))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(text: &str) -> Vec<u8> {
        (0..text.len()).step_by(2).map(|at| u8::from_str_radix(&text[at..at + 2], 16).unwrap()).collect()
    }

    fn key(from: u8) -> Key {
        Zeroizing::new(std::array::from_fn(|i| from + i as u8))
    }

    #[test]
    fn hmac_is_hmac() {
        // RFC 4231, cases 1 and 2. A short key is padded with zeros, so 32 bytes will do.
        let mut key = [0; 32];
        key[..20].fill(0x0b);
        assert_eq!(hmac(&key, &[b"Hi ", b"There"])[..], hex("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"));
        let mut key = [0; 32];
        key[..4].copy_from_slice(b"Jefe");
        assert_eq!(hmac(&key, &[b"what do ya want for nothing?"])[..], hex("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"));
    }

    #[test]
    fn sealing_is_xchacha20_poly1305() {
        // draft-irtf-cfrg-xchacha, A.3.1.
        let nonce: [u8; 24] = std::array::from_fn(|i| 0x40 + i as u8);
        let text = b"Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.";
        let aad = hex("50515253c0c1c2c3c4c5c6c7");
        let mut data = text.to_vec();
        seal(&key(0x80), &nonce, &aad, &mut data).unwrap();
        assert_eq!(data[..16], hex("bd6d179d3e83d43b9576579493c0e939"));
        assert_eq!(data[text.len()..], hex("c0875924c1c7987947deafd8780acf49"));
        let mut back = data.clone();
        unseal(&key(0x80), &nonce, &aad, &mut back).unwrap();
        assert_eq!(back, text);
        for at in 0..data.len() {
            let mut bad = data.clone();
            bad[at] ^= 1;
            assert!(unseal(&key(0x80), &nonce, &aad, &mut bad).is_err());
        }
    }

    #[test]
    fn stretching_is_argon2id() {
        // The reference implementation gives the same: argon2id, t=2, m=65536, p=1, "password", "somesalt".
        let params = Params::new(1 << 16, 2, 1, Some(32)).unwrap();
        let mut out = [0; 32];
        Argon2::new(Algorithm::Argon2id, Version::V0x13, params).hash_password_into(b"password", b"somesalt", &mut out).unwrap();
        assert_eq!(out[..], hex("09316115d5cf24ed5a15a31a3ba326e5cf32edc24702987c02b6566f61913cf7"));
    }

    #[test]
    fn keys_follow_the_document() {
        // Counted apart, with hmac and hashlib of Python.
        let safe = std::array::from_fn(|i| i as u8);
        let keys = Keys::new(&key(0), &safe);
        for (key, known) in [
            (&keys.header, "4c5b2438e40aaca67eca7126b02b885190b276c252f8954aada063224fd9ce98"),
            (&keys.index, "8a4158f0e1d5929822a095d10bc44a4509d757efedc3cdc3c7a4aac0e4bfdcce"),
            (&keys.chunk, "b3bdd20f80e530ba39369370674182dcbaa3853f57c2803c2ef330e49904ad29"),
            (&keys.name, "1da76aa23064d1feb4ffc11bef2656bac418457b56094431e53dbc1bba1690bf"),
            (&keys.cut, "27e9dc41e1337ce848d47a87d26517489cfd14898166162c1e64892b04d8779c"),
            (&derive(&key(0), "wrap", &safe), "afd989a19f1d3a6a29b5e5400abc8f2c0b7e821f328850eac960b1cb1a940bb2"),
        ] {
            assert_eq!(key[..], hex(known));
        }
    }

    #[test]
    fn only_the_password_opens_a_slot() {
        let (master, safe) = (key(7), [9; 16]);
        let slot = wrap(&master, "пароль".as_bytes(), &safe, Cost { memory_kib: 64 << 10, passes: 3 }).unwrap();
        assert_eq!(unwrap(&slot, "пароль".as_bytes(), &safe).unwrap().unwrap()[..], master[..]);
        assert!(unwrap(&slot, b"other", &safe).unwrap().is_none());
        assert!(unwrap(&slot, "пароль".as_bytes(), &[8; 16]).unwrap().is_none());
        let mut more = slot;
        more[8] = 4;
        assert!(unwrap(&more, "пароль".as_bytes(), &safe).unwrap().is_none());
    }

    #[test]
    fn a_file_cannot_ask_for_anything() {
        for (memory_kib, passes, allowed) in [
            (256 << 10, 3, true),
            (64 << 10, 3, true),
            (1 << 20, 4, true),
            (1 << 20, 5, false),
            ((1 << 20) + 1, 3, false),
            (u32::MAX, 3, false),
            (64 << 10, 17, false),
            (64 << 10, 2, false),
            ((64 << 10) - 1, 3, false),
            (0, 0, false),
        ] {
            assert_eq!(Cost { memory_kib, passes }.allowed(), allowed, "{memory_kib} {passes}");
        }
    }
}
