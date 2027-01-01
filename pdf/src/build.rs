use crate::{Fail, LARGE, REQUEST, Result, number, pages, progress, unescape};
use lopdf::{Dictionary, Document, Object, ObjectId, dictionary};
use std::collections::{BTreeMap, HashMap, HashSet};

type Id = ObjectId;
pub type Names = HashMap<Vec<u8>, Object>;

pub fn names(doc: &Document) -> Result<Names> {
    let root = doc.catalog()?;
    let mut names = Names::new();
    if let Ok(old) = root.get_deref(b"Dests", doc).and_then(Object::as_dict) {
        names.extend(old.iter().map(|(name, value)| (name.clone(), value.clone())));
    }
    let mut stack = Vec::new();
    if let Ok(tree) = root.get_deref(b"Names", doc).and_then(Object::as_dict).and_then(|d| d.get(b"Dests")) {
        stack.push(tree);
    }
    let mut seen = HashSet::new();
    while let Some(value) = stack.pop() {
        let (id, node) = doc.dereference(value)?;
        if id.is_some_and(|id| !seen.insert(id)) { return Err(Fail::Pdf); }
        let node = node.as_dict()?;
        if let Ok(kids) = node.get_deref(b"Kids", doc) {
            stack.extend(kids.as_array()?);
        }
        if let Ok(pairs) = node.get_deref(b"Names", doc) {
            for [key, value] in pairs.as_array()?.as_chunks::<2>().0 {
                names.insert(key.as_str()?.to_vec(), value.clone());
            }
        }
    }
    Ok(names)
}

// Turn named destinations into page references before different documents' names can collide.
fn keep(doc: &Document, item: &mut Dictionary, names: &Names, kept: &HashSet<Id>) -> bool {
    let target = if let Ok(dest) = item.get(b"Dest") {
        dest
    } else if let Ok(action) = item.get_deref(b"A", doc).and_then(Object::as_dict)
        && action.get(b"S").and_then(Object::as_name).is_ok_and(|s| s == b"GoTo")
    {
        let Ok(dest) = action.get(b"D") else { return false };
        dest
    } else {
        return true;
    };
    let mut dest = target;
    for _ in 0..16 {
        let Ok((_, value)) = doc.dereference(dest) else { return false };
        dest = match value {
            Object::Array(array) => {
                if !array.first().and_then(|p| p.as_reference().ok()).is_some_and(|id| kept.contains(&id)) {
                    return false;
                }
                item.set("Dest", value.clone());
                item.remove(b"A");
                return true;
            }
            Object::Name(key) | Object::String(key, _) => match names.get(key) {
                Some(value) => value,
                None => return false,
            },
            Object::Dictionary(dict) => match dict.get(b"D") {
                Ok(value) => value,
                Err(_) => return false,
            },
            _ => return false,
        };
    }
    false
}

fn outline(doc: &mut Document, names: &Names, kept: &HashSet<Id>) -> Result<Option<Id>> {
    let Ok(root) = doc.catalog()?.get_deref(b"Outlines", doc) else { return Ok(None) };
    let Ok(first) = root.as_dict()?.get(b"First") else { return Ok(None) };
    let top = first.as_reference()?;
    let root = doc.new_object_id();
    let mut stack = vec![(top, root)];
    let mut seen = HashSet::new();
    let mut children: HashMap<Id, Vec<Id>> = HashMap::new();
    let mut items = vec![(root, dictionary! { "Type" => "Outlines" })];
    while let Some((id, parent)) = stack.pop() {
        if !seen.insert(id) { return Err(Fail::Pdf); }
        let mut item = doc.get_dictionary(id)?.clone();
        if let Some(next) = item.remove(b"Next") {
            stack.push((next.as_reference()?, parent));
        }
        let first = item.remove(b"First");
        let mut group = parent;
        if keep(doc, &mut item, names, kept) {
            item.remove(b"Prev");
            item.remove(b"Last");
            item.set("Parent", parent);
            children.entry(parent).or_default().push(id);
            group = id;
            items.push((id, item));
        }
        if let Some(first) = first {
            stack.push((first.as_reference()?, group));
        }
    }
    if items.len() == 1 { return Ok(None); }
    // Children are complete by the time we count their visible descendants.
    for (id, mut item) in items.into_iter().rev() {
        let closed = item.remove(b"Count").is_some_and(|n| n.as_i64().is_ok_and(|n| n < 0));
        if let Some(kids) = children.remove(&id) {
            let mut count = 0i64;
            for (i, &kid) in kids.iter().enumerate() {
                let d = doc.get_dictionary_mut(kid)?;
                if i > 0 { d.set("Prev", kids[i - 1]); }
                if i + 1 < kids.len() { d.set("Next", kids[i + 1]); }
                count += 1 + d.get(b"Count").and_then(Object::as_i64).unwrap_or(0).max(0);
            }
            item.set("First", kids[0]);
            item.set("Last", kids[kids.len() - 1]);
            item.set("Count", if closed { -count } else { count });
        }
        doc.set_object(id, item);
    }
    Ok(Some(root))
}

fn annotations(doc: &Document, list: &Object, names: &Names, kept: &HashSet<Id>) -> Result<Vec<Dictionary>> {
    let mut result = Vec::new();
    for entry in doc.dereference(list)?.1.as_array()? {
        let mut item = doc.dereference(entry)?.1.as_dict()?.clone();
        if !keep(doc, &mut item, names, kept) { continue; }
        if item.get(b"Subtype").and_then(Object::as_name).is_ok_and(|s| s == b"Widget") {
            // A field's Kids may include widgets on removed pages. Keep its appearance and values locally.
            let mut parent = item.remove(b"Parent");
            let mut seen = HashSet::new();
            while let Some(value) = parent {
                let id = value.as_reference()?;
                if !seen.insert(id) { return Err(Fail::Pdf); }
                let field = doc.get_dictionary(id)?;
                for key in ["FT", "Ff", "V", "DV", "DA", "Q", "T", "Opt", "AP"] {
                    if !item.has(key.as_bytes()) && let Ok(value) = field.get(key.as_bytes()) {
                        item.set(key, value.clone());
                    }
                }
                parent = field.get(b"Parent").ok().cloned();
            }
            item.remove(b"Kids");
        }
        result.push(item);
    }
    Ok(result)
}

// Only follow references reachable from the new pages. Assign once, before following any cycle.
fn import(mut object: Object, ids: &mut HashMap<Id, Id>, pending: &mut Vec<Id>, out: &mut Document, multi: bool) -> Object {
    let mut stack = vec![&mut object];
    while let Some(value) = stack.pop() {
        let dict = match value {
            Object::Reference(id) => {
                *id = *ids.entry(*id).or_insert_with(|| {
                    pending.push(*id);
                    out.new_object_id()
                });
                continue;
            }
            Object::Array(values) => { stack.extend(values); continue; }
            Object::Dictionary(dict) => dict,
            Object::Stream(stream) => &mut stream.dict,
            _ => continue,
        };
        if multi { dict.remove(b"Metadata"); }
        stack.extend(dict.iter_mut().map(|(_, v)| v));
    }
    object
}

pub fn build(input: &str) -> Result<Document> {
    let mut out = Document::with_version("1.7");
    let parent = out.new_object_id();
    let mut catalog = dictionary! { "Type" => "Catalog", "Pages" => parent };
    let mut kids = Vec::new();
    let mut groups = BTreeMap::<String, Vec<_>>::new();
    for line in input.lines() {
        let fields: Vec<_> = line.split('\t').collect();
        let [source, page, turn] = fields[..] else { return Err(REQUEST) };
        let turn: i64 = number(turn)?;
        if !matches!(turn, 0 | 90 | 180 | 270) { return Err(REQUEST); }
        let id = out.new_object_id();
        kids.push(Object::Reference(id));
        groups.entry(unescape(source)).or_default().push((number::<usize>(page)?, turn, id));
    }
    let multi = groups.len() > 1;
    let mut fields = Vec::new();
    let mut left = pages::TOTAL;
    let mut done = 0;
    for (path, requests) in groups {
        let (mut doc, pages, _) = pages::load(&path, &mut left)?;
        let mut ids = HashMap::new();
        for &(page, _, id) in &requests {
            let old = pages.get(page.wrapping_sub(1)).ok_or(REQUEST)?.id;
            ids.entry(old).or_insert(id);
        }
        let kept = ids.keys().copied().collect();
        let names = names(&doc)?;
        let mut pending = Vec::new();
        if !multi {
            if let Ok(title) = doc.trailer.get_deref(b"Info", &doc).and_then(Object::as_dict)
                .and_then(|info| info.get_deref(b"Title", &doc)) && title.as_str().is_ok()
            {
                let info = out.add_object(dictionary! { "Title" => title.clone() });
                out.trailer.set("Info", info);
            }
            if let Ok(lang) = doc.catalog()?.get_deref(b"Lang", &doc) && lang.as_str().is_ok() {
                catalog.set("Lang", lang.clone());
            }
            if requests.windows(2).all(|pair| pair[0].0 < pair[1].0)
                && let Some(root) = outline(&mut doc, &names, &kept)?
            {
                catalog.set("Outlines", import(root.into(), &mut ids, &mut pending, &mut out, false));
            }
        }
        for (index, turn, id) in requests {
            let page = &pages[index - 1];
            let mut data = doc.get_dictionary(page.id)?.clone();
            data.remove(b"Parent");
            data.remove(b"StructParents");
            if multi {
                for key in ["Lang", "PieceInfo", "LastModified"] { data.remove(key.as_bytes()); }
            }
            data.set("Rotate", (page.turn + turn) % 360);
            let mut annots = Vec::new();
            if let Some(list) = data.remove(b"Annots") {
                for mut item in annotations(&doc, &list, &names, &kept)? {
                    item.remove(b"P");
                    let widget = item.get(b"Subtype").and_then(Object::as_name).is_ok_and(|s| s == b"Widget");
                    let mut item = import(item.into(), &mut ids, &mut pending, &mut out, multi);
                    item.as_dict_mut()?.set("P", id);
                    let annot = out.add_object(item);
                    annots.push(Object::Reference(annot));
                    if widget { fields.push(Object::Reference(annot)); }
                }
            }
            let mut data = import(data.into(), &mut ids, &mut pending, &mut out, multi);
            data.as_dict_mut()?.set("Parent", parent);
            if !annots.is_empty() { data.as_dict_mut()?.set("Annots", annots); }
            out.set_object(id, data);
            done += 1;
            progress(done, kids.len())?;
        }
        while let Some(old) = pending.pop() {
            let value = doc.objects.remove(&old).unwrap_or(Object::Null);
            let value = match value.type_name() {
                Ok(b"Pages" | b"Page" | b"Catalog") => Object::Null,
                _ => import(value, &mut ids, &mut pending, &mut out, multi),
            };
            if out.objects.len() > 500_000 { return Err(LARGE); }
            out.set_object(ids[&old], value);
        }
    }
    if !fields.is_empty() { catalog.set("AcroForm", dictionary! { "Fields" => fields }); }
    out.set_object(parent, dictionary! { "Type" => "Pages", "Count" => kids.len() as i64, "Kids" => kids });
    let root = out.add_object(catalog);
    out.trailer.set("Root", root);
    Ok(out)
}
