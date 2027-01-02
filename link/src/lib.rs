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
#[cfg(test)]
mod attack;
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
mod wanted;
mod wire;

use app::{App, Limits, Me, lock, spawn};
use keep::{Home, Known};
use std::collections::HashSet;
use std::io::BufRead;
use std::path::{Path, PathBuf};

/// Half-written files go first. The sockets go with the process. A disk or a question of the system that hangs does not keep
/// it from ending within three seconds.
pub fn end(code: i32) -> ! {
    spawn("end", move || {
        std::thread::sleep(std::time::Duration::from_millis(2000));
        stop(code)
    });
    store::clear();
    stop(code)
}

fn stop(code: i32) -> ! {
    // Everything said is flushed already, and nothing else may wait.
    #[cfg(unix)]
    sys::stop(code);
    #[cfg(not(unix))]
    std::process::exit(code)
}

/// The program, as macOS, Linux and Windows have it.
pub fn main() {
    let arguments: Vec<std::ffi::OsString> = std::env::args_os().skip(1).collect();
    let arguments: Vec<&Path> = arguments.iter().map(Path::new).collect();
    match arguments[..] {
        [command, home, folder] if command == Path::new("run") => work(Some(home.to_path_buf()), Some(folder.to_path_buf())),
        [command, home] if command == Path::new("forget-all") => {
            if let Err(error) = forget_all(home) {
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

fn forget_all(home: &Path) -> std::io::Result<()> {
    let home = Home::new(home)?;
    // The one that runs would go on with the old key.
    let _lock = home.lock().ok_or(std::io::Error::other("the program is running"))?;
    home.forget_all()
}

/// Does what stdin says until it closes. The process ends with it.
fn work(home: Option<PathBuf>, folder: Option<PathBuf>) -> ! {
    // The commands have a thread of their own: closing stdin must end the program even while one of them hangs.
    let (give, take) = std::sync::mpsc::channel();
    let (done, all_done) = std::sync::mpsc::channel::<()>();
    let started = spawn("commands", move || {
        let _done = done;
        run(home, folder, take.into_iter());
    });
    if !started {
        stop(4);
    }
    read(|line| drop(give.send(line)));
    // What was said last is still done, an `unpair` for one.
    drop(give);
    let _ = all_done.recv_timeout(std::time::Duration::from_millis(500));
    end(0)
}

/// Lines from the app, each with its fields, until there are no more.
fn read(give: impl Fn(Vec<String>)) {
    let mut input = std::io::stdin().lock();
    loop {
        let mut line = Vec::new();
        match input.read_until(b'\n', &mut line) {
            Ok(1..) => {}
            _ => return,
        }
        let line = String::from_utf8_lossy(&line);
        give(line.trim_end_matches(['\n', '\r']).split('\t').map(say::unescape).collect());
    }
}

fn run(mut home: Option<PathBuf>, mut folder: Option<PathBuf>, mut lines: impl Iterator<Item = Vec<String>>) {
    let mut me = Me { name: "Larchik".into(), model: String::new(), mobile: cfg!(target_os = "android"), words: String::new() };
    for line in lines.by_ref() {
        match &line.iter().map(String::as_str).collect::<Vec<_>>()[..] {
            ["start", ..] => break,
            ["home", path, ..] => home = Some(path.into()),
            ["folder", path, ..] => folder = Some(path.into()),
            ["forget-all", ..] => match home.as_deref().map(forget_all) {
                Some(Ok(())) => {
                    say!("renewed");
                    end(0)
                }
                _ => {
                    say!("off", "key");
                    end(4);
                }
            },
            line => introduce(&mut me, line),
        }
    }
    // stdin closed before `start`, or not all was said that is needed.
    let (Some(home), Some(folder)) = (home, folder) else { return off("key", lines) };
    let Ok(home) = Home::new(&home) else { return off("key", lines) };
    let lock_held = home.lock();
    let identity = match home.identity() {
        Ok(identity) => identity,
        Err(_) => return off("key", lines),
    };
    let (known, damaged) = Known::read(&home);
    if damaged {
        say!("trouble", "pair", "some known devices were lost");
    }
    let app: &'static App = Box::leak(Box::new(App::new(Limits::new(), home, identity, known, me, folder)));
    app.look_at_folder();
    if lock_held.is_some() {
        let leftovers = app.home.recover();
        spawn("clean", move || leftovers.clean(&app.identity.print.to_string()));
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
    let mut parcel = None;
    for line in lines {
        obey(app, &mut parcel, &line.iter().map(String::as_str).collect::<Vec<_>>());
    }
}

/// The open file behind a number the app names. It is ours from here on, and closes when nobody wants it.
#[cfg(unix)]
fn hand(number: &str) -> Option<std::fs::File> {
    // The tests cannot put a file into a program that runs, so they say where it is.
    #[cfg(feature = "test")]
    if number.starts_with('/') {
        return sys::take(std::os::fd::IntoRawFd::into_raw_fd(std::fs::File::open(number).ok()?));
    }
    sys::take(number.parse().ok()?)
}

#[cfg(not(unix))]
fn hand(_: &str) -> Option<std::fs::File> {
    None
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

fn obey(app: &'static App, parcel: &mut Option<(u32, Vec<send::Chosen>)>, line: &[&str]) {
    let number = |text: &str| text.parse::<u32>().unwrap_or(0);
    match line {
        ["scan", ..] => discover::scan(app),
        ["find", address, ..] => discover::find(app, address.to_string()),
        ["send", peer, ..] => *parcel = Some((number(peer), Vec::new())),
        ["+", path, ..] => {
            if let Some((_, paths)) = parcel {
                paths.push(send::Chosen::Path(path.into()));
            }
        }
        ["=", bytes, time, name, path, ..] => {
            if let Some((_, paths)) = parcel {
                paths.push(send::Chosen::Apps { bytes: bytes.parse().ok(), time: time.parse().ok(), name: name.to_string(), path: path.to_string() });
            }
        }
        ["given", token, file @ ..] => app.wanted.given(number(token), file.first().and_then(|file| hand(file))),
        ["go", ..] => {
            let (peer, paths) = parcel.take().unwrap_or_default();
            send::send(app, peer, paths);
        }
        ["accept", offer] => receive::decide(app, number(offer), true, None),
        ["accept", offer, chosen, ..] => {
            let chosen: HashSet<usize> = chosen.split(',').filter_map(|n| n.trim().parse().ok()).collect();
            receive::decide(app, number(offer), true, Some(chosen));
        }
        ["decline", offer, ..] => receive::decide(app, number(offer), false, None),
        ["cancel", id, ..] => {
            // Not answered yet, coming, or going.
            receive::decide(app, number(id), false, None);
            receive::cancel(app, number(id));
            send::cancel(app, number(id));
        }
        ["pair", peer, ..] => pair::begin(app, number(peer)),
        ["match", peer, answer, ..] => pair::decide(app, number(peer), *answer == "yes"),
        ["unpair", peer, ..] => pair::unpair(app, number(peer)),
        // What is coming now ends where it began.
        ["folder", path, ..] => {
            *lock(&app.folder) = path.into();
            app.look_at_folder();
        }
        ["networks", ..] => app.ticks.now(),
        ["name" | "kind" | "words", ..] => {
            introduce(&mut lock(&app.me), line);
            app.ticks.now();
        }
        _ => {}
    }
}
