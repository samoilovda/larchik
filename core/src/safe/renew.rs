//! Writes the whole safe into a new file with only what is in use, and puts it in place of the old one.

use super::crypt::{Key, Slot, sha256};
use super::cut::MOST;
use super::store::{DATA, Id, NODE, Safe};
use super::tree::{self, Body, DEPTH};
use super::{Result, check, damaged, hex, room};
use crate::proto::Progress;
use std::collections::HashMap;
use std::fs::{self, File};
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};

/// Beside the safe, or the rename would not be one step. The name depends on the safe's own, so two safes do not meet.
fn beside(path: &Path) -> PathBuf {
    let name = sha256(path.file_name().unwrap_or_default().as_bytes());
    path.with_file_name(format!(".larchik-safe-{}", *hex(&name[..8])))
}

/// Removes what a killed compaction left. The lock on the safe is held, so nobody is writing it.
pub fn clean(path: &Path) {
    let _ = fs::remove_file(beside(path));
}

/// Without this the name may be lost with the power. Some phone storage cannot do it, and then there is no other way.
pub fn sync_folder(path: &Path) {
    let _ = File::open(path.parent().unwrap_or(Path::new("/"))).and_then(|folder| folder.sync_all());
}

/// The old file is left alone until the new one is written, synced and read through.
pub fn renew(old: Safe, master: Key, slots: [Slot; 8]) -> Result<Safe> {
    let path = beside(&old.path);
    clean(&old.path);
    let made = fill(&old, &path, master, slots).and_then(|safe| {
        // As it was: others may be allowed to read it, or not.
        fs::set_permissions(&path, fs::metadata(&old.path)?.permissions()).map_err(room)?;
        fs::rename(&path, &old.path).map_err(room)?;
        sync_folder(&old.path);
        Ok(safe)
    });
    if made.is_err() {
        let _ = fs::remove_file(&path);
    }
    made
}

fn fill(old: &Safe, path: &Path, master: Key, slots: [Slot; 8]) -> Result<Safe> {
    // Each record is written and then read.
    let total: u64 = tree::used(old)?.iter().filter_map(|id| old.index.records.get(id)).map(|record| record.plain as u64).sum();
    let mut copy = Copy {
        old,
        new: Safe::fresh(path, old.header.safe, master.clone(), slots, old.header.number)?,
        names: HashMap::new(),
        progress: Progress::new(total.saturating_mul(2)),
    };
    copy.new.index.root = copy.node(&old.index.root, 0)?;
    copy.new.index.next = old.index.next;
    for snapshot in &old.index.snapshots {
        let root = copy.node(&snapshot.root, 0)?;
        copy.new.index.snapshots.push(super::Snapshot { root, ..snapshot.clone() });
    }
    let Copy { mut new, names, mut progress, .. } = copy;
    new.commit()?;
    new.switch()?;
    let number = new.header.number;
    drop(new);

    // Not what the memory has of it but what the file has.
    let new = Safe::with_key(path, &master, number, true)?;
    let sound = !new.worn && new.index_copies() == [true; 2] && new.index.records.len() == names.len() && tree::used(&new)?.len() == names.len();
    if !sound || check::records(&new, &mut progress) != (Default::default(), 0) {
        return Err(damaged("the new file did not come out right"));
    }
    Ok(new)
}

struct Copy<'a> {
    old: &'a Safe,
    new: Safe,
    /// Old name to new. They differ when the key does.
    names: HashMap<(u8, Id), Id>,
    progress: Progress,
}

impl Copy<'_> {
    fn node(&mut self, id: &Id, depth: usize) -> Result<Id> {
        if let Some(new) = self.names.get(&(NODE, *id)) {
            return Ok(*new);
        }
        if depth > DEPTH {
            return Err(damaged("folders are too deep"));
        }
        let mut node = tree::load(self.old, id)?;
        for entry in node.values_mut() {
            match &mut entry.body {
                Body::File { pieces, .. } => self.pieces(pieces)?,
                Body::Folder(inner) => *inner = self.node(inner, depth + 1)?,
            }
        }
        let new = tree::save(&mut self.new, &node)?;
        self.names.insert((NODE, *id), new);
        self.progress.add(self.old.index.records.get(id).map_or(0, |record| record.plain as u64));
        Ok(new)
    }

    fn pieces(&mut self, pieces: &mut [Id]) -> Result<()> {
        let mut missing: Vec<Id> = Vec::new();
        for id in pieces.iter() {
            if !self.names.contains_key(&(DATA, *id)) && !missing.contains(id) {
                missing.push(*id);
            }
            // A few at a time, to work on them at once and not fill the memory.
            if missing.len() * MOST >= 32 << 20 {
                self.copy(&std::mem::take(&mut missing))?;
            }
        }
        self.copy(&missing)?;
        for id in pieces {
            *id = *self.names.get(&(DATA, *id)).ok_or(damaged("a piece is missing"))?;
        }
        Ok(())
    }

    fn copy(&mut self, ids: &[Id]) -> Result<()> {
        if ids.is_empty() {
            return Ok(());
        }
        let data = ids.iter().map(|id| self.old.get(DATA, id)).collect::<Result<Vec<_>>>()?;
        let new = self.new.put(DATA, &data)?;
        self.names.extend(ids.iter().map(|id| (DATA, *id)).zip(new));
        self.progress.add(data.iter().map(|data| data.len() as u64).sum());
        Ok(())
    }
}
