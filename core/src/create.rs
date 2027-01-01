use crate::proto::{Fail, Progress, available_memory_kb};
use crate::time;
use sevenz_rust2::encoder_options::{AesEncoderOptions, Lzma2Options};
use sevenz_rust2::{ArchiveEntry, ArchiveWriter, EncoderConfiguration, EncoderMethod, Password, SourceReader};
use std::cell::RefCell;
use std::collections::HashSet;
use std::fs::{self, File};
use std::io::{self, BufWriter, ErrorKind, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::FileExt;
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::mpsc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::SystemTime;
use zip::write::{FileOptions, FullFileOptions, SimpleFileOptions, ZipFileBuilder};
use zip::{AesMode, CompressionMethod, PreparedZipFile, ZipWriter};

/// A 7z decodes everything before a file in its block, and one bad byte ruins the rest of it.
const BLOCK: u64 = 256 << 20;
/// ZIP files up to this size are compressed several at once, each in memory.
const SMALL: u64 = 16 << 20;
const BATCH: u64 = 64 << 20;

/// What is packed as well as it can be: pressing it again takes time and battery and gives next to nothing.
const PACKED: [&str; 33] = [
    "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif", "mp4", "m4v", "mov", "mkv", "webm", "3gp", "mp3", "m4a", "aac", "ogg", "oga", "opus",
    "flac", "zip", "7z", "rar", "gz", "tgz", "bz2", "tbz2", "xz", "txz", "zst", "tzst", "lzma",
];

struct Item {
    path: PathBuf,
    name: String,
    folder: bool,
    size: u64,
}

impl Item {
    /// Whether to put it in as it is. At the highest levels everything is pressed: there every byte counts.
    fn stored(&self, level: u32) -> bool {
        let packed = || Path::new(&self.name).extension().is_some_and(|e| PACKED.iter().any(|kind| e.eq_ignore_ascii_case(kind)));
        level == 0 || level < 7 && packed()
    }
}

pub fn create(target: &Path, level: u32, size: u64, password: &str, sources: &[String]) -> Result<(), Fail> {
    let mut items = Vec::new();
    let mut taken = HashSet::new();
    for source in sources {
        let source = Path::new(source);
        let name = source.file_name().ok_or(Fail::Broken("no name".into()))?.to_string_lossy();
        let name = own_name(&name, source.is_dir(), &mut taken);
        collect(source, name, target, &mut items)?;
    }
    let progress = Rc::new(RefCell::new(Progress::new(items.iter().map(|item| item.size).sum())));
    let is_7z = target.extension().is_some_and(|e| e.eq_ignore_ascii_case("7z"));
    let target = Pieces { target: target.into(), size, files: Vec::new(), at: 0, end: 0 };
    if is_7z { sevenz(target, level, password, items, progress) } else { zip(target, level, password, items, progress) }
}

/// Files of one name from different folders all stay: report.pdf, report (2).pdf. Phones and Windows
/// take Report.pdf for the same name.
pub fn own_name(name: &str, folder: bool, taken: &mut HashSet<String>) -> String {
    let (stem, extension) = match name.rfind('.') {
        Some(at) if at > 0 && !folder => name.split_at(at),
        _ => (name, ""),
    };
    (1..)
        .map(|number| if number == 1 { name.to_string() } else { format!("{stem} ({number}){extension}") })
        .find(|name| taken.insert(name.to_lowercase()))
        .unwrap()
}

/// What the app keeps for itself: unfinished work and the trash. The new archive may be made inside the very folder it packs.
fn is_own(name: &str) -> bool {
    name.starts_with(".larchik-")
}

fn collect(path: &Path, name: String, target: &Path, items: &mut Vec<Item>) -> Result<(), Fail> {
    let about = |error: io::Error| Fail::Broken(format!("{}: {error}", path.display()));
    let meta = fs::symlink_metadata(path).map_err(about)?;
    if meta.is_dir() {
        let mut inside: Vec<_> = fs::read_dir(path).map_err(about)?.collect::<Result<_, _>>().map_err(about)?;
        inside.sort_by_key(|entry| entry.file_name());
        items.push(Item { path: path.into(), name: name.clone(), folder: true, size: 0 });
        for entry in inside.iter().filter(|entry| !is_own(&entry.file_name().to_string_lossy())) {
            collect(&entry.path(), format!("{name}/{}", entry.file_name().to_string_lossy()), target, items)?;
        }
    } else if meta.is_file() && path != target {
        items.push(Item { path: path.into(), name, folder: false, size: meta.len() });
    }
    Ok(())
}

/// The new archive, whole or cut into files of one size.
struct Pieces {
    target: PathBuf,
    /// 0 for one file of any size.
    size: u64,
    files: Vec<File>,
    at: u64,
    end: u64,
}

impl Pieces {
    fn finish(mut self) -> io::Result<()> {
        // An archive of nothing is a file too.
        self.piece(0)?;
        self.files.iter().try_for_each(File::sync_all)
    }

    fn piece(&mut self, number: usize) -> io::Result<&File> {
        while self.files.len() <= number {
            let mut name = self.target.clone().into_os_string();
            if self.size > 0 {
                name.push(format!(".{:03}", self.files.len() + 1));
            }
            self.files.push(File::create(name)?);
        }
        Ok(&self.files[number])
    }
}

impl Write for Pieces {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let (number, offset, room) = match self.size {
            0 => (0, self.at, u64::MAX),
            size => ((self.at / size) as usize, self.at % size, size - self.at % size),
        };
        let part = &buf[..buf.len().min(room.min(usize::MAX as u64) as usize)];
        let count = self.piece(number)?.write_at(part, offset)?;
        self.at += count as u64;
        self.end = self.end.max(self.at);
        Ok(count)
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Seek for Pieces {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        let at = match to {
            SeekFrom::Start(at) => Some(at),
            SeekFrom::Current(by) => self.at.checked_add_signed(by),
            SeekFrom::End(by) => self.end.checked_add_signed(by),
        };
        self.at = at.ok_or(ErrorKind::InvalidInput)?;
        Ok(self.at)
    }
}

fn threads() -> usize {
    std::thread::available_parallelism().map_or(1, usize::from)
}

/// Opens the file only when it is its turn: a folder may hold more files than can be open.
struct Later {
    path: PathBuf,
    file: Option<File>,
    progress: Rc<RefCell<Progress>>,
}

impl Read for Later {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let about = |error: io::Error| io::Error::new(error.kind(), format!("{}: {error}", self.path.display()));
        if self.file.is_none() {
            self.file = Some(File::open(&self.path).map_err(about)?);
        }
        let count = self.file.as_mut().unwrap().read(buf).map_err(about)?;
        self.progress.borrow_mut().add(count as u64);
        Ok(count)
    }
}

fn sevenz(target: Pieces, level: u32, password: &str, items: Vec<Item>, progress: Rc<RefCell<Progress>>) -> Result<(), Fail> {
    let broken = |error: sevenz_rust2::Error| Fail::Broken(match error {
        sevenz_rust2::Error::Io(error, _) => error.to_string(),
        other => format!("{other:?}"),
    });
    let total: u64 = items.iter().map(|item| item.size).sum();
    let mut dictionary: u64 = match level {
        0..=2 => 1 << 20,
        3..=6 => 16 << 20,
        _ => 64 << 20,
    };
    // The match finder takes about ten dictionaries, and each thread has its own.
    let memory = available_memory_kb().map_or(2 << 30, |kb| kb as u64 * 1024) / 2;
    while dictionary > 1 << 20 && (dictionary * 14 > memory || dictionary / 2 >= total) {
        dictionary /= 2;
    }
    let chunk = (dictionary * 2).max(4 << 20);
    let threads = (memory / (dictionary * 14)).clamp(1, threads() as u64) as u32;
    let mut options = Lzma2Options::from_level_mt(level, threads, chunk);
    options.set_dictionary_size(dictionary as u32);

    let mut writer = ArchiveWriter::new(BufWriter::with_capacity(256 * 1024, target)).map_err(broken)?;
    let methods = |stored: bool| {
        let mut methods: Vec<EncoderConfiguration> = Vec::new();
        if !password.is_empty() {
            methods.push(AesEncoderOptions::new(Password::from(password)).into());
        }
        methods.push(if stored { EncoderMethod::COPY.into() } else { options.clone().into() });
        methods
    };
    writer.set_content_methods(methods(level == 0));
    writer.set_encrypt_header(!password.is_empty());

    let (mut files, rest): (Vec<_>, Vec<_>) = items.into_iter().partition(|item| !item.folder && item.size > 0);
    // Alike files side by side compress better.
    files.sort_by_cached_key(|item| (item.stored(level), Path::new(&item.name).extension().map(|e| e.to_ascii_lowercase())));
    for item in rest {
        writer.push_archive_entry(ArchiveEntry::from_path(&item.path, item.name), None::<File>).map_err(broken)?;
    }
    let mut files = files.into_iter().peekable();
    while let Some(first) = files.peek() {
        // A block is packed in one way.
        let stored = first.stored(level);
        writer.set_content_methods(methods(stored));
        let (mut entries, mut readers, mut size) = (Vec::new(), Vec::new(), 0);
        while let Some(item) = files.next_if(|item| item.stored(level) == stored && (size == 0 || size + item.size <= BLOCK)) {
            size += item.size;
            readers.push(SourceReader::new(Later { path: item.path.clone(), file: None, progress: progress.clone() }));
            entries.push(ArchiveEntry::from_path(&item.path, item.name));
        }
        writer.push_archive_entries(entries, readers).map_err(broken)?;
    }
    writer.finish()?.into_inner().map_err(|error| Fail::from(error.into_error()))?.finish()?;
    Ok(())
}

fn zip(target: Pieces, level: u32, password: &str, items: Vec<Item>, progress: Rc<RefCell<Progress>>) -> Result<(), Fail> {
    let broken = |error: zip::result::ZipError| Fail::Broken(error.to_string());
    let mut writer = ZipWriter::new(BufWriter::with_capacity(256 * 1024, target));
    let mut buffer = vec![0; 256 * 1024];
    let mut items = items.into_iter().peekable();
    while let Some(item) = items.next() {
        let options = options(&item, level)?;
        if item.folder {
            writer.add_directory(item.name.as_str(), options).map_err(broken)?;
        } else if password.is_empty() && item.size <= SMALL {
            let mut size = item.size;
            let mut batch = vec![(item, options)];
            while let Some(next) = items.next_if(|next| !next.folder && next.size <= SMALL && size + next.size <= BATCH) {
                size += next.size;
                let options = self::options(&next, level)?;
                batch.push((next, options));
            }
            for file in compress(&batch, &mut progress.borrow_mut())? {
                writer.add_prepared_file(file).map_err(broken)?;
            }
        } else {
            let options = if password.is_empty() { options } else { options.with_aes_encryption(AesMode::Aes256, password) };
            writer.start_file(item.name.as_str(), options).map_err(broken)?;
            let mut file = Later { path: item.path, file: None, progress: progress.clone() };
            loop {
                match file.read(&mut buffer)? {
                    0 => break,
                    count => writer.write_all(&buffer[..count])?,
                }
            }
        }
    }
    let file = writer.finish().map_err(broken)?;
    file.into_inner().map_err(|error| Fail::from(error.into_error()))?.finish()?;
    Ok(())
}

fn options(item: &Item, level: u32) -> Result<FullFileOptions<'static, 'static>, Fail> {
    let modified = fs::metadata(&item.path)?.modified().ok();
    let seconds = modified.and_then(|time| time.duration_since(SystemTime::UNIX_EPOCH).ok()).map(|time| time.as_secs() as i64);
    let stored = item.stored(level);
    let mut options = SimpleFileOptions::default()
        .compression_method(if stored { CompressionMethod::Stored } else { CompressionMethod::Deflated })
        .compression_level((!stored).then_some(level.min(9) as i64))
        // A file may grow while it is read, so the room for big sizes is taken early.
        .large_file(item.size >= u32::MAX as u64 - (64 << 20));
    if let Some([year, month, day, hour, minute, second]) = seconds.and_then(time::to_local) {
        // ZIP dates start in 1980.
        if let Ok(date) = zip::DateTime::from_date_and_time(year as u16, month as u8, day as u8, hour as u8, minute as u8, second as u8) {
            options = options.last_modified_time(date);
        }
    }
    Ok(FileOptions::into_full_options(options))
}

fn compress(batch: &[(Item, FullFileOptions<'static, 'static>)], progress: &mut Progress) -> Result<Vec<PreparedZipFile>, Fail> {
    let next = AtomicUsize::new(0);
    let mut done: Vec<_> = (0..batch.len()).map(|_| None).collect();
    let (send, ready) = mpsc::channel();
    std::thread::scope(|scope| {
        for _ in 0..threads().min(batch.len()) {
            let send = send.clone();
            let next = &next;
            scope.spawn(move || {
                loop {
                    let index = next.fetch_add(1, Ordering::Relaxed);
                    let Some((item, options)) = batch.get(index) else { break };
                    let result = compress_one(item, options);
                    send.send((index, result)).unwrap();
                }
            });
        }
        drop(send);
        // Report in completion order, write in source order.
        for (index, result) in ready {
            if result.is_ok() {
                progress.add(batch[index].0.size);
            }
            done[index] = Some(result);
        }
    });
    done.into_iter().map(|result| result.unwrap()).collect()
}

fn compress_one(item: &Item, options: &FullFileOptions<'static, 'static>) -> Result<PreparedZipFile, Fail> {
    let about = |error: io::Error| Fail::Broken(format!("{}: {error}", item.path.display()));
    let broken = |error: zip::result::ZipError| Fail::Broken(error.to_string());
    let mut builder = ZipFileBuilder::new(&item.name, options.clone()).map_err(broken)?;
    io::copy(&mut File::open(&item.path).map_err(about)?, &mut builder).map_err(about)?;
    builder.finish().map_err(broken)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_do_not_repeat() {
        let mut taken = HashSet::new();
        let names = [("a.txt", false), ("A.TXT", false), ("a.txt", false), ("a (2).txt", false), ("v1.0", true), ("v1.0", true), (".hidden", false), (".hidden", false)];
        let own: Vec<_> = names.iter().map(|(name, folder)| own_name(name, *folder, &mut taken)).collect();
        assert_eq!(own, ["a.txt", "A (2).TXT", "a (3).txt", "a (2) (2).txt", "v1.0", "v1.0 (2)", ".hidden", ".hidden (2)"]);
    }
}
