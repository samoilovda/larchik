//! ZIP from its local headers, for when the list of files at the end is gone or wrong, and gzip.

use super::formats::Found;
use super::source::{From, MOST, Source};
use flate2::bufread::{DeflateDecoder, GzDecoder};
use std::io::{self, Read, Write};

/// What is unpacked may be much more than what is carved; this much is left of it.
pub struct Allowance(pub u64);

/// Why the data stopped.
pub enum Stop {
    Write(io::Error),
    /// More came out than any honest archive would give.
    Bomb,
}

pub struct Local {
    flags: u16,
    method: u16,
    crc: u32,
    packed: u64,
    unpacked: u64,
    pub name: Vec<u8>,
    pub data: u64,
}

impl Local {
    pub fn encrypted(&self) -> bool {
        self.flags & 1 != 0
    }

    pub fn readable(&self) -> bool {
        !self.encrypted() && matches!(self.method, 0 | 8)
    }

    pub fn utf8(&self) -> bool {
        self.flags & 1 << 11 != 0 && std::str::from_utf8(&self.name).is_ok()
    }

    /// The sizes and the sum follow the data instead of standing before it.
    fn trailed(&self) -> bool {
        self.flags & 8 != 0
    }

    /// Where the data ends, for an entry that cannot be read and says so beforehand.
    pub fn end(&self) -> Option<u64> {
        (!self.trailed()).then(|| self.data.saturating_add(self.packed))
    }
}

pub fn local(source: &mut Source, at: u64) -> Option<Local> {
    let head = source.array::<30>(at)?;
    let short = |at: usize| u16::from_le_bytes([head[at], head[at + 1]]);
    let long = |at: usize| u32::from_le_bytes(head[at..at + 4].try_into().unwrap());
    let (named, extra) = (usize::from(short(26)), usize::from(short(28)));
    if !head.starts_with(b"PK\x03\x04") || short(4) & 0xFF > 63 || named == 0 || named > 4096 {
        return None;
    }
    let name = source.get(at + 30, named).to_vec();
    let data = at + 30 + (named + extra) as u64;
    if name.len() != named || data > source.limit {
        return None;
    }
    let (mut unpacked, mut packed) = (u64::from(long(22)), u64::from(long(18)));
    // Sizes past 4 GB are in an extra field.
    let mut fields = source.get(at + 30 + named as u64, extra);
    while let [id0, id1, size0, size1, rest @ ..] = fields {
        let Some((mut field, next)) = rest.split_at_checked(usize::from(u16::from_le_bytes([*size0, *size1]))) else { break };
        if [*id0, *id1] == [1, 0] {
            for size in [&mut unpacked, &mut packed] {
                if *size == u64::from(u32::MAX)
                    && let Some((value, rest)) = field.split_first_chunk()
                {
                    (*size, field) = (u64::from_le_bytes(*value), rest);
                }
            }
        }
        fields = next;
    }
    Some(Local { flags: short(6), method: short(8), crc: long(14), packed, unpacked, name, data })
}

pub struct Unpacked {
    /// Past the data and what trails it.
    pub end: u64,
    pub written: u64,
    /// All of it came out, with the right sum.
    pub whole: bool,
}

fn pour(data: &mut dyn Read, into: &mut dyn Write, allowance: &mut Allowance) -> Result<(u64, u32, bool), Stop> {
    let mut sum = crc32fast::Hasher::new();
    let mut buffer = [0; MOST];
    let mut written = 0;
    loop {
        match data.read(&mut buffer) {
            Ok(0) => return Ok((written, sum.finalize(), true)),
            Ok(count) => {
                allowance.0 = allowance.0.checked_sub(count as u64).ok_or(Stop::Bomb)?;
                into.write_all(&buffer[..count]).map_err(Stop::Write)?;
                sum.update(&buffer[..count]);
                written += count as u64;
            }
            Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
            Err(_) => return Ok((written, sum.finalize(), false)),
        }
    }
}

/// The sizes of a stored entry that gives them only after the data are found by looking for the
/// record that has them and checking that they fit the place it stands at.
fn trailer(source: &mut Source, data: u64) -> Option<u64> {
    let finder = memchr::memmem::Finder::new(b"PK\x07\x08");
    let mut at = data;
    while at - data < 1 << 30 {
        let piece = source.get(at, MOST);
        if piece.len() < 16 {
            return None;
        }
        let Some(index) = finder.find(piece) else {
            at += (piece.len() - 3) as u64;
            continue;
        };
        at += index as u64;
        let packed = at - data;
        if source.le32(at + 8).map(u64::from) == Some(packed) && source.le32(at + 12).map(u64::from) == Some(packed) {
            return Some(packed);
        }
        if source.le64(at + 8) == Some(packed) && source.le64(at + 16) == Some(packed) {
            return Some(packed);
        }
        at += 4;
    }
    None
}

/// Unpacks a readable entry into `into`.
pub fn unpack(source: &mut Source, entry: &Local, into: &mut dyn Write, allowance: &mut Allowance) -> Result<Unpacked, Stop> {
    let limit = source.limit;
    let said = match entry.method {
        0 if entry.trailed() && entry.packed == 0 => trailer(source, entry.data),
        _ => (!entry.trailed()).then_some(entry.packed),
    };
    let end = said.map_or(limit, |packed| entry.data.saturating_add(packed).min(limit));
    let mut data = From { source, at: entry.data, end };
    let (written, crc, finished) = if entry.method == 8 {
        pour(&mut DeflateDecoder::new(&mut data), into, allowance)?
    } else {
        pour(&mut data, into, allowance)?
    };
    let mut after = data.at;
    let packed = after - entry.data;
    let all = finished && said.is_none_or(|said| said == packed);
    let (mut sum, mut sized) = (entry.crc, entry.unpacked == written);
    if entry.trailed() {
        // A signature that may be left out, the sum, and the two sizes of 4 or 8 bytes.
        if source.starts(after, b"PK\x07\x08") {
            after += 4;
        }
        sum = source.le32(after).unwrap_or(!crc);
        sized = true;
        if source.le32(after + 4).map(u64::from) == Some(packed) && source.le32(after + 8).map(u64::from) == Some(written) {
            after += 12;
        } else if source.le64(after + 4) == Some(packed) && source.le64(after + 12) == Some(written) {
            after += 20;
        } else {
            sized = false;
        }
    }
    let whole = all && crc == sum && sized;
    Ok(Unpacked { end: after.min(limit), written, whole })
}

pub enum Archive {
    Whole(Found),
    /// Where the walk through it stopped making sense.
    BrokenAt(u64),
}

/// A ZIP that is all there: every entry unpacks, and the list at the end agrees with them.
pub fn archive(source: &mut Source, start: u64, allowance: &mut Allowance) -> Result<Archive, Stop> {
    let mut at = start;
    let mut entries = 0u64;
    let mut kind = "zip";
    while source.starts(at, b"PK\x03\x04") {
        let Some(entry) = local(source, at) else { return Ok(Archive::BrokenAt(at + 4)) };
        kind = match entry.name.as_slice() {
            b"AndroidManifest.xml" => "apk",
            b"word/document.xml" => "docx",
            b"xl/workbook.xml" => "xlsx",
            b"ppt/presentation.xml" => "pptx",
            b"META-INF/container.xml" => "epub",
            _ => kind,
        };
        let next = if entry.readable() {
            let out = unpack(source, &entry, &mut io::sink(), allowance)?;
            out.whole.then_some(out.end)
        } else {
            // Locked entries cannot be checked: their sizes have to do.
            entry.end().filter(|&end| end <= source.limit)
        };
        let Some(next) = next else { return Ok(Archive::BrokenAt(at + 4)) };
        at = next;
        entries += 1;
    }
    // Android puts the signature of a package between the last entry and the list.
    if let Some(size) = source.le64(at).filter(|&size| (24..1 << 28).contains(&size))
        && source.starts(at + size - 8, b"APK Sig Block 42")
    {
        at += size + 8;
    }
    let list = at;
    let mut listed = 0u64;
    while source.starts(at, b"PK\x01\x02") {
        let lengths = [28, 30, 32].map(|field| source.le16(at + field).map(u64::from));
        let [Some(name), Some(extra), Some(comment)] = lengths else { break };
        at += 46 + name + extra + comment;
        listed += 1;
    }
    if source.starts(at, b"PK\x06\x06") {
        match source.le64(at + 4).filter(|&size| size < 1 << 16) {
            Some(size) => at += 12 + size,
            None => return Ok(Archive::BrokenAt(list)),
        }
        if source.starts(at, b"PK\x06\x07") {
            at += 20;
        }
    }
    let offset = source.le32(at + 16);
    let comment = source.le16(at + 20);
    match (offset, comment) {
        (Some(offset), Some(comment))
            if source.starts(at, b"PK\x05\x06")
                && listed == entries
                && (offset == u32::MAX || u64::from(offset) == list - start)
                && at + 22 + u64::from(comment) <= source.limit =>
        {
            Ok(Archive::Whole(Found { end: at + 22 + u64::from(comment), whole: true, kind }))
        }
        _ => Ok(Archive::BrokenAt(list.max(start + 4))),
    }
}

/// A gzip stream of one or more members; the name is the one written in it.
pub fn gzip(source: &mut Source, start: u64, allowance: &mut Allowance) -> Result<Option<(Found, Vec<u8>)>, Stop> {
    let mut at = start;
    let mut name = Vec::new();
    let mut members = 0;
    let limit = source.limit;
    while source.array::<4>(at).is_some_and(|[a, b, c, flags]| [a, b, c] == [0x1F, 0x8B, 8] && flags & 0xE0 == 0) {
        let mut data = From { source: &mut *source, at, end: limit };
        let mut decoder = GzDecoder::new(&mut data);
        let (written, _, whole) = pour(&mut decoder, &mut io::sink(), allowance)?;
        if members == 0 {
            name = decoder.header().and_then(|header| header.filename()).unwrap_or_default().to_vec();
        }
        drop(decoder);
        if !whole {
            // A first member that gives nothing is more likely a chance likeness.
            let found = (members == 0 && written > 0).then_some(Found { end: data.at, whole: false, kind: "gz" });
            if members == 0 {
                return Ok(found.map(|found| (found, name)));
            }
            break;
        }
        at = data.at;
        members += 1;
    }
    Ok((members > 0).then_some((Found { end: at, whole: true, kind: "gz" }, name)))
}
