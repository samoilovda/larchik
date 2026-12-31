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
