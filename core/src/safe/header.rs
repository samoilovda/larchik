//! The two header slots: which state is the newest, and what its password is.

use super::crypt::{Keys, NONCE, SLOT, Slot, hmac, same, sha256};
use super::{Result, damaged};
use crate::proto::Fail;
use std::fs::File;
use std::io::{ErrorKind, Read, Seek, SeekFrom};

pub const BLOCK: usize = 4096;
/// A slot is one block over and over: a bad sector does not take the newest state away.
const COPIES: usize = 4;
const SLOT_BYTES: usize = BLOCK * COPIES;
/// Records start here.
pub const START: u64 = 2 * SLOT_BYTES as u64;
const MAGIC: &[u8; 8] = b"LARCHIK\x1A";
const PROOF: usize = 4032;
const SUM: usize = 4064;

#[derive(Clone, Default)]
pub struct Place {
    pub offset: u64,
    pub len: u64,
    pub nonce: [u8; NONCE],
}

#[derive(Clone)]
pub struct Header {
    pub safe: [u8; 16],
    pub number: u64,
    pub end: u64,
    pub index: [Place; 2],
    pub slots: [Slot; 8],
}

impl Header {
    /// What to write into a slot, and the proof by which this state is known.
    pub fn bytes(&self, keys: &Keys) -> (Vec<u8>, [u8; 32]) {
        let mut out = Vec::with_capacity(SLOT_BYTES);
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&1u64.to_le_bytes());
        out.extend_from_slice(&self.safe);
        out.extend_from_slice(&self.number.to_le_bytes());
        out.extend_from_slice(&self.end.to_le_bytes());
        for place in &self.index {
            out.extend_from_slice(&place.offset.to_le_bytes());
            out.extend_from_slice(&place.len.to_le_bytes());
            out.extend_from_slice(&place.nonce);
        }
        self.slots.iter().for_each(|slot| out.extend_from_slice(slot));
        out.resize(PROOF, 0);
        let proof = hmac(&keys.header, &[&out]);
        out.extend_from_slice(&proof);
        out.extend_from_slice(&sha256(&out));
        (out.repeat(COPIES), proof)
    }

    fn parse(block: &[u8]) -> Self {
        let number = |at: usize| u64::from_le_bytes(std::array::from_fn(|i| block[at + i]));
        let place = |at: usize| Place { offset: number(at), len: number(at + 8), nonce: std::array::from_fn(|i| block[at + 16 + i]) };
        Self {
            safe: std::array::from_fn(|i| block[16 + i]),
            number: number(32),
            end: number(40),
            index: [place(48), place(88)],
            slots: std::array::from_fn(|slot| std::array::from_fn(|i| block[128 + slot * SLOT + i])),
        }
    }
}

/// A header whose checksum is right. Whether it is a true one only the key can tell.
pub struct Head {
    pub header: Header,
    pub slot: usize,
    block: Vec<u8>,
}

impl Head {
    pub fn proven(&self, keys: &Keys) -> bool {
        same(&hmac(&keys.header, &[&self.block[..PROOF]]), &self.proof())
    }

    pub fn proof(&self) -> [u8; 32] {
        std::array::from_fn(|i| self.block[PROOF + i])
    }
}

pub struct Heads {
    /// The newest first.
    pub heads: Vec<Head>,
    /// Some copy is not as it was written.
    pub worn: bool,
}

pub fn read(mut file: &File) -> Result<Heads> {
    let mut all = vec![0; START as usize];
    file.seek(SeekFrom::Start(0))?;
    let mut got = 0;
    while got < all.len() {
        match file.read(&mut all[got..]) {
            Ok(0) => break,
            Ok(count) => got += count,
            Err(error) if error.kind() == ErrorKind::Interrupted => {}
            // A sector that cannot be read is zeros: another copy may be fine.
            Err(_) => got = (got / BLOCK + 1) * BLOCK,
        }
        file.seek(SeekFrom::Start(got as u64))?;
    }
    let mut heads: Vec<Head> = Vec::new();
    let (mut ours, mut newer) = (false, false);
    for (at, block) in all.as_chunks::<BLOCK>().0.iter().enumerate() {
        let known = block.starts_with(MAGIC);
        ours |= known;
        if !known || sha256(&block[..SUM])[..] != block[SUM..] {
            continue;
        }
        if block[8..16] != 1u64.to_le_bytes() {
            newer = true;
            continue;
        }
        heads.push(Head { header: Header::parse(block), slot: at / COPIES, block: block.to_vec() });
    }
    if newer {
        return Err(Fail::Foreign("made by a newer version".into()));
    }
    if heads.is_empty() {
        return Err(if ours { damaged("the header is damaged") } else { Fail::Foreign("not a safe".into()) });
    }
    let worn = heads.len() < 2 * COPIES || [0, 1].iter().any(|slot| {
        let mut blocks = heads.iter().filter(|head| head.slot == *slot).map(|head| &head.block);
        let first = blocks.next();
        blocks.any(|block| Some(block) != first)
    });
    heads.sort_by_key(|head| std::cmp::Reverse(head.header.number));
    Ok(Heads { heads, worn })
}
