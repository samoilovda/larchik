//! Looks for damage, and counts what compaction would free.

use super::header::START;
use super::store::{Id, Safe};
use super::tree::{self, Body, Entry, Walk};
use super::{Result, lost, worn};
use crate::proto::{self, Progress, say};
use std::collections::HashSet;

pub const WORN: &str = "a spare copy of the header is damaged, or a change was cut short while writing it";

pub fn info(safe: &Safe) -> Result<bool> {
    // One lost folder is no reason to tell nothing of the rest.
    let (used, gone) = tree::reachable(safe);
    let (mut left, mut whole) = (START, gone.is_none());
    for record in used.iter().filter_map(|id| safe.index.records.get(id)) {
        left += record.stored as u64 * if record.copy == 0 { 1 } else { 2 };
    }
    // Two indexes of this many records, and what fills their last sectors.
    left += 2 * (used.len() as u64 * 57 + 4096);
    let (mut files, mut bytes) = (0u64, 0u64);
    let mut count = |_: &str, entry: &Entry| {
        files += matches!(entry.body, Body::File { .. }) as u64;
        bytes = bytes.saturating_add(entry.size());
    };
    Walk::new(safe, &mut count, &mut |path| {
        whole = false;
        lost(path);
    })
    .entry("", &Entry::folder(safe.index.root, (0, 0)), 0)?;
    let size = safe.size()?;
    // Compaction does not touch a safe with something lost, so there is nothing to promise.
    let free = if whole { size.saturating_sub(left) } else { 0 };
    say(format_args!("I\t{size}\t{free}\t{files}\t{bytes}"));
    Ok(whole)
}

/// Reads every record. Returns those that are lost, and how many have only one good copy of two.
pub fn records(safe: &Safe, progress: &mut Progress) -> (HashSet<Id>, usize) {
    let (mut bad, mut spare) = (HashSet::new(), 0);
    for (id, record) in safe.index.in_order() {
        let first = safe.get_at(&id, &record, record.offset).is_ok();
        let second = record.copy != 0 && safe.get_at(&id, &record, record.copy).is_ok();
        if !first && !second {
            bad.insert(id);
        } else if record.copy != 0 && !(first && second) {
            spare += 1;
        }
        progress.add(record.plain as u64);
    }
    (bad, spare)
}

pub fn verify(safe: &Safe) -> Result<bool> {
    let mut whole = true;
    let mut note = |text: &str| {
        whole = false;
        worn(text);
    };
    if safe.worn {
        note(WORN);
    }
    if safe.index_copies() != [true; 2] {
        note("one of the two copies of the index is damaged");
    }
    let size = safe.size()?;
    if size > safe.header.end {
        note("the file has something after its end, left by a change that was cut short");
    }
    if size < safe.header.end {
        whole = false;
        proto::problem("the file is cut short");
    }
    let mut progress = Progress::new(safe.index.records.values().map(|record| record.plain as u64).sum());
    let (bad, spare) = records(safe, &mut progress);
    if spare > 0 {
        worn(&format!("one of the two copies is damaged for {spare} folders"));
    }
    whole &= bad.is_empty() && spare == 0;
    let states = std::iter::once((String::new(), safe.index.root)).chain(safe.index.snapshots.iter().map(|one| (format!("snapshot {}: ", one.number), one.root)));
    let mut named = HashSet::new();
    for (state, root) in states {
        let mut problems = Vec::new();
        let mut holes = Vec::new();
        let mut see = |path: &str, entry: &Entry| {
            let Body::File { size, pieces } = &entry.body else { return };
            let gone: Vec<_> = pieces.iter().filter(|id| bad.contains(*id)).collect();
            named.extend(gone.iter().map(|id| **id));
            if !gone.is_empty() || tree::Reader::new(safe, *size, pieces, 0).is_err() {
                problems.push(format!("{state}{path}: damaged"));
            }
        };
        Walk::new(safe, &mut see, &mut |path| holes.push(format!("{state}{path}"))).entry("", &Entry::folder(root, (0, 0)), 0)?;
        whole &= problems.is_empty() && holes.is_empty();
        problems.iter().for_each(|text| proto::problem(text));
        holes.iter().for_each(|path| lost(path));
    }
    // Everything else is used by nobody, or is a folder told of above.
    if bad.iter().any(|id| !named.contains(id)) {
        worn("damaged pieces that no file uses: compaction removes them");
    }
    Ok(whole)
}
