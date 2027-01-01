//! Looks for the words in a stream of text of any length, holding only a window of it.
//!
//! Text is compared with its runs of space as one blank, in small letters, ё as е. Most of a file has
//! none of the words, so the bytes are first searched as they are for two letters of the query in all
//! their cases, and only a window that has them is decoded and folded.

use crate::text::{BYTE_ENCODINGS, Enc, char_of, table};
use memchr::{memchr, memchr2, memchr3, memmem};

/// What is decoded at once.
const BLOCK: usize = 256 << 10;
/// Kept from the block before. A phrase spread over more bytes than this across a block's end is missed.
const TAIL: usize = 16 << 10;
/// A match waits for this much after it, so that its snippet has an end.
const HOLD: usize = 512;
/// Characters in a snippet.
const SNIPPET: usize = 120;
pub const QUERY: usize = 1000;

fn fold(c: char) -> char {
    match c {
        'A'..='Z' => c.to_ascii_lowercase(),
        '\0'..='\x7F' => c,
        'ё' | 'Ё' => 'е',
        'а'..='я' => c,
        'А'..='Я' => char::from_u32(c as u32 + 32).unwrap_or(c),
        _ => {
            let mut lower = c.to_lowercase();
            match (lower.next(), lower.next()) {
                (Some(lower), None) => lower,
                _ => c,
            }
        }
    }
}

/// Text with the differences that do not count taken out.
#[derive(Default)]
struct Folded {
    /// As written, but for the blanks: for the snippet. Character for character the same as `folded`.
    plain: String,
    folded: String,
    /// Where in `folded` each line end of the text went.
    lines: Vec<usize>,
}

impl Folded {
    fn clear(&mut self) {
        self.plain.clear();
        self.folded.clear();
        self.lines.clear();
    }

    fn push(&mut self, c: char) {
        match c {
            ' ' | '\t' | '\r' | '\n' => self.blank(c == '\n'),
            'a'..='z' => {
                self.plain.push(c);
                self.folded.push(c);
            }
            // A soft hyphen, a zero-width space and a byte order mark are not seen by the reader.
            '\u{AD}' | '\u{200B}' | '\u{FEFF}' => {}
            c if c.is_whitespace() || c.is_control() => self.blank(false),
            c => {
                self.plain.push(c);
                self.folded.push(fold(c));
            }
        }
    }

    fn blank(&mut self, line: bool) {
        if !self.folded.ends_with(' ') {
            self.plain.push(' ');
            self.folded.push(' ');
        }
        if line {
            self.lines.push(self.folded.len() - 1);
        }
    }

    fn decode(&mut self, bytes: &[u8], enc: Enc, table: &[char; 256]) {
        if enc == Enc::Utf8 {
            for chunk in bytes.utf8_chunks() {
                chunk.valid().chars().for_each(|c| self.push(c));
                if !chunk.invalid().is_empty() {
                    self.push('\u{FFFD}');
                }
            }
        } else {
            bytes.iter().for_each(|&b| self.push(table[usize::from(b)]));
        }
    }
}

/// Byte strings one of which is in any text that has the query, for one encoding.
#[derive(Default)]
struct Filter {
    /// All are looked for around the last byte of the first letter.
    patterns: Vec<Vec<u8>>,
    last: Vec<u8>,
    offset: usize,
    /// The query cannot be written in this encoding.
    never: bool,
}

impl Filter {
    fn passes(&self, bytes: &[u8]) -> bool {
        if self.never {
            return false;
        }
        if self.patterns.is_empty() {
            return true;
        }
        let mut from = self.offset;
        while from < bytes.len() {
            let rest = &bytes[from..];
            let found = match self.last[..] {
                [a] => memchr(a, rest),
                [a, b] => memchr2(a, b, rest),
                [a, b, c] => memchr3(a, b, c, rest),
                _ => return true,
            };
            let Some(found) = found else { return false };
            let start = from + found - self.offset;
            if self.patterns.iter().any(|pattern| bytes[start..].starts_with(pattern)) {
                return true;
            }
            from += found + 1;
        }
        false
    }
}

/// The ways a folded letter may be written, if they are all known.
fn variants(c: char) -> Option<Vec<char>> {
    match c {
        'е' => Some(vec!['е', 'Е', 'ё', 'Ё']),
        'a'..='z' | 'а'..='я' | 'ѐ'..='џ' => Some(vec![c, c.to_uppercase().next().unwrap_or(c)]),
        '\0'..='\x7F' => Some(vec![c]),
        c if c.to_uppercase().eq([c]) && c.to_lowercase().eq([c]) => Some(vec![c]),
        _ => None,
    }
}

fn encode(c: char, enc: Enc) -> Option<Vec<u8>> {
    if enc == Enc::Utf8 || c.is_ascii() {
        return Some(c.to_string().into_bytes());
    }
    (0x80..=0xFF).find(|&b| char_of(enc, b) == c).map(|b| vec![b])
}

/// The higher, the fewer texts have it.
fn rarity(c: char) -> usize {
    const COMMON: &str = "оеаинтсрвлкмдпуяыьгзбчйхжшюцщэфъ";
    const LATIN: &str = "etaoinshrdlcumwfgypbvkjxqz";
    if let Some(at) = COMMON.chars().position(|other| other == c).or_else(|| LATIN.chars().position(|other| other == c)) {
        at
    } else if c.is_ascii_digit() || c.is_ascii_punctuation() {
        12
    } else {
        40
    }
}

fn filter(query: &str, enc: Enc) -> Filter {
    let letters: Vec<char> = query.chars().collect();
    let ways = |c: char| -> Option<Vec<Vec<u8>>> { variants(c).map(|all| all.into_iter().filter_map(|c| encode(c, enc)).collect()) };
    // A letter with no way to write it in this encoding means the text cannot have the query.
    // Latin-1 is a guess, so leave its texts to the full comparison.
    if enc != Enc::Latin1 && letters.iter().any(|&c| c != ' ' && ways(c).is_some_and(|w| w.is_empty())) {
        return Filter { never: true, ..Filter::default() };
    }
    let mut best: Option<(usize, Filter)> = None;
    for at in 0..letters.len() {
        // The first letter is what memchr looks for: at most three different last bytes.
        let Some(first) = (letters[at] != ' ').then(|| ways(letters[at])).flatten() else { continue };
        let mut last: Vec<u8> = first.iter().filter_map(|way| way.last().copied()).collect();
        last.sort_unstable();
        last.dedup();
        if last.is_empty() || last.len() > 3 || first.iter().any(|way| way.len() != first[0].len()) {
            continue;
        }
        let second = letters.get(at + 1).filter(|&&c| c != ' ').and_then(|&c| ways(c).map(|w| (rarity(c), w)));
        let score = rarity(letters[at]) * 2 + second.as_ref().map_or(0, |(rare, _)| *rare + 20);
        let patterns = match second {
            Some((_, second)) => first.iter().flat_map(|a| second.iter().map(move |b| [&a[..], b].concat())).collect(),
            None => first.clone(),
        };
        if best.as_ref().is_none_or(|(other, _)| score > *other) {
            best = Some((score, Filter { patterns, last, offset: first[0].len() - 1, never: false }));
        }
    }
    best.map(|(_, filter)| filter).unwrap_or_default()
}

pub struct Query {
    finder: memmem::Finder<'static>,
    filters: Vec<Filter>,
}

impl Query {
    /// None for a query with nothing to look for.
    pub fn new(text: &str) -> Option<Self> {
        let mut folded = Folded::default();
        text.chars().take(QUERY).for_each(|c| folded.push(c));
        let query = folded.folded.trim();
        (!query.is_empty()).then(|| Self {
            finder: memmem::Finder::new(query.as_bytes()).into_owned(),
            filters: BYTE_ENCODINGS.iter().map(|&enc| filter(query, enc)).collect(),
        })
    }

    fn filter(&self, enc: Enc) -> &Filter {
        &self.filters[BYTE_ENCODINGS.iter().position(|&other| other == enc).unwrap_or(0)]
    }
}

/// A piece of the text around a match, and where the match is in it, in UTF-16 units as Java counts.
pub struct Snippet {
    pub text: String,
    pub start: usize,
    pub length: usize,
}

/// `plain` has single blanks only. `at..end` is the match, in characters.
fn snippet(plain: &str, at: usize, end: usize) -> Snippet {
    let around = SNIPPET.saturating_sub(end - at) / 2;
    let from = at.saturating_sub(around + 1);
    let chars: Vec<char> = plain.chars().skip(from).take(at - from + SNIPPET.max(around) + 2).collect();
    let (at, end) = (at - from, (end - from).min(at - from + SNIPPET));
    let mut start = at.saturating_sub(around);
    // Not in the middle of a word, unless the word does not fit at all.
    if start > 0 && chars[start - 1] != ' ' {
        start = (start..at).find(|&i| chars[i] == ' ').map_or(start, |blank| blank + 1);
    }
    let mut stop = (start + SNIPPET).max(end).min(chars.len());
    if stop < chars.len() && chars[stop] != ' ' {
        stop = (end..stop).rev().find(|&i| chars[i] == ' ').unwrap_or(stop);
    }
    while start < at && chars[start] == ' ' {
        start += 1;
    }
    while stop > end && chars[stop - 1] == ' ' {
        stop -= 1;
    }
    let units = |range: &[char]| range.iter().map(|c| c.len_utf16()).sum::<usize>();
    Snippet { text: chars[start..stop].iter().collect(), start: units(&chars[start..at]), length: units(&chars[at..end]) }
}

/// Told the line of each match, starting from 1, and how to get its snippet.
pub type Report<'a> = dyn FnMut(u64, &dyn Fn() -> Snippet) + 'a;

pub struct Scan<'a> {
    query: &'a Query,
    enc: Enc,
    table: [char; 256],
    buffer: Vec<u8>,
    /// Matches that end before this have been reported.
    done: usize,
    /// Line ends before the buffer.
    lines: u64,
    folded: Folded,
}

impl<'a> Scan<'a> {
    pub fn new(query: &'a Query, enc: Enc) -> Self {
        Self { query, enc, table: table(enc), buffer: Vec::new(), done: 0, lines: 0, folded: Folded::default() }
    }

    /// Only while everything pushed so far was ASCII.
    pub fn set_encoding(&mut self, enc: Enc) {
        self.enc = enc;
        self.table = table(enc);
    }

    pub fn push(&mut self, mut data: &[u8], report: &mut Report) {
        while !data.is_empty() {
            let room = (TAIL + BLOCK + HOLD).saturating_sub(self.buffer.len()).max(1);
            let (now, rest) = data.split_at(room.min(data.len()));
            self.buffer.extend_from_slice(now);
            data = rest;
            if self.buffer.len() >= TAIL + BLOCK + HOLD {
                self.search(false, report);
            }
        }
    }

    pub fn finish(&mut self, report: &mut Report) {
        self.search(true, report);
        self.buffer.clear();
        self.done = 0;
        self.lines = 0;
    }

    /// The nearest start of a character at or before `at`.
    fn boundary(&self, mut at: usize) -> usize {
        let least = at.saturating_sub(3);
        while self.enc == Enc::Utf8 && at > least && at < self.buffer.len() && self.buffer[at] & 0xC0 == 0x80 {
            at -= 1;
        }
        at
    }

    fn search(&mut self, last: bool, report: &mut Report) {
        let end = if last { self.buffer.len() } else { self.boundary(self.buffer.len() - HOLD) };
        if self.query.filter(self.enc).passes(&self.buffer) {
            self.folded.clear();
            let done = self.done.min(end);
            self.folded.decode(&self.buffer[..done], self.enc, &self.table);
            let before = self.folded.folded.len();
            self.folded.decode(&self.buffer[done..end], self.enc, &self.table);
            let until = self.folded.folded.len();
            self.folded.decode(&self.buffer[end..], self.enc, &self.table);
            let text = &self.folded;
            let length = self.query.finder.needle().len();
            // Matches come in order, so characters are counted onwards from the last one.
            let (mut bytes, mut chars) = (0, 0);
            for at in self.query.finder.find_iter(text.folded.as_bytes()) {
                let stop = at + length;
                if stop <= before || stop > until {
                    continue;
                }
                chars += text.folded[bytes..at].chars().count();
                bytes = at;
                let line = self.lines + text.lines.partition_point(|&blank| blank < at) as u64 + 1;
                let size = text.folded[at..stop].chars().count();
                report(line, &|| snippet(&text.plain, chars, chars + size));
            }
        }
        if !last {
            let from = self.boundary(end.saturating_sub(TAIL));
            self.lines += memchr::memchr_iter(b'\n', &self.buffer[..from]).count() as u64;
            self.buffer.drain(..from);
            self.done = end - from;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn find(query: &str, text: &[u8], enc: Enc, step: usize) -> Vec<(u64, String)> {
        let query = Query::new(query).unwrap();
        let mut scan = Scan::new(&query, enc);
        let mut found = Vec::new();
        let mut report = |line, make: &dyn Fn() -> Snippet| {
            // A snippet walks its whole window: the program asks for twenty of them, not for all.
            if found.len() >= 100 {
                return found.push((line, String::new()));
            }
            let s = make();
            let units: Vec<u16> = s.text.encode_utf16().collect();
            found.push((line, String::from_utf16(&units[s.start..s.start + s.length]).unwrap()));
        };
        text.chunks(step).for_each(|piece| scan.push(piece, &mut report));
        scan.finish(&mut report);
        found
    }

    #[test]
    fn case_yo_and_blanks() {
        let text = "Раз\nЁЖИК   в\r\n\tтумане и ежик в тумане. Hello\u{A0}World";
        let found = find("ежик  В Тумане", text.as_bytes(), Enc::Utf8, 7);
        assert_eq!(found, [(2, "ЁЖИК в тумане".into()), (3, "ежик в тумане".into())]);
        assert_eq!(find("HELLO world", text.as_bytes(), Enc::Utf8, 1000), [(3, "Hello World".into())]);
        assert!(find("туман в", text.as_bytes(), Enc::Utf8, 1000).is_empty());
    }

    #[test]
    fn nothing_is_lost_or_doubled_between_blocks() {
        // Matches all over the ends of the blocks, in two encodings.
        for (enc, word) in [(Enc::Utf8, "щука".as_bytes().to_vec()), (Enc::W1251, vec![0xF9, 0xF3, 0xEA, 0xE0])] {
            let mut text = Vec::new();
            let mut wanted = Vec::new();
            for line in 1..=20_000u64 {
                text.extend(std::iter::repeat_n(b'.', (line % 97) as usize));
                if line % 7 == 0 {
                    text.extend_from_slice(&word);
                    wanted.push(line);
                }
                text.push(b'\n');
            }
            for step in [4096, 100_000, usize::MAX] {
                let found = find("щука", &text, enc, step.min(text.len()));
                assert_eq!(found.iter().map(|f| f.0).collect::<Vec<_>>(), wanted);
            }
            // One line, no blanks: the block ends fall anywhere.
            let long: Vec<u8> = (0..300_000).flat_map(|_| word.clone()).collect();
            assert_eq!(find("щука", &long, enc, 65536).len(), 300_000);
        }
    }

    #[test]
    fn snippets_end_at_words() {
        let text = format!("{} needle {}", "alpha beta ".repeat(30), "gamma delta ".repeat(30));
        let query = Query::new("needle").unwrap();
        let mut scan = Scan::new(&query, Enc::Utf8);
        let mut got = None;
        scan.push(text.as_bytes(), &mut |_, make| got = Some(make().text));
        scan.finish(&mut |_, make| got = Some(make().text));
        let got = got.unwrap();
        assert!(got.chars().count() <= SNIPPET, "{got}");
        assert!(got.split(' ').all(|word| ["alpha", "beta", "needle", "gamma", "delta"].contains(&word)), "{got}");
    }
}
