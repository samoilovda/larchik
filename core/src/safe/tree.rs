//! Folders inside the safe. A folder is a node named by its content, so an unchanged one is shared by all
//! states, and a change makes new nodes only from the place of the change up to the root.

use super::store::{DATA, Id, NODE, Safe, Snapshot};
use super::{Bytes, Result, damaged, refused};
use crate::proto::Fail;
use std::collections::{BTreeMap, HashSet};
use std::io::{self, Read};

/// Deeper than any real folder, and shallow enough for the stack.
pub const DEPTH: usize = 200;
/// A small file can describe a tree without end: the same folder in itself many times over.
const MOST_ENTRIES: usize = 4_000_000;
const SETTLED: u8 = 1;

/// Seconds and nanoseconds.
pub type Time = (i64, u32);

#[derive(Clone, PartialEq)]
pub enum Body {
    File { size: u64, pieces: Vec<Id> },
    Folder(Id),
}

#[derive(Clone)]
pub struct Entry {
    pub modified: Time,
    /// When the inode changed, for snapshots.
    pub changed: Time,
    /// The times were not fresh when the file was read, so a later change must show in them.
    pub settled: bool,
    pub body: Body,
}

impl Entry {
    pub fn folder(node: Id, modified: Time) -> Self {
        Self { modified, changed: (0, 0), settled: false, body: Body::Folder(node) }
    }

    pub fn size(&self) -> u64 {
        if let Body::File { size, .. } = self.body { size } else { 0 }
    }
}

pub type Node = BTreeMap<String, Entry>;

/// On the way in and on the way out. Phones and Windows take the backslash for a separator.
pub fn good_name(name: &str) -> bool {
    !matches!(name, "" | "." | "..") && name.len() <= 255 && !name.contains(['/', '\\']) && !name.contains(char::is_control)
}

/// A path inside the safe, as parts. The empty one is the root.
pub fn parts(path: &str) -> Result<Vec<&str>> {
    if path.is_empty() {
        return Ok(Vec::new());
    }
    let parts: Vec<_> = path.split('/').collect();
    if parts.len() > DEPTH || !parts.iter().all(|part| good_name(part)) {
        return Err(refused(&format!("{path}: not a name for the safe")));
    }
    Ok(parts)
}

pub fn write(node: &Node) -> Vec<u8> {
    let mut out = (node.len() as u32).to_le_bytes().to_vec();
    for (name, entry) in node {
        out.push(if matches!(entry.body, Body::File { .. }) { 1 } else { 2 });
        out.push(if entry.settled { SETTLED } else { 0 });
        out.extend_from_slice(&(name.len() as u16).to_le_bytes());
        out.extend_from_slice(name.as_bytes());
        for (seconds, nanos) in [entry.modified, entry.changed] {
            out.extend_from_slice(&seconds.to_le_bytes());
            out.extend_from_slice(&nanos.to_le_bytes());
        }
        match &entry.body {
            Body::File { size, pieces } => {
                out.extend_from_slice(&size.to_le_bytes());
                out.extend_from_slice(&(pieces.len() as u32).to_le_bytes());
                pieces.iter().for_each(|id| out.extend_from_slice(id));
            }
            Body::Folder(id) => out.extend_from_slice(id),
        }
    }
    out
}

fn parse(data: &[u8]) -> Result<Node> {
    let senseless = || damaged("a folder makes no sense");
    let mut from = Bytes(data);
    let mut node = Node::new();
    for _ in 0..from.u32()? {
        let kind = from.u8()?;
        let flags = from.u8()?;
        let name = from.name()?;
        if !good_name(&name) || flags > SETTLED || node.last_key_value().is_some_and(|(last, _)| *last >= name) {
            return Err(senseless());
        }
        let modified = (from.u64()? as i64, from.u32()?);
        let changed = (from.u64()? as i64, from.u32()?);
        let body = match kind {
            1 => {
                let size = from.u64()?;
                let count = from.u32()? as usize;
                let ids = from.take(count.checked_mul(32).ok_or_else(senseless)?)?;
                Body::File { size, pieces: ids.as_chunks().0.to_vec() }
            }
            2 => Body::Folder(from.array()?),
            _ => return Err(senseless()),
        };
        node.insert(name, Entry { modified, changed, settled: flags == SETTLED, body });
    }
    if !from.0.is_empty() {
        return Err(senseless());
    }
    Ok(node)
}

pub fn load(safe: &Safe, id: &Id) -> Result<Node> {
    parse(&safe.get(NODE, id)?)
}

pub fn save(safe: &mut Safe, node: &Node) -> Result<Id> {
    Ok(safe.put(NODE, &[write(node)])?[0])
}

fn missing(path: &[&str]) -> Fail {
    refused(&format!("{}: not there", path.join("/")))
}

pub fn find(safe: &Safe, root: &Id, path: &[&str]) -> Result<Entry> {
    let mut entry = Entry::folder(*root, (0, 0));
    for (depth, part) in path.iter().enumerate() {
        let Body::Folder(node) = entry.body else { return Err(missing(path)) };
        entry = load(safe, &node)?.remove(*part).ok_or_else(|| missing(&path[..=depth]))?;
    }
    Ok(entry)
}

/// Changes one folder and returns the new root.
pub fn edit(safe: &mut Safe, root: &Id, path: &[&str], change: &mut dyn FnMut(&mut Safe, &mut Node) -> Result<()>) -> Result<Id> {
    let mut node = load(safe, root)?;
    if let [first, rest @ ..] = path {
        let Some(Body::Folder(inner)) = node.get(*first).map(|entry| entry.body.clone()) else { return Err(missing(path)) };
        let inner = edit(safe, &inner, rest, change)?;
        if let Some(entry) = node.get_mut(*first) {
            entry.body = Body::Folder(inner);
        }
    } else {
        change(safe, &mut node)?;
    }
    save(safe, &node)
}

/// What a walk meets. A folder comes before what is in it.
pub struct Walk<'a> {
    pub safe: &'a Safe,
    pub see: &'a mut dyn FnMut(&str, &Entry),
    /// A folder that cannot be read.
    pub lost: &'a mut dyn FnMut(&str),
    pub left: usize,
}

impl<'a> Walk<'a> {
    pub fn new(safe: &'a Safe, see: &'a mut dyn FnMut(&str, &Entry), lost: &'a mut dyn FnMut(&str)) -> Self {
        Self { safe, see, lost, left: MOST_ENTRIES }
    }

    pub fn entry(&mut self, path: &str, entry: &Entry, depth: usize) -> Result<()> {
        self.left = self.left.checked_sub(1).ok_or(damaged("too many entries"))?;
        // The root has no name and no line of its own.
        if !path.is_empty() {
            (self.see)(path, entry);
        }
        let Body::Folder(id) = &entry.body else { return Ok(()) };
        if depth > DEPTH {
            return Err(damaged("folders are too deep"));
        }
        match load(self.safe, id) {
            Ok(node) => node.iter().try_for_each(|(name, entry)| {
                let path = if path.is_empty() { name.clone() } else { format!("{path}/{name}") };
                self.entry(&path, entry, depth + 1)
            }),
            Err(_) => {
                (self.lost)(path);
                Ok(())
            }
        }
    }
}

/// The root of a snapshot, or of the current tree for 0.
pub fn root(safe: &Safe, state: u64) -> Result<Id> {
    if state == 0 { Ok(safe.index.root) } else { Ok(snapshot(safe, state)?.root) }
}

pub fn snapshot(safe: &Safe, number: u64) -> Result<&Snapshot> {
    safe.index.snapshots.iter().find(|snapshot| snapshot.number == number).ok_or_else(|| refused(&format!("no snapshot {number}")))
}

/// Every record some state needs.
pub fn used(safe: &Safe) -> Result<HashSet<Id>> {
    match reachable(safe) {
        (used, None) => Ok(used),
        (_, Some(fail)) => Err(fail),
    }
}

/// The same, going round the folders that cannot be read. Tells why the first of them cannot.
pub fn reachable(safe: &Safe) -> (HashSet<Id>, Option<Fail>) {
    let mut lost = None;
    let mut used = HashSet::new();
    let mut nodes = vec![safe.index.root];
    nodes.extend(safe.index.snapshots.iter().map(|snapshot| snapshot.root));
    while let Some(id) = nodes.pop() {
        if !used.insert(id) {
            continue;
        }
        let node = match load(safe, &id) {
            Ok(node) => node,
            Err(fail) => {
                lost.get_or_insert(fail);
                continue;
            }
        };
        for entry in node.into_values() {
            match entry.body {
                Body::File { pieces, .. } => used.extend(pieces),
                Body::Folder(id) => nodes.push(id),
            }
        }
    }
    (used, lost)
}

/// A file out of the safe, each piece checked before a byte of it is given.
pub struct Reader<'a> {
    safe: &'a Safe,
    pieces: std::slice::Iter<'a, Id>,
    piece: Vec<u8>,
    at: usize,
}

impl<'a> Reader<'a> {
    /// Starts at the offset, without reading what is before it.
    pub fn new(safe: &'a Safe, size: u64, pieces: &'a [Id], offset: u64) -> Result<Self> {
        let length = |id: &Id| safe.index.records.get(id).filter(|record| record.kind == DATA).map(|record| record.plain as u64);
        let all = pieces.iter().try_fold(0u64, |sum, id| sum.checked_add(length(id)?));
        if all != Some(size) {
            return Err(damaged("a piece is missing"));
        }
        let mut reader = Self { safe, pieces: pieces.iter(), piece: Vec::new(), at: 0 };
        let mut skip = offset.min(size);
        while let Some(length) = reader.pieces.as_slice().first().and_then(length).filter(|length| *length <= skip) {
            skip -= length;
            reader.pieces.next();
        }
        if skip > 0 {
            reader.next()?;
            reader.at = skip as usize;
        }
        Ok(reader)
    }

    fn next(&mut self) -> Result<bool> {
        let Some(id) = self.pieces.next() else { return Ok(false) };
        self.piece = self.safe.get(DATA, id)?;
        self.at = 0;
        Ok(true)
    }
}

impl Read for Reader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        while self.at >= self.piece.len() {
            if !self.next().map_err(|fail| io::Error::other(fail.text().unwrap_or("damaged").to_string()))? {
                return Ok(0);
            }
        }
        let count = buf.len().min(self.piece.len() - self.at);
        buf[..count].copy_from_slice(&self.piece[self.at..self.at + count]);
        self.at += count;
        Ok(count)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names() {
        for name in ["", ".", "..", "a/b", "a\\b", "a\nb", "a\0", "\u{85}", &"я".repeat(128)] {
            assert!(!good_name(name), "{name:?}");
        }
        for name in ["...", " ", "отчёт (2).pdf", ".nomedia", &"я".repeat(127)] {
            assert!(good_name(name), "{name:?}");
        }
        assert!(parts("a/../b").is_err() && parts("/a").is_err() && parts("a/").is_err() && parts("a//b").is_err());
        assert_eq!(parts("a/b").unwrap_or_default(), ["a", "b"]);
        assert!(parts("").unwrap_or(vec!["x"]).is_empty());
    }

    fn sample() -> Node {
        let file = Entry { modified: (-5, 7), changed: (9, 1), settled: true, body: Body::File { size: 3, pieces: vec![[4; 32], [5; 32]] } };
        Node::from([("a".into(), file), ("b".into(), Entry::folder([6; 32], (1, 2)))])
    }

    #[test]
    fn nodes_come_back_and_nothing_else_does() {
        let bytes = write(&sample());
        assert_eq!(write(&parse(&bytes).ok().unwrap()), bytes);
        assert!((0..bytes.len()).all(|end| parse(&bytes[..end]).is_err()));
        assert!(parse(&[&bytes[..], &[0]].concat()).is_err());
        // The names are at 8 in each entry. A hostile safe may say anything.
        for name in [b'/', b'\\', 0, b'z'] {
            let mut bad = bytes.clone();
            bad[8] = name;
            assert!(parse(&bad).is_err(), "{name}");
        }
        assert!(parse(&u32::MAX.to_le_bytes()).is_err());
    }
}
