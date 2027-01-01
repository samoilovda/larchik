use crate::out::{Miss, Out};
use crate::proto::{self, Fail, Kind, Listed, Name, memory_limit_kb};
use lzma_rust2::{LzmaReader, XzReader};
use ruzstd::decoding::StreamingDecoder;
use std::cell::Cell;
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom};
use std::rc::Rc;
use tar::{Archive, EntryType};

/// Counts what is read from the file: how much a tar.gz holds is not known until its end.
struct Counted {
    file: File,
    count: Rc<Cell<u64>>,
}

impl Read for Counted {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let count = self.file.read(buf)?;
        self.count.set(self.count.get() + count as u64);
        Ok(count)
    }
}

type Source = BufReader<Counted>;

/// Zstandard files may be several frames in a row.
struct Zstd<S: BufRead> {
    frame: Option<StreamingDecoder<S, ruzstd::decoding::FrameDecoder>>,
    limit: u64,
}

impl<S: BufRead> Zstd<S> {
    fn new(source: S) -> io::Result<Self> {
        let limit = memory_limit_kb() as u64 * 1024;
        Ok(Self { frame: Some(Self::frame(source, limit)?), limit })
    }

    fn frame(source: S, limit: u64) -> io::Result<StreamingDecoder<S, ruzstd::decoding::FrameDecoder>> {
        StreamingDecoder::new_with_max_window_size(source, limit).map_err(io::Error::other)
    }
}

impl<S: BufRead> Read for Zstd<S> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        while let Some(frame) = &mut self.frame {
            let count = frame.read(buf)?;
            if count > 0 || buf.is_empty() {
                return Ok(count);
            }
            // The library works the sum out and leaves it to us to compare.
            let sum = frame.decoder.get_checksum_from_data();
            if sum.is_some() && sum != frame.decoder.get_calculated_checksum() {
                return Err(io::Error::other("checksum mismatch"));
            }
            let mut source = self.frame.take().unwrap().into_inner();
            if !source.fill_buf()?.is_empty() {
                self.frame = Some(Self::frame(source, self.limit)?);
            }
        }
        Ok(0)
    }
}

struct Opened {
    archive: Archive<Box<dyn Read>>,
    size: u64,
    count: Rc<Cell<u64>>,
}

fn open(mut file: File) -> Result<Opened, Fail> {
    let size = file.metadata()?.len();
    let (data, _) = unpacked(file.try_clone()?)?;
    let mut head = Vec::new();
    let read = data.take(512).read_to_end(&mut head);
    if !is_tar(&head) {
        return Err(Fail::Foreign(read.err().map_or("unknown format".into(), |error| error.to_string())));
    }
    file.seek(SeekFrom::Start(0))?;
    let (data, count) = unpacked(file)?;
    Ok(Opened { archive: Archive::new(data), size, count })
}

/// The tar inside, and how much of the file is read so far.
type Unpacked = (Box<dyn Read>, Rc<Cell<u64>>);

fn unpacked(file: File) -> Result<Unpacked, Fail> {
    let count = Rc::new(Cell::new(0));
    let source: Source = BufReader::with_capacity(256 * 1024, Counted { file, count: count.clone() });
    let data = decoder(source)?;
    // The tar reader asks for small pieces, and a decoder call for each is slow.
    Ok((Box::new(BufReader::with_capacity(64 * 1024, data)), count))
}

/// How a stream is compressed, by its first bytes; gzip and bzip2 need little memory, the others much.
pub fn compression(head: &[u8]) -> Option<bool> {
    if head.starts_with(&[0x1F, 0x8B]) || head.starts_with(b"BZh") {
        Some(false)
    } else if [&b"\xFD7zXZ\0"[..], &[0x28, 0xB5, 0x2F, 0xFD], &[0x5D, 0, 0]].iter().any(|magic| head.starts_with(magic)) {
        Some(true)
    } else {
        None
    }
}

/// Unpacks what is compressed and passes the rest as it is.
pub fn decoder<'a>(mut source: impl BufRead + 'a) -> Result<Box<dyn Read + 'a>, Fail> {
    let head = source.fill_buf()?;
    let limit = memory_limit_kb().min(u32::MAX as usize - 1) as u32;
    let foreign = |error: io::Error| Fail::Foreign(error.to_string());
    Ok(if head.starts_with(&[0x1F, 0x8B]) {
        Box::new(flate2::bufread::MultiGzDecoder::new(source))
    } else if head.starts_with(b"BZh") {
        Box::new(bzip2::bufread::MultiBzDecoder::new(source))
    } else if head.starts_with(b"\xFD7zXZ\0") {
        Box::new(XzReader::new_mem_limit(source, true, limit))
    } else if head.starts_with(&[0x28, 0xB5, 0x2F, 0xFD]) {
        Box::new(Zstd::new(source).map_err(foreign)?)
    } else if head.starts_with(&[0x5D, 0, 0]) {
        Box::new(LzmaReader::new_mem_limit(source, limit, None).map_err(foreign)?)
    } else {
        Box::new(source)
    })
}

/// Old tars have no signature, but every header has a sum.
pub fn is_tar(head: &[u8]) -> bool {
    if head.len() < 512 || head[0] == 0 {
        return false;
    }
    let digits: String = head[148..156].iter().map(|&b| b as char).filter(char::is_ascii_digit).collect();
    let sum: u32 = head.iter().enumerate().map(|(i, &b)| if (148..156).contains(&i) { 32 } else { b as u32 }).sum();
    u32::from_str_radix(&digits, 8) == Ok(sum)
}

pub fn kind<R: Read>(entry: &tar::Entry<R>) -> Kind {
    match entry.header().entry_type() {
        EntryType::Directory => Kind::Folder,
        EntryType::Regular | EntryType::Continuous | EntryType::GNUSparse if entry.path_bytes().ends_with(b"/") => Kind::Folder,
        EntryType::Regular | EntryType::Continuous | EntryType::GNUSparse => Kind::File,
        _ => Kind::Link,
    }
}

pub fn declared<R: Read>(entry: &mut tar::Entry<R>, name: &[u8]) -> bool {
    match entry.pax_extensions() {
        Ok(Some(mut fields)) => fields.any(|field| field.is_ok_and(|f| f.key_bytes() == b"path" && f.value_bytes() == name)),
        _ => false,
    }
}

pub fn list(file: File) -> Result<bool, Fail> {
    let mut opened = open(file)?;
    for (index, entry) in opened.archive.entries()?.enumerate() {
        let mut entry = match entry {
            Ok(entry) => entry,
            Err(error) if index > 0 => {
                proto::problem(&error.to_string());
                return Ok(false);
            }
            Err(error) => return Err(error.into()),
        };
        if entry.header().entry_type().is_pax_global_extensions() {
            continue;
        }
        let bytes = entry.path_bytes().into_owned();
        let known = declared(&mut entry, &bytes);
        Listed {
            index,
            kind: kind(&entry),
            size: entry.size(),
            packed: None,
            modified: entry.header().mtime().ok().map(|time| time as i64),
            encrypted: false,
            crc: None,
            method: "",
            name: match std::str::from_utf8(&bytes) {
                Ok(name) if known => Name::Declared(name),
                _ => Name::Raw(&bytes),
            },
        }
        .print();
    }
    if let Err(error) = finish(opened.archive) {
        proto::problem(&error.to_string());
        return Ok(false);
    }
    Ok(true)
}

/// Reads what is left after the last entry: the sum that shows the damage comes at the very end.
fn finish(archive: Archive<Box<dyn Read>>) -> io::Result<()> {
    match io::copy(&mut archive.into_inner(), &mut io::sink()) {
        // Padding after the data, which is whole by then.
        Err(error) if error.to_string() == "invalid gzip header" => Ok(()),
        result => result.map(drop),
    }
}

pub fn extract(file: File, out: &mut Out) -> Result<(), Fail> {
    let mut opened = open(file)?;
    let (size, count) = (opened.size, opened.count.clone());
    // Files are counted by what is read of the archive, so what `out` adds must not show.
    out.progress.total = u64::MAX;
    let mut progress = proto::Progress::new(size);
    let mut files = 0;
    // A hard link is another name of a file from the same archive: storage cannot link, but it can copy.
    let mut written = HashMap::new();
    for (index, entry) in opened.archive.entries()?.enumerate() {
        if out.left() == 0 {
            progress.end(files);
            return Ok(());
        }
        progress.at(count.get(), files);
        let mut entry = match entry {
            Ok(entry) => entry,
            Err(error) => {
                out.whole = false;
                proto::problem(&error.to_string());
                return Ok(());
            }
        };
        if !out.wants(index) {
            continue;
        }
        let modified = entry.header().mtime().ok().map(|time| time as i64);
        let result = match kind(&entry) {
            Kind::Folder => {
                out.folder(index, modified)?;
                continue;
            }
            Kind::File => {
                let name = entry.path_bytes().into_owned();
                let left = if entry.header().entry_type() == EntryType::GNUSparse { 0 } else { entry.size() };
                let mut data = Watched { data: &mut entry, left, count: &count, files: &mut files, progress: &mut progress };
                out.file(index, modified, &mut data).map(|path| {
                    written.insert(name, path);
                })
            }
            Kind::Link => {
                let original = entry.link_name_bytes().and_then(|name| written.get(&*name).cloned());
                match original {
                    // Its data has been read with the original.
                    Some(_) if out.only_tests() => {
                        out.done(index);
                        continue;
                    }
                    Some(path) if entry.header().entry_type() == EntryType::Link => {
                        out.file(index, modified, &mut File::open(path)?).map(|_| ())
                    }
                    _ => {
                        out.link(index);
                        continue;
                    }
                }
            }
        };
        match result {
            Ok(()) => {}
            Err(Miss::Stop(fail)) => return Err(fail),
            Err(Miss::Read(error)) => out.problem(index, &error.to_string()),
        }
    }
    progress.end(files);
    if let Err(error) = finish(opened.archive) {
        out.whole = false;
        proto::problem(&error.to_string());
    }
    Ok(())
}

/// Moves the progress inside one big file too, and notices a file that ends too early.
struct Watched<'a, R> {
    data: &'a mut R,
    left: u64,
    count: &'a Cell<u64>,
    files: &'a mut u64,
    progress: &'a mut proto::Progress,
}

impl<R: Read> Read for Watched<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.progress.at(self.count.get(), *self.files);
        let count = self.data.read(buf)?;
        *self.files += count as u64;
        if count == 0 && !buf.is_empty() && self.left > 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        self.left = self.left.saturating_sub(count as u64);
        Ok(count)
    }
}
