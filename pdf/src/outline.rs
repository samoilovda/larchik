use crate::{Fail, LARGE, Result, build, escape, pages};
use lopdf::{Dictionary, Document, Object, ObjectId, decode_text_string};
use std::collections::{HashMap, HashSet};
use std::io::{self, Write};

const MOST: usize = 20_000;

/// The page an entry leads to, and how far down it, as a fraction of the height on the screen.
fn target(doc: &Document, item: &Dictionary, names: &build::Names, pages: &[pages::Page], numbers: &HashMap<ObjectId, usize>) -> Option<(usize, f64)> {
    let mut dest = match item.get(b"Dest") {
        Ok(dest) => dest,
        Err(_) => {
            let action = item.get_deref(b"A", doc).and_then(Object::as_dict).ok()?;
            if action.get_deref(b"S", doc).and_then(Object::as_name).ok()? != b"GoTo" { return None; }
            action.get(b"D").ok()?
        }
    };
    for _ in 0..16 {
        dest = match doc.dereference(dest).ok()?.1 {
            Object::Array(array) => {
                let number = match array.first()? {
                    Object::Reference(id) => *numbers.get(id)?,
                    Object::Integer(n) => usize::try_from(*n).ok().filter(|n| *n < pages.len())?,
                    _ => return None,
                };
                let page = &pages[number];
                let kind = array.get(1).and_then(|k| k.as_name().ok()).unwrap_or_default();
                let top = match kind {
                    b"XYZ" => array.get(3),
                    b"FitH" | b"FitBH" => array.get(2),
                    b"FitR" => array.get(5),
                    _ => None,
                }.and_then(|v| doc.dereference(v).ok()).and_then(|v| v.1.as_float_f64().ok());
                let down = match top {
                    Some(top) if page.turn == 0 && top.is_finite() => ((page.crop[3] - top) / (page.crop[3] - page.crop[1])).clamp(0., 1.),
                    _ => 0.,
                };
                return Some((number + 1, down));
            }
            Object::Name(key) | Object::String(key, _) => names.get(key)?,
            Object::Dictionary(dict) => dict.get(b"D").ok()?,
            _ => return None,
        };
    }
    None
}

/// An outline that is damaged further on still serves with what was read before.
pub fn print(path: &str) -> Result<()> {
    let mut left = pages::TOTAL;
    let mut doc = pages::open(path, &mut left)?;
    let pages = pages::pages(&mut doc)?;
    let numbers: HashMap<_, _> = pages.iter().enumerate().map(|(i, page)| (page.id, i)).collect();
    let names = build::names(&doc).unwrap_or_default();
    let mut out = io::BufWriter::new(io::stdout().lock());
    let first = doc.catalog()?.get_deref(b"Outlines", &doc).and_then(Object::as_dict)
        .and_then(|root| root.get(b"First")).and_then(Object::as_reference);
    let mut stack: Vec<(ObjectId, usize)> = first.into_iter().map(|id| (id, 0)).collect();
    let mut seen = HashSet::new();
    while let Some((id, depth)) = stack.pop() {
        if !seen.insert(id) { continue; }
        if seen.len() > MOST { return Err(LARGE); }
        let Ok(item) = doc.get_dictionary(id) else { continue };
        if let Ok(next) = item.get(b"Next").and_then(Object::as_reference) { stack.push((next, depth)); }
        if let Ok(kid) = item.get(b"First").and_then(Object::as_reference) { stack.push((kid, depth + 1)); }
        let title = item.get_deref(b"Title", &doc).and_then(decode_text_string).unwrap_or_default();
        let title: String = title.split_whitespace().collect::<Vec<_>>().join(" ").chars().filter(|c| !c.is_control()).take(300).collect();
        // A heading without a place still says what the entries below it belong to.
        let (page, down) = target(&doc, item, &names, &pages, &numbers).unwrap_or((0, 0.));
        writeln!(out, "O\t{depth}\t{page}\t{down:.4}\t{}", escape(&title))?;
    }
    out.flush().map_err(Fail::Io)
}
