//! A stranger's SVG drawn as PNG. It reads nothing but itself and the fonts of the system.

use crate::{Fail, REQUEST, Result, number, problem};
use resvg::tiny_skia::{Color, Pixmap, Transform};
use resvg::usvg::{self, fontdb};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::time::Duration;

const FILE: u64 = 16 << 20;
const UNPACKED: u64 = 32 << 20;
const SIDE: u32 = 4096;
const SECONDS: u64 = 20;

const DAMAGED: Fail = Fail::Bad("The SVG is damaged or unsupported.");
const LARGE: Fail = Fail::Bad("The SVG is too large.");

fn all(input: impl Read, most: u64) -> Result<Vec<u8>> {
    let mut data = Vec::new();
    input.take(most + 1).read_to_end(&mut data)?;
    if data.len() as u64 > most { return Err(LARGE); }
    Ok(data)
}

// Loaded at the first letter: a drawing without text does not read hundreds of fonts.
fn fonts() -> fontdb::Database {
    let mut db = fontdb::Database::new();
    // The Mac only runs the tests.
    let (folder, sans, serif, mono) = if cfg!(target_os = "macos") {
        ("/System/Library/Fonts", "Helvetica", "Times", "Menlo")
    } else {
        ("/system/fonts", "Roboto", "Noto Serif", "Droid Sans Mono")
    };
    db.load_fonts_dir(folder);
    db.set_sans_serif_family(sans);
    db.set_serif_family(serif);
    db.set_monospace_family(mono);
    db
}

fn png(source: &str, side: u32) -> Result<Vec<u8>> {
    let mut data = all(File::open(source)?, FILE)?;
    if data.starts_with(&[0x1f, 0x8b]) {
        data = all(flate2::read::GzDecoder::new(&data[..]), UNPACKED).map_err(|e| if matches!(e, Fail::Io(_)) { DAMAGED } else { e })?;
    }
    let text = std::str::from_utf8(&data).map_err(|_| DAMAGED)?;
    let fonts = usvg::FontdbResolver::new(fonts);
    let mut resolvers = usvg::Resolvers::default();
    // A link that is not data: would be opened as a path, also from inside an embedded SVG.
    resolvers.image_href.resolve_string = Box::new(|_, _, _| None);
    resolvers.font = &fonts;
    let mut options = usvg::Options::default();
    if !cfg!(target_os = "macos") { options.font_family = "Roboto".into(); }
    let tree = usvg::Tree::from_str(text, &options, &resolvers).map_err(|_| DAMAGED)?;
    let size = tree.size();
    let scale = side as f32 / size.width().max(size.height());
    let fit = |length: f32| ((length * scale).round() as u32).clamp(1, side);
    let mut pixels = Pixmap::new(fit(size.width()), fit(size.height())).ok_or(LARGE)?;
    // Most drawings count on white paper, and the viewer is black.
    pixels.fill(Color::WHITE);
    resvg::render(&tree, Transform::from_scale(scale, scale), &mut pixels.as_mut());
    pixels.encode_png().map_err(|_| DAMAGED)
}

pub fn draw(source: &str, target: &str, side: &str) -> Result<()> {
    std::panic::set_hook(Box::new(|_| {
        problem("The SVG could not be drawn.");
        std::process::exit(4);
    }));
    let side: u32 = number(side)?;
    if !(1..=SIDE).contains(&side) { return Err(REQUEST); }
    // Filters and patterns can keep the renderer busy for hours.
    std::thread::Builder::new().spawn(|| {
        std::thread::sleep(Duration::from_secs(SECONDS));
        problem("The SVG took too long to draw.");
        std::process::exit(4);
    })?;
    let source = source.to_owned();
    // usvg descends a thousand elements deep, more than a small stack holds.
    let worker = std::thread::Builder::new().stack_size(64 << 20).spawn(move || png(&source, side))?;
    let png = worker.join().map_err(|_| DAMAGED)??;
    let mut file = File::create_new(target)?;
    if let Err(error) = file.write_all(&png) {
        fs::remove_file(target)?;
        return Err(error.into());
    }
    Ok(())
}
