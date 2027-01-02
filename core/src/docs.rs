//! The text of documents: office files are ZIPs with XML inside, FB2 and HTML are markup themselves.
//!
//! A paragraph becomes a line, and tags inside it leave nothing behind, so that a word cut into
//! several runs is whole again.

use crate::find::{Query, Scan};
use crate::grep::Sink;
use crate::text::Enc;
use crate::xml::{Token, Xml, attribute, decode};
use std::collections::HashMap;
use std::io::{self, Read, Seek};
use zip::ZipArchive;

/// Shared strings of a spreadsheet are held up to this; cells point into them.
const STRINGS: usize = 48 << 20;
/// A cell, which may point to a string many times over, is searched up to this.
const CELL: usize = 64 << 10;

#[derive(Clone, Copy, PartialEq)]
pub enum Style {
    /// Text is in <t>, paragraphs are <p>.
    Office,
    /// OpenDocument.
    Odf,
    /// FB2 and the chapters of an EPUB.
    Book,
    /// Keeps the lines of the file, so a match has the number of a line in it.
    Html,
}

fn is(name: &[u8], any: &[&str]) -> bool {
    any.iter().any(|tag| name.eq_ignore_ascii_case(tag.as_bytes()))
}

const BOOK_BLOCKS: &[&str] = &["p", "v", "subtitle", "text-author", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6", "div", "blockquote", "br", "title", "empty-line", "book-title"];
const HTML_BLOCKS: &[&str] = &["p", "br", "div", "li", "tr", "td", "th", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "table", "section", "article", "header", "footer", "nav", "blockquote", "pre", "title", "hr", "dt", "dd", "option", "caption"];
/// Their contents are not text anyone reads.
const HIDDEN: &[&str] = &["script", "style", "binary", "instrText", "delText", "rPh"];

/// Goes through the markup and hands over its text in pieces.
pub fn markup(source: impl Read, style: Style, mut out: impl FnMut(&str)) -> io::Result<()> {
    let mut xml = Xml::new(source, style == Style::Html || style == Style::Book);
    let mut text = String::new();
    let mut inside = 0u32;
    let mut hidden = 0u32;
    while let Some(token) = xml.next()? {
        match token {
            Token::Open { name, empty, .. } => {
                if is(name, HIDDEN) {
                    hidden += u32::from(!empty);
                }
                match style {
                    Style::Office if name == b"t" => inside += u32::from(!empty),
                    Style::Office if is(name, &["tab"]) => text.push(' '),
                    Style::Office if is(name, &["br", "cr"]) => text.push(' '),
                    // An empty paragraph counts, as it does for the reader.
                    Style::Office | Style::Odf if empty && is(name, &["p", "h"]) => text.push('\n'),
                    Style::Odf if is(name, &["s", "tab", "line-break"]) => text.push(' '),
                    Style::Book if empty && is(name, BOOK_BLOCKS) => text.push(' '),
                    Style::Html | Style::Book if is(name, HTML_BLOCKS) || is(name, BOOK_BLOCKS) => text.push(' '),
                    _ => {}
                }
            }
            Token::Close(name) => {
                if is(name, HIDDEN) {
                    hidden = hidden.saturating_sub(1);
                }
                match style {
                    Style::Office if name == b"t" => inside = inside.saturating_sub(1),
                    Style::Office if name == b"p" => text.push('\n'),
                    Style::Odf if is(name, &["p", "h"]) => text.push('\n'),
                    Style::Book if is(name, BOOK_BLOCKS) => text.push('\n'),
                    Style::Html if is(name, HTML_BLOCKS) => text.push(' '),
                    _ => {}
                }
            }
            Token::Text { bytes, raw } => {
                if hidden == 0 && (style != Style::Office || inside > 0) {
                    let start = text.len();
                    if raw {
                        text.push_str(&String::from_utf8_lossy(bytes));
                    } else {
                        decode(bytes, &mut text);
                    }
                    // A line is a paragraph here, whatever the markup is broken into.
                    if style != Style::Html && text[start..].contains('\n') {
                        let flat = text[start..].replace('\n', " ");
                        text.truncate(start);
                        text.push_str(&flat);
                    }
                }
            }
        }
        if !text.is_empty() {
            out(&text);
            text.clear();
        }
    }
    if !text.is_empty() {
        out(&text);
    }
    Ok(())
}

/// Searches the text of one piece of markup; `prefix` goes before the line or paragraph number.
pub fn search_markup(source: impl Read, style: Style, query: &Query, prefix: &str, sink: &mut Sink) -> io::Result<()> {
    let mut scan = Scan::new(query, Enc::Utf8);
    let mut report = |line: u64, snippet: &dyn Fn() -> crate::find::Snippet| sink.hit(&format!("{prefix}{line}"), snippet);
    let result = markup(source, style, |text| scan.push(text.as_bytes(), &mut report));
    scan.finish(&mut report);
    result
}

#[derive(Clone, Copy)]
pub enum Document {
    Docx,
    Xlsx,
    Pptx,
    Text,
    Sheet,
    Epub,
}

/// By what is inside: the names of the files lie.
pub fn document<R: Read + Seek>(archive: &mut ZipArchive<R>) -> Option<Document> {
    if archive.index_for_name("word/document.xml").is_some() {
        return Some(Document::Docx);
    }
    if archive.index_for_name("xl/workbook.xml").is_some() {
        return Some(Document::Xlsx);
    }
    if archive.index_for_name("ppt/presentation.xml").is_some() {
        return Some(Document::Pptx);
    }
    let mut kind = Vec::new();
    archive.by_name("mimetype").ok()?.take(100).read_to_end(&mut kind).ok()?;
    if kind.starts_with(b"application/epub+zip") {
        Some(Document::Epub)
    } else if kind.starts_with(b"application/vnd.oasis.opendocument.spreadsheet") {
        Some(Document::Sheet)
    } else if kind.starts_with(b"application/vnd.oasis.opendocument.") {
        Some(Document::Text)
    } else {
        None
    }
}

/// Runs `work` on one file of a document, if it is there, and says what went wrong with it.
fn part<R: Read + Seek>(archive: &mut ZipArchive<R>, name: &str, sink: &mut Sink, work: impl FnOnce(&mut dyn Read, &mut Sink) -> io::Result<()>) {
    let Some(index) = archive.index_for_name(name) else { return };
    match archive.by_index(index) {
        Ok(entry) => {
            let mut entry = sink.limited(entry);
            if let Err(error) = work(&mut entry, sink) {
                sink.fail("damaged", &error.to_string());
            }
        }
        Err(zip::result::ZipError::UnsupportedArchive(what)) if what.contains("Password") => sink.fail("locked", name),
        Err(error) => sink.fail("damaged", &error.to_string()),
    }
}

/// `prefix` and a number at the end of the name: slide7.xml gives 7.
fn numbered(name: &str, prefix: &str) -> Option<u32> {
    name.strip_prefix(prefix)?.strip_suffix(".xml")?.parse().ok()
}

pub fn search<R: Read + Seek>(archive: &mut ZipArchive<R>, kind: Document, query: &Query, sink: &mut Sink) {
    let names: Vec<String> = archive.file_names().filter_map(Result::ok).map(|name| name.into_owned()).collect();
    match kind {
        Document::Docx => {
            let mut parts: Vec<(&str, &str)> = vec![("word/document.xml", "p")];
            for name in &names {
                let Some(short) = name.strip_prefix("word/") else { continue };
                if !name.ends_with(".xml") || short.contains('/') {
                    continue;
                }
                if short.starts_with("header") || short.starts_with("footer") {
                    parts.push((name, "h"));
                } else if short == "footnotes.xml" || short == "endnotes.xml" {
                    parts.push((name, "f"));
                } else if short == "comments.xml" {
                    parts.push((name, "m"));
                }
            }
            parts[1..].sort_unstable();
            for (name, prefix) in parts {
                part(archive, name, sink, |data, sink| search_markup(data, Style::Office, query, prefix, sink));
            }
        }
        Document::Pptx => {
            for (folder, prefix) in [("ppt/slides/slide", "s"), ("ppt/notesSlides/notesSlide", "n")] {
                let mut slides: Vec<(u32, &String)> = names.iter().filter_map(|name| Some((numbered(name, folder)?, name))).collect();
                slides.sort_unstable();
                for (number, name) in slides {
                    // One place for all of a slide.
                    let place = format!("{prefix}{number}");
                    part(archive, name, sink, |data, sink| {
                        let mut scan = Scan::new(query, Enc::Utf8);
                        let mut report = |_, snippet: &dyn Fn() -> crate::find::Snippet| sink.hit(&place, snippet);
                        let result = markup(data, Style::Office, |text| scan.push(text.as_bytes(), &mut report));
                        scan.finish(&mut report);
                        result
                    });
                }
            }
        }
        Document::Text => part(archive, "content.xml", sink, |data, sink| search_markup(data, Style::Odf, query, "p", sink)),
        Document::Epub => {
            let mut scan = Scan::new(query, Enc::Utf8);
            // Chapters in the order of the archive, and one count of paragraphs for all of them.
            for name in &names {
                let lower = name.to_ascii_lowercase();
                if ![".xhtml", ".html", ".htm"].iter().any(|end| lower.ends_with(end)) {
                    continue;
                }
                part(archive, name, sink, |data, sink| {
                    let mut report = |line: u64, snippet: &dyn Fn() -> crate::find::Snippet| sink.hit(&format!("p{line}"), snippet);
                    markup(data, Style::Book, |text| scan.push(text.as_bytes(), &mut report))
                });
            }
            scan.finish(&mut |line, snippet| sink.hit(&format!("p{line}"), snippet));
        }
        Document::Xlsx => xlsx(archive, &names, query, sink),
        Document::Sheet => part(archive, "content.xml", sink, |data, sink| ods(data, query, sink)),
    }
}

/// Sheets in the order of the workbook, with their names.
fn sheets<R: Read + Seek>(archive: &mut ZipArchive<R>, names: &[String], sink: &mut Sink) -> Vec<(String, String)> {
    let mut targets = HashMap::new();
    part(archive, "xl/_rels/workbook.xml.rels", sink, |data, _| {
        let mut xml = Xml::new(data, false);
        while let Some(token) = xml.next()? {
            if let Token::Open { name: b"Relationship", attributes, .. } = token
                && let (Some(id), Some(target)) = (attribute(attributes, "Id"), attribute(attributes, "Target"))
            {
                let path = target.strip_prefix('/').map_or_else(|| format!("xl/{target}"), str::to_owned);
                targets.insert(id, path);
            }
        }
        Ok(())
    });
    let mut sheets = Vec::new();
    part(archive, "xl/workbook.xml", sink, |data, _| {
        let mut xml = Xml::new(data, false);
        while let Some(token) = xml.next()? {
            if let Token::Open { name: b"sheet", attributes, .. } = token
                && let (Some(name), Some(path)) = (attribute(attributes, "name"), attribute(attributes, "r:id").and_then(|id| targets.get(&id)))
                && sheets.len() < 10_000
            {
                sheets.push((name, path.clone()));
            }
        }
        Ok(())
    });
    if sheets.is_empty() {
        let mut found: Vec<(u32, &String)> = names.iter().filter_map(|name| Some((numbered(name, "xl/worksheets/sheet")?, name))).collect();
        found.sort_unstable();
        sheets = found.into_iter().map(|(number, name)| (format!("Sheet{number}"), name.clone())).collect();
    }
    sheets
}

fn push_cell(cell: &mut String, text: &str) {
    let mut end = text.len().min(CELL.saturating_sub(cell.len()));
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    cell.push_str(&text[..end]);
}

/// Searches one cell.
fn cell(query: &Query, place: &str, text: &str, sink: &mut Sink) {
    let mut scan = Scan::new(query, Enc::Utf8);
    let mut report = |_, snippet: &dyn Fn() -> crate::find::Snippet| sink.hit(place, snippet);
    scan.push(text.as_bytes(), &mut report);
    scan.finish(&mut report);
}

fn xlsx<R: Read + Seek>(archive: &mut ZipArchive<R>, names: &[String], query: &Query, sink: &mut Sink) {
    let mut strings: Vec<Box<str>> = Vec::new();
    part(archive, "xl/sharedStrings.xml", sink, |data, sink| {
        let mut xml = Xml::new(data, false);
        let (mut text, mut piece) = (String::new(), String::new());
        let (mut inside, mut phonetic, mut held) = (false, false, 0);
        while let Some(token) = xml.next()? {
            match token {
                Token::Open { name: b"t", empty, .. } => inside = !empty && !phonetic,
                Token::Open { name: b"rPh", empty, .. } => phonetic = !empty,
                Token::Close(b"rPh") => phonetic = false,
                Token::Close(b"t") => inside = false,
                Token::Text { bytes, .. } if inside => {
                    piece.clear();
                    decode(bytes, &mut piece);
                    push_cell(&mut text, &piece);
                }
                Token::Close(b"si") | Token::Open { name: b"si", empty: true, .. } => {
                    held += text.len() + 24;
                    if held < STRINGS {
                        strings.push(text.as_str().into());
                    } else {
                        // Still searched, but no cell can be told.
                        cell(query, "c?", &text, sink);
                    }
                    text.clear();
                }
                _ => {}
            }
        }
        Ok(())
    });
    for (sheet, path) in sheets(archive, names, sink) {
        part(archive, &path, sink, |data, sink| {
            let mut xml = Xml::new(data, false);
            let (mut value, mut piece, mut reference) = (String::new(), String::new(), String::new());
            let (mut inside, mut shared) = (false, false);
            while let Some(token) = xml.next()? {
                match token {
                    Token::Open { name: b"c", attributes, .. } => {
                        reference = attribute(attributes, "r").unwrap_or_default();
                        reference.truncate(reference.floor_char_boundary(16));
                        shared = attribute(attributes, "t").is_some_and(|t| t == "s");
                        value.clear();
                    }
                    // A formula, <f>, is not what the cell shows.
                    Token::Open { name: b"v" | b"t", empty, .. } => inside = !empty,
                    Token::Close(b"v" | b"t") => inside = false,
                    Token::Text { bytes, .. } if inside => {
                        piece.clear();
                        decode(bytes, &mut piece);
                        push_cell(&mut value, &piece);
                    }
                    Token::Close(b"c") => {
                        let text = if shared { value.trim().parse().ok().and_then(|at: usize| strings.get(at)).map_or("", |s| s) } else { &value };
                        if !text.is_empty() {
                            cell(query, &format!("c{sheet}!{reference}"), text, sink);
                        }
                        value.clear();
                    }
                    _ => {}
                }
            }
            Ok(())
        });
    }
}

/// B for 1, AA for 26.
fn column(mut number: u64) -> String {
    let mut letters = Vec::new();
    loop {
        letters.push(b'A' + (number % 26) as u8);
        number /= 26;
        if number == 0 {
            break;
        }
        number -= 1;
    }
    letters.iter().rev().map(|&b| b as char).collect()
}

fn ods(data: &mut dyn Read, query: &Query, sink: &mut Sink) -> io::Result<()> {
    let mut xml = Xml::new(data, false);
    let (mut sheet, mut value, mut piece) = (String::new(), String::new(), String::new());
    let (mut row, mut col, mut rows, mut cols) = (0u64, 0u64, 1u64, 1u64);
    let mut inside = false;
    let repeat = |attributes: &[u8], name| attribute(attributes, name).and_then(|n| n.parse().ok()).unwrap_or(1u64).clamp(1, 1 << 30);
    while let Some(token) = xml.next()? {
        match token {
            Token::Open { name: b"table", attributes, .. } => {
                sheet = attribute(attributes, "name").unwrap_or_default();
                sheet.truncate(sheet.floor_char_boundary(200));
                row = 0;
            }
            Token::Open { name: b"table-row", attributes, empty } => {
                rows = repeat(attributes, "number-rows-repeated");
                col = 0;
                if empty {
                    row = row.saturating_add(rows);
                }
            }
            Token::Close(b"table-row") => row = row.saturating_add(rows),
            Token::Open { name: b"table-cell" | b"covered-table-cell", attributes, empty } => {
                cols = repeat(attributes, "number-columns-repeated");
                value.clear();
                if empty {
                    col = col.saturating_add(cols);
                } else {
                    inside = true;
                }
            }
            Token::Close(b"table-cell" | b"covered-table-cell") => {
                if !value.trim().is_empty() {
                    cell(query, &format!("c{sheet}!{}{}", column(col), row + 1), &value, sink);
                }
                value.clear();
                inside = false;
                col = col.saturating_add(cols);
            }
            Token::Open { name: b"s" | b"tab" | b"line-break", .. } | Token::Close(b"p") if inside => push_cell(&mut value, " "),
            Token::Text { bytes, .. } if inside => {
                piece.clear();
                decode(bytes, &mut piece);
                push_cell(&mut value, &piece);
            }
            _ => {}
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn text(source: &str, style: Style) -> String {
        let mut out = String::new();
        markup(source.as_bytes(), style, |piece| out.push_str(piece)).unwrap();
        out
    }

    #[test]
    fn runs_join_and_paragraphs_part() {
        let docx = "<w:body><w:p><w:r><w:t>Сло</w:t></w:r><w:r><w:rPr/><w:t xml:space=\"preserve\">во </w:t></w:r><w:r><w:instrText>PAGE</w:instrText><w:t>два</w:t></w:r></w:p><w:p/><w:p><w:r><w:t>три</w:t></w:r></w:p></w:body>";
        assert_eq!(text(docx, Style::Office), "Слово два\n\nтри\n");
        assert_eq!(text("<p>Сло<emphasis>во</emphasis>\nдва</p><binary>AAAA</binary><v>стих</v>", Style::Book).trim(), "Слово два\n стих");
        assert_eq!(text("<p>a<b>b</b></p>\n<style>p {}</style><td>c</td>", Style::Html), " ab \n c ");
    }

    #[test]
    fn columns() {
        assert_eq!([column(0), column(25), column(26), column(701), column(702)], ["A", "Z", "AA", "ZZ", "AAA"]);
    }
}
