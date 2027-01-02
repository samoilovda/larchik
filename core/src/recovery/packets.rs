//! The packets of PAR2 2.0. Whatever is read here comes from a file that may be damaged or made to
//! do harm: a packet counts only with the right sum, and its contents are checked before use.

use crate::proto::Fail;
use md5::{Digest, Md5};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::os::unix::fs::FileExt;
use std::path::Path;

pub const MAGIC: &[u8; 8] = b"PAR2\0PKT";
pub const MAIN: &[u8; 16] = b"PAR 2.0\0Main\0\0\0\0";
pub const DESCRIPTION: &[u8; 16] = b"PAR 2.0\0FileDesc";
pub const CHECKSUMS: &[u8; 16] = b"PAR 2.0\0IFSC\0\0\0\0";
pub const RECOVERY: &[u8; 16] = b"PAR 2.0\0RecvSlic";
pub const CREATOR: &[u8; 16] = b"PAR 2.0\0Creator\0";
pub const HEADER: usize = 64;

/// The most input slices the format has constants for.
pub const SLICES: u64 = 32768;
const SLICE_BYTES: u64 = 1 << 30;
const NAME_BYTES: usize = 255;
/// Packets other than recovery slices are kept in memory.
const KEPT: usize = 64 << 20;

pub type Hash = [u8; 16];

pub fn md5(parts: &[&[u8]]) -> Hash {
    let mut hasher = Md5::new();
    parts.iter().for_each(|part| hasher.update(part));
    hasher.finalize().into()
}

/// The 64 bytes before the body of a packet. `sum` is of the set, the type and the body.
pub fn header(set: &Hash, kind: &[u8; 16], body: u64, sum: &Hash) -> Vec<u8> {
    [&MAGIC[..], &(HEADER as u64 + body).to_le_bytes(), sum, set, kind].concat()
}

pub fn packet(set: &Hash, kind: &[u8; 16], body: &[u8]) -> Vec<u8> {
    let mut packet = header(set, kind, body.len() as u64, &md5(&[set, kind, body]));
    packet.extend_from_slice(body);
    packet
}

/// Only a plain name of a file in one folder.
pub fn plain(name: &[u8]) -> bool {
    !name.is_empty() && name.len() <= NAME_BYTES && name != b"." && name != b".." && !name.iter().any(|&b| matches!(b, b'/' | b'\\' | 0))
}

pub struct Protected {
    pub name: Vec<u8>,
    pub length: u64,
    pub md5: Hash,
    /// MD5 and CRC32 of every slice; None when every copy of the packet is damaged.
    pub sums: Option<Vec<(Hash, u32)>>,
}

pub struct Block {
    pub file: usize,
    pub at: u64,
    pub exponent: u32,
}

pub struct Set {
    pub slice: u64,
    /// In the order their slices are numbered.
    pub files: Vec<Protected>,
    pub blocks: Vec<Block>,
    /// The files the blocks are in.
    pub sources: Vec<File>,
}

impl Set {
    pub fn slices(&self, file: &Protected) -> usize {
        file.length.div_ceil(self.slice) as usize
    }
}

struct Seen {
    set: Hash,
    kind: [u8; 16],
    body: Vec<u8>,
}

#[derive(Default)]
struct Found {
    packets: Vec<Seen>,
    known: HashSet<Hash>,
    kept: usize,
    blocks: Vec<(Hash, Block)>,
}

/// Looks for packets anywhere in the file: after damage the next one need not be where it was.
fn gather(file: &File, number: usize, found: &mut Found) -> Result<(), Fail> {
    let length = file.metadata()?.len();
    let mut window = vec![0; 1 << 16];
    let mut buffer = vec![0; 1 << 20];
    // Where the window starts and how much of it is read: packets can be small and many.
    let (mut base, mut filled) = (0, 0);
    let finder = memchr::memmem::Finder::new(MAGIC);
    let mut at = 0;
    // What may be spent on packets that turn out wrong, so that a made-up file cannot take forever.
    let mut patience = 2 * length + (64 << 20);
    while at + HEADER as u64 <= length {
        if at < base || at + HEADER as u64 > base + filled as u64 {
            (base, filled) = (at, window.len().min((length - at) as usize));
            file.read_exact_at(&mut window[..filled], at)?;
        }
        let Some(offset) = finder.find(&window[(at - base) as usize..filled]) else {
            if base + filled as u64 == length {
                break;
            }
            at = base + (filled - MAGIC.len() + 1) as u64;
            continue;
        };
        at += offset as u64;
        if at + HEADER as u64 > length {
            break;
        }
        let mut head = [0; HEADER];
        file.read_exact_at(&mut head, at)?;
        let size = u64::from_le_bytes(head[8..16].try_into().unwrap());
        let sum: Hash = head[16..32].try_into().unwrap();
        let set: Hash = head[32..48].try_into().unwrap();
        let kind: [u8; 16] = head[48..64].try_into().unwrap();
        let fits = size >= HEADER as u64 && size.is_multiple_of(4) && size <= length - at;
        if !fits || (size > patience && size > 1 << 20) {
            at += MAGIC.len() as u64;
            continue;
        }
        let body = size - HEADER as u64;
        let keep = [MAIN, DESCRIPTION, CHECKSUMS].contains(&&kind);
        let recovery = &kind == RECOVERY && body >= 4 && body - 4 <= SLICE_BYTES;
        if !recovery && !(keep && body <= 4 << 20) {
            at += MAGIC.len() as u64;
            continue;
        }
        let mut hasher = Md5::new();
        hasher.update(&head[32..]);
        let mut data = Vec::new();
        let mut done = 0;
        while done < body {
            let count = buffer.len().min((body - done) as usize);
            file.read_exact_at(&mut buffer[..count], at + HEADER as u64 + done)?;
            hasher.update(&buffer[..count]);
            if keep {
                data.extend_from_slice(&buffer[..count]);
            }
            done += count as u64;
        }
        if Hash::from(hasher.finalize()) != sum {
            patience = patience.saturating_sub(size);
            at += MAGIC.len() as u64;
            continue;
        }
        if recovery {
            let mut exponent = [0; 4];
            file.read_exact_at(&mut exponent, at + HEADER as u64)?;
            if found.blocks.len() < 1 << 17 {
                found.blocks.push((set, Block { file: number, at: at + HEADER as u64 + 4, exponent: u32::from_le_bytes(exponent) }));
            }
        } else if found.known.insert(sum) {
            found.kept += data.len() + HEADER;
            if found.kept > KEPT {
                return Err(Fail::Broken("too many packets".into()));
            }
            found.packets.push(Seen { set, kind, body: data });
        }
        at += size;
    }
    Ok(())
}

/// The .par2 named and the volumes that par2 programs put beside it: name.vol00+01.par2 and so on.
fn family(path: &Path) -> Result<Vec<File>, Fail> {
    let mut sources = vec![File::open(path)?];
    let Some(name) = path.file_name().and_then(|name| name.to_str()) else { return Ok(sources) };
    let lower = name.to_ascii_lowercase();
    let Some(mut stem) = lower.strip_suffix(".par2") else { return Ok(sources) };
    if let Some(at) = stem.rfind(".vol") {
        stem = &stem[..at];
    }
    let (index, volume) = (format!("{stem}.par2"), format!("{stem}.vol"));
    let mut others: Vec<_> = fs::read_dir(folder_of(path))?
        .filter_map(Result::ok)
        .filter(|entry| {
            let other = entry.file_name().to_string_lossy().to_ascii_lowercase();
            entry.file_name() != path.file_name().unwrap()
                && (other == index || other.starts_with(&volume) && other.ends_with(".par2"))
                && entry.file_type().is_ok_and(|kind| kind.is_file())
        })
        .map(|entry| entry.path())
        .collect();
    others.sort();
    sources.extend(others.iter().take(256).filter_map(|path| File::open(path).ok()));
    Ok(sources)
}

pub fn folder_of(path: &Path) -> &Path {
    path.parent().filter(|parent| !parent.as_os_str().is_empty()).unwrap_or(Path::new("."))
}

pub fn read(path: &Path) -> Result<Set, Fail> {
    let sources = family(path)?;
    let mut found = Found::default();
    for (number, file) in sources.iter().enumerate() {
        gather(file, number, &mut found)?;
    }
    if found.packets.is_empty() && found.blocks.is_empty() {
        return Err(Fail::Foreign("not a PAR2 file, or nothing of it is left".into()));
    }
    let damaged = |what: &str| Fail::Broken(format!("the recovery file is too damaged: {what}"));
    let main = found
        .packets
        .iter()
        .find(|seen| &seen.kind == MAIN && md5(&[&seen.body]) == seen.set)
        .ok_or_else(|| damaged("no main packet"))?;
    let set = main.set;
    let body = &main.body;
    if body.len() < 12 {
        return Err(damaged("bad main packet"));
    }
    let slice = u64::from_le_bytes(body[..8].try_into().unwrap());
    let count = u32::from_le_bytes(body[8..12].try_into().unwrap()) as usize;
    if slice == 0 || !slice.is_multiple_of(4) || slice > SLICE_BYTES || count as u64 > SLICES || body.len() - 12 < count * 16 {
        return Err(damaged("bad main packet"));
    }

    let mut descriptions = HashMap::new();
    let mut checksums = HashMap::new();
    for seen in found.packets.iter().filter(|seen| seen.set == set && seen.body.len() >= 16) {
        let id: Hash = seen.body[..16].try_into().unwrap();
        if &seen.kind == DESCRIPTION {
            descriptions.insert(id, &seen.body[16..]);
        } else if &seen.kind == CHECKSUMS {
            checksums.insert(id, &seen.body[16..]);
        }
    }

    let mut files = Vec::new();
    let mut names = HashSet::new();
    let mut total = 0;
    for id in body[12..12 + count * 16].as_chunks::<16>().0 {
        let described = descriptions.get(id).filter(|body| body.len() > 40).ok_or_else(|| damaged("a file has no description"))?;
        let name = &described[40..];
        let name = name[..name.iter().rposition(|&b| b != 0).map_or(0, |at| at + 1)].to_vec();
        if !plain(&name) {
            return Err(Fail::Broken(format!("unsafe name in the recovery file: {}", String::from_utf8_lossy(&name))));
        }
        if !names.insert(name.clone()) {
            return Err(Fail::Broken("one name twice in the recovery file".into()));
        }
        let length = u64::from_le_bytes(described[32..40].try_into().unwrap());
        let slices = length.div_ceil(slice);
        total += slices.min(SLICES + 1);
        if total > SLICES {
            return Err(damaged("too many slices"));
        }
        let sums = checksums
            .get(id)
            .filter(|body| body.len() as u64 == slices * 20)
            .map(|body| body.as_chunks::<20>().0.iter().map(|sum| (sum[..16].try_into().unwrap(), u32::from_le_bytes(sum[16..].try_into().unwrap()))).collect());
        files.push(Protected { name, length, md5: described[..16].try_into().unwrap(), sums });
    }

    // One block of each exponent is as good as any number of them.
    let mut exponents = HashSet::new();
    let blocks = found
        .blocks
        .into_iter()
        .filter(|(of, block)| {
            let mut head = [0; 8];
            // The slice size of the block must be the set's own.
            let whole = block.at >= 68 && sources[block.file].read_exact_at(&mut head, block.at - 68 + 8).is_ok() && u64::from_le_bytes(head) == slice + 68;
            *of == set && whole && block.exponent < 65535 && exponents.insert(block.exponent)
        })
        .map(|(_, block)| block)
        .collect();
    Ok(Set { slice, files, blocks, sources })
}
