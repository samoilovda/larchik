//! Where a file of each format ends, worked out from its own structure. Each function is given a
//! place that begins like its format and answers None when there is nothing worth keeping.

use super::source::{MOST, Source};

#[derive(Debug, PartialEq)]
pub struct Found {
    pub end: u64,
    /// The structure is there to its end, and the sums the format has are right.
    pub whole: bool,
    pub kind: &'static str,
}

fn found(end: u64, whole: bool, kind: &'static str) -> Option<Found> {
    Some(Found { end, whole, kind })
}

pub fn jpeg(source: &mut Source, start: u64) -> Option<Found> {
    let mut at = start + 2;
    let mut scanned = false;
    let mut frame = false;
    loop {
        if source.byte(at) != Some(0xFF) {
            break;
        }
        while source.byte(at + 1) == Some(0xFF) {
            at += 1;
        }
        let Some(marker) = source.byte(at + 1) else { break };
        match marker {
            0xD9 => return if scanned { found(at + 2, true, "jpg") } else { None },
            0x01 => {
                at += 2;
                continue;
            }
            0..0xC0 | 0xD0..=0xD8 => break,
            _ => {}
        }
        let Some(length) = source.be16(at + 2).filter(|&length| length >= 2) else { break };
        let next = at + 2 + u64::from(length);
        if next > source.limit {
            at = source.limit;
            break;
        }
        at = next;
        frame |= matches!(marker, 0xC0..=0xCF) && !matches!(marker, 0xC4 | 0xC8 | 0xCC);
        if marker == 0xDA {
            if !frame {
                return None;
            }
            scanned = true;
            let (end, marker_follows) = entropy(source, at);
            at = end;
            if !marker_follows {
                break;
            }
        }
    }
    if scanned { found(at, false, "jpg") } else { None }
}

/// Passes the compressed picture. True when it stops at a marker that may follow it.
fn entropy(source: &mut Source, mut at: u64) -> (u64, bool) {
    let mut zeros = 0;
    loop {
        let piece = source.get(at, MOST);
        if piece.is_empty() {
            return (at, false);
        }
        let mut index = 0;
        while index < piece.len() && piece[index] != 0xFF {
            zeros = if piece[index] == 0 { zeros + 1 } else { 0 };
            index += 1;
            // No picture has pages of zeros in it: this is where it was cut off.
            if zeros == 4096 {
                return ((at + index as u64).saturating_sub(4096), false);
            }
        }
        at += index as u64;
        if index == piece.len() {
            continue;
        }
        zeros = 0;
        match source.byte(at + 1) {
            Some(0 | 0xD0..=0xD7) => at += 2,
            Some(0xFF) => at += 1,
            Some(0xC0..=0xC4 | 0xCC | 0xD9..=0xDD | 0xE0..=0xEF | 0xFE) => return (at, true),
            _ => return (at, false),
        }
    }
}

pub fn png(source: &mut Source, start: u64) -> Option<Found> {
    let mut at = start + 8;
    let mut sound = true;
    let mut first = true;
    while let Some(head) = source.array::<8>(at) {
        let length = u32::from_be_bytes(head[..4].try_into().unwrap());
        let kind = &head[4..];
        if length >= 1 << 31 || !kind.iter().all(u8::is_ascii_alphabetic) {
            break;
        }
        if first && (kind != b"IHDR" || length != 13) {
            return None;
        }
        let mut sum = crc32fast::Hasher::new();
        let stored = source.crc(at + 4, u64::from(length) + 4, &mut sum).and_then(|()| source.be32(at + 8 + u64::from(length)));
        let Some(stored) = stored else {
            at = source.limit;
            break;
        };
        if sum.finalize() != stored {
            if first {
                return None;
            }
            sound = false;
        }
        first = false;
        at += 12 + u64::from(length);
        if kind == b"IEND" {
            return found(at, sound, "png");
        }
    }
    if first { None } else { found(at, false, "png") }
}

pub fn gif(source: &mut Source, start: u64) -> Option<Found> {
    let table = |flags: u8| if flags & 0x80 != 0 { 3u64 << ((flags & 7) + 1) } else { 0 };
    let mut at = start + 13 + table(source.byte(start + 10)?);
    let mut pictures = false;
    // The small blocks that data is cut into, up to the empty one.
    let blocks = |source: &mut Source, mut at: u64| loop {
        let length = source.byte(at)?;
        at += 1 + u64::from(length);
        if length == 0 {
            return Some(at);
        }
    };
    loop {
        let next = match source.byte(at) {
            Some(0x3B) => return if pictures { found(at + 1, true, "gif") } else { None },
            Some(0x21) => blocks(source, at + 2),
            Some(0x2C) => {
                let Some(flags) = source.byte(at + 9) else { break };
                let data = at + 10 + table(flags);
                match source.byte(data) {
                    Some(2..=11) => {
                        pictures = true;
                        blocks(source, data + 1)
                    }
                    _ => break,
                }
            }
            Some(_) => break,
            None => None,
        };
        match next {
            Some(next) => at = next,
            None => {
                at = source.limit;
                break;
            }
        }
    }
    if pictures { found(at.min(source.limit), false, "gif") } else { None }
}

pub fn webp(source: &mut Source, start: u64) -> Option<Found> {
    let size = u64::from(source.le32(start + 4)?);
    let first = source.array::<4>(start + 12)?;
    if size < 12 || !matches!(&first, b"VP8 " | b"VP8L" | b"VP8X") {
        return None;
    }
    let end = start + 8 + size;
    let mut at = start + 12;
    while at < end {
        let Some(head) = source.array::<8>(at) else { break };
        let length = u64::from(u32::from_le_bytes(head[4..].try_into().unwrap()));
        if !head[..4].iter().all(|&b| matches!(b, 0x20..=0x7E)) {
            return found(at, false, "webp");
        }
        let next = at + 8 + length + (length & 1);
        if next > end + 1 {
            return found(at, false, "webp");
        }
        at = next;
    }
    // WebP has no sums: whole means that the parts add up.
    found(end.min(source.limit), at >= end && end <= source.limit, "webp")
}

pub fn seven_z(source: &mut Source, start: u64) -> Option<Found> {
    let head = source.array::<32>(start)?;
    let number = |at: usize| u64::from_le_bytes(head[at..at + 8].try_into().unwrap());
    if crc32fast::hash(&head[12..]) != u32::from_le_bytes(head[8..12].try_into().unwrap()) {
        return None;
    }
    let next = (start + 32).checked_add(number(12))?;
    let end = next.checked_add(number(20))?;
    if end > source.limit {
        return found(source.limit, false, "7z");
    }
    let mut sum = crc32fast::Hasher::new();
    source.crc(next, number(20), &mut sum)?;
    found(end, sum.finalize() == u32::from_le_bytes(head[28..].try_into().unwrap()), "7z")
}

pub fn sqlite(source: &mut Source, start: u64) -> Option<Found> {
    let head = source.array::<100>(start)?;
    let number = |at: usize| u32::from_be_bytes(head[at..at + 4].try_into().unwrap());
    let page = match u16::from_be_bytes([head[16], head[17]]) {
        1 => 65536,
        size if size >= 512 && size.is_power_of_two() => u64::from(size),
        _ => return None,
    };
    let pages = u64::from(number(28));
    if head[21..24] != [64, 32, 32] || pages == 0 || !matches!(source.byte(start + 100), Some(2 | 5 | 10 | 13)) {
        return None;
    }
    let end = start + page * pages;
    // An old SQLite leaves the count behind, and the two change counters then differ.
    found(end.min(source.limit), end <= source.limit && number(24) == number(92), "sqlite")
}

pub fn mp4(source: &mut Source, start: u64) -> Option<Found> {
    const TOP: [&[u8; 4]; 17] = [
        b"moov", b"mdat", b"free", b"skip", b"wide", b"uuid", b"meta", b"moof", b"mfra", b"pdin", b"udta", b"sidx", b"styp", b"pnot", b"prft",
        b"emsg", b"PICT",
    ];
    let first = u64::from(source.be32(start)?);
    if !(12..=4096).contains(&first) || first % 4 != 0 {
        return None;
    }
    let kind = match &source.array::<4>(start + 8)? {
        b"heic" | b"heix" | b"hevc" | b"mif1" | b"msf1" => "heic",
        b"avif" | b"avis" => "avif",
        b"qt  " => "mov",
        b"M4A " | b"M4B " => "m4a",
        brand if brand.starts_with(b"3g") => "3gp",
        _ => "mp4",
    };
    let still = matches!(kind, "heic" | "avif");
    let mut at = start + first;
    let (mut index, mut data) = (false, false);
    let mut cut = false;
    while let Some(head) = source.array::<8>(at) {
        let name: &[u8; 4] = head[4..].try_into().unwrap();
        if !TOP.contains(&name) {
            break;
        }
        let (size, least) = match u32::from_be_bytes(head[..4].try_into().unwrap()) {
            // To the end of the file: a recording that was never finished.
            0 if name == b"mdat" => (u64::MAX, 8),
            1 => (source.array(at + 8).map(u64::from_be_bytes).unwrap_or(0), 16),
            size => (u64::from(size), 8),
        };
        if size < least {
            break;
        }
        data |= name == b"mdat" || name == b"moof";
        if size > source.limit - at {
            at = source.limit;
            cut = true;
            break;
        }
        index |= name == b"moov" || still && name == b"meta";
        at += size;
    }
    if !index && !data { None } else { found(at, index && data && !cut, kind) }
}

/// The length of an MPEG layer III frame and what has to stay the same from frame to frame.
fn frame(head: [u8; 4]) -> Option<(u64, [u8; 3])> {
    const BITRATES_1: [u32; 16] = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0];
    const BITRATES_2: [u32; 16] = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0];
    let [sync, second, third, _] = head;
    let version = second >> 3 & 3;
    if sync != 0xFF || second & 0xE0 != 0xE0 || version == 1 || second >> 1 & 3 != 1 {
        return None;
    }
    let first = version == 3;
    let bitrate = if first { BITRATES_1 } else { BITRATES_2 }[usize::from(third >> 4)];
    let rate = *[44100u32, 48000, 32000].get(usize::from(third >> 2 & 3))? >> [2, 0, 1, 0][usize::from(version)];
    if bitrate == 0 {
        return None;
    }
    let length = if first { 144_000 } else { 72_000 } * bitrate / rate + u32::from(third >> 1 & 1);
    Some((u64::from(length), [sync, second & 0xFE, third >> 2 & 3]))
}

/// Where the ID3v2 tag at `start` ends: a cover picture inside it is part of the music file.
/// `start` itself when there is no tag.
pub fn tag_end(source: &mut Source, start: u64) -> u64 {
    match source.array::<10>(start) {
        Some(head) if head.starts_with(b"ID3") && (2..=4).contains(&head[3]) && head[6..].iter().all(|&b| b < 0x80) => {
            let size = head[6..].iter().fold(0u64, |size, &b| size << 7 | u64::from(b));
            start + 10 + size + if head[5] & 0x10 != 0 { 10 } else { 0 }
        }
        _ => start,
    }
}

pub fn mp3(source: &mut Source, start: u64) -> Option<Found> {
    let mut at = tag_end(source, start);
    let tagged = at > start;
    if !tagged && source.starts(start, b"ID3") {
        return None;
    }
    let (length, same) = frame(source.array(at)?)?;
    // Xing and Info in the first frame say how many frames follow.
    let announced = source.get(at, 192.min(length as usize)).windows(12).find_map(|window| {
        (matches!(&window[..4], b"Xing" | b"Info") && window[7] & 1 != 0).then(|| u32::from_be_bytes(window[8..].try_into().unwrap()))
    });
    let mut count = 0u64;
    let mut cut = false;
    while let Some((length, _)) = source.array(at).and_then(frame).filter(|(_, other)| *other == same) {
        if at + length > source.limit {
            at = source.limit;
            cut = true;
            break;
        }
        at += length;
        count += 1;
    }
    // Without a tag only a long run of frames tells music from chance.
    if count < if tagged { 4 } else { 16 } {
        return None;
    }
    if source.starts(at, b"TAG") && source.limit - at >= 128 {
        at += 128;
    }
    let short = announced.is_some_and(|frames| count <= u64::from(frames));
    found(at, !cut && !short, "mp3")
}

/// The place `startxref` before this %%EOF points at really holds a table of the file at `start`.
fn table_is_there(source: &mut Source, start: u64, end: u64) -> bool {
    let from = end.saturating_sub(64).max(start);
    let tail = source.get(from, (end - from) as usize);
    let Some(word) = memchr::memmem::rfind(tail, b"startxref") else { return false };
    let digits: Vec<u8> = tail[word + 9..].iter().skip_while(|b| b.is_ascii_whitespace()).take_while(|b| b.is_ascii_digit()).copied().collect();
    let offset: Option<u64> = std::str::from_utf8(&digits).ok().and_then(|text| text.parse().ok());
    match offset {
        Some(offset) if offset > 0 && offset < end - start => source.starts(start + offset, b"xref") || object(source.get(start + offset, 32)),
        _ => false,
    }
}

/// "12 0 obj"
fn object(text: &[u8]) -> bool {
    let mut words = text.split(|b| b.is_ascii_whitespace()).filter(|word| !word.is_empty());
    let number = |word: Option<&[u8]>| word.is_some_and(|word| word.iter().all(u8::is_ascii_digit));
    number(words.next()) && number(words.next()) && words.next().is_some_and(|word| word.starts_with(b"obj"))
}

pub fn pdf(source: &mut Source, start: u64) -> Option<Found> {
    if !source.byte(start + 5).is_some_and(|b| b.is_ascii_digit()) {
        return None;
    }
    // Where the next PDF seems to begin, and the last sign of this one before that.
    let mut other = None;
    let mut last = None;
    let mut seen = start;
    let mut at = start + 5;
    // A file that was cut off has no end to find: the search stops where nothing of a PDF has
    // turned up for long.
    while at - seen < 64 << 20 {
        let piece = source.get(at, MOST);
        if piece.len() < 5 {
            break;
        }
        // The words that matter, in the order they stand.
        let mut marks: Vec<(usize, u8)> = memchr::memchr2_iter(b'%', b'e', piece)
            .filter_map(|index| {
                let rest = &piece[index..];
                if rest.starts_with(b"%%EOF") {
                    Some((index, 0))
                } else if rest.starts_with(b"%PDF-") && index > 0 && matches!(piece[index - 1], b'\n' | b'\r') {
                    Some((index, 1))
                } else if rest.starts_with(b"endobj") {
                    Some((index, 2))
                } else {
                    None
                }
            })
            .collect();
        let whole_piece = piece.len() == MOST;
        let step = if whole_piece { MOST - 16 } else { piece.len() };
        marks.retain(|&(index, _)| index < step);
        for (index, mark) in marks {
            let here = at + index as u64;
            if mark != 1 {
                seen = here;
            }
            match mark {
                1 => other = other.or(Some(here)),
                2 if other.is_none() => last = Some(here + 6),
                2 => {}
                _ => {
                    let mut end = here + 5;
                    if source.byte(end) == Some(b'\r') {
                        end += 1;
                    }
                    if source.byte(end) == Some(b'\n') {
                        end += 1;
                    }
                    if other.is_none() {
                        last = Some(end);
                    }
                    if table_is_there(source, start, here) {
                        // An update of the file may be written after its end.
                        let rest = source.get(end, 64);
                        let rest = &rest[rest.iter().take_while(|b| b.is_ascii_whitespace()).count()..];
                        let updated = object(rest) || rest.starts_with(b"xref") || rest.starts_with(b"%") && !rest.starts_with(b"%PDF");
                        if !updated {
                            return found(end, true, "pdf");
                        }
                    }
                }
            }
        }
        if !whole_piece {
            break;
        }
        at += step as u64;
    }
    found(last?.min(source.limit), false, "pdf")
}
