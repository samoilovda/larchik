//! Finds devices in the local network, receives files from them and sends files to them, in the protocol of LocalSend v2.
//! One program for every system Larchik runs on; the app talks to it in lines. It ends when its stdin closes, or when nobody
//! reads its stdout, and nothing stays listening after the app. What it says and hears is in docs/link.md.
//!
//!     larchik-link run HOME FOLDER     HOME keeps the key and the known devices, FOLDER is where files come to
//!     larchik-link forget-all HOME     a new key and no known devices
//!
//! Exit codes: 0 done, 2 not a command, 4 failed.
#![deny(unsafe_code)]

mod app;
mod discover;
mod http;
mod json;
mod keep;
mod messages;
mod names;
mod net;
mod pair;
mod receive;
mod say;
mod send;
mod store;
#[cfg(unix)]
mod sys;
mod time;
mod tls;
mod wire;

use app::{App, Limits, Me, lock, spawn};
use keep::{Home, Known};
use std::io::BufRead;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use store::Shelf;

/// Half-written files go first. The sockets go with the process.
pub fn end(code: i32) -> ! {
    store::clear();
    std::process::exit(code)
}

fn main() {
    let arguments: Vec<std::ffi::OsString> = std::env::args_os().skip(1).collect();
    let arguments: Vec<&Path> = arguments.iter().map(Path::new).collect();
    match arguments[..] {
        [command, home, folder] if command == Path::new("run") => run(home, folder),
        [command, home] if command == Path::new("forget-all") => {
            let done = Home::new(home).and_then(|home| {
                // The one that runs would go on with the old key.
                let _lock = home.lock().ok_or(std::io::Error::other("the program is running"))?;
                home.forget_all()
            });
            if let Err(error) = done {
                eprintln!("{error}");
                std::process::exit(4);
            }
        }
        _ => {
            eprintln!("larchik-link run HOME FOLDER | forget-all HOME");
            std::process::exit(2);
        }
    }
}

/// Lines from the app, each with its fields. The program ends with the last one.
fn lines() -> impl Iterator<Item = Vec<String>> {
    let mut input = std::io::stdin().lock();
    std::iter::from_fn(move || {
        let mut line = Vec::new();
        match input.read_until(b'\n', &mut line) {
            Ok(1..) => {}
            _ => end(0),
        }
        let line = String::from_utf8_lossy(&line);
        Some(line.trim_end_matches(['\n', '\r']).split('\t').map(say::unescape).collect())
    })
}

fn run(home: &Path, folder: &Path) {
    let mut me = Me { name: "Larchik".into(), model: String::new(), mobile: cfg!(target_os = "android"), words: String::new() };
    let mut folder = folder.to_path_buf();
    let mut lines = lines();
    for line in lines.by_ref() {
        match &line.iter().map(String::as_str).collect::<Vec<_>>()[..] {
            ["start", ..] => break,
            ["folder", path, ..] => folder = path.into(),
            line => introduce(&mut me, line),
        }
    }
    let Ok(home) = Home::new(home) else { return off("key", lines) };
    let lock_held = home.lock();
    let identity = match home.identity() {
        Ok(identity) => identity,
        Err(_) => return off("key", lines),
    };
    let (known, damaged) = Known::read(&home);
    if damaged {
        say!("trouble", "pair", "some known devices were lost");
    }
    let app: &'static App = Box::leak(Box::new(App::new(Limits::new(), home, identity, known, me)));
    match Shelf::open(&folder, &app.identity.print.to_string()) {
        Ok(shelf) => {
            if lock_held.is_some() {
                shelf.tidy();
            }
            *lock(&app.shelf) = Some(Arc::new(shelf));
        }
        Err(error) => say!("trouble", "folder", error),
    }
    {
        // Devices that are not here now can be unpaired as well: one of them may be lost.
        let mut state = lock(&app.state);
        for (print, name) in state.known.paired.clone() {
            let id = app.name_of(&mut state, &print.to_string());
            say!("knows", id, name, print.code());
        }
    }
    spawn("discovery", move || discover::run(app));
    spawn("ticks", move || {
        app.meters.run(|| {
            receive::reap(app);
            #[cfg(unix)]
            if sys::unheard() {
                end(4);
            }
        })
    });
    // A thread of its own for the commands: closing stdin must end the program even while one of them waits for a lock.
    let (give, take) = std::sync::mpsc::channel::<Vec<String>>();
    spawn("commands", move || {
        let mut parcel = None;
        while let Ok(line) = take.recv() {
            obey(app, &mut parcel, &line.iter().map(String::as_str).collect::<Vec<_>>());
        }
    });
    for line in lines {
        let _ = give.send(line);
    }
}

/// Nothing to do but wait for the end.
fn off(reason: &str, lines: impl Iterator<Item = Vec<String>>) {
    say!("off", reason);
    lines.for_each(drop);
}

fn introduce(me: &mut Me, line: &[&str]) {
    match line {
        ["name", name, ..] => {
            let name = names::safe_text(name, 60);
            if !name.is_empty() {
                me.name = name;
            }
        }
        ["kind", kind, model @ ..] => {
            me.mobile = *kind == "mobile";
            me.model = names::safe_text(model.first().unwrap_or(&""), 40);
        }
        ["words", text, ..] => me.words = names::safe_text(text, 60),
        _ => {}
    }
}

fn obey(app: &'static App, parcel: &mut Option<(u32, Vec<PathBuf>)>, line: &[&str]) {
    let number = |text: &str| text.parse::<u32>().unwrap_or(0);
    match line {
        ["scan", ..] => discover::scan(app),
        ["find", address, ..] => discover::find(app, address.to_string()),
        ["send", peer, ..] => *parcel = Some((number(peer), Vec::new())),
        ["+", path, ..] => {
            if let Some((_, paths)) = parcel {
                paths.push(path.into());
            }
        }
        ["go", ..] => {
            if let Some((peer, paths)) = parcel.take() {
                send::send(app, peer, paths);
            }
        }
        ["accept", offer] => receive::decide(app, number(offer), true, None),
        ["accept", offer, chosen, ..] => {
            let chosen: Vec<usize> = chosen.split(',').filter_map(|n| n.trim().parse().ok()).collect();
            receive::decide(app, number(offer), true, Some(&chosen));
        }
        ["decline", offer, ..] => receive::decide(app, number(offer), false, None),
        ["cancel", id, ..] => {
            if !receive::cancel(app, number(id)) {
                send::cancel(app, number(id));
            }
        }
        ["pair", peer, ..] => pair::begin(app, number(peer)),
        ["match", peer, answer, ..] => pair::decide(app, number(peer), *answer == "yes"),
        ["unpair", peer, ..] => pair::unpair(app, number(peer)),
        ["folder", path, ..] => match Shelf::open(Path::new(path), &app.identity.print.to_string()) {
            // What is coming now ends where it began.
            Ok(shelf) => *lock(&app.shelf) = Some(Arc::new(shelf)),
            Err(error) => say!("trouble", "folder", error),
        },
        ["networks", ..] => app.ticks.now(),
        ["name" | "kind" | "words", ..] => {
            introduce(&mut lock(&app.me), line);
            app.ticks.now();
        }
        _ => {}
    }
}
