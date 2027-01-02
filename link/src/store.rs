//! Writes received files. Nothing here follows or makes a link, and no name leads out of the folder.
//!
//! A file is written as `.larchik-link-…` in the folder of received files and moved to its name when it is whole,
//! with a rename that refuses to replace. The shared storage of Android 11 has no such rename and no hard links. There the name
//! is taken first with an empty file of our own, and that one is replaced. So that a kill in between leaves no empty file, the
//! name is noted before.

use crate::names::numbered;
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{self, ErrorKind};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError, TryLockError};
use std::time::{Duration, Instant, SystemTime};

const OWN: &str = ".larchik-link-";

/// A folder held open: swapping it or a part of its path for a link moves nothing we write. Where that cannot be had
/// (Windows), every step looks first, and a link put there in between would be followed.
#[cfg(all(unix, not(feature = "plain")))]
mod held {
    use super::*;
    use crate::sys;

    pub struct Folder(File);

    impl Folder {
        /// The folder the person chose. It may be a link itself: `/sdcard` is one.
        pub fn open(path: &Path) -> io::Result<Self> {
            let file = File::open(path)?;
            if file.metadata()?.is_dir() { Ok(Self(file)) } else { Err(ErrorKind::NotADirectory.into()) }
        }
        pub fn inside(&self, name: &str) -> io::Result<Self> {
            sys::folder_in(&self.0, name).map(Self)
        }
        pub fn make(&self, name: &str) -> io::Result<()> {
            sys::make_in(&self.0, name)
        }
        pub fn create(&self, name: &str) -> io::Result<File> {
            sys::new_in(&self.0, name)
        }
        pub fn rename(&self, old: &str, to: &Self, new: &str) -> io::Result<()> {
            sys::rename_in(&self.0, old, &to.0, new)
        }
        pub fn rename_new(&self, old: &str, to: &Self, new: &str) -> io::Result<()> {
            sys::rename_new(&self.0, old, &to.0, new)
        }
        pub fn has(&self, name: &str) -> bool {
            sys::is_in(&self.0, name)
        }
        pub fn remove(&self, name: &str) -> io::Result<()> {
            sys::remove_in(&self.0, name)
        }
    }
}

#[cfg(any(not(unix), feature = "plain"))]
mod held {
    use super::*;
    use std::fs::OpenOptions;

    pub struct Folder(PathBuf);

    impl Folder {
        pub fn open(path: &Path) -> io::Result<Self> {
            if fs::metadata(path)?.is_dir() { Ok(Self(path.to_path_buf())) } else { Err(ErrorKind::NotADirectory.into()) }
        }
        pub fn inside(&self, name: &str) -> io::Result<Self> {
            let path = self.0.join(name);
            if fs::symlink_metadata(&path)?.is_dir() { Ok(Self(path)) } else { Err(ErrorKind::NotADirectory.into()) }
        }
        pub fn make(&self, name: &str) -> io::Result<()> {
            fs::create_dir(self.0.join(name))
        }
        pub fn create(&self, name: &str) -> io::Result<File> {
            OpenOptions::new().write(true).create_new(true).open(self.0.join(name))
        }
        pub fn rename(&self, old: &str, to: &Self, new: &str) -> io::Result<()> {
            fs::rename(self.0.join(old), to.0.join(new))
        }
        pub fn rename_new(&self, _: &str, _: &Self, _: &str) -> io::Result<()> {
            Err(ErrorKind::Unsupported.into())
        }
        pub fn has(&self, name: &str) -> bool {
            fs::symlink_metadata(self.0.join(name)).is_ok()
        }
        pub fn remove(&self, name: &str) -> io::Result<()> {
            fs::remove_file(self.0.join(name))
        }
    }
}

use held::Folder;

/// Bytes that fit there, or where it will be made. Nothing is made for the question: a stranger may have asked it.
pub fn room(path: &Path) -> u64 {
    #[cfg(unix)]
    for place in path.ancestors() {
        match crate::sys::room(place) {
            Err(error) if error.kind() == ErrorKind::NotFound => {}
            room => return room.unwrap_or(u64::MAX),
        }
    }
    // Not known. A full disk shows itself when writing.
    let _ = path;
    u64::MAX
}

/// What the next start has to clean up if this program is killed. Both files are in HOME and gone after an orderly end.
struct Notes {
    /// Folders something was received into, for there may be halves of files.
    folders: PathBuf,
    noted: Vec<PathBuf>,
    /// The name that is being taken just now.
    name: PathBuf,
}

static NOTES: Mutex<Option<Notes>> = Mutex::new(None);

fn notes() -> MutexGuard<'static, Option<Notes>> {
    NOTES.lock().unwrap_or_else(PoisonError::into_inner)
}

/// How far the time of an empty file may be from that of the note, to be ours. Memory sticks count in two seconds.
const NEAR: Duration = Duration::from_secs(5);

fn nanos(time: SystemTime) -> u128 {
    time.duration_since(SystemTime::UNIX_EPOCH).unwrap_or_default().as_nanos()
}

/// What a killed program left.
pub struct Leftovers {
    name: Option<(u128, PathBuf)>,
    folders: Vec<PathBuf>,
}

/// Begins to take notes, and reads those of the program before. Only for the one that holds the lock of HOME.
pub fn recover(home: &Path) -> Leftovers {
    let mut new = Notes { folders: home.join("link-folders"), noted: Vec::new(), name: home.join("link-name") };
    let path = |text: &str| PathBuf::from(crate::say::unescape(text));
    let text = fs::read_to_string(&new.name).unwrap_or_default();
    let name = text.lines().next().and_then(|line| line.split_once('\t')).and_then(|(time, text)| Some((time.parse().ok()?, path(text))));
    // They stay in the notes: cleaning up may be cut short as well.
    new.noted = fs::read_to_string(&new.folders).unwrap_or_default().lines().take(20).map(path).collect();
    let folders = new.noted.clone();
    *notes() = Some(new);
    Leftovers { name, folders }
}

impl Leftovers {
    /// A Mac may ask the person about the folders, so nothing waits for this.
    pub fn clean(&self, print: &str) {
        if let Some((then, path)) = &self.name {
            // Ours only if it is still empty and as old as the note.
            let ours = fs::symlink_metadata(path).is_ok_and(|meta| meta.is_file() && meta.len() == 0 && meta.modified().is_ok_and(|time| nanos(time).abs_diff(*then) < NEAR.as_nanos()));
            if ours {
                let _ = fs::remove_file(path);
            }
        }
        for path in &self.folders {
            // None is made for this.
            if path.is_dir()
                && let Ok(shelf) = Shelf::open(path, print)
            {
                shelf.tidy();
            }
        }
    }
}

/// Before the first half of a file is made there.
fn note_folder(path: &Path) {
    if let Some(notes) = notes().as_mut()
        && !notes.noted.iter().any(|noted| noted == path)
    {
        notes.noted.push(path.to_path_buf());
        let text: String = notes.noted.iter().map(|path| crate::say::line(&[&path.to_string_lossy()])).collect();
        let _ = fs::write(&notes.folders, text);
    }
}

/// Before an empty file is made there, and None when it is not empty any more. A kill does not undo what was written, and
/// for a power cut it would cost too much.
fn note_name(path: Option<&Path>) {
    if let Some(notes) = notes().as_ref() {
        let text = path.map(|path| crate::say::line(&[&nanos(SystemTime::now()).to_string(), &path.to_string_lossy()]));
        let _ = fs::write(&notes.name, text.unwrap_or_default());
    }
}

/// Where files come to.
pub struct Shelf {
    folder: Folder,
    path: PathBuf,
    /// From our own certificate, so that two programs with different keys do not clean up after each other.
    tag: String,
}

/// Halves of files, to be gone when the program ends. Ending takes this lock and no other.
struct Halves {
    over: bool,
    next: u64,
    open: HashMap<u64, (Arc<Shelf>, String)>,
}

static HALVES: Mutex<Option<Halves>> = Mutex::new(None);

fn halves() -> MutexGuard<'static, Option<Halves>> {
    let mut halves = HALVES.lock().unwrap_or_else(PoisonError::into_inner);
    let now = halves.get_or_insert_with(|| Halves { over: false, next: 0, open: HashMap::new() });
    if now.over {
        // The program is ending. Nothing may be begun, and this thread has nothing else to do.
        drop(halves);
        loop {
            std::thread::park();
        }
    }
    halves
}

/// Removes what is half written. A disk that hangs does not keep the program from ending.
pub fn clear() {
    let until = Instant::now() + Duration::from_secs(2);
    loop {
        let mut halves = match HALVES.try_lock() {
            Ok(halves) => halves,
            Err(TryLockError::Poisoned(halves)) => halves.into_inner(),
            Err(TryLockError::WouldBlock) if Instant::now() < until => {
                std::thread::sleep(Duration::from_millis(5));
                continue;
            }
            Err(TryLockError::WouldBlock) => return,
        };
        let halves = halves.get_or_insert_with(|| Halves { over: true, next: 0, open: HashMap::new() });
        halves.over = true;
        for (shelf, name) in halves.open.values() {
            let _ = shelf.folder.remove(name);
        }
        halves.open.clear();
        if let Some(notes) = notes().as_ref() {
            let _ = fs::remove_file(&notes.folders);
            let _ = fs::remove_file(&notes.name);
        }
        return;
    }
}

impl Shelf {
    pub fn open(path: &Path, print: &str) -> io::Result<Self> {
        fs::create_dir_all(path)?;
        Ok(Self { folder: Folder::open(path)?, path: path.to_path_buf(), tag: print.chars().take(8).collect() })
    }

    /// Halves of files from a time when the program was killed in the middle. Call only when no other one with our key runs.
    /// What this one is writing stays: the folder may be changed there and back.
    pub fn tidy(&self) {
        let own = format!("{OWN}{}-", self.tag);
        let now = format!("{own}{}-", std::process::id());
        for entry in fs::read_dir(&self.path).into_iter().flatten().flatten() {
            if let Some(name) = entry.file_name().to_str().filter(|name| name.starts_with(&own) && !name.starts_with(&now)) {
                let _ = self.folder.remove(name);
            }
        }
    }

    pub fn begin(self: &Arc<Self>) -> io::Result<Half> {
        let mut halves = halves();
        let Some(list) = halves.as_mut() else { return Err(io::Error::other("ending")) };
        list.next += 1;
        let number = list.next;
        let name = format!("{OWN}{}-{}-{number}", self.tag, std::process::id());
        note_folder(&self.path);
        let file = self.folder.create(&name)?;
        list.open.insert(number, (self.clone(), name.clone()));
        Ok(Half { shelf: self.clone(), number, name, file: Some(file), written: 0 })
    }
}

/// A file on its way. Dropped before `finish`, it leaves nothing behind.
pub struct Half {
    shelf: Arc<Shelf>,
    number: u64,
    name: String,
    file: Option<File>,
    written: u64,
}

/// From this size on a file is on the disk, and not only on its way there, before it is said to be kept. It takes some 5 ms,
/// which is nothing for a video and would be most of the time for 10,000 small files.
const WORTH_IT: u64 = 1 << 20;

impl Half {
    pub fn write(&mut self, data: &[u8]) -> io::Result<()> {
        use std::io::Write;
        self.written += data.len() as u64;
        self.file.as_mut().ok_or(ErrorKind::BrokenPipe)?.write_all(data)
    }

    /// Gives it its name, or the next free one, and tells where it is.
    pub fn finish(mut self, tops: &mut Tops, path: &str, modified: Option<SystemTime>) -> io::Result<PathBuf> {
        if let (Some(file), Some(time)) = (&self.file, modified) {
            // Not worth failing over: the file is fine without its date.
            let _ = file.set_modified(time);
        }
        if self.written >= WORTH_IT
            && let Err(error) = self.file.as_ref().map_or(Ok(()), File::sync_all)
            && !matches!(error.kind(), ErrorKind::InvalidInput | ErrorKind::Unsupported)
        {
            return Err(error);
        }
        self.file = None;
        // Ending waits for this, or it could leave the empty file that holds the name.
        let mut halves = halves();
        let shelf = self.shelf.clone();
        let mut parts: Vec<&str> = path.split('/').collect();
        let last = parts.pop().unwrap_or("file");
        let mut folder = None;
        let mut full = shelf.path.clone();
        for (depth, part) in parts.into_iter().enumerate() {
            let at = folder.as_ref().unwrap_or(&shelf.folder);
            let name = if depth == 0 { tops.name(at, part)? } else { part.to_string() };
            let next = match at.inside(&name) {
                Err(error) if error.kind() == ErrorKind::NotFound => {
                    at.make(&name)?;
                    at.inside(&name)?
                }
                found => found?,
            };
            full.push(name);
            folder = Some(next);
        }
        let to = folder.as_ref().unwrap_or(&shelf.folder);
        let name = match free(last, |name| shelf.folder.rename_new(&self.name, to, name)) {
            Err(error) if error.kind() == ErrorKind::Unsupported => self.replace(to, last, &full)?,
            named => named?.0,
        };
        if let Some(halves) = halves.as_mut() {
            halves.open.remove(&self.number);
        }
        full.push(name);
        Ok(full)
    }
}

impl Half {
    /// Takes the name with an empty file and puts ours in its place.
    fn replace(&self, to: &Folder, last: &str, full: &Path) -> io::Result<String> {
        let taken = free(last, |name| {
            // A file of the person's is not noted, be it empty or not.
            if to.has(name) {
                return Err(ErrorKind::AlreadyExists.into());
            }
            note_name(Some(&full.join(name)));
            to.create(name)
        });
        let renamed = taken.and_then(|(name, _)| match self.shelf.folder.rename(&self.name, to, &name) {
            Ok(()) => Ok(name),
            Err(error) => {
                let _ = to.remove(&name);
                Err(error)
            }
        });
        note_name(None);
        renamed
    }
}

impl Drop for Half {
    fn drop(&mut self) {
        self.file = None;
        let mut halves = halves();
        if halves.as_mut().and_then(|halves| halves.open.remove(&self.number)).is_some() {
            let _ = self.shelf.folder.remove(&self.name);
        }
    }
}

/// The folders of one parcel. Each is made anew, with a number if its name is taken: a parcel never mixes with what was there,
/// or "Library/…" accepted into a home folder would land among the person's own files.
#[derive(Default)]
pub struct Tops(HashMap<String, String>);

impl Tops {
    fn name(&mut self, folder: &Folder, wanted: &str) -> io::Result<String> {
        if let Some(name) = self.0.get(wanted) {
            return Ok(name.clone());
        }
        let (name, ()) = free(wanted, |name| folder.make(name))?;
        self.0.insert(wanted.to_string(), name.clone());
        Ok(name)
    }
}

fn free<T>(name: &str, make: impl Fn(&str) -> io::Result<T>) -> io::Result<(String, T)> {
    for number in 0..10_000 {
        let name = numbered(name, number);
        match make(&name) {
            Ok(made) => return Ok((name, made)),
            // On Windows a folder of that name says so.
            Err(error) if error.kind() == ErrorKind::AlreadyExists || cfg!(windows) && error.kind() == ErrorKind::PermissionDenied => {}
            Err(error) => return Err(error),
        }
    }
    Err(io::Error::other("too many files of this name"))
}

pub fn is_full(error: &io::Error) -> bool {
    matches!(error.kind(), ErrorKind::StorageFull | ErrorKind::QuotaExceeded)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn folder(name: &str) -> PathBuf {
        let path = std::env::temp_dir().join(format!("larchik-link-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&path);
        fs::create_dir_all(&path).unwrap();
        path
    }

    fn put(shelf: &Arc<Shelf>, tops: &mut Tops, name: &str, data: &str) -> io::Result<PathBuf> {
        let mut half = shelf.begin()?;
        half.write(data.as_bytes())?;
        half.finish(tops, name, Some(SystemTime::UNIX_EPOCH + Duration::from_secs(1_000_000_000)))
    }

    #[test]
    fn files_get_free_names() {
        let root = folder("free");
        let shelf = Arc::new(Shelf::open(&root.join("in"), "abcdef0123").unwrap());
        let root = root.join("in");
        let mut tops = Tops::default();
        assert_eq!(put(&shelf, &mut tops, "a.txt", "1").unwrap(), root.join("a.txt"));
        assert_eq!(put(&shelf, &mut tops, "a.txt", "2").unwrap(), root.join("a (1).txt"));
        assert_eq!(put(&shelf, &mut tops, "d/e/a.txt", "3").unwrap(), root.join("d/e/a.txt"));
        assert_eq!(put(&shelf, &mut tops, "d/b.txt", "4").unwrap(), root.join("d/b.txt"));
        assert_eq!(put(&shelf, &mut Tops::default(), "d/b.txt", "5").unwrap(), root.join("d (1)/b.txt"));
        assert_eq!(fs::read_to_string(root.join("a.txt")).unwrap(), "1");
        assert_eq!(fs::metadata(root.join("a.txt")).unwrap().modified().unwrap(), SystemTime::UNIX_EPOCH + Duration::from_secs(1_000_000_000));
        let mut half = shelf.begin().unwrap();
        half.write(b"x").unwrap();
        drop(half);
        fs::write(root.join(".larchik-link-abcdef01-9-9"), "old").unwrap();
        fs::write(root.join(".larchik-link-99999999-9-9"), "of another").unwrap();
        shelf.tidy();
        let mut left: Vec<_> = fs::read_dir(&root).unwrap().map(|entry| entry.unwrap().file_name().into_string().unwrap()).collect();
        left.sort();
        assert_eq!(left, [".larchik-link-99999999-9-9", "a (1).txt", "a.txt", "d", "d (1)"]);
        fs::remove_dir_all(root.parent().unwrap()).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn links_lead_nowhere() {
        use std::os::unix::fs::symlink;
        let root = folder("links");
        let (inside, outside) = (root.join("in"), root.join("out"));
        fs::create_dir(&outside).unwrap();
        let shelf = Arc::new(Shelf::open(&inside, "abcdef0123").unwrap());
        symlink(&outside, inside.join("d")).unwrap();
        symlink(outside.join("new"), inside.join("a")).unwrap();
        let mut tops = Tops::default();
        assert_eq!(put(&shelf, &mut tops, "d/x", "1").unwrap(), inside.join("d (1)/x"));
        assert_eq!(put(&shelf, &mut tops, "a", "1").unwrap(), inside.join("a (1)"));
        // Swapped while the parcel is on its way.
        fs::remove_dir_all(inside.join("d (1)")).unwrap();
        symlink(&outside, inside.join("d (1)")).unwrap();
        assert!(put(&shelf, &mut tops, "d/y", "1").is_err());
        fs::create_dir(inside.join("e")).unwrap();
        // The folder itself, moved away: what comes goes along with it, and not through the link in its place.
        #[cfg(not(feature = "plain"))]
        {
            fs::rename(&inside, root.join("moved")).unwrap();
            symlink(&outside, &inside).unwrap();
            put(&shelf, &mut tops, "z", "1").unwrap();
            assert!(root.join("moved/z").exists());
        }
        assert_eq!(fs::read_dir(&outside).unwrap().count(), 0);
        fs::remove_dir_all(&root).unwrap();
    }
}
