//! The directory is the only part we have to rewrite.
use crate::proto::{self, Fail, Input, Name, Progress, unescape};
use crate::time;
use flate2::{Compression, Crc, write::DeflateEncoder};
use std::collections::HashSet;
use std::fs::{self, File, Metadata};
use std::io::{BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::{FileExt, MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

const LOCKED: Fail = Fail::Revision(5, "encrypted ZIP entry");
const SPLIT: Fail = Fail::Revision(6, "split ZIP");
const BAD: Fail = Fail::Revision(7, "damaged ZIP directory or local header");
const PREFIX: Fail = Fail::Revision(8, "data before the first ZIP header");
const OVERLAP: Fail = Fail::Revision(9, "overlapping ZIP entries");
const DUPLICATE: Fail = Fail::Revision(10, "duplicate ZIP name");
const CHANGED: Fail = Fail::Revision(11, "source changed");
const VERIFY: Fail = Fail::Revision(12, "ZIP verification failed");
const MAX: u64 = u32::MAX as u64;
const LOCAL: u32 = 0x04034b50;
const CENTRAL: u32 = 0x02014b50;
const END: u32 = 0x06054b50;
const END64: u32 = 0x06064b50;
const LOCATOR: u32 = 0x07064b50;
const DESCRIPTOR: u32 = 0x08074b50;

type Result<T> = std::result::Result<T, Fail>;

fn word(b: &[u8], i: usize) -> usize {
    u16::from_le_bytes(b[i..i + 2].try_into().unwrap()) as usize
}
fn long(b: &[u8], i: usize) -> u32 {
    u32::from_le_bytes(b[i..i + 4].try_into().unwrap())
}
fn wide(b: &[u8], i: usize) -> u64 {
    u64::from_le_bytes(b[i..i + 8].try_into().unwrap())
}
fn put(b: &mut [u8], i: usize, value: usize) {
    b[i..i + 2].copy_from_slice(&(value as u16).to_le_bytes());
}
fn put32(b: &mut [u8], i: usize, value: u64) {
    b[i..i + 4].copy_from_slice(&(value.min(MAX) as u32).to_le_bytes());
}
fn put64(b: &mut [u8], i: usize, value: u64) {
    b[i..i + 8].copy_from_slice(&value.to_le_bytes());
}

fn read(file: &File, at: u64, size: usize) -> Result<Vec<u8>> {
    let mut data = vec![0; size];
    file.read_exact_at(&mut data, at).map_err(|_| BAD)?;
    Ok(data)
}

struct Directory {
    entries: Vec<Entry>,
    comment: Vec<u8>,
    zip64: bool,
}

struct Entry {
    record: Vec<u8>,
    start: u64,
    data: u64,
    end: u64,
    packed: u64,
    size: u64,
    offset64: Option<usize>,
}

fn extra(bytes: &[u8], mut at: usize, len: usize, id: usize) -> Result<Option<std::ops::Range<usize>>> {
    let end = at + len;
    while at < end {
        if at + 4 > end {
            return Err(BAD);
        }
        let next = at + 4 + word(bytes, at + 2);
        if next > end {
            return Err(BAD);
        }
        if word(bytes, at) == id {
            return Ok(Some(at + 4..next));
        }
        at = next;
    }
    Ok(None)
}

fn sizes(header: &[u8], field: &mut std::ops::Range<usize>, i: usize) -> Result<u64> {
    let value = long(header, i) as u64;
    if value != MAX {
        return Ok(value);
    }
    if field.len() < 8 {
        return Err(BAD);
    }
    field.start += 8;
    Ok(wide(header, field.start - 8))
}

fn encryption(flags: usize, method: usize) -> Result<()> {
    if flags & 0x2041 != 0 || method == 99 { Err(LOCKED) } else { Ok(()) }
}

impl Entry {
    fn parse(record: Vec<u8>) -> Result<Self> {
        encryption(word(&record, 8), word(&record, 10))?;
        let name = word(&record, 28);
        if name == 0 || record[46..46 + name].contains(&0) {
            return Err(BAD);
        }
        let mut field = extra(&record, 46 + name, word(&record, 30), 1)?.unwrap_or_default();
        let size = sizes(&record, &mut field, 24)?;
        let packed = sizes(&record, &mut field, 20)?;
        let offset64 = (long(&record, 42) == u32::MAX).then_some(field.start);
        let start = sizes(&record, &mut field, 42)?;
        let disk = word(&record, 34);
        if disk == 65535 {
            if field.len() < 4 {
                return Err(BAD);
            }
            if long(&record, field.start) != 0 {
                return Err(SPLIT);
            }
        } else if disk != 0 {
            return Err(SPLIT);
        }
        Ok(Self { record, start, size, packed, offset64, data: 0, end: 0 })
    }

    fn local(&mut self, file: &File, limit: u64, last: bool) -> Result<bool> {
        let beyond = if last { BAD } else { OVERLAP };
        if self.start + 30 > limit {
            return Err(beyond);
        }
        let mut h = read(file, self.start, 30)?;
        let r = &self.record;
        let flags = word(&h, 6);
        if long(&h, 0) != LOCAL {
            return Err(BAD);
        }
        encryption(flags, word(&h, 8))?;
        let name = word(&h, 26);
        let len = word(&h, 28);
        if name != word(r, 28) || flags != word(r, 8) || word(&h, 8) != word(r, 10) {
            return Err(BAD);
        }
        self.data = self.start + 30 + (name + len) as u64;
        self.end = self.data.checked_add(self.packed).ok_or(BAD)?;
        if self.end > limit {
            return Err(beyond);
        }
        h.extend(read(file, self.start + 30, name + len)?);
        if h[30..30 + name] != r[46..46 + name] {
            return Err(BAD);
        }
        let large = long(&h, 18) == u32::MAX || long(&h, 22) == u32::MAX;
        let crc = long(r, 16);
        if flags & 8 == 0 {
            let mut field = if large { extra(&h, 30 + name, len, 1)?.ok_or(BAD)? } else { 0..0 };
            if long(&h, 14) != crc || sizes(&h, &mut field, 22)? != self.size || sizes(&h, &mut field, 18)? != self.packed {
                return Err(BAD);
            }
        } else {
            let d = read(file, self.end, (limit - self.end).min(24) as usize)?;
            let wide = large || long(r, 20) == u32::MAX || long(r, 24) == u32::MAX;
            let n = descriptor(&d, crc, self.packed, self.size, wide).ok_or(BAD)?;
            self.end += n as u64;
        }
        Ok(large)
    }

    fn relocate(&mut self, at: u64) -> Result<()> {
        let r = &mut self.record;
        if let Some(i) = self.offset64 {
            put64(r, i, at);
        } else {
            put32(r, 42, at);
            if at >= MAX {
                let start = 46 + word(r, 28);
                let len = word(r, 30);
                let field = extra(r, start, len, 1)?;
                let grow = if field.is_some() { 8 } else { 12 };
                if len + grow > 65535 {
                    return Err(BAD);
                }
                put(r, 30, len + grow);
                if let Some(field) = field {
                    let index = field.start + 8 * (usize::from(long(r, 24) == u32::MAX) + usize::from(long(r, 20) == u32::MAX));
                    put(r, field.start - 2, field.len() + 8);
                    r.splice(index..index, at.to_le_bytes());
                } else {
                    r.splice(start..start, [1, 0, 8, 0].into_iter().chain(at.to_le_bytes()));
                }
            }
        }
        Ok(())
    }

    fn key(&self) -> Result<String> {
        let r = &self.record;
        let end = 46 + word(r, 28);
        let raw = &r[46..end];
        if word(r, 8) & 0x800 == 0
            && let Some(field) = extra(r, end, word(r, 30), 0x7075)?
        {
            let data = &r[field];
            let mut crc = Crc::new();
            crc.update(raw);
            if data.len() > 5
                && data[0] == 1
                && long(data, 1) == crc.sum()
                && let Ok(text) = std::str::from_utf8(&data[5..])
            {
                return Ok(key(text));
            }
        }
        if let Ok(text) = std::str::from_utf8(raw) {
            return Ok(key(text));
        }
        // The app also checks decoded names in the encoding chosen by the user.
        const HIGH: &str =
            "АБВГДЕЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯабвгдежзийклмноп░▒▓│┤╡╢╖╕╣║╗╝╜╛┐└┴┬├─┼╞╟╚╔╩╦╠═╬╧╨╤╥╙╘╒╓╫╪┘┌█▄▌▐▀рстуфхцчшщъыьэюяЁёЄєЇїЎў°∙·√№¤■\u{a0}";
        let dos: String = raw.iter().map(|&b| if b < 128 { b as char } else { HIGH.chars().nth(b as usize - 128).unwrap() }).collect();
        Ok(key(&dos))
    }
}

fn key(name: &str) -> String {
    name.split(['/', '\\']).filter(|s| !s.is_empty() && *s != ".").collect::<Vec<_>>().join("/").to_uppercase().to_lowercase()
}

fn descriptor(d: &[u8], crc: u32, packed: u64, size: u64, large: bool) -> Option<usize> {
    for skip in [4, 0] {
        if d.len() < skip + 12 || skip == 4 && long(d, 0) != DESCRIPTOR || long(d, skip) != crc {
            continue;
        }
        let at = skip + 4;
        let big = d.len() >= at + 16 && wide(d, at) == packed && wide(d, at + 8) == size;
        if large && big {
            return Some(at + 16);
        }
        if long(d, at) as u64 == packed && long(d, at + 4) as u64 == size {
            return Some(at + 8);
        }
        if big {
            return Some(at + 16);
        }
    }
    None
}

fn directory(file: &File) -> Result<Directory> {
    let len = file.metadata()?.len();
    let tail = read(file, len.saturating_sub(65557), len.min(65557) as usize)?;
    if tail.starts_with(&DESCRIPTOR.to_le_bytes()) && len == tail.len() as u64 {
        return Err(SPLIT);
    }
    if tail.len() < 22 {
        return Err(BAD);
    }
    let pos = (0..=tail.len() - 22).rev().find(|&i| long(&tail, i) == END && i + 22 + word(&tail, i + 20) == tail.len()).ok_or(BAD)?;
    let e = &tail[pos..];
    let mut end = len - e.len() as u64;
    let head = long(&read(file, 0, 4)?, 0);
    if head == DESCRIPTOR || word(e, 4) != 0 || word(e, 6) != 0 || word(e, 8) != word(e, 10) {
        return Err(SPLIT);
    }
    if !matches!(head, LOCAL | END | END64) {
        return Err(PREFIX);
    }
    let mut count = word(e, 10) as u64;
    let mut size = long(e, 12) as u64;
    let mut start = long(e, 16) as u64;
    let mut zip64 = false;
    if end >= 20 {
        let loc = read(file, end - 20, 20)?;
        if long(&loc, 0) == LOCATOR {
            if long(&loc, 4) != 0 || long(&loc, 16) != 1 {
                return Err(SPLIT);
            }
            let at = wide(&loc, 8);
            if at > end - 20 || end - 20 - at < 56 {
                return Err(BAD);
            }
            let z = read(file, at, 56)?;
            if long(&z, 0) != END64 || wide(&z, 4) != end - 20 - at - 12 {
                return Err(BAD);
            }
            if long(&z, 16) != 0 || long(&z, 20) != 0 || wide(&z, 24) != wide(&z, 32) {
                return Err(SPLIT);
            }
            if count != 65535 && count != wide(&z, 32) || size != MAX && size != wide(&z, 40) || start != MAX && start != wide(&z, 48) {
                return Err(BAD);
            }
            count = wide(&z, 32);
            size = wide(&z, 40);
            start = wide(&z, 48);
            end = at;
            zip64 = true;
        }
    }
    if start.checked_add(size) != Some(end) || count > size / 46 {
        return Err(BAD);
    }
    let mut entries = Vec::new();
    let mut at = start;
    for _ in 0..count {
        if at + 46 > end {
            return Err(BAD);
        }
        let mut record = read(file, at, 46)?;
        if long(&record, 0) != CENTRAL {
            return Err(BAD);
        }
        let more = word(&record, 28) + word(&record, 30) + word(&record, 32);
        if at + 46 + more as u64 > end {
            return Err(BAD);
        }
        record.extend(read(file, at + 46, more)?);
        at += record.len() as u64;
        let entry = Entry::parse(record)?;
        if entry.start >= start {
            return Err(BAD);
        }
        zip64 |= entry.offset64.is_some() || long(&entry.record, 20) == u32::MAX || long(&entry.record, 24) == u32::MAX;
        entries.push(entry);
    }
    if at != end {
        return Err(BAD);
    }
    let mut order: Vec<_> = (0..entries.len()).collect();
    order.sort_unstable_by_key(|&i| entries[i].start);
    if order.first().map_or(start, |&i| entries[i].start) != 0 {
        return Err(PREFIX);
    }
    for (n, &i) in order.iter().enumerate() {
        let limit = order.get(n + 1).map_or(start, |&j| entries[j].start);
        zip64 |= entries[i].local(file, limit, limit == start)?;
    }
    Ok(Directory { entries, comment: e[22..].to_vec(), zip64 })
}

fn finish(out: &mut File, records: &[Vec<u8>], comment: &[u8], zip64: bool) -> Result<()> {
    let start = out.stream_position()?;
    for r in records {
        out.write_all(r)?;
    }
    let end = out.stream_position()?;
    let size = end - start;
    let count = records.len();
    if zip64 || count >= 65535 || start >= MAX || size >= MAX {
        let mut z = [0; 76];
        put32(&mut z, 0, END64 as u64);
        put64(&mut z, 4, 44);
        put(&mut z, 12, 45);
        put(&mut z, 14, 45);
        put64(&mut z, 24, count as u64);
        put64(&mut z, 32, count as u64);
        put64(&mut z, 40, size);
        put64(&mut z, 48, start);
        put32(&mut z, 56, LOCATOR as u64);
        put64(&mut z, 64, end);
        put32(&mut z, 72, 1);
        out.write_all(&z)?;
    }
    let mut e = [0; 22];
    put32(&mut e, 0, END as u64);
    put(&mut e, 8, count.min(65535));
    put(&mut e, 10, count.min(65535));
    put32(&mut e, 12, size);
    put32(&mut e, 16, start);
    put(&mut e, 20, comment.len());
    out.write_all(&e)?;
    out.write_all(comment)?;
    out.sync_all()?;
    Ok(())
}

struct Addition {
    path: PathBuf,
    name: String,
    meta: Metadata,
}

pub fn version(m: &Metadata) -> String {
    // Not the inode or ctime: shared storage of Android gives new ones when memory runs low.
    format!("{}:{}:{}", m.len(), m.mtime(), m.mtime_nsec())
}

pub fn identity(name: &[u8], start: u64, size: u64, packed: u64, crc: u32) -> String {
    format!("{start}:{size}:{packed}:{crc}:{}", Name::Raw(name).text())
}

fn unchanged(path: &Path, meta: &Metadata) -> Result<()> {
    let now = fs::symlink_metadata(path).map_err(|_| CHANGED)?;
    if version(&now) != version(meta) {
        return Err(CHANGED);
    }
    Ok(())
}

impl Addition {
    fn size(&self) -> u64 {
        if self.meta.is_dir() { 0 } else { self.meta.len() }
    }

    fn write(&self, out: &mut File, buffer: &mut [u8], progress: &mut Progress) -> Result<Vec<u8>> {
        let start = out.stream_position()?;
        let size = self.size();
        let large = size >= MAX;
        let name = self.name.as_bytes();
        let data = start + 30 + name.len() as u64 + if large { 20 } else { 0 };
        out.seek(SeekFrom::Start(data))?;
        let mut crc = Crc::new();
        let mut packed = size;
        if self.meta.is_file() {
            let mut source = File::options().read(true).custom_flags(libc::O_NOFOLLOW).open(&self.path)?;
            let mut encoder = DeflateEncoder::new(&mut *out, Compression::default());
            let mut left = size;
            while left > 0 {
                let n = left.min(buffer.len() as u64) as usize;
                source.read_exact(&mut buffer[..n]).map_err(|_| CHANGED)?;
                crc.update(&buffer[..n]);
                encoder.write_all(&buffer[..n])?;
                left -= n as u64;
                progress.add(n as u64);
            }
            encoder.finish()?;
            packed = out.stream_position()? - data;
            if packed >= size {
                source.rewind()?;
                out.seek(SeekFrom::Start(data))?;
                if std::io::copy(&mut source.take(size), out)? != size {
                    return Err(CHANGED);
                }
                out.set_len(data + size)?;
                packed = size;
            }
        }
        unchanged(&self.path, &self.meta)?;
        let mut h = vec![0; 30];
        put32(&mut h, 0, LOCAL as u64);
        put(&mut h, 4, if large || start >= MAX { 45 } else { 20 });
        put(&mut h, 6, 0x800);
        put(&mut h, 8, if packed < size { 8 } else { 0 });
        let [y, m, d, hour, min, sec] = time::to_local(self.meta.mtime()).unwrap_or([1980, 1, 1, 0, 0, 0]);
        put(&mut h, 10, (hour * 2048 + min * 32 + sec / 2) as usize);
        put(&mut h, 12, ((y.clamp(1980, 2107) - 1980) * 512 + m * 32 + d) as usize);
        put32(&mut h, 14, crc.sum() as u64);
        put32(&mut h, 18, if large { MAX } else { packed });
        put32(&mut h, 22, size);
        put(&mut h, 26, name.len());
        h.extend(name);
        if large {
            put(&mut h, 28, 20);
            h.extend([1, 0, 16, 0]);
            h.extend(size.to_le_bytes());
            h.extend(packed.to_le_bytes());
        }
        out.write_all_at(&h, start)?;
        out.seek(SeekFrom::Start(data + packed))?;
        let mut record = vec![0; 46];
        put32(&mut record, 0, CENTRAL as u64);
        put(&mut record, 4, 45);
        record[6..32].copy_from_slice(&h[4..30]);
        if self.meta.is_dir() {
            put32(&mut record, 38, 16);
        }
        record.extend(&h[30..]);
        let mut entry = Entry::parse(record)?;
        entry.relocate(start)?;
        Ok(entry.record)
    }
}

fn build(source: &Path, input: Input, out: &mut File) -> Result<()> {
    let file = File::open(source)?;
    let meta = file.metadata()?;
    let work = (|| {
        let mut lines = input.lines.into_iter().peekable();
        let checked = lines.next_if(|line| line.starts_with("version\t"));
        if let Some(line) = &checked && line[8..] != version(&meta) {
            return Err(CHANGED);
        }
        let checked = checked.is_some();
        let mut old = directory(&file)?;
        let mut keep = HashSet::new();
        let mut add = Vec::new();
        let mut names = HashSet::new();
        for line in lines {
            let bad = || Fail::Broken("bad revision request".into());
            match line.split('\t').collect::<Vec<_>>().as_slice() {
                ["keep", index, rest @ ..] => {
                    let i = index.parse::<usize>().map_err(|_| bad())?;
                    let entry = old.entries.get(i).ok_or(CHANGED)?;
                    if checked {
                        let r = &entry.record;
                        let name = &r[46..46 + word(r, 28)];
                        if rest != [identity(name, entry.start, entry.size, entry.packed, long(r, 16))] {
                            return Err(CHANGED);
                        }
                    } else if !rest.is_empty() {
                        return Err(bad());
                    }
                    if !keep.insert(i) || !names.insert(entry.key()?) {
                        return Err(DUPLICATE);
                    }
                }
                ["add", path, name] => {
                    let path = PathBuf::from(unescape(path));
                    let meta = fs::symlink_metadata(&path)?;
                    let mut name = unescape(name);
                    if meta.is_dir() && !name.ends_with('/') {
                        name.push('/');
                    }
                    if !meta.is_dir() && !meta.is_file()
                        || meta.is_file() && name.ends_with('/')
                        || name.len() > 65535
                        || name.contains(['\0', '\\'])
                        || name.strip_suffix('/').unwrap_or(&name).split('/').any(|s| matches!(s, "" | "." | ".."))
                    {
                        return Err(bad());
                    }
                    if !names.insert(key(&name)) {
                        return Err(DUPLICATE);
                    }
                    add.push(Addition { path, name, meta });
                }
                _ => return Err(bad()),
            }
        }
        let mut entries: Vec<_> = old.entries.drain(..).enumerate().filter_map(|(i, e)| keep.contains(&i).then_some(e)).collect();
        let total = entries
            .iter()
            .flat_map(|e| [e.end - e.start, e.size])
            .chain(add.iter().flat_map(|a| [a.size(); 2]))
            .try_fold(0u64, |a, b| a.checked_add(b))
            .ok_or(BAD)?;
        drop(names);
        drop(keep);
        let mut progress = Progress::new(total.max(1));
        let mut buffer = vec![0; 256 * 1024];
        let mut records = Vec::new();
        for entry in &mut entries {
            entry.relocate(out.stream_position()?)?;
            let mut at = entry.start;
            while at < entry.end {
                let n = (entry.end - at).min(buffer.len() as u64) as usize;
                file.read_exact_at(&mut buffer[..n], at)?;
                out.write_all(&buffer[..n])?;
                at += n as u64;
                progress.add(n as u64);
            }
            records.push(std::mem::take(&mut entry.record));
        }
        for item in &add {
            records.push(item.write(out, &mut buffer, &mut progress)?);
        }
        finish(out, &records, &old.comment, old.zip64 || add.iter().any(|a| a.size() >= MAX))?;
        drop(entries);
        let new = directory(out).map_err(|_| VERIFY)?;
        if new.comment != old.comment || new.entries.len() != records.len() {
            return Err(VERIFY);
        }
        // Read the copy once. Identical compressed bytes can still be a damaged file.
        let mut zip = zip::ZipArchive::new(BufReader::new(&*out)).map_err(|_| VERIFY)?;
        if zip.len() != records.len() {
            return Err(VERIFY);
        }
        for (i, entry) in new.entries.iter().enumerate() {
            let bad = || {
                proto::say(format_args!("B\t{i}"));
                let r = &entry.record;
                proto::problem(&String::from_utf8_lossy(&r[46..46 + word(r, 28)]));
                VERIFY
            };
            if entry.record != records[i] {
                return Err(bad());
            }
            // The old raw-copy protocol accepts unknown methods only if the bytes themselves match size and CRC.
            let method = zip.by_index_data(i).map_err(|_| bad())?.compression();
            let raw = !checked && crate::zipped::method(method).is_empty();
            let mut reader = if raw { zip.by_index_raw(i) } else { zip.by_index(i) }.map_err(|_| bad())?;
            let mut crc = Crc::new();
            let mut size = 0;
            loop {
                let n = reader.read(&mut buffer).map_err(|_| bad())?;
                if n == 0 {
                    break;
                }
                size += n as u64;
                if size > entry.size {
                    return Err(bad());
                }
                crc.update(&buffer[..n]);
                progress.add(n as u64);
            }
            if size != entry.size || crc.sum() != long(&entry.record, 16) {
                return Err(bad());
            }
        }
        for item in &add {
            unchanged(&item.path, &item.meta)?;
        }
        if total == 0 {
            progress.add(1);
        }
        Ok(())
    })();
    unchanged(source, &meta)?;
    work
}

pub fn run(source: &Path, target: &Path, input: Input) -> Result<()> {
    if !input.password.is_empty() {
        return Err(LOCKED);
    }
    if source == target || target.try_exists()? {
        return Err(Fail::Broken("target exists".into()));
    }
    let part = target.with_file_name(format!(".larchik-{}.part", std::process::id()));
    let mut out = File::options().create_new(true).read(true).write(true).open(&part)?;
    let result = build(source, input, &mut out).and_then(|()| {
        // Reserve the name exclusively, even on storage without hard links.
        File::create_new(target)?;
        if let Err(e) = fs::rename(&part, target) {
            fs::remove_file(target)?;
            return Err(e.into());
        }
        Ok(())
    });
    if result.is_err() {
        fs::remove_file(part)?;
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_and_unsigned_descriptors() {
        for large in [false, true] {
            let mut bytes = DESCRIPTOR.to_le_bytes().to_vec();
            bytes.extend(DESCRIPTOR.to_le_bytes());
            if large {
                bytes.extend(7u64.to_le_bytes());
                bytes.extend(MAX.to_le_bytes());
            } else {
                bytes.extend(7u32.to_le_bytes());
                bytes.extend(42u32.to_le_bytes());
            }
            for start in [0, 4] {
                assert_eq!(descriptor(&bytes[start..], DESCRIPTOR, 7, if large { MAX } else { 42 }, large), Some(bytes.len() - start));
            }
        }
    }

    #[test]
    fn offset_crosses_four_gib() {
        let mut record = vec![0; 46];
        put(&mut record, 28, 1);
        put(&mut record, 32, 4);
        record.extend(b"xnote");
        let mut entry = Entry::parse(record).ok().unwrap();
        for at in [MAX + 17, 22] {
            assert!(entry.relocate(at).is_ok());
            entry = Entry::parse(entry.record).ok().unwrap();
            assert_eq!(entry.start, at);
            assert!(entry.record.ends_with(b"note"));
        }
    }
}
