//! Splits XML and HTML into tags and text, as they come. Nothing is checked: a broken document gives
//! what can be read of it. No piece is longer than the buffer, whatever the document is like.

use std::io::{self, Read};

const SIZE: usize = 64 << 10;

pub enum Token<'a> {
    /// `empty` for <a/>. The name has no namespace prefix.
    Open { name: &'a [u8], attributes: &'a [u8], empty: bool },
    Close(&'a [u8]),
    /// With entities still in it, unless it comes from CDATA.
    Text { bytes: &'a [u8], raw: bool },
}

#[derive(Clone, Copy)]
enum Inside {
    Nothing,
    Comment,
    Cdata,
    /// A tag too long to hold.
    Tag,
}

pub struct Xml<R> {
    source: R,
    buffer: Vec<u8>,
    at: usize,
    filled: usize,
    ended: bool,
    inside: Inside,
    /// HTML scripts and styles are not markup until their own closing tag.
    html: bool,
    script: Option<&'static [u8]>,
}

fn local(name: &[u8]) -> &[u8] {
    name.iter().rposition(|&b| b == b':').map_or(name, |colon| &name[colon + 1..])
}

fn position(bytes: &[u8], what: &[u8]) -> Option<usize> {
    memchr::memmem::find(bytes, what)
}

/// Where a tag ends: a `>` that is not inside quotes.
fn tag_end(bytes: &[u8]) -> Option<usize> {
    let mut quote = None;
    let mut before = 0;
    for (at, &b) in bytes.iter().enumerate() {
        match quote {
            Some(q) if b == q => quote = None,
            Some(_) => {}
            // A quote opens only after `=`: HTML has stray ones.
            None if (b == b'"' || b == b'\'') && before == b'=' => quote = Some(b),
            None if b == b'>' => return Some(at),
            None => {}
        }
        if !b.is_ascii_whitespace() {
            before = b;
        }
    }
    None
}

impl<R: Read> Xml<R> {
    pub fn new(source: R, html: bool) -> Self {
        Self { source, buffer: vec![0; SIZE], at: 0, filled: 0, ended: false, inside: Inside::Nothing, html, script: None }
    }

    fn more(&mut self) -> io::Result<()> {
        self.buffer.copy_within(self.at..self.filled, 0);
        self.filled -= self.at;
        self.at = 0;
        let count = crate::text::read_full(&mut self.source, &mut self.buffer[self.filled..])?;
        self.filled += count;
        self.ended = self.filled < self.buffer.len();
        Ok(())
    }

    pub fn next(&mut self) -> io::Result<Option<Token<'_>>> {
        enum Found {
            Open(usize, usize, usize, usize, bool),
            Close(usize, usize),
            Text(usize, usize, bool),
        }
        let found = loop {
            // Half the buffer is more than any tag worth reading.
            if self.filled - self.at < SIZE / 2 && !self.ended {
                self.more()?;
            }
            let start = self.at;
            let rest = &self.buffer[start..self.filled];
            if rest.is_empty() {
                return Ok(None);
            }
            match self.inside {
                Inside::Comment | Inside::Cdata => {
                    let cdata = matches!(self.inside, Inside::Cdata);
                    let mark: &[u8] = if cdata { b"]]>" } else { b"-->" };
                    let (text, skip) = match position(rest, mark) {
                        Some(end) => {
                            self.inside = Inside::Nothing;
                            (end, end + 3)
                        }
                        None if self.ended => (rest.len(), rest.len()),
                        None => {
                            let end = whole(rest, rest.len().saturating_sub(2));
                            (end, end)
                        }
                    };
                    self.at += skip;
                    if cdata && text > 0 {
                        break Found::Text(start, start + text, true);
                    }
                    continue;
                }
                Inside::Tag => {
                    match memchr::memchr(b'>', rest) {
                        Some(end) => {
                            self.inside = Inside::Nothing;
                            self.at += end + 1;
                        }
                        None => self.at = self.filled,
                    }
                    continue;
                }
                Inside::Nothing => {}
            }
            if let Some(script) = self.script {
                match rest.windows(script.len()).position(|w| w.eq_ignore_ascii_case(script)) {
                    Some(end) => {
                        self.script = None;
                        self.at += end;
                    }
                    None if self.ended => self.at = self.filled,
                    None => self.at = self.filled - script.len().min(rest.len()),
                }
                continue;
            }
            if rest[0] == b'<' && rest.get(1).is_none_or(|&b| b.is_ascii_alphabetic() || b >= 0x80 || b"!?/_".contains(&b)) {
                if rest.starts_with(b"<!--") {
                    self.inside = Inside::Comment;
                    self.at += 4;
                    continue;
                }
                if rest.starts_with(b"<![CDATA[") {
                    self.inside = Inside::Cdata;
                    self.at += 9;
                    continue;
                }
                let Some(end) = tag_end(rest) else {
                    self.inside = Inside::Tag;
                    self.at = self.filled;
                    continue;
                };
                self.at += end + 1;
                let body = &rest[1..end];
                if body.starts_with(b"!") || body.starts_with(b"?") {
                    continue;
                }
                let close = body.starts_with(b"/");
                let skip = usize::from(close);
                let length = body[skip..].iter().position(|&b| b.is_ascii_whitespace() || b == b'/').unwrap_or(body.len() - skip);
                let name = &body[skip..skip + length];
                let short = local(name);
                let name_start = start + 1 + skip + (name.len() - short.len());
                let name_end = start + 1 + skip + length;
                if close {
                    break Found::Close(name_start, name_end);
                }
                let empty = body.ends_with(b"/");
                if self.html && !empty {
                    self.script = [&b"</script"[..], b"</style"].into_iter().find(|close| close[2..].eq_ignore_ascii_case(name));
                }
                break Found::Open(name_start, name_end, name_end, start + end - usize::from(empty && end > 1 + length), empty);
            }
            let end = match memchr::memchr(b'<', &rest[1..]) {
                Some(end) => end + 1,
                None if self.ended => rest.len(),
                // Not in the middle of an entity or of a character.
                None => {
                    let amp = rest[rest.len().saturating_sub(32)..].iter().rposition(|&b| b == b'&');
                    let end = amp.map_or(rest.len(), |at| rest.len().saturating_sub(32) + at);
                    whole(rest, end)
                }
            };
            self.at += end;
            break Found::Text(start, start + end, false);
        };
        let buffer = &self.buffer;
        Ok(Some(match found {
            Found::Open(a, b, c, d, empty) => Token::Open { name: &buffer[a..b], attributes: &buffer[c..d.max(c)], empty },
            Found::Close(a, b) => Token::Close(&buffer[a..b]),
            Found::Text(a, b, raw) => Token::Text { bytes: &buffer[a..b], raw },
        }))
    }
}

/// `end`, moved back to where a UTF-8 character begins.
fn whole(bytes: &[u8], mut end: usize) -> usize {
    let least = end.saturating_sub(3);
    while end > least && end < bytes.len() && bytes[end] & 0xC0 == 0x80 {
        end -= 1;
    }
    end.max(1).min(bytes.len())
}

/// The value of an attribute, by its name without a prefix or with the one given.
pub fn attribute(mut attributes: &[u8], name: &str) -> Option<String> {
    loop {
        let equals = memchr::memchr(b'=', attributes)?;
        let key = attributes[..equals].trim_ascii();
        let value = attributes[equals + 1..].trim_ascii_start();
        let (&quote, value) = value.split_first()?;
        let end = memchr::memchr(quote, value)?;
        let full = key.rsplit(|b| b.is_ascii_whitespace()).next().unwrap_or(key);
        if full == name.as_bytes() || !name.contains(':') && local(full) == name.as_bytes() {
            let mut text = String::new();
            decode(&value[..end], &mut text);
            return Some(text);
        }
        attributes = &value[end + 1..];
    }
}

/// Appends text with its entities turned into characters.
pub fn decode(mut bytes: &[u8], out: &mut String) {
    let mut append = |bytes: &[u8]| {
        for chunk in bytes.utf8_chunks() {
            out.push_str(chunk.valid());
            if !chunk.invalid().is_empty() {
                out.push('\u{FFFD}');
            }
        }
    };
    while let Some(amp) = memchr::memchr(b'&', bytes) {
        append(&bytes[..amp]);
        bytes = &bytes[amp..];
        let found = memchr::memchr(b';', &bytes[..bytes.len().min(32)]).and_then(|end| Some((entity(&bytes[1..end])?, end)));
        match found {
            Some((c, end)) => {
                append(c.encode_utf8(&mut [0; 4]).as_bytes());
                bytes = &bytes[end + 1..];
            }
            None => {
                append(b"&");
                bytes = &bytes[1..];
            }
        }
    }
    append(bytes);
}

fn entity(name: &[u8]) -> Option<char> {
    if let Some(number) = name.strip_prefix(b"#") {
        let (digits, base) = match number.strip_prefix(b"x").or_else(|| number.strip_prefix(b"X")) {
            Some(digits) => (digits, 16),
            None => (number, 10),
        };
        return char::from_u32(u32::from_str_radix(std::str::from_utf8(digits).ok()?, base).ok()?);
    }
    Some(match name {
        b"amp" => '&',
        b"lt" => '<',
        b"gt" => '>',
        b"quot" => '"',
        b"apos" => '\'',
        b"nbsp" => '\u{A0}',
        b"shy" => '\u{AD}',
        b"laquo" => '«',
        b"raquo" => '»',
        b"mdash" => '—',
        b"ndash" => '–',
        b"hellip" => '…',
        b"lsquo" => '‘',
        b"rsquo" => '’',
        b"ldquo" => '“',
        b"rdquo" => '”',
        b"bdquo" => '„',
        b"copy" => '©',
        b"reg" => '®',
        b"trade" => '™',
        b"deg" => '°',
        b"times" => '×',
        b"euro" => '€',
        b"bull" => '•',
        b"middot" => '·',
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn text(source: &[u8], html: bool) -> String {
        let mut xml = Xml::new(source, html);
        let mut out = String::new();
        while let Some(token) = xml.next().unwrap() {
            match token {
                Token::Text { bytes, raw: false } => decode(bytes, &mut out),
                Token::Text { bytes, raw: true } => out.push_str(&String::from_utf8_lossy(bytes)),
                Token::Open { name, attributes, .. } => {
                    out.push_str(&format!("[{}", String::from_utf8_lossy(name)));
                    if let Some(id) = attribute(attributes, "id") {
                        out.push_str(&format!(" {id}"));
                    }
                    out.push(']');
                }
                Token::Close(name) => out.push_str(&format!("[/{}]", String::from_utf8_lossy(name))),
            }
        }
        out
    }

    #[test]
    fn tags_entities_and_the_rest() {
        let source = br#"<?xml version="1.0"?><!DOCTYPE a><w:p w:id='1 > 0'>A &amp;&#x44F;&#33;<!-- <no> --><![CDATA[<b>&amp;]]><br/> 1 < 2</w:p>"#;
        assert_eq!(text(source, false), "[p 1 > 0]A &я!<b>&amp;[br] 1 < 2[/p]");
        assert_eq!(text(b"<script>if (a</b) {}</SCRIPT>x &unknown; &", true), "[script][/SCRIPT]x &unknown; &");
    }

    #[test]
    fn long_pieces_are_cut_and_nothing_is_lost() {
        let body = "ж&amp;".repeat(100_000);
        let source = format!("<a>{body}</a><!--{body}--><![CDATA[{}]]><b x='{body}'>end", "ы".repeat(200_000));
        let out = text(source.as_bytes(), false);
        assert_eq!(out.matches('ж').count(), 100_000);
        assert_eq!(out.matches('&').count(), 100_000);
        assert_eq!(out.matches('ы').count(), 200_000);
        assert!(!out.contains('\u{FFFD}'));
        assert!(out.ends_with("end"));
    }

    #[test]
    fn broken_input_does_not_stop_it() {
        for source in [&b"<"[..], b"<a", b"</", b"<!--x", b"<![CDATA[y", b"<a b=\"", b"<a/>", b"</>", b"<:/>", b"&#99999999999;"] {
            text(source, true);
        }
    }
}
