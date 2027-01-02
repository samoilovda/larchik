use flate2::{Compression, write::GzEncoder};
use std::io::Write;
use std::path::PathBuf;
use std::process::{Command, Output};

fn folder() -> PathBuf {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../build/svg-tests");
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn draw(name: &str, data: &[u8], side: u32) -> (Output, PathBuf) {
    let (source, target) = (folder().join(name), folder().join(format!("{name}.png")));
    std::fs::write(&source, data).unwrap();
    let _ = std::fs::remove_file(&target);
    let result = Command::new(env!("CARGO_BIN_EXE_larchik-docs")).arg("svg").arg(&source).arg(&target).arg(side.to_string()).output().unwrap();
    (result, target)
}

/// Width, height and the RGB of the middle pixel.
fn drawn(name: &str, data: &[u8], side: u32) -> (u32, u32, [u8; 3]) {
    let (result, target) = draw(name, data, side);
    assert!(result.status.success(), "{name}: {}", String::from_utf8_lossy(&result.stdout));
    let pixels = resvg::tiny_skia::Pixmap::load_png(target).unwrap();
    let middle = pixels.pixel(pixels.width() / 2, pixels.height() / 2).unwrap();
    (pixels.width(), pixels.height(), [middle.red(), middle.green(), middle.blue()])
}

fn refused(name: &str, data: &[u8]) {
    let (result, target) = draw(name, data, 100);
    assert_eq!(result.status.code(), Some(4), "{name}");
    assert!(result.stdout.starts_with(b"X\t"), "{name}");
    assert!(!target.exists(), "{name}");
}

fn svg(size: &str, body: &str) -> String {
    format!(r#"<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" {size}>{body}</svg>"#)
}

const RED: &str = r#"<rect width="100%" height="100%" fill="red"/>"#;

fn gzip(data: &[u8]) -> Vec<u8> {
    let mut out = GzEncoder::new(Vec::new(), Compression::default());
    out.write_all(data).unwrap();
    out.finish().unwrap()
}

#[test]
fn plain_and_compressed() {
    let text = svg(r#"width="40" height="20""#, RED);
    assert_eq!(drawn("plain.svg", text.as_bytes(), 200), (200, 100, [255, 0, 0]));
    assert_eq!(drawn("plain.svgz", &gzip(text.as_bytes()), 200), (200, 100, [255, 0, 0]));
}

#[test]
fn letters() {
    let text = svg(r#"width="100" height="100""#, r#"<text x="0" y="90" font-size="130" font-family="Nothing, sans-serif">█</text>"#);
    assert_eq!(drawn("letters.svg", text.as_bytes(), 100).2, [0, 0, 0]);
}

#[test]
fn outside_is_not_read() {
    let secret = folder().join("secret.svg");
    std::fs::write(&secret, svg(r#"width="10" height="10""#, RED)).unwrap();
    let path = secret.canonicalize().unwrap();
    let image = |href: &str| svg(r#"width="10" height="10""#, &format!(r#"<image width="10" height="10" xlink:href="{href}"/>"#));
    for (name, href) in [("absolute.svg", path.to_str().unwrap()), ("relative.svg", "secret.svg"), ("web.svg", "https://example.invalid/a.svg")] {
        assert_eq!(drawn(name, image(href).as_bytes(), 10).2, [255, 255, 255], "{name}");
    }
    // The same through an embedded drawing, which has its own loader.
    let data = |text: &str| format!("data:image/svg+xml,{}", text.replace('%', "%25").replace('#', "%23").replace('<', "%3C").replace('>', "%3E").replace('"', "%22"));
    assert_eq!(drawn("embedded.svg", image(&data(&svg(r#"width="10" height="10""#, RED))).as_bytes(), 10).2, [255, 0, 0]);
    assert_eq!(drawn("nested.svg", image(&data(&image(path.to_str().unwrap()))).as_bytes(), 10).2, [255, 255, 255]);
    let entity = format!(r#"<!DOCTYPE svg [<!ENTITY x SYSTEM "file://{}">]>{}"#, path.display(), svg(r#"width="10" height="10""#, "&x;"));
    let (result, _) = draw("entity.svg", entity.as_bytes(), 10);
    assert!(matches!(result.status.code(), Some(0 | 4)));
}

fn picture(data: &[u8]) -> String {
    let data: String = data.iter().map(|b| format!("%{b:02X}")).collect();
    svg(r#"width="10" height="10""#, &format!(r#"<image width="10" height="10" xlink:href="data:image/png,{data}"/>"#))
}

/// A PNG of zeros that says to be this large, which takes little room packed.
fn zeros(width: u32, height: u32, rows: usize) -> Vec<u8> {
    let mut out = b"\x89PNG\r\n\x1a\n".to_vec();
    let mut pixels = flate2::write::ZlibEncoder::new(Vec::new(), Compression::best());
    for _ in 0..rows { pixels.write_all(&vec![0; width as usize * 4 + 1]).unwrap(); }
    let head = [&width.to_be_bytes()[..], &height.to_be_bytes(), &[8, 6, 0, 0, 0]].concat();
    for (kind, data) in [(b"IHDR", head), (b"IDAT", pixels.finish().unwrap()), (b"IEND", vec![])] {
        out.extend((data.len() as u32).to_be_bytes());
        let body = [&kind[..], &data].concat();
        let mut sum = flate2::Crc::new();
        sum.update(&body);
        out.extend(body);
        out.extend(sum.sum().to_be_bytes());
    }
    out
}

#[test]
fn photos_inside() {
    let mut red = resvg::tiny_skia::Pixmap::new(4, 4).unwrap();
    red.fill(resvg::tiny_skia::Color::from_rgba8(255, 0, 0, 255));
    assert_eq!(drawn("photo.svg", picture(&red.encode_png().unwrap()).as_bytes(), 10).2, [255, 0, 0]);
    drawn("cut-photo.svg", picture(&red.encode_png().unwrap()[..40]).as_bytes(), 10);
    // Gigabytes of pixels: either passed over or refused, but never half a file.
    for (name, data) in [("wide.svg", zeros(30_000, 30_000, 300)), ("full.svg", zeros(12_000, 12_000, 12_000))] {
        let (result, target) = draw(name, picture(&data).as_bytes(), 10);
        assert_eq!(result.status.success(), target.exists(), "{name}");
    }
}

#[test]
fn circles_of_use() {
    let size = r#"width="10" height="10""#;
    drawn("self.svg", svg(size, r##"<g id="a"><use xlink:href="#a"/></g>"##).as_bytes(), 10);
    // Each other: usvg gives up on the file, which is as good as drawing it.
    let (result, _) = draw("pair.svg", svg(size, r##"<g id="a"><use xlink:href="#b"/></g><g id="b"><use xlink:href="#a"/></g>"##).as_bytes(), 10);
    assert!(matches!(result.status.code(), Some(0 | 4)));
    // Ten of ten of ten: ten billion rectangles from a screen of text.
    let mut body = String::from(r#"<defs><g id="l0"><rect width="1" height="1"/></g>"#);
    for i in 1..=10 {
        body += &format!(r#"<g id="l{i}">{}</g>"#, format!(r##"<use xlink:href="#l{}"/>"##, i - 1).repeat(10));
    }
    refused("bomb.svg", svg(size, &(body + r##"</defs><use xlink:href="#l10"/>"##)).as_bytes());
}

#[test]
fn huge() {
    let size = r#"width="1000000000" height="500000000""#;
    assert_eq!(drawn("huge.svg", svg(size, RED).as_bytes(), 100), (100, 50, [255, 0, 0]));
    let thin = svg(r#"width="1000000" height="1""#, RED);
    assert_eq!(drawn("thin.svg", thin.as_bytes(), 100).1, 1);
    let (result, _) = draw("side.svg", svg(r#"width="1" height="1""#, RED).as_bytes(), 100_000);
    assert_eq!(result.status.code(), Some(4));
    refused("file.svg", &vec![b' '; (16 << 20) + 1]);
    refused("unpacked.svgz", &gzip(&vec![b' '; (32 << 20) + 1]));
    let deep = svg(r#"width="10" height="10""#, &("<g>".repeat(200_000) + &"</g>".repeat(200_000)));
    refused("deep.svg", deep.as_bytes());
}

#[test]
fn damaged() {
    refused("empty.svg", b"");
    refused("other.svg", b"not a drawing at all");
    refused("cut.svg", b"<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" he");
    refused("cut.svgz", &gzip(svg("", RED).as_bytes())[..20]);
    refused("nothing.svg", svg(r#"width="0" height="0""#, RED).as_bytes());
}
