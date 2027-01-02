//! The file itself: records, the index, and the order in which a change reaches the disk.

use super::crypt::{Key, Keys, NONCE, Slot, TAG, hmac, random, seal, unseal, unwrap};
use super::cut::{Cutter, MOST};
use super::header::{self, BLOCK, Head, Header, Heads, Place, START};
use super::{Bytes, Result, damaged, failed, refused, room};
use crate::proto::Fail;
use flate2::Compression;
use flate2::bufread::{DeflateDecoder, DeflateEncoder};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File, OpenOptions, TryLockError};
use std::sync::Mutex;
use std::io::{ErrorKind, Read};
use std::os::unix::fs::{FileExt, MetadataExt};
use std::path::{Path, PathBuf};
use zeroize::Zeroizing;

/// Name of a record: a keyed hash of what is in it.
pub type Id = [u8; 32];

pub const DATA: u8 = 1;
pub const NODE: u8 = 2;
const MOST_NODE: usize = 256 << 20;
const MOST_INDEX: u64 = 1 << 30;
/// What a record has besides the data: nonce, method, tag.
const EXTRA: usize = NONCE + 1 + TAG;
const BUFFER: usize = 4 << 20;

#[derive(Clone, Copy)]
pub struct Record {
    pub kind: u8,
    pub offset: u64,
    /// Where the second copy is, or 0.
    pub copy: u64,
    pub stored: u32,
    pub plain: u32,
}

#[derive(Clone)]
pub struct Snapshot {
    pub number: u64,
    pub made: i64,
    pub files: u64,
    pub bytes: u64,
    /// Files that could not be read.
    pub missed: u32,
    pub root: Id,
    pub label: String,
}

#[derive(Default)]
pub struct Index {
    pub root: Id,
    pub next: u64,
    pub snapshots: Vec<Snapshot>,
    pub records: HashMap<Id, Record>,
}

impl Index {
    fn bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.len());
        out.extend_from_slice(&self.root);
        out.extend_from_slice(&self.next.to_le_bytes());
        out.extend_from_slice(&(self.snapshots.len() as u32).to_le_bytes());
        for snapshot in &self.snapshots {
            out.extend_from_slice(&snapshot.number.to_le_bytes());
            out.extend_from_slice(&snapshot.made.to_le_bytes());
            out.extend_from_slice(&snapshot.files.to_le_bytes());
            out.extend_from_slice(&snapshot.bytes.to_le_bytes());
            out.extend_from_slice(&snapshot.missed.to_le_bytes());
            out.extend_from_slice(&snapshot.root);
            out.extend_from_slice(&(snapshot.label.len() as u16).to_le_bytes());
            out.extend_from_slice(snapshot.label.as_bytes());
        }
        out.extend_from_slice(&(self.records.len() as u32).to_le_bytes());
        for (id, record) in self.in_order() {
            out.extend_from_slice(&id);
            out.push(record.kind);
            out.extend_from_slice(&record.offset.to_le_bytes());
            out.extend_from_slice(&record.copy.to_le_bytes());
            out.extend_from_slice(&record.stored.to_le_bytes());
            out.extend_from_slice(&record.plain.to_le_bytes());
        }
        out
    }

    /// Known before the offsets are.
    fn len(&self) -> usize {
        48 + self.snapshots.iter().map(|snapshot| 70 + snapshot.label.len()).sum::<usize>() + self.records.len() * 57
    }

    pub fn in_order(&self) -> Vec<(Id, Record)> {
        let mut records: Vec<_> = self.records.iter().map(|(id, record)| (*id, *record)).collect();
        records.sort_unstable_by_key(|(_, record)| record.offset);
        records
    }

    fn parse(data: &[u8], end: u64) -> Result<Self> {
        let mut from = Bytes(data);
        let mut index = Index { root: from.array()?, next: from.u64()?, ..Self::default() };
        for _ in 0..from.u32()? {
            let snapshot = Snapshot {
                number: from.u64()?,
                made: from.u64()? as i64,
                files: from.u64()?,
                bytes: from.u64()?,
                missed: from.u32()?,
                root: from.array()?,
                label: from.name()?,
            };
            index.snapshots.push(snapshot);
        }
        for _ in 0..from.u32()? {
            let id = from.array()?;
            let record = Record { kind: from.u8()?, offset: from.u64()?, copy: from.u64()?, stored: from.u32()?, plain: from.u32()? };
            let inside = |offset: u64| offset >= START && offset.checked_add(record.stored as u64).is_some_and(|last| last <= end);
            let most = match record.kind {
                DATA => MOST,
                NODE => MOST_NODE,
                _ => return Err(damaged("the index makes no sense")),
            };
            let (stored, plain) = (record.stored as usize, record.plain as usize);
            let sound = inside(record.offset) && (record.copy == 0 || inside(record.copy)) && plain <= most && (EXTRA..=plain + EXTRA).contains(&stored);
            if !sound || index.records.insert(id, record).is_some() {
                return Err(damaged("the index makes no sense"));
            }
        }
        if from.0.iter().any(|&byte| byte != 0) {
            return Err(damaged("the index makes no sense"));
        }
        Ok(index)
    }
}

/// A change under way.
struct Change {
    /// The file is cut back to this if the change fails.
    start: u64,
    /// Where the buffer goes.
    at: u64,
    buffer: Vec<u8>,
    /// New nodes, to be written once more.
    nodes: Vec<(Id, Vec<u8>)>,
    /// Records written or read back during this change.
    good: HashSet<Id>,
    /// From here on the new state may be on the disk, and its data must stay.
    done: bool,
}

pub struct Safe {
    pub path: PathBuf,
    file: File,
    pub master: Key,
    pub keys: Keys,
    pub cutter: Cutter,
    pub header: Header,
    slot: usize,
    /// Which key slot the password opened.
    pub opened: usize,
    pub proof: [u8; 32],
    /// The committed end in the other slot, if that slot is whole.
    other: Option<u64>,
    pub worn: bool,
    pub index: Index,
    change: Option<Change>,
}

/// Opens the file, for a change also locks it.
pub fn file(path: &Path, change: bool) -> Result<(PathBuf, File)> {
    // A rename must replace the file and not a link to it.
    let path = fs::canonicalize(path)?;
    let file = OpenOptions::new().read(true).write(change).open(&path)?;
    let meta = file.metadata()?;
    if !meta.is_file() {
        return Err(Fail::Foreign("not a safe".into()));
    }
    if change {
        lock(&file)?;
        // Compaction may have put a new file here in the meantime.
        let now = fs::metadata(&path)?;
        if (now.dev(), now.ino()) != (meta.dev(), meta.ino()) {
            return Err(busy());
        }
    }
    Ok((path, file))
}

fn busy() -> Fail {
    Fail::Safe(21, "another change is under way".into())
}

/// One writer at a time. The storage that Android shares between apps knows no locks: there one file in the folder
/// this program is started in stands for all the safes. Larchik always starts it in its own cache.
fn lock(file: &File) -> Result<()> {
    static HELD: Mutex<Option<File>> = Mutex::new(None);
    let cannot = |error| failed(format!("cannot lock: {error}"));
    match file.try_lock() {
        Ok(()) => return Ok(()),
        Err(TryLockError::WouldBlock) => return Err(busy()),
        Err(TryLockError::Error(error)) if error.kind() == ErrorKind::Unsupported => {}
        Err(TryLockError::Error(error)) => return Err(cannot(error)),
    }
    let mut held = HELD.lock().map_err(|_| failed("cannot lock"))?;
    // Compaction opens a second safe under the same lock.
    if held.is_none() {
        let common = OpenOptions::new().write(true).create(true).truncate(false).open("safe.lock").map_err(cannot)?;
        match common.try_lock() {
            Ok(()) => *held = Some(common),
            Err(TryLockError::WouldBlock) => return Err(busy()),
            Err(TryLockError::Error(error)) => return Err(cannot(error)),
        }
    }
    Ok(())
}

impl Safe {
    pub fn with_password(path: &Path, password: &[u8], change: bool) -> Result<Self> {
        let (path, file) = file(path, change)?;
        let heads = header::read(&file)?;
        let newest = &heads.heads[0].header;
        for (opened, slot) in newest.slots.iter().enumerate() {
            if let Some(master) = unwrap(slot, password, &newest.safe)? {
                let slot = *slot;
                let altered = || damaged("the header was altered");
                let mut safe = Self::pick(path, file, master, heads, 0)?.ok_or_else(altered)?;
                // The proven header may not be the one the password was tried on.
                if safe.header.slots[opened] != slot {
                    return Err(altered());
                }
                safe.opened = opened;
                return Ok(safe);
            }
        }
        Err(Fail::Password)
    }

    /// A safe older than `least` is refused.
    pub fn with_key(path: &Path, master: &Key, least: u64, change: bool) -> Result<Self> {
        let (path, file) = file(path, change)?;
        let heads = header::read(&file)?;
        Self::pick(path, file, master.clone(), heads, least)?.ok_or(Fail::Password)
    }

    /// Takes the newest state this key made.
    fn pick(path: PathBuf, file: File, master: Key, heads: Heads, least: u64) -> Result<Option<Self>> {
        let worn = heads.worn;
        let mut heads = proven(heads, &master).into_iter();
        let Some(head) = heads.next() else { return Ok(None) };
        if head.header.number < least {
            return Err(Fail::Safe(22, format!("state {} is older than {least}", head.header.number)));
        }
        let other = heads.find(|other| other.slot != head.slot);
        let mut safe = Self::build(path, file, master, head);
        safe.worn = worn || other.is_none();
        safe.other = other.as_ref().map(|other| other.header.end);
        match safe.load(&safe.header) {
            Ok(index) => safe.index = index,
            Err(_) if other.is_some_and(|other| safe.load(&other.header).is_ok()) => {
                return Err(Fail::Safe(26, "the newest state is damaged, the one before it is whole".into()));
            }
            Err(fail) => return Err(fail),
        }
        Ok(Some(safe))
    }

    fn build(path: PathBuf, file: File, master: Key, head: Head) -> Self {
        let keys = Keys::new(&master, &head.header.safe);
        let cutter = Cutter::new(&keys.cut);
        let (slot, proof) = (head.slot, head.proof());
        Self { path, file, master, keys, cutter, header: head.header, slot, opened: 0, proof, other: None, worn: false, index: Index::default(), change: None }
    }

    /// Are these pieces here and whole? Reads all of them.
    pub fn sound(&self, pieces: &[Id]) -> bool {
        pieces.chunks(4).all(|some| match some {
            [one] => self.get(DATA, one).is_ok(),
            _ => std::thread::scope(|scope| {
                let all: Vec<_> = some.iter().map(|id| scope.spawn(move || self.get(DATA, id).is_ok())).collect();
                // All of them are to be joined, also after a bad one.
                all.into_iter().fold(true, |good, one| one.join().unwrap_or(false) && good)
            }),
        })
    }

    /// The master key by the password alone, whatever has happened to the rest of the newest state.
    pub fn master(path: &Path, password: &[u8]) -> Result<Key> {
        let (_, file) = file(path, false)?;
        let newest = &header::read(&file)?.heads[0].header;
        for slot in &newest.slots {
            if let Some(master) = unwrap(slot, password, &newest.safe)? {
                return Ok(master);
            }
        }
        Err(Fail::Password)
    }

    /// Makes the state before the newest the current one, if the newest cannot be read.
    pub fn back(path: &Path, master: &Key) -> Result<Self> {
        let (path, file) = file(path, true)?;
        let heads = header::read(&file)?;
        let mut heads = proven(heads, master).into_iter();
        let Some(newest) = heads.next() else { return Err(Fail::Password) };
        let older = heads.find(|head| head.slot != newest.slot);
        let (number, end) = (newest.header.number, newest.header.end);
        let mut safe = Self::build(path, file, master.clone(), newest);
        if let Ok(index) = safe.load(&safe.header) {
            safe.index = index;
            if safe.get(NODE, &safe.index.root).is_ok() {
                return Err(refused("the newest state can be read"));
            }
        }
        let older = older.ok_or(damaged("there is no earlier state"))?;
        safe.index = safe.load(&older.header)?;
        safe.get(NODE, &safe.index.root)?;
        // The broken slot is the one to write over, and nothing of the broken state: it may still be wanted.
        safe.slot = older.slot;
        safe.header = older.header;
        safe.header.number = number;
        safe.header.end = safe.header.end.max(end).max(safe.size()?).checked_next_multiple_of(BLOCK as u64).ok_or(damaged("the header makes no sense"))?;
        // The broken state may have lost its end, and a file shorter than its header says would pass for damaged.
        safe.file.set_len(safe.header.end).map_err(room)?;
        safe.switch()?;
        Ok(safe)
    }

    /// A new file with an empty index. Its first commit makes it a safe.
    pub fn fresh(path: &Path, safe: [u8; 16], master: Key, slots: [Slot; 8], number: u64) -> Result<Self> {
        let file = OpenOptions::new().read(true).write(true).create_new(true).open(path).map_err(room)?;
        if let Err(fail) = lock(&file).and_then(|()| file.set_len(START).map_err(room)) {
            // It was not there before.
            let _ = fs::remove_file(path);
            return Err(fail);
        }
        let keys = Keys::new(&master, &safe);
        let cutter = Cutter::new(&keys.cut);
        let header = Header { safe, number, end: START, index: Default::default(), slots };
        let index = Index { next: 1, ..Index::default() };
        Ok(Self { path: path.into(), file, master, keys, cutter, header, slot: 1, opened: 0, proof: [0; 32], other: Some(START), worn: false, index, change: None })
    }

    pub fn size(&self) -> Result<u64> {
        Ok(self.file.metadata()?.len())
    }

    pub fn inode(&self) -> Result<(u64, u64)> {
        let meta = self.file.metadata()?;
        Ok((meta.dev(), meta.ino()))
    }

    fn load(&self, header: &Header) -> Result<Index> {
        self.load_copy(header, 0).or_else(|_| self.load_copy(header, 1))
    }

    fn load_copy(&self, header: &Header, copy: usize) -> Result<Index> {
        let Place { offset, len, nonce } = &header.index[copy];
        if *len > MOST_INDEX || *offset < START || offset.checked_add(*len).is_none_or(|end| end > header.end) {
            return Err(damaged("the index makes no sense"));
        }
        let mut data = self.read(*offset, *len as usize)?;
        unseal(&self.keys.index, nonce, INDEX[copy], &mut data)?;
        Index::parse(&data, header.end)
    }

    /// Whether each copy of the index can be read.
    pub fn index_copies(&self) -> [bool; 2] {
        [0, 1].map(|copy| self.load_copy(&self.header, copy).is_ok())
    }

    fn read(&self, offset: u64, len: usize) -> Result<Vec<u8>> {
        if let Some(change) = self.change.as_ref().filter(|change| offset >= change.at) {
            let from = (offset - change.at) as usize;
            return change.buffer.get(from..from + len).map(<[u8]>::to_vec).ok_or(damaged("nothing there"));
        }
        // Before memory is taken for it.
        if offset.checked_add(len as u64).is_none_or(|end| self.file.metadata().is_ok_and(|meta| end > meta.len())) {
            return Err(damaged("the file is cut short"));
        }
        let mut data = vec![0; len];
        self.file.read_exact_at(&mut data, offset).map_err(|error| damaged(&error.to_string()))?;
        Ok(data)
    }

    /// What was put in under this name, or an error: never anything else.
    pub fn get(&self, kind: u8, id: &Id) -> Result<Vec<u8>> {
        let record = self.index.records.get(id).filter(|record| record.kind == kind).ok_or(damaged("a piece is missing"))?;
        self.get_at(id, record, record.offset).or_else(|fail| if record.copy == 0 { Err(fail) } else { self.get_at(id, record, record.copy) })
    }

    pub fn get_at(&self, id: &Id, record: &Record, offset: u64) -> Result<Vec<u8>> {
        let mut data = self.read(offset, record.stored as usize)?;
        let nonce = std::array::from_fn(|i| data[i]);
        data.drain(..NONCE);
        unseal(&self.keys.chunk, &nonce, &aad(record.kind, id, record.plain), &mut data)?;
        let plain = record.plain as usize;
        let data = match data.first() {
            Some(0) => {
                data.remove(0);
                data
            }
            Some(1) => {
                let mut out = Vec::with_capacity(plain);
                DeflateDecoder::new(&data[1..]).take(plain as u64 + 1).read_to_end(&mut out).map_err(|_| damaged("cannot unpack"))?;
                out
            }
            _ => return Err(damaged("unknown packing")),
        };
        // The seal was right, so this would be our own mistake or bad memory. It must not pass either.
        if data.len() != plain || hmac(&self.keys.name, &[&[record.kind], &data]) != *id {
            return Err(damaged("not what was put in"));
        }
        Ok(data)
    }

    fn pack(&self, kind: u8, id: &Id, data: &[u8]) -> Result<Vec<u8>> {
        // The start tells if it is worth it: photos and films are packed already.
        let packed = |data: &[u8], level| -> Result<Vec<u8>> {
            let mut out = Vec::new();
            DeflateEncoder::new(data, Compression::new(level)).read_to_end(&mut out)?;
            Ok(out)
        };
        let start = &data[..data.len().min(64 << 10)];
        let helps = |packed: &[u8], data: &[u8]| packed.len() < data.len() / 20 * 19;
        let small = if helps(&packed(start, 1)?, start) { Some(packed(data, 6)?) } else { None };
        let small = small.filter(|small| helps(small, data));
        let (method, body) = small.as_deref().map_or((0, data), |small| (1, small));
        let nonce = random::<NONCE>()?;
        let mut sealed = Vec::with_capacity(EXTRA + body.len());
        sealed.push(method);
        sealed.extend_from_slice(body);
        seal(&self.keys.chunk, &nonce, &aad(kind, id, data.len() as u32), &mut sealed)?;
        sealed.splice(..0, nonce);
        Ok(sealed)
    }

    /// Names the piece, and seals it unless the safe has it. What it has is read back first: trusting a damaged
    /// piece would lose the good one in hand.
    fn prepare(&self, kind: u8, data: &[u8]) -> Result<(Id, Option<Vec<u8>>)> {
        let id = hmac(&self.keys.name, &[&[kind], data]);
        let good = self.change.as_ref().is_some_and(|change| change.good.contains(&id));
        // Of a folder both copies have to be good, or only one would be left from now on.
        let sound = |record: &Record| self.get_at(&id, record, record.offset).is_ok() && (record.copy == 0 || self.get_at(&id, record, record.copy).is_ok());
        if good || self.index.records.get(&id).is_some_and(|record| record.kind == kind && sound(record)) {
            return Ok((id, None));
        }
        Ok((id, Some(self.pack(kind, &id, data)?)))
    }

    /// Puts pieces in, working on all of them at once.
    pub fn put(&mut self, kind: u8, pieces: &[Vec<u8>]) -> Result<Vec<Id>> {
        self.begin()?;
        if pieces.iter().any(|piece| piece.len() > if kind == DATA { MOST } else { MOST_NODE }) {
            return Err(refused("too many files in one folder"));
        }
        let this = &*self;
        let ready: Vec<_> = match pieces {
            [piece] => vec![this.prepare(kind, piece)],
            _ => std::thread::scope(|scope| {
                let all: Vec<_> = pieces.iter().map(|piece| scope.spawn(move || this.prepare(kind, piece))).collect();
                all.into_iter().map(|one| one.join().unwrap_or_else(|_| Err(failed("a thread failed")))).collect()
            }),
        };
        let mut ids = Vec::with_capacity(pieces.len());
        for (piece, ready) in pieces.iter().zip(ready) {
            let (id, sealed) = ready?;
            ids.push(id);
            let Some(change) = self.change.as_mut() else { return Err(failed("no change begun")) };
            // The same piece may come twice in one batch.
            let Some(sealed) = sealed.filter(|_| !change.good.contains(&id)) else {
                change.good.insert(id);
                continue;
            };
            let record = Record { kind, offset: change.at + change.buffer.len() as u64, copy: 0, stored: sealed.len() as u32, plain: piece.len() as u32 };
            change.buffer.extend_from_slice(&sealed);
            change.good.insert(id);
            if kind == NODE {
                change.nodes.push((id, sealed));
            }
            self.index.records.insert(id, record);
            if change.buffer.len() >= BUFFER {
                self.flush()?;
            }
        }
        Ok(ids)
    }

    /// Cuts off what a killed change left. Without the other header it is not known whose bytes those are, so they stay.
    fn begin(&mut self) -> Result<()> {
        if self.change.is_some() {
            return Ok(());
        }
        let size = self.size()?;
        if size < self.header.end {
            return Err(damaged("the file is cut short"));
        }
        let start = self.other.map_or(size, |other| other.max(self.header.end)).checked_next_multiple_of(BLOCK as u64).ok_or(damaged("the header makes no sense"))?;
        if size > start {
            self.file.set_len(start).map_err(room)?;
        }
        self.change = Some(Change { start, at: start, buffer: Vec::new(), nodes: Vec::new(), good: HashSet::new(), done: false });
        Ok(())
    }

    fn flush(&mut self) -> Result<()> {
        if let Some(change) = &mut self.change {
            self.file.write_all_at(&change.buffer, change.at).map_err(room)?;
            change.at += change.buffer.len() as u64;
            change.buffer.clear();
        }
        Ok(())
    }

    /// Makes the index as it is now the current state.
    pub fn commit(&mut self) -> Result<()> {
        self.begin()?;
        let Some(change) = self.change.as_mut() else { return Err(failed("no change begun")) };
        let block = BLOCK as u64;
        let first = change.at + change.buffer.len() as u64;
        let least = (self.index.len() + TAG) as u64;
        if least > MOST_INDEX / 2 || u32::try_from(self.index.records.len()).is_err() {
            return Err(refused("the safe is too big"));
        }
        // At least a sector long: then no sector has both copies of a node.
        let middle = (first + least.max(block)).checked_next_multiple_of(block).ok_or(damaged("the header makes no sense"))?;
        let mut second = middle;
        let nodes = std::mem::take(&mut change.nodes);
        for (id, sealed) in &nodes {
            if let Some(record) = self.index.records.get_mut(id) {
                record.copy = second;
            }
            second += sealed.len() as u64;
        }
        let end = (second + least).checked_next_multiple_of(block).ok_or(damaged("the header makes no sense"))?;
        let mut body = Zeroizing::new(self.index.bytes());
        let mut places = [Place { offset: first, len: middle - first, nonce: random()? }, Place { offset: second, len: end - second, nonce: random()? }];
        for (copy, place) in places.iter_mut().enumerate() {
            body.resize(place.len as usize - TAG, 0);
            let mut sealed = body.to_vec();
            seal(&self.keys.index, &place.nonce, INDEX[copy], &mut sealed)?;
            change.buffer.extend_from_slice(&sealed);
            if copy == 0 {
                nodes.iter().for_each(|(_, sealed)| change.buffer.extend_from_slice(sealed));
            }
        }
        self.flush()?;
        self.file.sync_all().map_err(room)?;
        self.header.index = places;
        self.header.end = end;
        self.switch()
    }

    /// Writes the header over the older one.
    pub fn switch(&mut self) -> Result<()> {
        if let Some(change) = &mut self.change {
            change.done = true;
        }
        self.header.number = self.header.number.checked_add(1).ok_or(damaged("the header makes no sense"))?;
        let (bytes, proof) = self.header.bytes(&self.keys);
        let slot = 1 - self.slot;
        self.file.write_all_at(&bytes, slot as u64 * (START / 2)).map_err(room)?;
        self.file.sync_all().map_err(room)?;
        (self.slot, self.proof, self.change) = (slot, proof, None);
        self.other = Some(self.header.end);
        Ok(())
    }

    /// Cuts off everything after the committed end.
    pub fn trim(&mut self) -> Result<()> {
        if self.size()? > self.header.end {
            self.file.set_len(self.header.end).map_err(room)?;
            self.file.sync_all().map_err(room)?;
        }
        Ok(())
    }
}

impl Drop for Safe {
    /// A change that failed gives its room back.
    fn drop(&mut self) {
        if let Some(change) = self.change.as_ref().filter(|change| !change.done) {
            let _ = self.file.set_len(change.start);
        }
    }
}

const INDEX: [&[u8]; 2] = [b"A", b"B"];

fn aad(kind: u8, id: &Id, plain: u32) -> [u8; 37] {
    let mut aad = [kind; 37];
    aad[1..33].copy_from_slice(id);
    aad[33..].copy_from_slice(&plain.to_le_bytes());
    aad
}

fn proven(heads: Heads, master: &Key) -> Vec<Head> {
    heads.heads.into_iter().filter(|head| head.proven(&Keys::new(master, &head.header.safe))).collect()
}
