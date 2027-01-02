//! Takes files and folders of the phone into the safe.

use super::cut::MOST;
use super::store::{DATA, Id, Safe};
use super::tree::{self, Body, DEPTH, Entry, Node, Time, good_name};
use super::Result;
use crate::proto::{self, Progress};
use std::fs::{self, File, Metadata, OpenOptions};
use std::io::{self, Read};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

/// FAT keeps even seconds.
const FRESH: i64 = 3;
const THREADS: usize = 8;
/// Or as many as make up this much: a phone is short of memory.
const BATCH: usize = 8 << 20;

/// A file or folder found on the phone.
pub struct Found {
    path: PathBuf,
    meta: Metadata,
    inside: Vec<(String, Found)>,
}

pub struct Scan {
    pub progress: Progress,
    pub files: u64,
    /// Files and folders left out because of a problem. Links are not one.
    pub missed: u32,
    /// Nothing was left out.
    pub whole: bool,
    /// The safe may lie in the folder it takes in.
    own: (u64, u64),
}

pub fn now() -> Time {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or((0, 0), |time| (time.as_secs() as i64, time.subsec_nanos()))
}

fn modified(meta: &Metadata) -> Time {
    (meta.mtime(), meta.mtime_nsec() as u32)
}

fn changed(meta: &Metadata) -> Time {
    (meta.ctime(), meta.ctime_nsec() as u32)
}

/// Any of these moves when the file does.
fn stamp(meta: &Metadata) -> (u64, u64, u64, Time, Time) {
    (meta.dev(), meta.ino(), meta.len(), modified(meta), changed(meta))
}

impl Scan {
    pub fn new(safe: &Safe) -> Result<Self> {
        Ok(Self { progress: Progress::default(), files: 0, missed: 0, whole: true, own: safe.inode()? })
    }

    fn miss(&mut self, path: &Path, why: &str) {
        self.whole = false;
        self.missed = self.missed.saturating_add(1);
        proto::problem(&format!("{}: {why}", path.display()));
    }

    /// Looks through the folder without opening files. None for what is not to be taken.
    pub fn look(&mut self, path: &Path, depth: usize) -> Option<Found> {
        let meta = match fs::symlink_metadata(path) {
            Ok(meta) => meta,
            Err(error) => {
                self.miss(path, &error.to_string());
                return None;
            }
        };
        let mut inside = Vec::new();
        if meta.is_symlink() {
            self.whole = false;
            proto::link(&path.to_string_lossy());
            return None;
        } else if meta.is_dir() {
            if depth >= DEPTH {
                self.miss(path, "too deep");
                return None;
            }
            let entries = match fs::read_dir(path).and_then(|entries| entries.collect::<io::Result<Vec<_>>>()) {
                Ok(entries) => entries,
                Err(error) => {
                    self.miss(path, &error.to_string());
                    return None;
                }
            };
            for entry in entries {
                let (path, name) = (entry.path(), entry.file_name());
                match name.to_str() {
                    // What the app keeps for itself: unfinished work and the trash.
                    Some(name) if name.starts_with(".larchik-") => {}
                    Some(name) if good_name(name) => inside.extend(self.look(&path, depth + 1).map(|found| (name.to_string(), found))),
                    _ => self.miss(&path, "a name the safe does not take"),
                }
            }
        } else if !meta.is_file() {
            self.miss(path, "not a file");
            return None;
        } else if (meta.dev(), meta.ino()) == self.own {
            return None;
        } else {
            self.progress.total += meta.len();
        }
        Some(Found { path: path.into(), meta, inside })
    }

    /// Puts it into the safe. `before` is the same place in the snapshot before, where files may have stayed as they were.
    pub fn take(&mut self, safe: &mut Safe, found: &Found, before: Option<&Entry>) -> Result<Option<Entry>> {
        if !found.meta.is_dir() {
            return self.file(safe, found, before);
        }
        // Without the old folder everything is read again, and that is all.
        let old = match before.map(|entry| &entry.body) {
            Some(Body::Folder(id)) => tree::load(safe, id).unwrap_or_default(),
            _ => Node::new(),
        };
        let mut node = Node::new();
        for (name, inner) in &found.inside {
            if let Some(entry) = self.take(safe, inner, old.get(name))? {
                node.insert(name.clone(), entry);
            }
        }
        Ok(Some(Entry::folder(tree::save(safe, &node)?, modified(&found.meta))))
    }

    fn file(&mut self, safe: &mut Safe, found: &Found, before: Option<&Entry>) -> Result<Option<Entry>> {
        let same = |old: &&Entry| {
            let Body::File { size, pieces } = &old.body else { return false };
            let meta = &found.meta;
            old.settled && *size == meta.len() && old.modified == modified(meta) && old.changed == changed(meta)
                // What is damaged in the safe is taken anew while the file is still there.
                && safe.sound(pieces)
        };
        if let Some(old) = before.filter(same) {
            self.progress.add(found.meta.len());
            self.files += 1;
            return Ok(Some(old.clone()));
        }
        let mut why = String::new();
        for _ in 0..3 {
            match self.read(safe, &found.path)? {
                Ok(entry) => {
                    self.files += 1;
                    return Ok(Some(entry));
                }
                Err(error) if error.kind() == io::ErrorKind::Interrupted => why = "changes while it is read".into(),
                Err(error) => {
                    why = error.to_string();
                    break;
                }
            }
        }
        self.miss(&found.path, &why);
        Ok(None)
    }

    /// The outer error is of the safe, the inner one of this file. Interrupted: the file changed on the way.
    fn read(&mut self, safe: &mut Safe, path: &Path) -> Result<io::Result<Entry>> {
        let began = now().0;
        // Something else may have taken its place since: neither follow a link nor wait for a pipe.
        let opened = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path);
        let (mut file, before) = match opened.and_then(|file| file.metadata().map(|meta| (file, meta))) {
            Ok((file, meta)) if meta.is_file() => (file, meta),
            Ok(_) => return Ok(Err(io::Error::other("not a file"))),
            Err(error) => return Ok(Err(error)),
        };
        let threads = std::thread::available_parallelism().map_or(1, usize::from).min(THREADS);
        let (mut buffer, mut batch, mut pieces, mut size) = (Vec::new(), Vec::new(), Vec::<Id>::new(), 0u64);
        loop {
            let ended = match fill(&mut file, &mut buffer) {
                Ok(ended) => ended,
                Err(error) => return Ok(Err(error)),
            };
            if !buffer.is_empty() {
                let rest = buffer.split_off(safe.cutter.cut(&buffer));
                size += buffer.len() as u64;
                self.progress.add(buffer.len() as u64);
                batch.push(std::mem::replace(&mut buffer, rest));
            }
            let last = ended && buffer.is_empty();
            if last || batch.len() == threads || batch.iter().map(Vec::len).sum::<usize>() >= BATCH {
                pieces.extend(safe.put(DATA, &batch)?);
                batch.clear();
            }
            // It grows faster than it is read: never mind the end.
            if last || size > before.len() {
                break;
            }
        }
        let after = match file.metadata() {
            Ok(after) => after,
            Err(error) => return Ok(Err(error)),
        };
        if stamp(&before) != stamp(&after) || size != before.len() {
            return Ok(Err(io::ErrorKind::Interrupted.into()));
        }
        let (modified, changed) = (modified(&after), changed(&after));
        // A change in the same tick of the clock as this reading would not show.
        let settled = modified.0.max(changed.0) < began - FRESH;
        Ok(Ok(Entry { modified, changed, settled, body: Body::File { size, pieces } }))
    }
}

/// Reads until there is enough for any chunk. True when the file ended first.
fn fill(file: &mut File, buffer: &mut Vec<u8>) -> io::Result<bool> {
    let lacks = MOST.saturating_sub(buffer.len());
    Ok(file.take(lacks as u64).read_to_end(buffer)? < lacks)
}

impl Found {
    pub fn is_folder(&self) -> bool {
        self.meta.is_dir()
    }
}
