//! What the program and the app say to each other: lines of tab-separated fields.
//!
//! `E index kind size packed modified encrypted crc method charset name` - an entry. Kind is f, d or l
//! (a link), modified is Unix time. Packed, modified, crc and method are empty where the archive does
//! not tell, and packed also where files are packed together. Charset is u when the archive says what the name is written in,
//! r when it does not: every byte but plain ASCII is then the character U+2800 + byte.
//! ZIP adds `V version` and `K key` after each entry for revise. `B index` identifies a bad output entry.
//! `P percent bytes total` - bytes of files read or written so far. Total is empty where the program
//! does not know it: a tar.gz tells only how much of the archive is behind.
//! `L name` - a link left out, `X text` - a problem.
//!
//! Exit codes: 0 done, 1 done but for the problems listed, 2 the password is missing or wrong,
//! 3 not an archive this program reads, 4 failed, 5 to 12 see revise.rs, 20 to 26 see safe/mod.rs.

use std::io::{self, Read, Write};

#[derive(Debug)]
pub enum Fail {
    Password,
    /// Another program may read it.
    Foreign(String),
    Broken(String),
    Revision(u8, &'static str),
    /// Codes from 20 up, see safe/mod.rs.
    #[cfg_attr(not(feature = "safe"), allow(dead_code))]
    Safe(u8, String),
}

impl Fail {
    pub fn code(&self) -> u8 {
        match self {
            Fail::Password => 2,
            Fail::Foreign(_) => 3,
            Fail::Broken(_) => 4,
            Fail::Revision(code, _) | Fail::Safe(code, _) => *code,
        }
    }

    pub fn text(&self) -> Option<&str> {
        match self {
            Fail::Password => None,
            Fail::Revision(_, text) => Some(text),
            Fail::Foreign(text) | Fail::Broken(text) | Fail::Safe(_, text) => Some(text),
        }
    }
}

impl From<io::Error> for Fail {
    fn from(error: io::Error) -> Self {
        Fail::Broken(error.to_string())
    }
}

pub struct Input {
    pub password: String,
    pub lines: Vec<String>,
}

impl Input {
    /// `protect` has no password: its first line is a file like the rest.
    pub fn read(revise: bool, password: bool) -> Result<Self, Fail> {
        let mut text = String::new();
        io::stdin().read_to_string(&mut text)?;
        let mut lines = text.lines();
        let password = if password { unescape(lines.next().unwrap_or("")) } else { String::new() };
        // In revise even the middle field can contain a tab. Split before unescaping it.
        let lines = lines.map(|line| if revise { line.to_owned() } else { unescape(line) }).collect();
        Ok(Self { password, lines })
    }
}

pub fn unescape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars();
    while let Some(c) = chars.next() {
        out.push(match c {
            '\\' => match chars.next() {
                Some('n') => '\n',
                Some('r') => '\r',
                Some('t') => '\t',
                Some(other) => other,
                None => '\\',
            },
            c => c,
        });
    }
    out
}

pub fn escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c => out.push(c),
        }
    }
    out
}

pub fn say(line: std::fmt::Arguments) {
    // The app went away: there is nobody to work for.
    if io::stdout().write_fmt(format_args!("{line}\n")).is_err() {
        std::process::exit(4);
    }
}

pub enum Name<'a> {
    Declared(&'a str),
    Raw(&'a [u8]),
}

impl Name<'_> {
    pub fn text(&self) -> String {
        match self {
            Name::Declared(name) => name.to_string(),
            Name::Raw(bytes) => bytes
                .iter()
                .map(|&b| match b {
                    b'\\' => char::from_u32(0x2800 + b as u32).unwrap(),
                    0x20..=0x7E => b as char,
                    _ => char::from_u32(0x2800 + b as u32).unwrap(),
                })
                .collect(),
        }
    }
}

#[derive(Clone, Copy, PartialEq)]
pub enum Kind {
    File,
    Folder,
    Link,
}

pub struct Listed<'a> {
    pub index: usize,
    pub kind: Kind,
    pub size: u64,
    pub packed: Option<u64>,
    pub modified: Option<i64>,
    pub encrypted: bool,
    pub crc: Option<u32>,
    pub method: &'a str,
    pub name: Name<'a>,
}

impl Listed<'_> {
    pub fn print(&self) {
        let kind = match self.kind {
            Kind::File => 'f',
            Kind::Folder => 'd',
            Kind::Link => 'l',
        };
        let packed = self.packed.map(|size| size.to_string()).unwrap_or_default();
        let modified = self.modified.map(|t| t.to_string()).unwrap_or_default();
        let crc = self.crc.map(|crc| format!("{crc:08X}")).unwrap_or_default();
        let charset = if matches!(self.name, Name::Declared(_)) { 'u' } else { 'r' };
        let name = escape(&self.name.text());
        say(format_args!(
            "E\t{}\t{kind}\t{}\t{packed}\t{modified}\t{}\t{crc}\t{}\t{charset}\t{name}",
            self.index, self.size, self.encrypted as u8, self.method
        ));
    }
}

pub fn problem(text: &str) {
    say(format_args!("X\t{}", escape(text)));
}

pub fn link(name: &str) {
    say(format_args!("L\t{}", escape(name)));
}

/// More of a file than this never passes without a word.
const STRIDE: u64 = 16 << 20;

/// Reports whole percents, each once unless the files say more than the percents do.
#[derive(Default)]
pub struct Progress {
    pub total: u64,
    done: u64,
    shown: u64,
    files: u64,
}

impl Progress {
    pub fn new(total: u64) -> Self {
        Self { total, ..Self::default() }
    }

    pub fn add(&mut self, bytes: u64) {
        let done = self.done + bytes;
        self.step(done, done, Some(self.total));
    }

    /// For when the work is measured by one thing and the files are another.
    pub fn at(&mut self, done: u64, files: u64) {
        self.step(done, files, None);
    }

    /// The archive is read a little ahead of the files, and a small one all at once.
    pub fn end(&mut self, files: u64) {
        self.files = 0;
        self.shown = 0;
        self.at(self.total, files);
    }

    fn step(&mut self, done: u64, files: u64, total: Option<u64>) {
        self.done = done;
        let percent = (done as u128 * 100 / self.total.max(1) as u128).min(100) as u64;
        if percent > self.shown || files >= self.files + STRIDE {
            self.shown = percent;
            self.files = files;
            let total = total.map(|total| total.to_string()).unwrap_or_default();
            say(format_args!("P\t{percent}\t{files}\t{total}"));
        }
    }
}

/// Decoders may take this much for a dictionary: past it Android kills the app instead.
pub fn memory_limit_kb() -> usize {
    available_memory_kb().map_or(1 << 20, |kb| kb / 4 * 3)
}

pub fn available_memory_kb() -> Option<usize> {
    let info = std::fs::read_to_string("/proc/meminfo").ok()?;
    let line = info.lines().find(|line| line.starts_with("MemAvailable:"))?;
    line.split_whitespace().nth(1)?.parse().ok()
}
