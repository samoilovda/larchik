use crate::{Fail, LARGE, REQUEST, Result, number, pages, progress, unescape};
use flate2::{Compression, write::ZlibEncoder};
use lopdf::{Dictionary, Document, Object, ObjectId, Stream, dictionary};
use std::collections::{BTreeMap, HashMap};
use std::fs::File;
use std::io::{BufRead, BufReader, Read, Write};

fn image(doc: &mut Document, path: &str, left: &mut usize) -> Result<ObjectId> {
    let mut file = BufReader::new(File::open(path)?);
    let mut header = String::new();
    file.by_ref().take(64).read_line(&mut header)?;
    let parts: Vec<_> = header.strip_suffix('\n').ok_or(REQUEST)?.split(' ').collect();
    let ["RGBA", w, h] = parts[..] else { return Err(REQUEST) };
    let (w, h) = (number::<usize>(w)?, number::<usize>(h)?);
    if !(1..=16384).contains(&w) || !(1..=16384).contains(&h) || w * h > 16 << 20 {
        return Err(LARGE);
    }
    *left = left.checked_sub(w * h * 4).ok_or(LARGE)?;
    let mut rgb = ZlibEncoder::new(Vec::new(), Compression::default());
    let mut alpha = ZlibEncoder::new(Vec::new(), Compression::default());
    let mut row = vec![0; w * 4];
    let mut mask = vec![0; w];
    for _ in 0..h {
        file.read_exact(&mut row)?;
        for (i, a) in mask.iter_mut().enumerate() {
            *a = row[i * 4 + 3];
            row.copy_within(i * 4..i * 4 + 3, i * 3);
        }
        rgb.write_all(&row[..w * 3])?;
        alpha.write_all(&mask)?;
    }
    if !file.fill_buf()?.is_empty() { return Err(REQUEST); }
    let mut dict = dictionary! {
        "Type" => "XObject", "Subtype" => "Image", "Width" => w as i64, "Height" => h as i64,
        "BitsPerComponent" => 8, "Filter" => "FlateDecode", "ColorSpace" => "DeviceGray"
    };
    let mask = doc.add_object(Stream::new(dict.clone(), alpha.finish()?));
    dict.set("ColorSpace", "DeviceRGB");
    dict.set("SMask", mask);
    Ok(doc.add_object(Stream::new(dict, rgb.finish()?)))
}

fn matrix(page: &pages::Page, rect: [f64; 4]) -> [f64; 6] {
    let [left, bottom, right, top] = page.crop;
    let (width, height) = page.size();
    let [x, y, w, h] = rect;
    let (x, y, w, h) = (x * width, y * height, w * width, h * height);
    // The image's origin is its lower left. Undo the viewer's clockwise page rotation.
    match page.turn {
        90 => [0., w, -h, 0., left + y + h, bottom + x],
        180 => [-w, 0., 0., -h, right - x, bottom + y + h],
        270 => [0., -w, h, 0., right - y - h, top - x],
        _ => [w, 0., 0., h, left + x, top - y - h],
    }
}

fn local(doc: &Document, dict: &Dictionary, key: &[u8]) -> Result<Dictionary> {
    if !dict.has(key) { return Ok(Dictionary::new()); }
    Ok(dict.get_deref(key, doc)?.as_dict()?.clone())
}

pub fn stamp(source: &str, input: &str) -> Result<Document> {
    let mut left = pages::TOTAL;
    let (mut doc, pages, _) = pages::load(source, &mut left)?;
    let mut groups = BTreeMap::<usize, Vec<_>>::new();
    let total = input.lines().count();
    for line in input.lines() {
        let parts: Vec<_> = line.split('\t').collect();
        let [page, x, y, w, h, file] = parts[..] else { return Err(REQUEST) };
        let rect: [f64; 4] = [number(x)?, number(y)?, number(w)?, number(h)?];
        let [x, y, w, h] = rect;
        if !(x >= 0. && y >= 0. && w > 0. && h > 0. && x + w <= 1.000001 && y + h <= 1.000001) {
            return Err(REQUEST);
        }
        groups.entry(number(page)?).or_default().push((rect, unescape(file)));
    }
    let mut images = HashMap::new();
    let mut done = 0;
    let start = doc.add_object(Stream::new(dictionary! {}, b"q\n".to_vec()));
    for (index, stamps) in groups {
        let page = pages.get(index.wrapping_sub(1)).ok_or(REQUEST)?;
        let data = doc.get_dictionary(page.id)?;
        let mut resources = local(&doc, data, b"Resources")?;
        let mut objects = local(&doc, &resources, b"XObject")?;
        let mut contents = vec![Object::Reference(start)];
        if let Ok(old) = data.get(b"Contents") {
            match doc.dereference(old)?.1 {
                Object::Array(items) => contents.extend(items.iter().cloned()),
                Object::Stream(_) => contents.push(old.clone()),
                Object::Null => (),
                _ => return Err(Fail::Pdf),
            }
        }
        let mut ops = b"\nQ\n".to_vec();
        let mut i = 0;
        for (rect, path) in stamps {
            let id = match images.get(&path) {
                Some(&id) => id,
                None => {
                    let id = image(&mut doc, &path, &mut left)?;
                    images.insert(path, id);
                    id
                }
            };
            let name = loop {
                i += 1;
                let name = format!("Stamp{i}");
                if !objects.has(name.as_bytes()) { break name; }
            };
            objects.set(name.as_bytes(), id);
            let [a, b, c, d, e, f] = matrix(page, rect);
            writeln!(ops, "q {a} {b} {c} {d} {e} {f} cm /{name} Do Q")?;
            done += 1;
            progress(done, total)?;
        }
        contents.push(doc.add_object(Stream::new(dictionary! {}, ops)).into());
        resources.set("XObject", objects);
        let data = doc.get_dictionary_mut(page.id)?;
        data.set("Resources", resources);
        data.set("Contents", contents);
    }
    if doc.version.as_str() < "1.4" { doc.version = "1.4".into(); }
    doc.prune_objects();
    Ok(doc)
}
