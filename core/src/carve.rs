//! Pulls what can still be recognised out of a broken archive, backup or image of a disk. Only the
//! bytes are looked at: there is no list of files, or it cannot be trusted.

mod formats;
mod source;
mod zipped;

use crate::out::is_fatal;
use crate::proto::{self, Fail, Name, Progress};
use formats::Found;
use source::{MOST, Source};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use zipped::{Allowance, Archive, Stop};

const RESULTS: u32 = 100_000;
const PROBLEMS: u32 = 100;

/// What is written out. Nothing already in the folder is touched.
struct Sink {
    folder: PathBuf,
    temporary: PathBuf,
    number: u32,
    allowance: Allowance,
    problems: u32,
}

/// One line of the result, besides the file itself.
struct Line<'a> {
    whole: bool,
    offset: u64,
    size: u64,
    kind: &'a str,
    name: &'a [u8],
    utf8: bool,
}

impl Sink {
    fn problem(&mut self, text: &str) {
        self.problems += 1;
        if self.problems <= PROBLEMS {
            proto::problem(text);
        }
    }

    fn open(&self) -> Result<File, Fail> {
        let _ = fs::remove_file(&self.temporary);
        Ok(OpenOptions::new().write(true).create_new(true).open(&self.temporary)?)
    }

    /// Gives the temporary file its number.
    fn keep(&mut self, line: Line) -> Result<(), Fail> {
        let (path, name) = loop {
            if self.number >= RESULTS {
                return Err(Fail::Broken("too many results".into()));
            }
            self.number += 1;
            let name = format!("{:04}.{}", self.number, line.kind);
            let path = self.folder.join(&name);
            if fs::symlink_metadata(&path).is_err() {
                break (path, name);
            }
        };
        fs::rename(&self.temporary, path)?;
        let status = if line.whole { 'w' } else { 'p' };
        let reported = if line.utf8 { Name::Declared(std::str::from_utf8(line.name).unwrap_or_default()) } else { Name::Raw(line.name) };
        let charset = if line.utf8 { 'u' } else { 'r' };
        proto::say(format_args!(
            "C\t{status}\t{}\t{}\t{}\t{name}\t{charset}\t{}",
            line.offset,
            line.size,
            line.kind,
            proto::escape(&reported.text())
        ));
        Ok(())
    }

    /// Writes a stretch of the source as it is.
    fn copy(&mut self, source: &mut Source, start: u64, found: &Found, name: &[u8]) -> Result<(), Fail> {
        let size = found.end - start;
        let mut file = self.open()?;
        let mut at = start;
        while at < found.end {
            let piece = source.get(at, (found.end - at).min(MOST as u64) as usize);
            if piece.is_empty() {
                return Err(Fail::Broken("the file changed while it was read".into()));
            }
            file.write_all(piece)?;
            at += piece.len() as u64;
        }
        self.keep(Line { whole: found.whole, offset: start, size, kind: found.kind, name, utf8: std::str::from_utf8(name).is_ok() })
    }
}

/// The ending for an entry: the one its name has, if it is a harmless one, else one its bytes tell.
fn ending(name: &[u8], head: &[u8]) -> String {
    let from_name = name
        .rsplit(|&b| b == b'/')
        .next()
        .and_then(|name| name.iter().rposition(|&b| b == b'.').map(|dot| &name[dot + 1..]))
        .filter(|end| (1..=8).contains(&end.len()) && end.iter().all(u8::is_ascii_alphanumeric));
    if let Some(end) = from_name {
        return String::from_utf8_lossy(end).to_ascii_lowercase();
    }
    let known: [(&[u8], &str); 7] = [
        (b"\xFF\xD8\xFF", "jpg"),
        (b"\x89PNG", "png"),
        (b"GIF8", "gif"),
        (b"%PDF-", "pdf"),
        (b"PK\x03\x04", "zip"),
        (b"7z\xBC\xAF", "7z"),
        (b"SQLite format 3\0", "sqlite"),
    ];
    known.iter().find(|(magic, _)| head.starts_with(magic)).map_or("bin", |(_, end)| end).to_string()
}

/// Keeps the first bytes of what is written, to tell what it is.
struct Headed {
    file: File,
    head: Vec<u8>,
}

impl Write for Headed {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let count = self.file.write(data)?;
        let room = 16 - self.head.len();
        self.head.extend_from_slice(&data[..count.min(room)]);
        Ok(count)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.file.flush()
    }
}

struct Carve {
    source: Source,
    sink: Sink,
    /// Nothing that begins before this is looked at: it is part of something recovered whole.
    covered: u64,
    /// Entries before this belong to an archive that is already known not to be whole.
    broken_zip: u64,
    /// Music cut short would otherwise be found again at every frame.
    covered_mp3: u64,
}

fn failed(stop: Stop) -> Result<(), Fail> {
    match stop {
        Stop::Write(error) if is_fatal(&error) => Err(error.into()),
        Stop::Write(error) => Err(Fail::Broken(error.to_string())),
        Stop::Bomb => Err(Fail::Broken("unpacks into far more than the file holds: stopped".into())),
    }
}

impl Carve {
    /// A ZIP entry on its own: unpacked, checked, and its name only reported.
    fn entry(&mut self, start: u64) -> Result<(), Fail> {
        let Some(entry) = zipped::local(&mut self.source, start) else { return Ok(()) };
        if !entry.readable() {
            let why = if entry.encrypted() { "encrypted" } else { "packed in a way not read here" };
            self.sink.problem(&format!("{}: left out, {why}", String::from_utf8_lossy(&entry.name)));
            if let Some(end) = entry.end().filter(|&end| end <= self.source.limit) {
                self.covered = end;
            }
            return Ok(());
        }
        let mut out = Headed { file: self.sink.open()?, head: Vec::new() };
        let out_of = match zipped::unpack(&mut self.source, &entry, &mut out, &mut self.sink.allowance) {
            Ok(unpacked) => unpacked,
            Err(stop) => return failed(stop),
        };
        if out_of.whole {
            self.covered = out_of.end;
        }
        // Folders and empty files are nothing to rescue.
        if out_of.written == 0 {
            return Ok(());
        }
        let kind = ending(&entry.name, &out.head);
        let line = Line { whole: out_of.whole, offset: start, size: out_of.written, kind: &kind, name: &entry.name, utf8: entry.utf8() };
        self.sink.keep(line)
    }

    fn zip(&mut self, start: u64) -> Result<(), Fail> {
        if start >= self.broken_zip {
            match zipped::archive(&mut self.source, start, &mut self.sink.allowance) {
                Ok(Archive::Whole(found)) => return self.take(start, found, b""),
                Ok(Archive::BrokenAt(at)) => self.broken_zip = at,
                Err(stop) => return failed(stop),
            }
        }
        self.entry(start)
    }

    fn take(&mut self, start: u64, found: Found, name: &[u8]) -> Result<(), Fail> {
        if found.end <= start {
            return Ok(());
        }
        // MP3 and WebP have no sums: one cut short may seem to run on over what follows it, so
        // they do not hide what is found inside them.
        match found.kind {
            "mp3" => {
                self.covered_mp3 = found.end;
                self.covered = self.covered.max(formats::tag_end(&mut self.source, start));
            }
            "webp" => {}
            _ if found.whole => self.covered = found.end,
            _ => {}
        }
        self.sink.copy(&mut self.source, start, &found, name)
    }

    /// Tries whatever the bytes here look like the start of.
    fn look(&mut self, start: u64) -> Result<(), Fail> {
        let head: Vec<u8> = self.source.get(start, 16).to_vec();
        let source = &mut self.source;
        let found = match head.as_slice() {
            [b'P', b'K', 3, 4, ..] => return self.zip(start),
            [0x1F, 0x8B, 8, ..] => {
                return match zipped::gzip(source, start, &mut self.sink.allowance) {
                    Ok(Some((found, name))) => self.take(start, found, &name),
                    Ok(None) => Ok(()),
                    Err(stop) => failed(stop),
                };
            }
            [0xFF, 0xD8, 0xFF, ..] => formats::jpeg(source, start),
            [0xFF, ..] | [b'I', b'D', b'3', ..] if start >= self.covered_mp3 => formats::mp3(source, start),
            [0x89, b'P', b'N', b'G', b'\r', b'\n', 0x1A, b'\n', ..] => formats::png(source, start),
            [b'G', b'I', b'F', b'8', b'7' | b'9', b'a', ..] => formats::gif(source, start),
            [b'R', b'I', b'F', b'F', _, _, _, _, b'W', b'E', b'B', b'P', ..] => formats::webp(source, start),
            [b'%', b'P', b'D', b'F', b'-', ..] => formats::pdf(source, start),
            [b'7', b'z', 0xBC, 0xAF, 0x27, 0x1C, ..] => formats::seven_z(source, start),
            [b'S', b'Q', b'L', b'i', b't', b'e', ..] if head == b"SQLite format 3\0" => formats::sqlite(source, start),
            [_, _, _, _, b'f', b't', b'y', b'p', ..] => formats::mp4(source, start),
            _ => None,
        };
        found.map_or(Ok(()), |found| self.take(start, found, b""))
    }
}

/// Where in the piece something may begin.
fn next_start(piece: &[u8]) -> Option<usize> {
    const FIRST: [bool; 256] = {
        let mut first = [false; 256];
        let bytes = [b'P', 0x1F, 0xFF, b'I', 0x89, b'G', b'R', b'%', b'7', b'S', b'f'];
        let mut index = 0;
        while index < bytes.len() {
            first[bytes[index] as usize] = true;
            index += 1;
        }
        first
    };
    piece.iter().position(|&byte| FIRST[byte as usize])
}

/// False when something had to be left out.
pub fn carve(path: &Path, folder: &Path) -> Result<bool, Fail> {
    let mut file = File::open(path)?;
    // Not from the metadata: a device has no length there.
    let length = file.seek(SeekFrom::End(0))?;
    fs::create_dir_all(folder)?;
    let sink = Sink {
        folder: folder.to_path_buf(),
        temporary: folder.join(format!(".larchik-carve-{}.tmp", std::process::id())),
        number: 0,
        allowance: Allowance(length.saturating_mul(100).saturating_add(1 << 30)),
        problems: 0,
    };
    let mut carve = Carve { source: Source::new(file, length), sink, covered: 0, broken_zip: 0, covered_mp3: 0 };
    let result = scan(&mut carve, length);
    let _ = fs::remove_file(&carve.sink.temporary);
    if let Err(fail) = result {
        // What has been saved by now may be all that is left of somebody's files: it stays.
        let Fail::Broken(text) = &fail else { return Err(fail) };
        if carve.sink.number == 0 {
            return Err(fail);
        }
        carve.sink.problem(text);
        return Ok(false);
    }
    if carve.source.unreadable {
        carve.sink.problem("parts of the file could not be read");
    }
    Ok(carve.sink.problems == 0)
}

fn scan(carve: &mut Carve, length: u64) -> Result<(), Fail> {
    let mut progress = Progress::new(length);
    let mut reported = 0;
    // What was spent on looks that came to nothing or to a part. When it runs far ahead of the scan,
    // looks are kept short, so that a file full of false beginnings is not read over and over.
    let mut wasted = 0u64;
    let mut at = 0;
    while at < length {
        if at > reported {
            progress.add(at - reported);
            reported = at;
        }
        let piece = carve.source.get(at, MOST);
        let Some(index) = next_start(piece) else {
            at += piece.len().max(1) as u64;
            continue;
        };
        let byte = piece[index];
        at += index as u64;
        // The mark of an MP4 stands after the size of its first box.
        let start = match byte {
            b'f' if carve.source.starts(at, b"ftyp") && at >= 4 => at - 4,
            b'f' => {
                at += 1;
                continue;
            }
            _ => at,
        };
        if start >= carve.covered {
            let patience = start.saturating_mul(4).saturating_add(64 << 20);
            let limit = if wasted > patience { (start + 4096).min(length) } else { length };
            (carve.source.limit, carve.source.reached) = (limit, start);
            let before = carve.covered;
            carve.look(start)?;
            if carve.covered == before {
                wasted = wasted.saturating_add(carve.source.reached.saturating_sub(start + 64));
            }
            carve.source.limit = length;
        }
        at = (at + 1).max(carve.covered);
    }
    progress.add(length - reported);
    Ok(())
}
