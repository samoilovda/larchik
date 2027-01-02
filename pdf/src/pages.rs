use crate::{Fail, LARGE, Result};
use lopdf::{Dictionary, Document, LoadOptions, Object, ObjectId};
use std::collections::HashSet;
use std::fs::File;
use std::io::{self, Read, Write};

const STREAM: usize = 64 << 20;
pub const TOTAL: usize = 256 << 20;

pub struct Page {
    pub id: ObjectId,
    pub crop: [f64; 4],
    pub turn: i64,
}

impl Page {
    pub fn size(&self) -> (f64, f64) {
        let [x, y, right, top] = self.crop;
        if self.turn % 180 == 0 { (right - x, top - y) } else { (top - y, right - x) }
    }
}

fn rectangle(doc: &Document, value: &Object) -> Result<[f64; 4]> {
    let coords = doc.dereference(value)?.1.as_array()?;
    let mut rect = [0.; 4];
    if coords.len() != 4 {
        return Err(Fail::Pdf);
    }
    for (v, item) in rect.iter_mut().zip(coords) {
        *v = doc.dereference(item)?.1.as_float_f64()?;
        if !v.is_finite() || v.abs() > 1e8 {
            return Err(Fail::Pdf);
        }
    }
    if rect[0] > rect[2] { rect.swap(0, 2); }
    if rect[1] > rect[3] { rect.swap(1, 3); }
    if rect[0] == rect[2] || rect[1] == rect[3] {
        return Err(Fail::Pdf);
    }
    Ok(rect)
}

// Walk down once. Following Parent separately for every leaf can take quadratic time.
pub fn pages(doc: &mut Document) -> Result<Vec<Page>> {
    let root = doc.catalog()?.get(b"Pages")?.as_reference()?;
    let mut stack = vec![(root, None, Dictionary::new())];
    let mut seen = HashSet::new();
    let mut pages = Vec::new();
    while let Some((id, parent, mut attrs)) = stack.pop() {
        if !seen.insert(id) {
            return Err(Fail::Pdf);
        }
        let node = doc.get_dictionary(id)?;
        if node.get(b"Parent").ok().map(Object::as_reference).transpose()? != parent {
            return Err(Fail::Pdf);
        }
        for key in ["Resources", "MediaBox", "CropBox", "Rotate"] {
            if let Ok(value) = node.get(key.as_bytes()) {
                attrs.set(key, value.clone());
            }
        }
        if node.has_type(b"Pages") {
            let kids = node.get_deref(b"Kids", doc)?.as_array()?;
            if kids.len() + seen.len() + stack.len() > 100_000 {
                return Err(LARGE);
            }
            let kids = kids.iter().map(Object::as_reference).collect::<lopdf::Result<Vec<_>>>()?;
            // Share even an inline resource dictionary inherited by thousands of pages.
            if let Ok(Object::Dictionary(_)) = attrs.get(b"Resources") {
                let resources = attrs.remove(b"Resources").ok_or(Fail::Pdf)?;
                attrs.set("Resources", doc.add_object(resources));
            }
            stack.extend(kids.into_iter().rev().map(|kid| (kid, Some(id), attrs.clone())));
            continue;
        }
        if !node.has_type(b"Page") {
            return Err(Fail::Pdf);
        }
        let media = rectangle(doc, attrs.get(b"MediaBox")?)?;
        let crop = match attrs.get(b"CropBox") {
            Ok(value) => rectangle(doc, value)?,
            Err(_) => media,
        };
        let turn = if attrs.has(b"Rotate") { attrs.get_deref(b"Rotate", doc)?.as_i64()?.rem_euclid(360) } else { 0 };
        if turn % 90 != 0 {
            return Err(Fail::Pdf);
        }
        let page = doc.get_dictionary_mut(id)?;
        for (key, value) in attrs {
            page.set(key, value);
        }
        pages.push(Page { id, crop, turn });
    }
    if pages.is_empty() { return Err(Fail::Pdf); }
    Ok(pages)
}

pub fn open(path: &str, left: &mut usize) -> Result<Document> {
    let file = File::open(path)?;
    let len = file.metadata()?.len();
    if len > *left as u64 { return Err(LARGE); }
    let mut bytes = Vec::with_capacity(len as usize);
    file.take(*left as u64 + 1).read_to_end(&mut bytes)?;
    *left = left.checked_sub(bytes.len()).ok_or(LARGE)?;
    // The lenient parser can rebuild a page tree even from half a file.
    if !bytes.windows(5).rev().any(|s| s == b"%%EOF") { return Err(Fail::Pdf); }
    let options = LoadOptions { strict: false, ..LoadOptions::with_max_decompressed_size(STREAM) };
    let doc = Document::load_mem_with_options(&bytes, options)?;
    drop(bytes);
    if doc.trailer.has(b"Encrypt") || doc.was_encrypted() {
        return Err(Fail::Password);
    }
    if doc.max_id > 2_000_000 || doc.objects.len() > 300_000 {
        return Err(LARGE);
    }
    Ok(doc)
}

pub fn load(path: &str, left: &mut usize) -> Result<(Document, Vec<Page>, bool)> {
    let mut doc = open(path, left)?;
    for value in doc.objects.values() {
        let Object::Stream(stream) = value else { continue };
        let size = if stream.dict.has(b"Filter") {
            match stream.decompressed_content_with_limit(STREAM.min(*left)) {
                Ok(data) => data.len(),
                // Opaque images (e.g. JPEG) are copied as is.
                Err(lopdf::Error::Unimplemented(_)) => stream.content.len(),
                Err(error) => return Err(error.into()),
            }
        } else {
            stream.content.len()
        };
        if size > STREAM { return Err(LARGE); }
        // What the stream takes in the file is counted there already.
        *left = left.checked_sub(size.saturating_sub(stream.content.len())).ok_or(LARGE)?;
    }
    let pages = pages(&mut doc)?;
    let signed = prepare(&mut doc)?;
    Ok((doc, pages, signed))
}

fn signature<'a>(doc: &'a Document, mut field: &'a Dictionary) -> Result<bool> {
    let mut seen = HashSet::new();
    loop {
        if field.has(b"FT") {
            return Ok(field.get_deref(b"FT", doc)?.as_name()? == b"Sig");
        }
        let Ok(parent) = field.get(b"Parent") else { return Ok(false) };
        let id = parent.as_reference()?;
        if !seen.insert(id) { return Err(Fail::Pdf); }
        field = doc.get_dictionary(id)?;
    }
}

// Fields and actions may be inline, indirect or shared by several widgets.
fn prepare(doc: &mut Document) -> Result<bool> {
    let base = doc.catalog()?.get_deref(b"URI", doc).and_then(Object::as_dict)
        .and_then(|d| d.get_deref(b"Base", doc)).and_then(Object::as_str)
        .ok().and_then(|s| std::str::from_utf8(s).ok()).map(str::to_owned);
    let mut signed = doc.catalog_mut()?.remove(b"Perms").is_some();
    let ids: Vec<_> = doc.objects.iter().filter_map(|(&id, obj)|
        matches!(obj, Object::Dictionary(_) | Object::Array(_)).then_some(id)).collect();
    for id in ids {
        let mut object = doc.objects.remove(&id).ok_or(Fail::Pdf)?;
        let mut stack = vec![&mut object];
        while let Some(value) = stack.pop() {
            let dict = match value {
                Object::Array(values) => { stack.extend(values); continue; }
                Object::Dictionary(dict) => dict,
                _ => continue,
            };
            signed |= dict.has_type(b"Sig") || dict.get_deref(b"FT", doc).and_then(Object::as_name).is_ok_and(|s| s == b"Sig");
            if dict.has(b"V") && signature(doc, dict)? {
                dict.remove(b"V");
            }
            if let Some(base) = &base
                && dict.get_deref(b"S", doc).and_then(Object::as_name).is_ok_and(|s| s == b"URI")
                && let Ok(bytes) = dict.get_deref(b"URI", doc).and_then(Object::as_str)
                && let Ok(link) = std::str::from_utf8(bytes)
                && let Some(url) = crate::uri::resolve(base, link)
            {
                dict.set("URI", Object::string_literal(url));
            }
            stack.extend(dict.iter_mut().map(|(_, v)| v));
        }
        doc.set_object(id, object);
    }
    Ok(signed)
}

pub fn info(path: &str) -> Result<()> {
    let mut left = TOTAL;
    let (doc, pages, signed) = load(path, &mut left)?;
    let catalog = doc.catalog()?;
    let form = catalog.has(b"AcroForm");
    let outline = catalog.has(b"Outlines");
    let mut files = catalog.has(b"AF") || catalog.get_deref(b"Names", &doc).and_then(Object::as_dict)
        .is_ok_and(|names| names.has(b"EmbeddedFiles"));
    for object in doc.objects.values() {
        if let Ok(dict) = object.as_dict() {
            files |= dict.get(b"Subtype").and_then(Object::as_name).is_ok_and(|s| s == b"FileAttachment");
        } else if let Object::Stream(stream) = object {
            files |= stream.dict.has_type(b"EmbeddedFile");
        }
    }
    let mut out = io::stdout().lock();
    writeln!(out, "I\t{}\t{}\t{}\t{}\t{}", pages.len(), signed as u8, form as u8, outline as u8, files as u8)?;
    for page in pages {
        let (w, h) = page.size();
        let unit = doc.get_dictionary(page.id)?.get_deref(b"UserUnit", &doc).and_then(Object::as_float_f64).unwrap_or(1.);
        if !(0. < unit && unit <= 75000.) { return Err(Fail::Pdf); }
        writeln!(out, "E\t{}\t{}\t{}", w * unit, h * unit, page.turn)?;
    }
    Ok(())
}
