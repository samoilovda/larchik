//! Writes extracted files. Nothing here follows or makes a link, and no name can leave the folder.

use crate::proto::{self, Fail, Progress};
use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, ErrorKind, Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

const NAME_BYTES: usize = 255;

pub struct Out {
    /// None when the archive is only tested: everything is read and nothing is written.
    root: Option<PathBuf>,
    /// Entry index to the path the app chose for it.
    wanted: HashMap<usize, String>,
    /// Folders made so far, and where they really are.
    folders: HashMap<PathBuf, PathBuf>,
    dates: Vec<(PathBuf, SystemTime)>,
    buffer: Vec<u8>,
    pub progress: Progress,
    /// Nothing was left out.
    pub whole: bool,
}

/// Why a file is not there. A full disk ends everything, bad data only this file.
pub enum Miss {
    Read(io::Error),
    Stop(Fail),
}

impl Out {
    pub fn new(root: Option<&Path>, wanted: HashMap<usize, String>) -> Result<Self, Fail> {
        if let Some(root) = root {
            fs::create_dir_all(root)?;
        }
        Ok(Self {
            root: root.map(Path::to_path_buf),
            wanted,
            folders: HashMap::new(),
            dates: Vec::new(),
            buffer: vec![0; 256 * 1024],
            progress: Progress::default(),
            whole: true,
        })
    }

    /// For who learns the entries on the way.
    #[cfg_attr(not(feature = "safe"), allow(dead_code))]
    pub fn want(&mut self, index: usize, name: String) {
        self.wanted.insert(index, name);
    }

    pub fn only_tests(&self) -> bool {
        self.root.is_none()
    }

    pub fn wants(&self, index: usize) -> bool {
        self.wanted.contains_key(&index)
    }

    pub fn name(&self, index: usize) -> &str {
        self.wanted.get(&index).map_or("", String::as_str)
    }

    pub fn left(&self) -> usize {
        self.wanted.len()
    }

    /// The entry is dealt with, for better or worse.
    pub fn done(&mut self, index: usize) {
        self.wanted.remove(&index);
    }

    pub fn problem(&mut self, index: usize, why: &str) {
        self.whole = false;
        proto::problem(&format!("{}: {why}", self.name(index)));
        self.done(index);
    }

    pub fn link(&mut self, index: usize) {
        // It has nothing in it to be damaged.
        if self.only_tests() {
            return self.done(index);
        }
        self.whole = false;
        proto::link(self.name(index));
        self.done(index);
    }

    pub fn folder(&mut self, index: usize, modified: Option<i64>) -> Result<(), Fail> {
        if self.only_tests() {
            self.done(index);
            return Ok(());
        }
        let path = safe_path(self.name(index));
        match self.make_folder(&path) {
            Ok(made) => {
                self.dates.extend(modified.and_then(system_time).map(|time| (made, time)));
                self.done(index);
            }
            Err(Miss::Read(error)) => self.problem(index, &error.to_string()),
            Err(Miss::Stop(fail)) => return Err(fail),
        }
        Ok(())
    }

    /// Folders get their dates last: every file put into one changes it.
    pub fn finish(&self) {
        for (folder, time) in &self.dates {
            let _ = File::open(folder).and_then(|folder| folder.set_modified(*time));
        }
    }

    /// Writes the entry and returns where. A file that did not come out whole is removed.
    pub fn file(&mut self, index: usize, modified: Option<i64>, data: &mut dyn Read) -> Result<PathBuf, Miss> {
        if self.only_tests() {
            self.copy(data, &mut io::sink())?;
            self.done(index);
            return Ok(PathBuf::new());
        }
        let path = safe_path(self.name(index));
        if path.as_os_str().is_empty() {
            return Err(Miss::Read(io::Error::other("no name")));
        }
        let (mut file, path) = self.make_file(&path)?;
        let copied = self.copy(data, &mut file);
        if let Err(miss) = copied {
            drop(file);
            let _ = fs::remove_file(&path);
            return Err(miss);
        }
        if let Some(time) = modified.and_then(system_time) {
            // Not worth failing over: the file is fine without its date.
            let _ = file.set_modified(time);
        }
        self.done(index);
        Ok(path)
    }

    fn copy(&mut self, data: &mut dyn Read, file: &mut dyn Write) -> Result<(), Miss> {
        loop {
            let count = match data.read(&mut self.buffer) {
                Ok(0) => return Ok(()),
                Ok(count) => count,
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(error) => return Err(Miss::Read(error)),
            };
            file.write_all(&self.buffer[..count]).map_err(|error| Miss::Stop(error.into()))?;
            self.progress.add(count as u64);
        }
    }

    /// Returns where the folder is: a file may have its name already, as phone storage takes
    /// License and license for the same.
    fn make_folder(&mut self, path: &Path) -> Result<PathBuf, Miss> {
        let Some(name) = path.file_name().and_then(|name| name.to_str()) else { return Ok(self.root.clone().unwrap_or_default()) };
        if let Some(made) = self.folders.get(path) {
            return Ok(made.clone());
        }
        let parent = self.make_folder(path.parent().unwrap_or(Path::new("")))?;
        let full = first_free(&parent, name, "", |full| match fs::create_dir(full) {
            // Not through a link, should there be one.
            Err(error) if error.kind() == ErrorKind::AlreadyExists && fs::symlink_metadata(full)?.is_dir() => Ok(()),
            result => result,
        })?;
        self.folders.insert(path.to_path_buf(), full.1.clone());
        Ok(full.1)
    }

    /// Two entries of one name both stay: the second becomes name_1.
    fn make_file(&mut self, path: &Path) -> Result<(File, PathBuf), Miss> {
        let folder = self.make_folder(path.parent().unwrap_or(Path::new("")))?;
        let (stem, extension) = split_name(path.file_name().and_then(|n| n.to_str()).unwrap_or(""));
        first_free(&folder, stem, extension, |full| OpenOptions::new().write(true).create_new(true).open(full))
    }
}

fn first_free<T>(folder: &Path, stem: &str, extension: &str, make: impl Fn(&Path) -> io::Result<T>) -> Result<(T, PathBuf), Miss> {
    for number in 0..10_000 {
        let name = if number == 0 { format!("{stem}{extension}") } else { fit(stem, &format!("_{number}{extension}")) };
        let full = folder.join(name);
        match make(&full) {
            Ok(made) => return Ok((made, full)),
            Err(error) if error.kind() == ErrorKind::AlreadyExists => {}
            Err(error) if is_fatal(&error) => return Err(Miss::Stop(error.into())),
            Err(error) => return Err(Miss::Read(error)),
        }
    }
    Err(Miss::Read(io::Error::other("too many files of this name")))
}

/// The storage itself gave up, so the next file has no better chance.
pub fn is_fatal(error: &io::Error) -> bool {
    matches!(error.kind(), ErrorKind::StorageFull | ErrorKind::QuotaExceeded | ErrorKind::ReadOnlyFilesystem) || error.raw_os_error() == Some(libc::EIO)
}

pub fn system_time(time: i64) -> Option<SystemTime> {
    let distance = Duration::from_secs(time.unsigned_abs());
    if time < 0 { SystemTime::UNIX_EPOCH.checked_sub(distance) } else { SystemTime::UNIX_EPOCH.checked_add(distance) }
}

fn split_name(name: &str) -> (&str, &str) {
    match name.rfind('.') {
        Some(at) if at > 0 && name.len() - at <= 16 => name.split_at(at),
        _ => (name, ""),
    }
}

fn fit(stem: &str, tail: &str) -> String {
    let mut end = stem.len().min(NAME_BYTES.saturating_sub(tail.len()));
    while !stem.is_char_boundary(end) {
        end -= 1;
    }
    format!("{}{tail}", &stem[..end])
}

/// Drops whatever could lead out of the folder and replaces what phone storage does not take.
pub fn safe_path(name: &str) -> PathBuf {
    name.split('/')
        .filter(|part| !matches!(*part, "" | "." | ".."))
        .map(|part| {
            let part: String = part
                .chars()
                .map(|c| if c.is_control() || matches!(c, '"' | '*' | ':' | '<' | '>' | '?' | '\\' | '|') { '_' } else { c })
                .collect();
            let (stem, extension) = split_name(&part);
            fit(stem, extension)
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn paths_stay_inside() {
        for (name, safe) in [
            ("../../evil", "evil"),
            ("/etc/passwd", "etc/passwd"),
            ("a/./b//../c", "a/b/c"),
            ("..", ""),
            ("a\\..\\b:c?.txt", "a_.._b_c_.txt"),
            ("a\0b", "a_b"),
        ] {
            assert_eq!(safe_path(name), Path::new(safe), "{name}");
        }
    }

    #[test]
    fn long_names_keep_the_extension() {
        let path = safe_path(&format!("{}.txt", "長".repeat(200)));
        let name = path.to_str().unwrap();
        assert!(name.len() <= NAME_BYTES && name.ends_with("長.txt"), "{}", name.len());
    }
}
