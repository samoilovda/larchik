//! Finds words in files, in documents and in the entries of archives, without writing anything out.
//!
//! Output, tab-separated. In every field a backslash, tab, line feed and carriage return are written
//! \\ \t \n \r; a snippet has no line breaks or control characters, they are all single blanks.
//! WHERE below is five fields: path, charset of entry, entry, charset of inner, inner. Entry is the
//! name in an archive and inner the name in an archive inside it, both empty if there is none. Charsets
//! are u or r as in `list` (see proto.rs).
//!
//! `H WHERE place start length snippet` - a match. Place is l12 (line), p12 (paragraph), s3 (slide),
//! n3 (its notes), cSheet1!B4 (cell); in a docx also h2 (header or footer), f2 (footnote) and m2
//! (comment) with the paragraph. Start and length of the match are in UTF-16 units of the snippet.
//! `M WHERE count` - that many more matches there, past the 20 shown.
//! `F WHERE reason detail` - not searched, or not to the end: locked, damaged, unsupported, deep, big,
//! unreadable.
//! `P percent bytes total` - of the files on stdin.
//! `D matches files searched binary failed limited` - the last line: matches shown, files with a
//! match, files and entries read, binary ones passed over, F lines, 1 if LIMIT stopped the search.
//!
//! Exit codes: 0 all was searched, 1 but for the F lines, 4 failed.

use crate::docs::{self, Style};
use crate::find::{Query, Scan, Snippet};
use crate::proto::{Fail, Kind, Name, Progress, escape, memory_limit_kb, say};
use crate::tarball;
use crate::text::{self, Enc, Guess, Utf8, read_full};
use sevenz_rust2::{ArchiveReader, BlockDecoder, Error, Password};
use std::cell::Cell;
use std::fs::File;
use std::io::{self, BufReader, Cursor, Read, Seek};
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Mutex, MutexGuard, PoisonError};
use zip::ZipArchive;
use zip::result::ZipError;

const PER_FILE: u64 = 20;
const THREADS: usize = 8;
const HEAD: usize = 64 << 10;
/// An archive inside an archive cannot be read as it comes, so it is held, up to this.
const NESTED: u64 = 48 << 20;
/// What one file may unpack to before it is taken for a bomb: this, or so many times its size.
const UNPACKED: u64 = 4 << 30;
const RATIO: u64 = 200;

struct Shared<'a> {
    query: &'a Query,
    limit: u64,
    shown: AtomicU64,
    files: AtomicU64,
    searched: AtomicU64,
    binary: AtomicU64,
    failed: AtomicU64,
    stop: AtomicBool,
    progress: Mutex<Progress>,
    /// 7z, xz, zstd and LZMA ask for large dictionaries, so only one thread unpacks them at a time.
    heavy: Mutex<()>,
}

impl Shared<'_> {
    fn stopped(&self) -> bool {
        self.stop.load(Ordering::Relaxed)
    }

    fn read(&self, bytes: u64) {
        self.progress.lock().unwrap_or_else(PoisonError::into_inner).add(bytes);
    }
}

/// Where the matches of one file of the list go.
pub struct Sink<'a> {
    shared: &'a Shared<'a>,
    path: &'a str,
    /// Names inside archives, outermost first.
    levels: Vec<(char, String)>,
    count: u64,
    matched: bool,
    /// Left of what this file may unpack to.
    budget: Rc<Cell<u64>>,
    heavy: Option<MutexGuard<'a, ()>>,
}

impl<'a> Sink<'a> {
    fn new(shared: &'a Shared<'a>, path: &'a str, size: u64) -> Self {
        let budget = Rc::new(Cell::new(size.saturating_mul(RATIO).max(UNPACKED)));
        Self { shared, path, levels: Vec::new(), count: 0, matched: false, budget, heavy: None }
    }

    fn place(&self) -> String {
        let mut text = escape(self.path);
        for level in 0..2 {
            let (charset, name) = self.levels.get(level).map_or(('u', ""), |(c, name)| (*c, name.as_str()));
            text.push_str(&format!("\t{charset}\t{}", escape(name)));
        }
        text
    }

    pub fn hit(&mut self, place: &str, snippet: &dyn Fn() -> Snippet) {
        self.count += 1;
        if self.count > PER_FILE || self.shared.stopped() {
            return;
        }
        if self.shared.shown.fetch_add(1, Ordering::Relaxed) >= self.shared.limit {
            self.shared.stop.store(true, Ordering::Relaxed);
            return;
        }
        if !std::mem::replace(&mut self.matched, true) {
            self.shared.files.fetch_add(1, Ordering::Relaxed);
        }
        let s = snippet();
        say(format_args!("H\t{}\t{}\t{}\t{}\t{}", self.place(), escape(place), s.start, s.length, escape(&s.text)));
    }

    pub fn fail(&mut self, reason: &str, detail: &str) {
        // Reading that was broken off on purpose fails in all sorts of ways.
        if self.shared.stopped() {
            return;
        }
        let reason = if self.budget.get() == 0 { "big" } else { reason };
        self.shared.failed.fetch_add(1, Ordering::Relaxed);
        say(format_args!("F\t{}\t{reason}\t{}", self.place(), escape(detail)));
    }

    /// Wraps a reader of unpacked data: it ends when the search does, and fails past the budget.
    pub fn limited<R: Read>(&self, source: R) -> Limited<'a, R> {
        Limited { source, shared: self.shared, budget: self.budget.clone() }
    }

    /// The count of matches is per file, and per entry of an archive.
    fn enter(&mut self, charset: char, name: String) -> u64 {
        self.levels.push((charset, name));
        std::mem::take(&mut self.count)
    }

    fn rest(&mut self) {
        if self.count > PER_FILE && !self.shared.stopped() {
            say(format_args!("M\t{}\t{}", self.place(), self.count - PER_FILE));
        }
        self.count = 0;
    }

    fn leave(&mut self, count: u64) {
        self.rest();
        self.levels.pop();
        self.count = count;
    }

    fn hold_heavy(&mut self) {
        if self.heavy.is_none() {
            self.heavy = Some(self.shared.heavy.lock().unwrap_or_else(PoisonError::into_inner));
        }
    }
}

pub struct Limited<'a, R> {
    source: R,
    shared: &'a Shared<'a>,
    budget: Rc<Cell<u64>>,
}

impl<R: Read> Read for Limited<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.shared.stopped() {
            return Ok(0);
        }
        if self.budget.get() == 0 && !buf.is_empty() {
            return Err(io::Error::other("unpacks to too much"));
        }
        let room = buf.len().min(usize::try_from(self.budget.get()).unwrap_or(usize::MAX));
        let count = self.source.read(&mut buf[..room])?;
        self.budget.set(self.budget.get() - count as u64);
        Ok(count)
    }
}

/// Counts what is read of a file for the progress.
struct Counted<'a, R> {
    source: R,
    shared: &'a Shared<'a>,
    count: Rc<Cell<u64>>,
    size: u64,
}

impl<R: Read> Read for Counted<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.shared.stopped() {
            return Ok(0);
        }
        let count = self.source.read(buf)?;
        // A file may grow while it is read.
        let new = (count as u64).min(self.size - self.count.get());
        self.count.set(self.count.get() + new);
        self.shared.read(new);
        Ok(count)
    }
}

fn zip_magic(head: &[u8]) -> bool {
    head.starts_with(b"PK\x03\x04") || head.starts_with(b"PK\x05\x06")
}

const SEVEN_Z: &[u8] = b"7z\xBC\xAF\x27\x1C";

fn file(sink: &mut Sink, path: &str, size: u64) {
    let shared = sink.shared;
    let count = Rc::new(Cell::new(0));
    let result: io::Result<()> = (|| {
        let mut file = File::open(path)?;
        let mut head = [0; 8];
        let read = read_full(&mut file, &mut head)?;
        file.rewind()?;
        let head = &head[..read];
        if zip_magic(head) {
            zip_file(sink, BufReader::with_capacity(64 << 10, file), 0);
        } else if head.starts_with(SEVEN_Z) {
            seven(sink, BufReader::with_capacity(256 << 10, file), 0);
        } else {
            let mut source = Counted { source: file, shared, count: count.clone(), size };
            stream(sink, &mut source, 0, false);
        }
        Ok(())
    })();
    if let Err(error) = result {
        sink.fail("unreadable", &error.to_string());
    }
    sink.rest();
    shared.read(size - count.get());
}

/// Whatever comes as a stream: a file, an entry, or what was compressed.
fn stream(sink: &mut Sink, source: &mut dyn Read, depth: u8, unpacked: bool) {
    let mut head = vec![0; HEAD];
    match read_full(source, &mut head) {
        Ok(read) => head.truncate(read),
        Err(error) => return sink.fail("damaged", &error.to_string()),
    }
    if depth > 0 && (zip_magic(&head) || head.starts_with(SEVEN_Z)) {
        if depth > 1 && head.starts_with(SEVEN_Z) {
            return sink.fail("deep", "an archive in an archive in an archive");
        }
        let seven_z = head.starts_with(SEVEN_Z);
        if let Err(error) = source.take(NESTED + 1 - head.len() as u64).read_to_end(&mut head) {
            return sink.fail("damaged", &error.to_string());
        }
        if head.len() as u64 > NESTED {
            return sink.fail("big", "too big to open inside an archive");
        }
        return if seven_z { seven(sink, Cursor::new(head), depth) } else { zip_file(sink, Cursor::new(head), depth) };
    }
    if !unpacked && let Some(heavy) = tarball::compression(&head) {
        if heavy {
            sink.hold_heavy();
        }
        let joined = BufReader::with_capacity(64 << 10, Cursor::new(head).chain(source));
        return match tarball::decoder(joined) {
            Ok(data) => {
                let mut data = sink.limited(data);
                stream(sink, &mut data, depth, true)
            }
            Err(fail) => sink.fail("unsupported", fail.text().unwrap_or("")),
        };
    }
    if head.len() >= 512 && tarball::is_tar(&head[..512]) {
        if depth > 1 {
            return sink.fail("deep", "an archive in an archive in an archive");
        }
        return tar(sink, Cursor::new(head).chain(source), depth);
    }
    content(sink, head, source);
}

/// The encoding a markup file declares for itself.
fn declared(head: &[u8]) -> Option<Enc> {
    let start = head[..head.len().min(2048)].to_ascii_lowercase();
    let at = [&b"encoding="[..], b"charset="].iter().find_map(|key| Some(memchr::memmem::find(&start, key)? + key.len()))?;
    let value: Vec<u8> = start[at..].iter().copied().skip_while(|&b| b == b'"' || b == b'\'').take_while(|&b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_').collect();
    match &value[..] {
        b"windows-1251" | b"cp1251" | b"win-1251" => Some(Enc::W1251),
        b"koi8-r" | b"koi8-u" => Some(Enc::Koi8),
        b"cp866" | b"ibm866" => Some(Enc::Cp866),
        b"utf-8" => Some(Enc::Utf8),
        b"iso-8859-1" | b"windows-1252" => Some(Enc::Latin1),
        _ => None,
    }
}

/// One file of text, markup or something unreadable.
fn content(sink: &mut Sink, head: Vec<u8>, rest: &mut dyn Read) {
    if head.starts_with(b"%PDF-") {
        return sink.fail("unsupported", "PDF");
    }
    if head.starts_with(b"\xD0\xCF\x11\xE0\xA1\xB1\x1A\xE1") {
        return sink.fail("unsupported", "old or password-protected Office document");
    }
    let enc = match text::guess(&head) {
        Guess::Binary => {
            sink.shared.binary.fetch_add(1, Ordering::Relaxed);
            return;
        }
        Guess::Ascii => None,
        Guess::Text(enc) => Some(enc),
    };
    sink.shared.searched.fetch_add(1, Ordering::Relaxed);
    let wide = matches!(enc, Some(Enc::Utf16Le | Enc::Utf16Be));
    let mut start = Vec::new();
    let sniffed = &head[..head.len().min(4096)];
    match enc {
        Some(enc) if wide => drop(Utf8::new(sniffed, enc).read_to_end(&mut start)),
        _ => start.extend_from_slice(sniffed),
    }
    start.make_ascii_lowercase();
    let trimmed = start.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(&start).trim_ascii_start();
    let has = |what: &[u8]| memchr::memmem::find(trimmed, what).is_some();
    // A log or a source file may mention a tag; a document begins with one.
    let markup = trimmed.starts_with(b"<");
    let style = if markup && has(b"<fictionbook") {
        Some((Style::Book, "p"))
    } else if markup && (has(b"<!doctype html") || has(b"<html")) {
        Some((Style::Html, "l"))
    } else {
        None
    };
    let enc = if wide || !markup { enc } else { declared(&head).or(enc) };
    let mut source = Cursor::new(head).chain(rest);
    let query = sink.shared.query;
    let result = match style {
        Some((style, prefix)) => {
            let enc = enc.unwrap_or(Enc::Utf8);
            docs::search_markup(Utf8::new(source, enc), style, query, prefix, sink)
        }
        None if wide => plain(sink, &mut Utf8::new(source, enc.unwrap_or(Enc::Utf16Le)), Some(Enc::Utf8)),
        None => plain(sink, &mut source, enc),
    };
    if let Err(error) = result {
        sink.fail("damaged", &error.to_string());
    }
}

/// `enc` is None while only ASCII has been seen, which reads the same in all of them.
fn plain(sink: &mut Sink, source: &mut dyn Read, mut enc: Option<Enc>) -> io::Result<()> {
    let mut scan = Scan::new(sink.shared.query, enc.unwrap_or(Enc::Utf8));
    let mut block = vec![0; HEAD];
    let mut report = |line: u64, snippet: &dyn Fn() -> Snippet| sink.hit(&format!("l{line}"), snippet);
    let result = loop {
        let count = match read_full(source, &mut block) {
            Ok(0) => break Ok(()),
            Ok(count) => count,
            Err(error) => break Err(error),
        };
        let data = &block[..count];
        if enc.is_none() && !data.is_ascii() {
            let found = text::narrow(data);
            scan.set_encoding(found);
            enc = Some(found);
        }
        scan.push(data, &mut report);
    };
    scan.finish(&mut report);
    result
}

fn zip_file<R: Read + Seek>(sink: &mut Sink, source: R, depth: u8) {
    let mut archive = match ZipArchive::new(source) {
        Ok(archive) => archive,
        Err(ZipError::UnsupportedArchive(what)) => return sink.fail("unsupported", what),
        Err(error) => return sink.fail("damaged", &error.to_string()),
    };
    if let Some(kind) = docs::document(&mut archive) {
        if depth > 1 {
            return sink.fail("deep", "a document in an archive in an archive");
        }
        sink.shared.searched.fetch_add(1, Ordering::Relaxed);
        return docs::search(&mut archive, kind, sink.shared.query, sink);
    }
    if depth > 1 {
        return sink.fail("deep", "an archive in an archive in an archive");
    }
    for index in 0..archive.len() {
        if sink.shared.stopped() {
            return;
        }
        let (charset, name, folder, encrypted) = match archive.by_index_raw(index) {
            Ok(entry) => {
                let extra = entry.extra_data().unwrap_or_default();
                let name = crate::zipped::name(&entry, &extra);
                let charset = if matches!(name, Name::Declared(_)) { 'u' } else { 'r' };
                (charset, name.text(), entry.name_raw().ends_with(b"/"), entry.encrypted())
            }
            Err(error) => {
                sink.fail("damaged", &error.to_string());
                continue;
            }
        };
        if folder {
            continue;
        }
        let count = sink.enter(charset, name);
        if encrypted {
            sink.fail("locked", "");
        } else {
            match archive.by_index(index) {
                Ok(entry) => {
                    let mut data = sink.limited(entry);
                    stream(sink, &mut data, depth + 1, false);
                }
                Err(error @ (ZipError::UnsupportedArchive(_) | ZipError::CompressionMethodNotSupported(_))) => sink.fail("unsupported", &error.to_string()),
                Err(error) => sink.fail("damaged", &error.to_string()),
            }
        }
        sink.leave(count);
    }
}

fn seven<R: Read + Seek>(sink: &mut Sink, mut source: R, depth: u8) {
    sink.hold_heavy();
    let empty = Password::empty();
    let archive = match ArchiveReader::new_with_memory_limit(&mut source, Password::empty(), memory_limit_kb()) {
        Ok(reader) => reader.archive().clone(),
        Err(Error::PasswordRequired | Error::MaybeBadPassword(_)) => return sink.fail("locked", ""),
        Err(Error::UnsupportedCompressionMethod(name)) => return sink.fail("unsupported", &name),
        Err(error) => return sink.fail("damaged", &error.to_string()),
    };
    for block in 0..archive.blocks.len() {
        if sink.shared.stopped() {
            return;
        }
        let files: Vec<usize> = (0..archive.files.len()).filter(|&i| archive.stream_map.file_block_index.get(i) == Some(&Some(block))).collect();
        if files.iter().any(|&i| archive.is_file_encrypted(i)) {
            for index in files {
                let count = sink.enter('u', archive.files[index].name().to_string());
                sink.fail("locked", "");
                sink.leave(count);
            }
            continue;
        }
        let decoder = BlockDecoder::new(1, block, &archive, &empty, &mut source);
        let result = decoder.for_each_entries(&mut |entry, data| {
            if sink.shared.stopped() {
                return Ok(false);
            }
            let count = sink.enter('u', entry.name().to_string());
            let mut data = sink.limited(data);
            if !entry.is_directory() {
                stream(sink, &mut data, depth + 1, false);
            }
            sink.leave(count);
            // The next file of the block begins where this one ends.
            match io::copy(&mut data, &mut io::sink()) {
                Ok(_) => Ok(true),
                Err(error) => Err(Error::Io(error, "".into())),
            }
        });
        if let Err(error) = result {
            let detail = match error {
                Error::ChecksumVerificationFailed => "checksum mismatch".into(),
                Error::Io(error, _) => error.to_string(),
                other => other.to_string(),
            };
            sink.fail("damaged", &detail);
        }
    }
}

fn tar(sink: &mut Sink, source: impl Read, depth: u8) {
    let mut archive = tar::Archive::new(source);
    let entries = match archive.entries() {
        Ok(entries) => entries,
        Err(error) => return sink.fail("damaged", &error.to_string()),
    };
    for entry in entries {
        if sink.shared.stopped() {
            return;
        }
        let mut entry = match entry {
            Ok(entry) => entry,
            Err(error) => return sink.fail("damaged", &error.to_string()),
        };
        if tarball::kind(&entry) != Kind::File || entry.header().entry_type().is_pax_global_extensions() {
            continue;
        }
        let bytes = entry.path_bytes().into_owned();
        let known = tarball::declared(&mut entry, &bytes);
        let (charset, name) = match std::str::from_utf8(&bytes) {
            Ok(name) if known => ('u', name.to_string()),
            _ => ('r', Name::Raw(&bytes).text()),
        };
        let size = entry.size();
        let sparse = entry.header().entry_type() == tar::EntryType::GNUSparse;
        let count = sink.enter(charset, name);
        let mut data = sink.limited(&mut entry);
        let mut read = Tally { source: &mut data, count: 0 };
        stream(sink, &mut read, depth + 1, false);
        let rest = io::copy(&mut read, &mut io::sink());
        if !sparse && read.count < size {
            sink.fail("damaged", "cut short");
        } else if let Err(error) = rest {
            sink.fail("damaged", &error.to_string());
        }
        sink.leave(count);
    }
}

struct Tally<R> {
    source: R,
    count: u64,
}

impl<R: Read> Read for Tally<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let count = self.source.read(buf)?;
        self.count += count as u64;
        Ok(count)
    }
}

pub fn run(limit: u64, query: &str, paths: &[String]) -> Result<bool, Fail> {
    let query = Query::new(query).ok_or(Fail::Broken("nothing to search for".into()))?;
    let mut list: Vec<(&str, u64, Option<String>)> = paths
        .iter()
        .filter(|path| !path.is_empty())
        .map(|path| match std::fs::metadata(path) {
            Ok(data) if data.is_file() => (path.as_str(), data.len(), None),
            // A pipe would keep a thread waiting forever.
            Ok(_) => (path.as_str(), 0, Some("not a file".into())),
            Err(error) => (path.as_str(), 0, Some(error.to_string())),
        })
        .collect();
    // The large ones first, so that the end is not one thread working through one of them.
    list.sort_by_key(|&(_, size, _)| std::cmp::Reverse(size));
    let shared = Shared {
        query: &query,
        limit,
        shown: AtomicU64::new(0),
        files: AtomicU64::new(0),
        searched: AtomicU64::new(0),
        binary: AtomicU64::new(0),
        failed: AtomicU64::new(0),
        stop: AtomicBool::new(limit == 0),
        progress: Mutex::new(Progress::new(list.iter().map(|item| item.1).sum())),
        heavy: Mutex::new(()),
    };
    let next = AtomicUsize::new(0);
    let threads = std::thread::available_parallelism().map_or(1, usize::from).min(THREADS).min(list.len().max(1));
    std::thread::scope(|scope| {
        for _ in 0..threads {
            scope.spawn(|| {
                while let Some((path, size, problem)) = list.get(next.fetch_add(1, Ordering::Relaxed)) {
                    if shared.stopped() {
                        break;
                    }
                    let mut sink = Sink::new(&shared, path, *size);
                    match problem {
                        Some(problem) => sink.fail("unreadable", problem),
                        None => file(&mut sink, path, *size),
                    }
                }
            });
        }
    });
    let count = |number: &AtomicU64| number.load(Ordering::Relaxed);
    let failed = count(&shared.failed);
    say(format_args!(
        "D\t{}\t{}\t{}\t{}\t{failed}\t{}",
        count(&shared.shown).min(limit),
        count(&shared.files),
        count(&shared.searched),
        count(&shared.binary),
        u8::from(shared.stopped())
    ));
    Ok(failed == 0)
}
