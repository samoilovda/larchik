use lopdf::encryption::crypt_filters::{Aes128CryptFilter, CryptFilter};
use lopdf::{Document, EncryptionState, EncryptionVersion, Object, Permissions, Stream, dictionary};
use std::collections::BTreeMap;
use std::path::PathBuf;
use std::process::Command;
use std::sync::Arc;

fn sample() -> Document {
    let mut doc = Document::with_version("1.7");
    let pages = doc.new_object_id();
    let content = doc.add_object(Stream::new(dictionary! {}, b"0 0 10 10 re f".to_vec()));
    let page = doc.add_object(dictionary! {
        "Type" => "Page", "Parent" => pages, "Resources" => dictionary! {}, "Contents" => content
    });
    doc.set_object(pages, dictionary! {
        "Type" => "Pages", "Count" => 1, "Kids" => vec![page.into()],
        "MediaBox" => vec![0.into(), 0.into(), 100.into(), 200.into()]
    });
    let root = doc.add_object(dictionary! { "Type" => "Catalog", "Pages" => pages });
    doc.trailer.set("Root", root);
    let id = Object::string_literal("Larchik documents");
    doc.trailer.set("ID", vec![id.clone(), id]);
    doc
}

fn path(name: &str) -> PathBuf {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../build/docs-formats");
    std::fs::create_dir_all(&dir).unwrap();
    dir.join(name)
}

#[test]
fn passwords() {
    for aes in [false, true] {
        let mut doc = sample();
        let permissions = Permissions::PRINTABLE;
        let version = if aes {
            let filter: Arc<dyn CryptFilter> = Arc::new(Aes128CryptFilter);
            EncryptionVersion::V4 {
                document: &doc, permissions, owner_password: "owner", user_password: "read",
                crypt_filters: BTreeMap::from([(b"StdCF".to_vec(), filter)]), encrypt_metadata: true,
                stream_filter: b"StdCF".to_vec(), string_filter: b"StdCF".to_vec(),
            }
        } else {
            EncryptionVersion::V1 { document: &doc, permissions, owner_password: "owner", user_password: "read" }
        };
        let state = EncryptionState::try_from(version).unwrap();
        doc.encrypt(&state).unwrap();
        let file = path(if aes { "aes.pdf" } else { "rc4.pdf" });
        doc.save(&file).unwrap();
        let result = Command::new(env!("CARGO_BIN_EXE_larchik-docs")).arg("info").arg(file).output().unwrap();
        assert_eq!(result.status.code(), Some(2));
    }
}

#[test]
fn object_and_xref_streams() {
    let mut data = Vec::new();
    sample().save_modern(&mut data).unwrap();
    for marker in [b"/ObjStm".as_slice(), b"/XRef"] {
        assert!(data.windows(marker.len()).any(|w| w == marker));
    }
    let file = path("modern.pdf");
    std::fs::write(&file, data).unwrap();
    let result = Command::new(env!("CARGO_BIN_EXE_larchik-docs")).arg("info").arg(file).output().unwrap();
    assert!(result.status.success());
    assert!(result.stdout.ends_with(b"E\t100\t200\t0\n"));
}

fn edit(args: &[&str], input: &str, name: &str) -> Document {
    use std::io::Write;
    use std::process::Stdio;
    let target = path(&format!("{}-{name}", std::process::id()));
    let mut child = Command::new(env!("CARGO_BIN_EXE_larchik-docs")).args(args).arg(&target)
        .stdin(Stdio::piped()).stdout(Stdio::piped()).spawn().unwrap();
    child.stdin.take().unwrap().write_all(input.as_bytes()).unwrap();
    let result = child.wait_with_output().unwrap();
    assert!(result.status.success(), "{:?}", String::from_utf8_lossy(&result.stdout));
    Document::load(target).unwrap()
}

#[test]
fn signature_appearance_survives_but_value_does_not() {
    let mut doc = sample();
    let page = doc.get_pages()[&1];
    let value = doc.add_object(dictionary! { "Type" => "Sig", "Contents" => Object::string_literal("old") });
    let field = doc.new_object_id();
    let widget = doc.add_object(dictionary! {
        "Subtype" => "Widget", "Parent" => field, "AP" => dictionary! { "N" => Object::string_literal("picture") }
    });
    doc.set_object(field, dictionary! { "FT" => "Sig", "V" => value, "Kids" => vec![widget.into()] });
    let other = doc.add_object(dictionary! { "Subtype" => "Widget", "FT" => "Tx", "V" => Object::string_literal("name") });
    doc.get_dictionary_mut(page).unwrap().set("Annots", vec![widget.into(), other.into()]);
    doc.catalog_mut().unwrap().set("AcroForm", dictionary! { "Fields" => vec![field.into(), other.into()] });
    doc.catalog_mut().unwrap().set("Perms", dictionary! { "DocMDP" => value });
    let file = path("signed.pdf");
    doc.save(&file).unwrap();
    let info = Command::new(env!("CARGO_BIN_EXE_larchik-docs")).arg("info").arg(&file).output().unwrap();
    assert!(info.stdout.starts_with(b"I\t1\t1\t1\t"));
    let ink = path("mark.rgba");
    std::fs::write(&ink, b"RGBA 1 1\n\xff\0\0\xff").unwrap();
    for out in [
        edit(&["build"], &format!("{}\t1\t90\n", file.display()), "rebuilt.pdf"),
        edit(&["stamp", file.to_str().unwrap()], &format!("1\t0\t0\t0.2\t0.1\t{}\n", ink.display()), "marked.pdf"),
    ] {
        let fields: Vec<_> = out.objects.values().filter_map(|o| o.as_dict().ok()).collect();
        assert!(fields.iter().any(|d| d.has(b"AP")));
        assert!(fields.iter().any(|d| d.get(b"V").and_then(Object::as_str).is_ok_and(|v| v == b"name")));
        assert!(!fields.iter().any(|d| d.get(b"FT").and_then(Object::as_name).is_ok_and(|v| v == b"Sig") && d.has(b"V")));
        assert!(!fields.iter().any(|d| d.has_type(b"Sig")));
    }
}

#[test]
fn links_use_each_sources_base() {
    let mut input = String::new();
    let mut expected = Vec::new();
    for host in ["first", "second"] {
        let mut doc = sample();
        let base = doc.add_object(dictionary! { "Base" => Object::string_literal(format!("https://{host}/dir/a.pdf?old")) });
        doc.catalog_mut().unwrap().set("URI", base);
        let mut list = Vec::new();
        for (relative, absolute) in [
            ("bill.pdf", format!("https://{host}/dir/bill.pdf")),
            ("/root/./a/../b?q=../#p", format!("https://{host}/root/b?q=../#p")),
            ("../b?q#p", format!("https://{host}/b?q#p")),
            ("?new", format!("https://{host}/dir/a.pdf?new")),
            ("#here", format!("https://{host}/dir/a.pdf?old#here")),
            ("//other/x", "https://other/x".into()),
            ("mailto:a@b", "mailto:a@b".into()),
        ] {
            let action = dictionary! { "S" => "URI", "URI" => Object::string_literal(relative), "IsMap" => true };
            let action: Object = if list.is_empty() { doc.add_object(action).into() } else { action.into() };
            list.push(doc.add_object(dictionary! { "Subtype" => "Link", "A" => action }).into());
            expected.push(absolute);
        }
        let page = doc.get_pages()[&1];
        doc.get_dictionary_mut(page).unwrap().set("Annots", list);
        let file = path(&format!("{host}.pdf"));
        doc.save(&file).unwrap();
        input.push_str(&format!("{}\t1\t0\n", file.display()));
    }
    let out = edit(&["build"], &input, "links.pdf");
    let mut links = Vec::new();
    for id in out.get_pages().into_values() {
        for item in out.get_dictionary(id).unwrap().get(b"Annots").unwrap().as_array().unwrap() {
            let action = out.dereference(item).unwrap().1.as_dict().unwrap().get_deref(b"A", &out).unwrap().as_dict().unwrap();
            assert!(action.has(b"IsMap"));
            links.push(String::from_utf8(action.get(b"URI").unwrap().as_str().unwrap().to_vec()).unwrap());
        }
    }
    assert_eq!(links, expected);
}

#[test]
fn outline_survives_loops_and_odd_entries() {
    let mut doc = sample();
    let page = *doc.get_pages().values().next().unwrap();
    let root = doc.new_object_id();
    let ids: Vec<_> = (0..5).map(|_| doc.new_object_id()).collect();
    let text = |s: &str| {
        let mut bytes = vec![0xfe, 0xff];
        bytes.extend(s.encode_utf16().flat_map(u16::to_be_bytes));
        Object::String(bytes, lopdf::StringFormat::Hexadecimal)
    };
    doc.set_object(root, dictionary! { "Type" => "Outlines", "First" => ids[0], "Last" => ids[3] });
    doc.set_object(ids[0], dictionary! { "Title" => text("Глава\t1\n"), "Next" => ids[2], "First" => ids[1], "Dest" => vec![page.into(), "Fit".into()] });
    // A named place, and a child that leads back to its parent.
    doc.set_object(ids[1], dictionary! { "Title" => Object::string_literal("named"), "Dest" => "spot", "First" => ids[0] });
    doc.set_object(ids[2], dictionary! { "Title" => text("Часть \\ II"), "Next" => ids[3] });
    doc.set_object(ids[3], dictionary! { "Title" => text("Число"), "Next" => ids[4], "A" => dictionary! { "S" => "GoTo", "D" => vec![0.into(), "Fit".into()] } });
    doc.set_object(ids[4], dictionary! { "Title" => text("Мимо"), "Next" => ids[0], "Dest" => vec![99.into(), "Fit".into()] });
    let catalog = doc.catalog_mut().unwrap();
    catalog.set("Outlines", root);
    catalog.set("Dests", dictionary! { "spot" => vec![page.into(), "FitH".into(), Object::Integer(-100_000)] });
    let file = path("outline.pdf");
    doc.save(&file).unwrap();
    let out = Command::new(env!("CARGO_BIN_EXE_larchik-docs")).arg("outline").arg(&file).output().unwrap();
    assert!(out.status.success());
    assert_eq!(String::from_utf8(out.stdout).unwrap(),
        "O\t0\t1\t0.0000\tГлава 1\nO\t1\t1\t1.0000\tnamed\nO\t0\t0\t0.0000\tЧасть \\\\ II\nO\t0\t1\t0.0000\tЧисло\nO\t0\t0\t0.0000\tМимо\n");
}
