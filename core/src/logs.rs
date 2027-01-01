//! Sums up a log of any size: how many lines of each level, the time it covers, and which errors and
//! warnings repeat most. With an older log, says which of them are new or gone, grew or shrank.
//!
//! Output, tab-separated, fields escaped as everywhere (\\ \t \n \r). WHICH is n for FILE, o for OLD.
//! `P percent bytes total`
//! `N WHICH lines`
//! `T WHICH first last` - the first and last time stamps, as written; both empty if none was seen.
//! `C WHICH level lines` - FATAL, ERROR, WARN, INFO, DEBUG, TRACE; only those that occur.
//! `O WHICH` - too many different messages to hold: counts may be too small and rare groups are
//! missing, so "new" and "gone" are less certain.
//! `G mark level count old first last message example` - a group of errors or warnings. Mark is - (no
//! OLD), new, gone, more, fewer (by over a quarter) or same. Count is in FILE and old in OLD, empty
//! without it. First and last are line numbers, in OLD for a gone group. The 200 most frequent of
//! FILE come first, then up to 200 that are gone, both by count.
//!
//! Exit codes: 0 done, 3 not a text file, 4 failed.

use crate::proto::{Fail, Progress, escape, say};
use crate::text::{self, Enc, Guess, Utf8, read_full};
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Cursor, Read};
use std::path::Path;

/// What is read of a line; the rest of a longer one is passed by.
const LINE: usize = 4096;
const GROUPS: usize = 20_000;
const SHOWN: usize = 200;
const MESSAGE: usize = 300;
const EXAMPLE: usize = 500;
const LEVELS: [&str; 6] = ["FATAL", "ERROR", "WARN", "INFO", "DEBUG", "TRACE"];
/// Levels up to this one are grouped.
const GROUPED: usize = 2;

struct Group {
    count: u64,
    first: u64,
    last: u64,
    example: String,
}

#[derive(Default)]
struct Summary {
    lines: u64,
    levels: [u64; 6],
    first: String,
    last: String,
    groups: HashMap<(usize, String), Group>,
    full: bool,
}

impl Summary {
    fn add(&mut self, line: &str) {
        self.lines += 1;
        let stamp = stamp_in(line);
        if let Some((from, to)) = stamp {
            let text = &line[from..to];
            if self.first.is_empty() {
                self.first = text.to_string();
            }
            self.last.clear();
            self.last.push_str(text);
        }
        let Some(level) = level(line, stamp) else { return };
        self.levels[level] += 1;
        if level > GROUPED {
            return;
        }
        let key = (level, message(line, stamp));
        match self.groups.get_mut(&key) {
            Some(group) => {
                group.count += 1;
                group.last = self.lines;
            }
            None => {
                if self.groups.len() >= GROUPS {
                    self.prune();
                }
                let example = cut(line, EXAMPLE).to_string();
                self.groups.insert(key, Group { count: 1, first: self.lines, last: self.lines, example });
            }
        }
    }

    /// Keeps the more frequent half, so that a message that becomes common late is still found.
    fn prune(&mut self) {
        self.full = true;
        let mut ranks: Vec<(u64, u64)> = self.groups.values().map(|group| (u64::MAX - group.count, group.first)).collect();
        let middle = ranks.len() / 2;
        let limit = *ranks.select_nth_unstable(middle).1;
        self.groups.retain(|_, group| (u64::MAX - group.count, group.first) < limit);
    }

    fn top<'a>(&'a self, keep: impl Fn(&(usize, String)) -> bool + 'a) -> Vec<(&'a (usize, String), &'a Group)> {
        let mut all: Vec<_> = self.groups.iter().filter(|(key, _)| keep(key)).collect();
        all.sort_unstable_by(|(a_key, a), (b_key, b)| b.count.cmp(&a.count).then(a.first.cmp(&b.first)).then(a_key.cmp(b_key)));
        all.truncate(SHOWN);
        all
    }
}

fn cut(text: &str, length: usize) -> &str {
    &text[..text.floor_char_boundary(length)]
}

const MONTHS: [&[u8]; 12] = [b"Jan", b"Feb", b"Mar", b"Apr", b"May", b"Jun", b"Jul", b"Aug", b"Sep", b"Oct", b"Nov", b"Dec"];

/// The length of what fits a pattern: d is a digit, M a month, anything else stands for itself.
fn fits(bytes: &[u8], pattern: &str) -> Option<usize> {
    let mut at = 0;
    for p in pattern.bytes() {
        match p {
            b'd' if bytes.get(at)?.is_ascii_digit() => at += 1,
            b'M' if MONTHS.contains(&bytes.get(at..at + 3)?) => at += 3,
            b'd' | b'M' => return None,
            p if *bytes.get(at)? == p => at += 1,
            _ => return None,
        }
    }
    Some(at)
}

fn digits(bytes: &[u8]) -> usize {
    bytes.iter().take_while(|b| b.is_ascii_digit()).count()
}

/// The length of the time of day with its fraction and zone.
fn clock(bytes: &[u8]) -> Option<usize> {
    let mut at = fits(bytes, "dd:dd:dd")?;
    if matches!(bytes.get(at), Some(b'.' | b',')) && digits(&bytes[at + 1..]) > 0 {
        at += 1 + digits(&bytes[at + 1..]);
    }
    let space = usize::from(bytes.get(at) == Some(&b' '));
    let zone = &bytes[at + space..];
    if space == 0 && zone.first() == Some(&b'Z') {
        at += 1;
    } else if let Some(length) = ["+dd:dd", "-dd:dd", "+dddd", "-dddd"].iter().find_map(|p| fits(zone, p)) {
        at += space + length;
    }
    Some(at)
}

/// The length of a time stamp that `bytes` begin with.
fn stamp(bytes: &[u8]) -> Option<usize> {
    let dated = |date: &str, between: &[u8]| {
        let at = fits(bytes, date)?;
        let time = bytes.get(at).filter(|b| between.contains(b)).and_then(|_| clock(&bytes[at + 1..]));
        Some(time.map_or((at, false), |length| (at + 1 + length, true)))
    };
    if let Some((length, _)) = ["dddd-dd-dd", "dddd/dd/dd"].iter().find_map(|date| dated(date, b" T_")) {
        return Some(length);
    }
    // These are too common as plain numbers to count without a time.
    for (date, between) in [("dd-dd", &b" "[..]), ("dd.dd.dddd", b" "), ("dd/M/dddd", b": "), ("M  d", b" "), ("M dd", b" ")] {
        if let Some((length, true)) = dated(date, between) {
            return Some(length);
        }
    }
    clock(bytes)
}

/// Where the time stamp of a line is; it is near the start.
fn stamp_in(line: &str) -> Option<(usize, usize)> {
    let bytes = line.as_bytes();
    // Seconds or milliseconds since 1970 at the start.
    let number = digits(bytes);
    if (number == 10 || number == 13) && matches!(bytes[0], b'1' | b'2') {
        return Some((0, number));
    }
    (0..bytes.len().min(64)).find_map(|at| {
        let inside = at > 0 && bytes[at - 1].is_ascii_alphanumeric();
        let start = bytes[at].is_ascii_digit() || bytes[at].is_ascii_uppercase();
        (!inside && start).then(|| stamp(&bytes[at..]).map(|length| (at, at + length)))?
    })
}

fn level_name(word: &[u8]) -> Option<usize> {
    const NAMES: [(&str, usize); 16] = [
        ("error", 1), ("warn", 2), ("info", 3), ("warning", 2), ("debug", 4), ("fatal", 0), ("trace", 5), ("err", 1),
        ("critical", 0), ("crit", 0), ("severe", 1), ("notice", 3), ("verbose", 5), ("panic", 0), ("emerg", 0), ("alert", 0),
    ];
    NAMES.iter().find(|(name, _)| word.eq_ignore_ascii_case(name.as_bytes())).map(|&(_, level)| level)
}

fn letter(byte: u8) -> Option<usize> {
    match byte {
        b'F' | b'A' => Some(0),
        b'E' => Some(1),
        b'W' => Some(2),
        b'I' => Some(3),
        b'D' => Some(4),
        b'V' => Some(5),
        _ => None,
    }
}

/// `E/Tag` of logcat, or its single letter after the process and thread.
fn logcat(rest: &str, stamped: bool) -> Option<usize> {
    let bytes = rest.as_bytes();
    if bytes.get(1) == Some(&b'/') && bytes.get(2).is_some_and(u8::is_ascii_alphabetic) {
        return letter(bytes[0]);
    }
    if !stamped {
        return None;
    }
    let mut numbers = false;
    for (at, token) in rest.split_ascii_whitespace().take(5).enumerate() {
        if token.bytes().all(|b| b.is_ascii_digit() || b == b'-') {
            numbers = true;
        } else if !numbers {
            break;
        } else if token.len() == 1 || token.as_bytes()[1] == b'/' {
            return letter(token.as_bytes()[0]);
        } else if at > 3 {
            break;
        }
    }
    None
}

fn level(line: &str, stamp: Option<(usize, usize)>) -> Option<usize> {
    let after = stamp.map_or(0, |(_, to)| to);
    let rest = line[after..].trim_start_matches([' ', '\t', ']']);
    if let Some(level) = logcat(rest, stamp.is_some()) {
        return Some(level);
    }
    let start = line.len() - rest.len();
    let head = &line.as_bytes()[..line.len().min(200)];
    let mut at = 0;
    while at < head.len() {
        if !head[at].is_ascii_alphabetic() {
            at += 1;
            continue;
        }
        let end = at + head[at..].iter().take_while(|b| b.is_ascii_alphabetic()).count();
        let word = &head[at..end];
        if let Some(level) = level_name(word) {
            let joined = |b: Option<&u8>| b.is_some_and(|&b| b == b'_' || b.is_ascii_digit());
            let before = at.checked_sub(1).map(|i| head[i]);
            let next = head.get(end);
            let capitals = word.iter().all(u8::is_ascii_uppercase) && !joined(before.as_ref()) && !joined(next);
            let bracketed = matches!(before, Some(b'[' | b'<')) && matches!(next, Some(b']' | b'>' | b':'));
            let first = at == start && matches!(next, Some(b':'));
            if capitals || bracketed || first || keyed(&head[..at]) {
                return Some(level);
            }
        }
        at = end;
    }
    None
}

/// level=, "severity": and the like.
fn keyed(before: &[u8]) -> bool {
    let trim = |mut text: &[u8]| {
        while let [rest @ .., b'"' | b'\'' | b' '] = text {
            text = rest;
        }
        text.to_vec()
    };
    let text = trim(before);
    let Some((b'=' | b':', key)) = text.split_last() else { return false };
    let key = trim(key);
    [&b"level"[..], b"severity", b"lvl"].iter().any(|name| key.len() >= name.len() && key[key.len() - name.len()..].eq_ignore_ascii_case(name))
}

/// The line without what differs between one time and another.
fn message(line: &str, stamp: Option<(usize, usize)>) -> String {
    let mut out = String::new();
    match stamp {
        Some((mut from, mut to)) => {
            if line[..from].ends_with('[') && line[to..].starts_with(']') {
                (from, to) = (from - 1, to + 1);
            }
            normalise(&line[..from], &mut out);
            // The process and thread after the stamp of logcat are no part of the message.
            let mut rest = line[to..].trim_start();
            while let Some((first, tail)) = rest.split_once(' ')
                && !first.is_empty()
                && first.bytes().all(|b| b.is_ascii_digit() || b == b'-')
            {
                rest = tail.trim_start();
            }
            normalise(rest, &mut out);
        }
        None => normalise(line, &mut out),
    }
    let end = out.trim_end().floor_char_boundary(MESSAGE);
    out.truncate(end);
    out
}

fn word_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

/// 8-4-4-4-12 hexadecimal digits.
fn uuid(bytes: &[u8]) -> Option<usize> {
    let all = bytes.get(..36)?;
    all.iter().enumerate().all(|(i, b)| if matches!(i, 8 | 13 | 18 | 23) { *b == b'-' } else { b.is_ascii_hexdigit() }).then_some(36)
}

/// An IPv4 address with its port, or an IPv6 one.
fn address(bytes: &[u8]) -> Option<usize> {
    let mut at = 0;
    let mut parts = 0;
    while parts < 4 {
        let n = digits(&bytes[at..]);
        if !(1..=3).contains(&n) {
            break;
        }
        at += n;
        parts += 1;
        if parts == 4 {
            if bytes.get(at) == Some(&b':') && digits(&bytes[at + 1..]) > 0 {
                at += 1 + digits(&bytes[at + 1..]);
            }
            return Some(at);
        }
        if bytes.get(at) != Some(&b'.') {
            break;
        }
        at += 1;
    }
    let length = bytes.iter().take_while(|&&b| b.is_ascii_hexdigit() || b == b':').count();
    let six = &bytes[..length];
    let colons = six.iter().filter(|&&b| b == b':').count();
    (colons >= 3 || colons == 2 && six.windows(2).any(|w| w == b"::") && six.iter().any(u8::is_ascii_digit)).then_some(length)
}

/// Appends `text` with numbers, identifiers, addresses, times and quoted strings replaced.
fn normalise(text: &str, out: &mut String) {
    let bytes = text.as_bytes();
    let mut at = 0;
    while at < bytes.len() && out.len() < MESSAGE {
        let b = bytes[at];
        let joined = at > 0 && word_byte(bytes[at - 1]);
        // An apostrophe inside a word is not a quote.
        if b == b'"' || b == b'`' || b == b'\'' && !joined {
            let mut end = at + 1;
            while end < bytes.len() && bytes[end] != b {
                end += if bytes[end] == b'\\' { 2 } else { 1 };
            }
            if end >= bytes.len() {
                out.push(b as char);
                at += 1;
            } else if bytes.get(end + 1) == Some(&b':') {
                // The key of JSON stays.
                out.push_str(&text[at..=end]);
                at = end + 1;
            } else {
                out.push(b as char);
                out.push('…');
                out.push(b as char);
                at = end + 1;
            }
            continue;
        }
        if b.is_ascii_whitespace() || b.is_ascii_control() {
            if !out.is_empty() && !out.ends_with(' ') {
                out.push(' ');
            }
            at += 1;
            continue;
        }
        if b == b':' && bytes.get(at + 1) == Some(&b':') && !joined && let Some(length) = address(&bytes[at..]) {
            out.push_str("<ip>");
            at += length;
            continue;
        }
        if !word_byte(b) {
            let c = text[at..].chars().next().unwrap_or(' ');
            out.push(c);
            at += c.len_utf8();
            continue;
        }
        let rest = &bytes[at..];
        let known = if joined {
            None
        } else if let Some(length) = uuid(rest) {
            Some(("<uuid>", length))
        } else if let Some(length) = stamp(rest) {
            Some(("<time>", length))
        } else {
            address(rest).map(|length| ("<ip>", length))
        };
        if let Some((name, length)) = known {
            out.push_str(name);
            at += length;
            continue;
        }
        let length = rest.iter().take_while(|&&b| word_byte(b)).count();
        let word = &text[at..at + length];
        at += length;
        let hex = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_hexdigit());
        if bytes.get(at) == Some(&b'@') && bytes.get(at + 1).is_some_and(|&b| word_byte(b)) {
            // name@host, or Object@1a2b3c of Java.
            let host = bytes[at + 1..].iter().take_while(|&&b| word_byte(b) || b == b'.' || b == b'-').count();
            if text[at + 1..at + 1 + host].contains('.') {
                out.push_str("<addr>");
                at += 1 + host;
                continue;
            }
            if hex(&text[at + 1..at + 1 + host]) {
                out.push_str(word);
                out.push_str("@<hex>");
                at += 1 + host;
                continue;
            }
        }
        if word.strip_prefix("0x").is_some_and(hex) || length >= 8 && hex(word) && word.bytes().any(|b| b.is_ascii_digit()) {
            out.push_str("<hex>");
            continue;
        }
        let mut number = false;
        for c in word.chars() {
            if !c.is_ascii_digit() {
                out.push(c);
            } else if !number {
                out.push_str("<n>");
            }
            number = c.is_ascii_digit();
        }
    }
}

/// Reads the next line, keeping its first `LINE` bytes. False at the end.
fn next_line(source: &mut impl BufRead, line: &mut Vec<u8>) -> io::Result<bool> {
    line.clear();
    let mut any = false;
    loop {
        let piece = source.fill_buf()?;
        if piece.is_empty() {
            return Ok(any);
        }
        any = true;
        let end = memchr::memchr(b'\n', piece);
        let text = &piece[..end.unwrap_or(piece.len())];
        line.extend_from_slice(&text[..text.len().min(LINE - line.len())]);
        let used = end.map_or(piece.len(), |end| end + 1);
        source.consume(used);
        if end.is_some() {
            return Ok(true);
        }
    }
}

struct Told<'a, R> {
    source: R,
    progress: &'a mut Progress,
}

impl<R: Read> Read for Told<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let count = self.source.read(buf)?;
        self.progress.add(count as u64);
        Ok(count)
    }
}

fn read(file: File, progress: &mut Progress) -> Result<Summary, Fail> {
    let mut source = Told { source: file, progress };
    let mut head = vec![0; 64 << 10];
    let length = read_full(&mut source, &mut head)?;
    head.truncate(length);
    let (enc, wide) = match text::guess(&head) {
        // A log cut off by a crash may hold zeros; judge the beginning.
        Guess::Binary => return Err(Fail::Foreign("not a text file".into())),
        Guess::Ascii => (None, false),
        Guess::Text(enc) => (Some(enc), matches!(enc, Enc::Utf16Le | Enc::Utf16Be)),
    };
    let whole = Cursor::new(head).chain(source);
    let data: Box<dyn Read + '_> = match enc {
        Some(enc) if wide => Box::new(Utf8::new(whole, enc)),
        _ => Box::new(whole),
    };
    let mut data = BufReader::with_capacity(256 << 10, data);
    let mut summary = Summary::default();
    let mut line = Vec::new();
    let mut decoded = String::new();
    while next_line(&mut data, &mut line)? {
        if line.last() == Some(&b'\r') {
            line.pop();
        }
        if summary.lines == 0 && line.starts_with(b"\xEF\xBB\xBF") {
            line.drain(..3);
        }
        match std::str::from_utf8(&line) {
            Ok(text) => summary.add(text),
            // Cut inside a character, or a line in an old encoding.
            Err(error) if line.len() - error.valid_up_to() < 4 => summary.add(std::str::from_utf8(&line[..error.valid_up_to()]).unwrap_or("")),
            Err(_) => {
                decoded.clear();
                match text::narrow(&line) {
                    Enc::Utf8 => decoded.push_str(&String::from_utf8_lossy(&line)),
                    narrow => decoded.extend(line.iter().map(|&b| text::char_of(narrow, b))),
                }
                summary.add(&decoded);
            }
        }
    }
    Ok(summary)
}

fn clean(text: &str) -> String {
    escape(&text.replace(|c: char| c.is_control() && c != '\t', " "))
}

fn print_group(mark: &str, key: &(usize, String), count: u64, old: Option<u64>, group: &Group) {
    let old = old.map(|old| old.to_string()).unwrap_or_default();
    say(format_args!(
        "G\t{mark}\t{}\t{count}\t{old}\t{}\t{}\t{}\t{}",
        LEVELS[key.0],
        group.first,
        group.last,
        clean(&key.1),
        clean(&group.example)
    ));
}

pub fn run(file: &Path, older: Option<&Path>) -> Result<(), Fail> {
    let mut files = Vec::new();
    for path in [Some(file), older].into_iter().flatten() {
        // A pipe would never end.
        if !std::fs::metadata(path)?.is_file() {
            return Err(Fail::Broken("not a file".into()));
        }
        files.push(File::open(path)?);
    }
    let mut total = 0;
    for file in &files {
        total += file.metadata()?.len();
    }
    let mut progress = Progress::new(total);
    let summaries = files.into_iter().map(|file| read(file, &mut progress)).collect::<Result<Vec<_>, _>>()?;
    for (summary, which) in summaries.iter().zip(['n', 'o']) {
        say(format_args!("N\t{which}\t{}", summary.lines));
        say(format_args!("T\t{which}\t{}\t{}", clean(&summary.first), clean(&summary.last)));
        for (level, count) in LEVELS.iter().zip(summary.levels).filter(|(_, count)| *count > 0) {
            say(format_args!("C\t{which}\t{level}\t{count}"));
        }
        if summary.full {
            say(format_args!("O\t{which}"));
        }
    }
    let new = &summaries[0];
    let old = summaries.get(1);
    for (key, group) in new.top(|_| true) {
        let before = old.map(|old| old.groups.get(key).map_or(0, |group| group.count));
        let mark = match before {
            None => "-",
            Some(0) => "new",
            Some(before) if group.count * 4 > before * 5 => "more",
            Some(before) if group.count * 5 < before * 4 => "fewer",
            Some(_) => "same",
        };
        print_group(mark, key, group.count, before, group);
    }
    if let Some(old) = old {
        for (key, group) in old.top(|key| !new.groups.contains_key(key)) {
            print_group("gone", key, 0, Some(group.count), group);
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn levels(line: &str) -> Option<&'static str> {
        level(line, stamp_in(line)).map(|level| LEVELS[level])
    }

    #[test]
    fn levels_in_their_usual_spellings() {
        for (line, level) in [
            ("2027-01-01 10:00:00,123 ERROR boom", Some("ERROR")),
            ("ERROR:root:boom", Some("ERROR")),
            ("2027/01/01 10:00:00 [warn] 12#12: slow", Some("WARN")),
            ("{\"ts\":1,\"level\":\"fatal\",\"msg\":\"x\"}", Some("FATAL")),
            ("time=x severity=Warning y", Some("WARN")),
            ("error: no such file", Some("ERROR")),
            ("01-01 10:00:00.000  1234  5678 E AndroidRuntime: FATAL EXCEPTION", Some("ERROR")),
            ("01-01 10:00:00.000 W/System( 12): x", Some("WARN")),
            ("I/Tag: x", Some("INFO")),
            ("2027-01-01 10:00:00.000  123-456  Tag  com.example  D  hello", Some("DEBUG")),
            ("Jan  5 10:00:00 host app[1]: <err> bad", Some("ERROR")),
            ("the error was handled", None),
            ("ERROR_CODE=0 all fine", None),
            ("  at com.example.Main(Main.java:5)", None),
        ] {
            assert_eq!(levels(line), level, "{line}");
        }
    }

    #[test]
    fn time_stamps() {
        for (line, found) in [
            ("2027-01-01T10:00:00.5Z x", "2027-01-01T10:00:00.5Z"),
            ("[2027-01-01 10:00:00 +03:00] x", "2027-01-01 10:00:00 +03:00"),
            ("1.2.3.4 - - [10/Oct/2026:13:55:36 -0700] \"GET\"", "10/Oct/2026:13:55:36 -0700"),
            ("Jan  5 10:00:00 host", "Jan  5 10:00:00"),
            ("01-31 23:59:59.999 1 2 I x", "01-31 23:59:59.999"),
            ("31.12.2026 23:00:00 Ошибка", "31.12.2026 23:00:00"),
            ("1798761600123 start", "1798761600123"),
            ("at 10:11:12 it broke", "10:11:12"),
        ] {
            assert_eq!(stamp_in(line).map(|(a, b)| &line[a..b]), Some(found), "{line}");
        }
        assert_eq!(stamp_in("version 12-34 of 5"), None);
    }

    #[test]
    fn what_varies_is_taken_out() {
        let normal = |line| message(line, stamp_in(line));
        assert_eq!(
            normal("2027-01-01 10:00:00 ERROR user 'bob' id=550e8400-e29b-41d4-a716-446655440000 from 10.0.0.7:80 took 35ms at 0x7ffe deadbeef01"),
            "ERROR user '…' id=<uuid> from <ip> took <n>ms at <hex> <hex>"
        );
        assert_eq!(
            normal("ERROR can't reach fe80::1ff:fe23:4567:890a or ::1, worker-12 me@example.com Obj@1f2e {\"code\": 5, \"why\": \"x y\"}"),
            "ERROR can't reach <ip> or <ip>, worker-<n> <addr> Obj@<hex> {\"code\": <n>, \"why\": \"…\"}"
        );
        assert_eq!(normal("01-01 10:00:00.000  1234  5678 E Tag: x 1"), "E Tag: x <n>");
        // Stray quotes and half a character's worth of anything do not break it.
        for line in ["'", "\"\\", "a\\\"", "::", "0x", "@@a@", "ы@ы", "1.2.3.", "[", "]"] {
            normal(line);
        }
    }

    #[test]
    fn the_table_stays_small_and_keeps_the_common() {
        let mut summary = Summary::default();
        for i in 0..100_000u32 {
            // A new word each time: numbers alone would be one group.
            let word: String = (0..5).map(|k| char::from(b'g' + ((i >> (4 * k)) % 16) as u8)).collect();
            summary.add(&format!("ERROR lost {word}"));
            if i % 10 == 0 {
                summary.add("ERROR disk full");
            }
        }
        assert!(summary.full && summary.groups.len() <= GROUPS);
        assert_eq!(summary.top(|_| true)[0].0.1, "ERROR disk full");
        assert_eq!(summary.top(|_| true)[0].1.count, 10_000);
    }
}
