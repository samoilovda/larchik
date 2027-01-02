//! larchik-docs info FILE         -> I count signed form outline attachments, then E width height rotation per page
//! larchik-docs svg FILE TARGET SIDE -> a PNG whose longer side is SIDE
//! larchik-docs outline FILE      -> O depth page down title, page 0 when it leads nowhere
//! larchik-docs build TARGET      <- source page turn
//! larchik-docs stamp FILE TARGET <- page x y width height file
//!
//! One record per line, fields separated by tabs, backslash, tab, CR and LF escaped as in core.
//! Pages start at 1. Angles are clockwise degrees. Sizes are in points, stamp rectangles in
//! fractions of the displayed crop from its top left. Stamp files start with "RGBA w h\n".
//! Flags are 0 or 1. P percent done total counts pages or stamps. X text gives the problem.
//! Exit 0 done, 2 encrypted, 3 unreadable PDF, 4 failed. No partial success: TARGET is removed, except
//! when memory runs out while it is being written. The caller deletes it after any failure.
#![deny(unsafe_code)]

mod build;
mod limit;
mod outline;
mod pages;
mod stamp;
mod svg;
mod uri;

use lopdf::Document;
use std::fs::{self, File};
use std::io::{self, BufWriter, Read, Write};
use std::process::ExitCode;
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};
use std::time::Duration;

#[derive(Debug)]
enum Fail {
    Password,
    Pdf,
    Bad(&'static str),
    Io(io::Error),
}

type Result<T> = std::result::Result<T, Fail>;
const REQUEST: Fail = Fail::Bad("The request is incomplete or invalid.");
const LARGE: Fail = Fail::Bad("The document is too large.");

impl From<io::Error> for Fail {
    fn from(error: io::Error) -> Self {
        Fail::Io(error)
    }
}

impl From<lopdf::Error> for Fail {
    fn from(_: lopdf::Error) -> Self {
        Fail::Pdf
    }
}

fn unescape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars();
    while let Some(c) = chars.next() {
        out.push(match c {
            '\\' => match chars.next() {
                Some('n') => '\n',
                Some('r') => '\r',
                Some('t') => '\t',
                other => other.unwrap_or('\\'),
            },
            c => c,
        });
    }
    out
}

fn escape(text: &str) -> String {
    text.replace('\\', "\\\\").replace('\t', "\\t").replace('\n', "\\n").replace('\r', "\\r")
}

fn problem(message: &str) {
    let _ = writeln!(io::stdout(), "X\t{}", escape(message));
}

static STEPS: AtomicUsize = AtomicUsize::new(0);

// A malformed stream can keep a decoder busy without allocating anything.
fn watch() {
    let mut last = 0;
    let mut idle = 0;
    loop {
        std::thread::sleep(Duration::from_secs(1));
        let now = STEPS.load(Relaxed);
        if now == usize::MAX { return; }
        idle = if now == last { idle + 1 } else { 0 };
        if idle >= 60 {
            problem("The PDF took too long to read.");
            std::process::exit(4);
        }
        last = now;
    }
}

fn progress(done: usize, total: usize) -> Result<()> {
    STEPS.fetch_add(1, Relaxed);
    let percent = done * 100 / total;
    if percent > (done - 1) * 100 / total {
        writeln!(io::stdout(), "P\t{percent}\t{done}\t{total}")?;
    }
    Ok(())
}

fn number<T: std::str::FromStr>(field: &str) -> Result<T> {
    field.parse().map_err(|_| REQUEST)
}

fn save(mut doc: Document, path: &str) -> Result<()> {
    STEPS.store(usize::MAX, Relaxed);
    // Straight into the file: a second copy of a large scan would not fit into memory.
    let mut file = BufWriter::with_capacity(1 << 20, File::create_new(path)?);
    let saved = doc.save_to(&mut file).map_err(Fail::from).and_then(|_| file.flush().map_err(Fail::from));
    if saved.is_err() {
        drop(file);
        fs::remove_file(path)?;
    }
    saved
}

fn run() -> Result<()> {
    limit::memory()?;
    let args: Vec<_> = std::env::args().skip(1).collect();
    let args: Vec<_> = args.iter().map(String::as_str).collect();
    // It has its own deadline: there are no steps to count.
    if let ["svg", source, target, side] = args[..] {
        return svg::draw(source, target, side);
    }
    std::thread::Builder::new().spawn(watch)?;
    if let ["info", path] = args[..] {
        return pages::info(path);
    }
    if let ["outline", path] = args[..] {
        return outline::print(path);
    }
    let mut input = String::new();
    io::stdin().take((8 << 20) + 1).read_to_string(&mut input)?;
    if input.len() > 8 << 20 || input.is_empty() || input.lines().count() > 50_000 {
        return Err(REQUEST);
    }
    match args[..] {
        ["build", target] => save(build::build(&input)?, target),
        ["stamp", source, target] => save(stamp::stamp(source, &input)?, target),
        _ => Err(REQUEST),
    }
}

fn main() -> ExitCode {
    std::panic::set_hook(Box::new(|_| {
        problem("The PDF could not be read.");
        std::process::exit(4);
    }));
    let code = match run() {
        Ok(()) => 0,
        Err(Fail::Password) => 2,
        Err(Fail::Pdf) => {
            problem("The PDF is damaged or unsupported.");
            3
        }
        Err(Fail::Bad(text)) => {
            problem(text);
            4
        }
        Err(Fail::Io(error)) => {
            problem(&format!("The file operation failed ({error})."));
            4
        }
    };
    ExitCode::from(code)
}
