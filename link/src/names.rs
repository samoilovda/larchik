//! A stranger's words made safe: for the screen, and for the names of files.

use std::collections::{HashMap, HashSet};
use unicode_normalization::UnicodeNormalization;

/// A name takes 255 bytes at most, and " (12)" may come after it.
const NAME_BYTES: usize = 200;
/// Deeper folders and longer paths are legal, but most programs cannot open what is there. What is over loses folders from the middle.
const DEPTH: usize = 40;
const PATH_BYTES: usize = 900;

/// Turns text round, hides itself or breaks the line: with these "gpj.exe" is shown as "exe.jpg". The two joiners stay,
/// emoji and Persian need them.
fn hidden(c: char) -> bool {
    c.is_control()
        || matches!(c as u32,
            0xAD | 0x600..=0x605 | 0x61C | 0x6DD | 0x70F | 0x890 | 0x891 | 0x8E2 | 0x180E | 0x200B | 0x200E | 0x200F | 0x2028..=0x202E
            | 0x2060..=0x206F | 0xFEFF | 0xFFF0..=0xFFFB | 0xFFFD..=0xFFFF | 0xE000..=0xF8FF | 0xFDD0..=0xFDEF | 0x110BD | 0x110CD
            | 0x13430..=0x1343F | 0x1BCA0..=0x1BCA3 | 0x1D173..=0x1D17A | 0xE0000..=0xE00FF | 0xE01F0..=0x10FFFF)
}

fn clean(raw: &str) -> String {
    // A hostile text may be megabytes long, and nobody reads past the first lines.
    raw.chars().take(4096).nfc().filter(|c| !hidden(*c)).collect()
}

/// For the screen: one line, no tricks with direction.
pub fn safe_text(raw: &str, most: usize) -> String {
    let text = clean(raw);
    let text = text.trim();
    match text.char_indices().nth(most) {
        Some((end, _)) => format!("{}…", text[..end].trim_end()),
        None => text.to_string(),
    }
}

/// The ending with its dot, when there is one worth keeping.
fn split(name: &str) -> (&str, &str) {
    match name.rfind('.') {
        Some(at) if at > 0 && (2..=21).contains(&(name.len() - at)) => name.split_at(at),
        _ => (name, ""),
    }
}

/// Windows opens a device under these names, whatever the ending.
fn reserved(name: &str) -> bool {
    let stem = name.split('.').next().unwrap_or("").trim_end().to_uppercase();
    if matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$") {
        return true;
    }
    let Some(number) = stem.strip_prefix("COM").or_else(|| stem.strip_prefix("LPT")) else { return false };
    matches!(number, "0" | "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³")
}

/// One part of a path. Empty when nothing is left of it. `shown` is for what lands in the folder of received files itself:
/// it gets no dot in front, so that it is seen there, and a parcel accepted into a home folder brings no `.profile`.
fn safe_part(raw: &str, shown: bool) -> String {
    let name: String = clean(raw).chars().map(|c| if matches!(c, '<' | '>' | ':' | '"' | '|' | '?' | '*' | '/' | '\\') { '_' } else { c }).collect();
    let mut name = name.trim().trim_end_matches(['.', ' ']);
    // Names of our own kind are cleaned up at the start.
    if shown || name.to_lowercase().starts_with(".larchik-") {
        name = name.trim_start_matches(['.', ' ']);
    }
    let (stem, ending) = split(name);
    let mut end = stem.len().min(NAME_BYTES - ending.len());
    while !stem.is_char_boundary(end) {
        end -= 1;
    }
    let name = format!("{}{ending}", stem[..end].trim_end());
    // Cutting may have laid a dot bare.
    let name = name.trim_end_matches(['.', ' ']);
    if reserved(name) { format!("_{name}") } else { name.to_string() }
}

/// A stranger's path made into one that stays in the folder, the parts joined with "/". LocalSend sends the files of a
/// folder as "folder/sub/file" on every system. Older ones on Windows may leave "\" in.
pub fn safe_path(raw: &str) -> Vec<String> {
    let mut from = raw.len().saturating_sub(16 * 1024);
    while !raw.is_char_boundary(from) {
        from += 1;
    }
    let mut raw: Vec<&str> = raw[from..].split(['/', '\\']).filter(|part| !matches!(*part, "" | "." | "..")).collect();
    // "C:" of an absolute path.
    if raw.len() > 1 && raw[0].len() == 2 && raw[0].ends_with(':') {
        raw.remove(0);
    }
    let last = raw.pop().unwrap_or("");
    let mut parts: Vec<String> = Vec::new();
    for part in raw {
        let part = safe_part(part, parts.is_empty());
        if !part.is_empty() {
            parts.push(part);
        }
    }
    let name = safe_part(last, parts.is_empty());
    parts.push(if name.is_empty() { "file".into() } else { name });
    while parts.len() > DEPTH || parts.len() > 2 && parts.iter().map(|part| part.len() + 1).sum::<usize>() > PATH_BYTES {
        parts.remove(parts.len() / 2);
    }
    parts
}

/// The names of one parcel, as they are shown and saved. Equal ones get numbers, also those that differ only in case: phones,
/// Macs and Windows take them for one. Folders that differ only in case are one folder.
pub fn distinct(paths: Vec<Vec<String>>) -> Vec<String> {
    let mut folders: HashMap<String, String> = HashMap::new();
    let mut heads = Vec::with_capacity(paths.len());
    for parts in &paths {
        let mut at = String::new();
        for part in &parts[..parts.len() - 1] {
            let next = format!("{at}{part}");
            at = format!("{}/", folders.entry(next.to_lowercase()).or_insert(next));
        }
        heads.push(at);
    }
    let mut taken: HashSet<String> = HashSet::new();
    let mut numbers: HashMap<String, u32> = HashMap::new();
    let mut free = |path: &str| !folders.contains_key(path) && taken.insert(path.to_string());
    paths
        .iter()
        .zip(heads)
        .map(|(parts, head)| {
            let name = parts.last().map_or("file", String::as_str);
            let whole = format!("{head}{name}");
            let low = whole.to_lowercase();
            if free(&low) {
                return whole;
            }
            let number = numbers.entry(low).or_insert(1);
            loop {
                let path = format!("{head}{}", numbered(name, *number));
                *number += 1;
                if free(&path.to_lowercase()) {
                    return path;
                }
            }
        })
        .collect()
}

/// The name itself for 0, then "a (1).txt".
pub fn numbered(name: &str, number: u32) -> String {
    if number == 0 {
        return name.to_string();
    }
    let (stem, ending) = split(name);
    format!("{stem} ({number}){ending}")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn safe(raw: &str) -> String {
        safe_path(raw).join("/")
    }

    #[test]
    fn names_stay_in_their_folder() {
        for (raw, name) in [
            ("../../etc/passwd", "etc/passwd"), ("..\\..\\a.txt", "a.txt"), ("..", "file"), (".", "file"), ("", "file"), ("/", "file"), ("a/../..", "a"),
            (".hidden", "hidden"), ("...x", "x"), (" . .x", "x"), ("a\0b\nc.txt", "abc.txt"), ("photo\u{202E}gpj.exe", "photogpj.exe"),
            ("\u{2066}x\u{2069}.txt", "x.txt"), ("a\u{FEFF}\u{200B}.txt", "a.txt"), ("con:a|b?.txt", "con_a_b_.txt"), ("x. . .", "x"),
            ("Отчёт за май.pdf", "Отчёт за май.pdf"), ("写真.jpg", "写真.jpg"), ("👩‍🚀.png", "👩‍🚀.png"), ("и\u{306}.txt", "й.txt"),
            ("dir/sub/a.txt", "dir/sub/a.txt"), ("dir\\sub\\a.txt", "dir/sub/a.txt"), ("dir/", "dir"), ("\u{FFFD}.txt", "txt"), ("\u{E0041}a", "a"),
            ("C:\\Users\\a.txt", "Users/a.txt"), ("/abs/a", "abs/a"), ("a/\u{202E}/b", "a/b"), ("a/./..../b", "a/b"), (".ssh/keys", "ssh/keys"),
            ("repo/.gitignore", "repo/.gitignore"), ("repo/.LARCHIK-x", "repo/LARCHIK-x"), (".larchik-link-1", "larchik-link-1"), ("../.. /x", "x"),
        ] {
            assert_eq!(safe(raw), name, "{raw:?}");
        }
    }

    #[test]
    fn names_windows_keeps_for_itself() {
        for (raw, name) in [
            ("con", "_con"), ("CON.txt", "_CON.txt"), ("a/Nul .tar.gz/b", "a/_Nul .tar.gz/b"), ("com1", "_com1"), ("lpt².x", "_lpt².x"),
            ("com10", "com10"), ("common.txt", "common.txt"), ("console", "console"), (".con", "_con"), ("x/aux.", "x/_aux"), ("com", "com"),
        ] {
            assert_eq!(safe(raw), name, "{raw:?}");
        }
    }

    #[test]
    fn long_names_keep_their_ending() {
        for name in ["я".repeat(5000) + ".jpeg", "😀".repeat(300) + ".jpeg", "a".repeat(4000) + ".jpeg"] {
            let safe = safe(&name);
            assert!(safe.len() <= 200 && safe.len() >= 190, "{}", safe.len());
        }
        assert!(safe(&("😀".repeat(300) + ".jpeg")).ends_with("😀.jpeg"));
        assert!(safe(&format!("a.{}", "b".repeat(1000))).len() <= 200);
        assert!(!safe(&format!("{}.{}", "a".repeat(199), "b".repeat(100))).ends_with('.'));
        assert_eq!(safe_text(&"x".repeat(1_000_000), 60).chars().count(), 61);
        assert_eq!(safe_text(" \u{202E}a\nb\u{2028} ", 60), "ab");
        let deep = safe_path(&format!("top/{}end", "d/".repeat(5000)));
        assert!(deep.len() <= 40 && deep.last().unwrap() == "end");
        let long = safe_path(&format!("top/{}/end.txt", vec!["x".repeat(190); 30].join("/")));
        assert!(long.join("/").len() <= 900 && long[0] == "top" && long.last().unwrap() == "end.txt");
    }

    fn all(names: &[&str]) -> Vec<String> {
        distinct(names.iter().map(|name| safe_path(name)).collect())
    }

    #[test]
    fn equal_names_get_numbers() {
        assert_eq!(all(&["a.txt", "A.txt", "a (1).txt", "a.txt", "b", "b"]), ["a.txt", "A (1).txt", "a (1) (1).txt", "a (2).txt", "b", "b (1)"]);
        assert_eq!(all(&vec!["x"; 1000]).into_iter().collect::<HashSet<_>>().len(), 1000);
        assert_eq!(all(&["D/a", "d/A", "d/b", "D"]), ["D/a", "D/A (1)", "D/b", "D (1)"]);
        assert_eq!(all(&["x", "x/y", "X/y/z"]), ["x (1)", "x/y (1)", "x/y/z"]);
    }
}
