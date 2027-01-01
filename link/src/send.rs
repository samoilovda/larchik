//! The client side: saying hello, and sending files to one device.

use crate::app::{App, Meter, lock, spawn};
use crate::http::{Reply, Stream, Talk, encode, talk};
use crate::json::{Bad, Reader, Writer};
use crate::messages::{API, Device};
use crate::names::numbered;
use crate::net::is_local;
use crate::say;
use crate::time;
use crate::tls::{Print, is_stranger};
use crate::wanted::Ticket;
use crate::wire::{Line, is_late};
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufRead, ErrorKind, Read, Seek, Write};
use std::net::Ipv4Addr;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime};
use unicode_normalization::UnicodeNormalization;

#[derive(Clone)]
pub struct Target {
    pub address: Ipv4Addr,
    pub port: u16,
    pub print: Option<Print>,
    pub secure: bool,
}

pub struct Times {
    pub connect: Duration,
    pub idle: Duration,
    /// Bounds the whole call, for the short ones nobody watches.
    pub within: Option<Duration>,
}

const SHORT: Times = Times { connect: Duration::from_secs(3), idle: Duration::from_secs(4), within: Some(Duration::from_secs(6)) };

/// An encrypted peer without a print is refused: any certificate would do. Only a `first` meeting goes without.
pub fn open(app: &App, to: &Target, line: &Line, times: &Times, first: bool) -> io::Result<(Talk, Option<Print>)> {
    if !is_local(to.address) {
        return Err(io::Error::other("not a local address"));
    }
    if to.secure && to.print.is_none() && !first {
        return Err(io::Error::other("no print"));
    }
    let wire = line.connect(to.address, to.port, times.connect, times.idle, times.within.map(|within| Instant::now() + within))?;
    if !to.secure {
        return Ok((talk(Stream::Plain(wire)), None));
    }
    let (stream, shown) = app.identity.connect(wire, to.address, to.print.as_ref())?;
    Ok((talk(Stream::Client(Box::new(stream))), Some(shown)))
}

fn head(to: &Target, path: &str, kind: &str, length: u64) -> String {
    format!("POST {path} HTTP/1.1\r\nHost: {}:{}\r\nContent-Type: {kind}\r\nContent-Length: {length}\r\n\r\n", to.address, to.port)
}

pub fn post(talk: &mut Talk, to: &Target, path: &str, json: &str) -> io::Result<()> {
    talk.get_mut().write_all((head(to, path, "application/json", json.len() as u64) + json).as_bytes())?;
    talk.get_mut().flush()
}

/// Says hello and learns who is there. At a `first` meeting the print is not known before; it is always taken from the
/// certificate, not from the words.
pub fn meet(app: &App, to: &Target, connect: Duration, first: bool) -> io::Result<(Device, Option<Print>)> {
    let (mut talk, shown) = open(app, to, &Line::default(), &Times { connect, ..SHORT }, first)?;
    post(&mut talk, to, &format!("{API}/register"), &app.device().json(false))?;
    let reply = Reply::read(&mut talk, 64 * 1024)?;
    if reply.code != 200 {
        return Err(io::Error::other("no hello"));
    }
    let mut device = Device::read(&mut Reader::new(&reply.text)).map_err(|Bad(why)| io::Error::other(why))?;
    // LocalSend does not repeat these in its answer.
    device.port = to.port;
    device.secure = to.secure;
    if shown.is_some() {
        device.print = shown.clone();
    }
    Ok((device, shown))
}

/// Tells the other side that a parcel is called off. LocalSend waits for these words.
pub fn tell_cancel(app: &App, to: &Target, session: &str) {
    let times = Times { connect: Duration::from_secs(2), idle: Duration::from_secs(2), within: Some(Duration::from_secs(3)) };
    let said = open(app, to, &Line::default(), &times, false).and_then(|(mut talk, _)| {
        let query = if session.is_empty() { String::new() } else { format!("?sessionId={}", encode(session)) };
        post(&mut talk, to, &format!("{API}/cancel{query}"), "")?;
        Reply::read(&mut talk, 1024)
    });
    drop(said);
}

/// What the person chose, as the app says it.
pub enum Chosen {
    /// A file or a folder we look at ourselves.
    Path(PathBuf),
    /// A file the app opens for us when we come to it. Only the app knows what the path means. None for a number that was none.
    Apps { bytes: Option<u64>, time: Option<i64>, name: String, path: String },
}

enum Source {
    Ours(PathBuf),
    Apps(String),
}

struct Item {
    source: Source,
    name: String,
    size: u64,
    modified: Option<SystemTime>,
}

/// Names of the files of a folder are sent as "folder/sub/file", the way LocalSend does. Links in a folder are left out: they
/// may lead anywhere, around in a circle too. Files are not opened here, only looked at.
struct Walk<'a> {
    app: &'a App,
    parcel: &'a Outgoing,
    items: Vec<Item>,
    /// Links, and what could not be read.
    skipped: usize,
}

/// What systems and Larchik itself keep in folders, and nobody means to send.
fn is_litter(name: &str) -> bool {
    name == ".DS_Store" || name.starts_with("._") || name.starts_with(".larchik-")
}

/// A name from the app gets what the names of our own listing get, or None for a file nobody means to send.
fn apps_name(name: &str) -> Option<String> {
    let parts: Vec<String> = name.split('/').filter(|part| !matches!(*part, "" | "." | "..")).map(sent_name).collect();
    (!parts.is_empty() && !parts.iter().skip(1).any(|part| is_litter(part))).then(|| parts.join("/"))
}

impl Walk<'_> {
    fn add(&mut self, path: &Path, name: String, depth: usize) {
        let Ok(meta) = fs::symlink_metadata(path) else {
            self.skipped += 1;
            return;
        };
        if self.parcel.is_over() || self.items.len() > self.app.limits.files || self.app.home.holds(path) {
            // Our own key is nobody's business.
            self.skipped += 1;
        } else if meta.is_file() {
            self.items.push(Item { source: Source::Ours(path.into()), name, size: meta.len(), modified: meta.modified().ok() });
        } else if meta.is_dir() && depth < 100 {
            let Ok(inside) = fs::read_dir(path) else {
                self.skipped += 1;
                return;
            };
            let mut inside: Vec<_> = inside.flatten().map(|entry| entry.file_name()).collect();
            inside.sort();
            for entry in inside {
                let part = entry.to_string_lossy();
                if !is_litter(&part) {
                    self.add(&path.join(&entry), format!("{name}/{}", sent_name(&part)), depth + 1);
                }
            }
        } else {
            self.skipped += 1;
        }
    }
}

/// "\" is a letter of a name here and the end of a folder on Windows.
fn sent_name(name: &str) -> String {
    name.nfc().map(|c| if c == '\\' { '_' } else { c }).collect()
}

/// LocalSend puts pictures and videos where the other ones are.
fn kind(name: &str) -> &'static str {
    match name.rsplit_once('.').map(|(_, ending)| ending.to_ascii_lowercase()).as_deref() {
        Some("jpg" | "jpeg") => "image/jpeg",
        Some("png") => "image/png",
        Some("gif") => "image/gif",
        Some("webp") => "image/webp",
        Some("heic") => "image/heic",
        Some("mp4") => "video/mp4",
        Some("mov") => "video/quicktime",
        Some("mkv") => "video/x-matroska",
        Some("pdf") => "application/pdf",
        Some("txt") => "text/plain",
        Some("apk") => "application/vnd.android.package-archive",
        _ => "application/octet-stream",
    }
}

/// A parcel on its way out. Its thread may hang in opening a file for as long as a Mac asks the person whether we may read
/// it. So whoever calls the parcel off ends it, and the thread finds out when it comes back.
pub struct Outgoing {
    pub id: u32,
    pub peer: u32,
    pub address: Ipv4Addr,
    pub line: Line,
    pub session: Mutex<Option<String>>,
    pub theirs: AtomicBool,
    to: Target,
    meter: Arc<Meter>,
    now: Mutex<Now>,
}

#[derive(Default)]
struct Now {
    /// How many files it has, when that is known.
    count: Option<usize>,
    /// The app knows its name.
    begun: bool,
    /// Nothing more may be said about it.
    over: bool,
}

impl Outgoing {
    fn is_over(&self) -> bool {
        lock(&self.now).over
    }

    /// A line about it, unless it is over. None comes after `end`.
    fn say(&self, line: &[&str]) {
        let now = lock(&self.now);
        if !now.over {
            crate::say::raw(&crate::say::line(line));
        }
    }

    /// Nothing of it is there. True when the app has not heard of it, so that it gets a `trouble` in place of a parcel.
    fn never_was(&self, app: &App) -> bool {
        let mut state = lock(&app.state);
        let mut now = lock(&self.now);
        if now.begun {
            return false;
        }
        now.over = true;
        state.outgoing.retain(|one| one.id != self.id);
        say!("trouble", "send", "no such path");
        true
    }

    /// `known` is how many files and bytes, None when that still takes time.
    fn began(&self, app: &App, known: Option<(usize, u64)>) {
        let mut now = lock(&self.now);
        if now.over || now.count.is_some() {
            return;
        }
        now.count = known.map(|(count, _)| count);
        now.begun = true;
        let (count, bytes) = known.unwrap_or_default();
        say!("began", self.id, "out", self.peer, count, bytes);
        if known.is_some() {
            app.meters.add(&self.meter);
        }
    }
}

/// Sends what the person chose. One parcel at a time for a peer: LocalSend takes no more.
pub fn send(app: &'static App, peer: u32, chosen: Vec<Chosen>) {
    let parcel = {
        let mut state = lock(&app.state);
        let Some(found) = state.peers.iter().find(|one| one.id == peer) else {
            say!("trouble", "send", "no such peer");
            return;
        };
        if state.outgoing.iter().any(|parcel| parcel.peer == peer) {
            say!("trouble", "send", "one parcel at a time");
            return;
        }
        let to = Target { address: found.address, port: found.device.port, print: found.print.clone(), secure: found.print.is_some() };
        let id = app.number();
        let parcel = Arc::new(Outgoing {
            id,
            peer,
            address: to.address,
            line: Line::default(),
            session: Mutex::new(None),
            theirs: AtomicBool::new(false),
            to,
            meter: Meter::new(id),
            now: Mutex::default(),
        });
        state.outgoing.push(parcel.clone());
        parcel
    };
    let started = parcel.clone();
    let slow = parcel.clone();
    spawn("slow", move || {
        std::thread::sleep(Duration::from_millis(700));
        // Reading a folder may hang as well, and without a name for the parcel it could not be called off.
        slow.began(app, None);
    });
    let works = spawn("send", move || {
        let mut walk = Walk { app, parcel: &parcel, items: Vec::new(), skipped: 0 };
        let mut taken = HashSet::new();
        let mut there = false;
        let mut given = HashSet::new();
        for one in &chosen {
            let path = match one {
                Chosen::Path(path) => path,
                Chosen::Apps { bytes, time, name, path } => {
                    there = true;
                    match (bytes, apps_name(name)) {
                        (Some(size), Some(name)) => {
                            let name = (0..).map(|number| numbered(&name, number)).find(|name| given.insert(name.to_lowercase())).unwrap_or(name);
                            let modified = time.and_then(|time| u64::try_from(time).ok()).and_then(|time| SystemTime::UNIX_EPOCH.checked_add(Duration::from_secs(time)));
                            walk.items.push(Item { source: Source::Apps(path.clone()), name, size: *size, modified });
                        }
                        (None, _) => walk.skipped += 1,
                        (_, None) => {}
                    }
                    continue;
                }
            };
            // The person may have chosen a link. What it leads to is meant, under the name that was seen.
            let Ok(real) = fs::canonicalize(path) else {
                walk.skipped += 1;
                continue;
            };
            there = true;
            let name = sent_name(&path.file_name().or(real.file_name()).map_or("files".into(), |name| name.to_string_lossy()));
            // Two folders of one name from different places must not become one.
            let name = (0..).map(|number| numbered(&name, number)).find(|name| taken.insert(name.to_lowercase())).unwrap_or(name);
            walk.add(&real, name, 0);
        }
        let Walk { items, skipped, .. } = walk;
        if !there && parcel.never_was(app) {
            return;
        }
        parcel.began(app, Some((items.len(), items.iter().map(|item| item.size).sum())));
        if skipped > 0 {
            parcel.say(&["skipped", &parcel.id.to_string(), &skipped.to_string()]);
        }
        let (how, text) = if items.is_empty() {
            ("nothing", String::new())
        } else if items.len() > app.limits.files {
            ("broken", "too many files".into())
        } else if let Err(how) = first_look(app, &parcel, &items) {
            (how, String::new())
        } else {
            transfer(app, &parcel, &items)
        };
        finish(app, &parcel, how, text);
    });
    if !works {
        finish(app, &started, "broken", "no thread".into());
    }
}

/// Opens a file of each place before the other side is asked about anything: if the system here has to ask the person for
/// leave, that comes first, and the other person does not wait for it. An error when nothing at all can be read.
fn first_look(app: &App, parcel: &Outgoing, items: &[Item]) -> Result<(), &'static str> {
    let mut places = HashSet::new();
    let (one_of_each, rest): (Vec<&Item>, Vec<&Item>) = items.iter().partition(|item| {
        places.insert(match &item.source {
            Source::Ours(path) => path.parent(),
            // The app needs nobody's leave, and is asked for one file only.
            Source::Apps(_) => None,
        })
    });
    let begun = Instant::now();
    let mut good = false;
    let mut how = "changed";
    for item in one_of_each.into_iter().take(1000) {
        if parcel.is_over() {
            return Ok(());
        }
        match open_file(app, parcel, item, None) {
            Ok(_) => good = true,
            Err(why) if is_unreadable(&why) => how = "unreadable",
            Err(_) => {}
        }
    }
    if good || rest.into_iter().take_while(|_| !parcel.is_over() && begun.elapsed() < app.limits.given).any(|item| open_file(app, parcel, item, None).is_ok()) { Ok(()) } else { Err(how) }
}

fn finish(app: &App, parcel: &Outgoing, mut how: &'static str, mut text: String) {
    if matches!(how, "broken" | "silent") && !parcel.line.is_closed() && lock(&parcel.session).is_some() {
        // Who stops a parcel cuts the connection first and says so a moment later.
        for _ in 0..15 {
            std::thread::sleep(Duration::from_millis(100));
            if parcel.line.is_closed() {
                break;
            }
        }
    }
    if parcel.is_over() {
        return;
    }
    if parcel.line.is_closed() && !matches!(how, "whole" | "part") {
        how = "cancelled";
        text.clear();
        if !parcel.theirs.load(Ordering::Relaxed) {
            // Before the parcel is over for the app: without a session these words would hit the next request too.
            let session = lock(&parcel.session).clone().unwrap_or_default();
            tell_cancel(app, &parcel.to, &session);
        }
    }
    let mut state = lock(&app.state);
    let mut now = lock(&parcel.now);
    if std::mem::replace(&mut now.over, true) {
        return;
    }
    state.outgoing.retain(|one| one.id != parcel.id);
    app.meters.end(&parcel.meter);
    let done = parcel.meter.files.load(Ordering::Relaxed);
    let (id, sent, count) = (parcel.id.to_string(), done.to_string(), now.count.unwrap_or(0).to_string());
    let mut fields = vec!["end", &id, how, &sent, &count];
    if !text.is_empty() {
        fields.push(&text);
    }
    crate::say::raw(&crate::say::line(&fields));
    drop(now);
    drop(state);
    if let Some(print) = parcel.to.print.as_ref().filter(|_| done > 0) {
        app.met(print);
    }
}

pub fn cancel(app: &'static App, id: u32) {
    let Some(parcel) = lock(&app.state).outgoing.iter().find(|parcel| parcel.id == id).cloned() else { return };
    parcel.line.close();
    stop(app, parcel);
}

/// Nothing more goes to this device.
pub fn cut_off(app: &'static App, print: &Print) {
    let parcels: Vec<_> = lock(&app.state).outgoing.iter().filter(|parcel| parcel.to.print.as_ref() == Some(print)).cloned().collect();
    for parcel in parcels {
        parcel.line.close();
        stop(app, parcel);
    }
}

/// The line is cut. Mostly the parcel ends by itself at once, and if its thread hangs, here.
pub fn stop(app: &'static App, parcel: Arc<Outgoing>) {
    spawn("cancel", move || {
        for _ in 0..10 {
            std::thread::sleep(Duration::from_millis(50));
            if parcel.is_over() {
                return;
            }
        }
        finish(app, &parcel, "cancelled", String::new());
    });
}

fn offer(app: &App, items: &[Item]) -> String {
    let mut files = Writer::new();
    for (i, item) in items.iter().enumerate() {
        let id = i.to_string();
        let mut file = Writer::new().text("id", &id).text("fileName", &item.name).raw("size", item.size).text("fileType", kind(&item.name));
        if let Some(modified) = item.modified.and_then(time::write) {
            file = file.raw("metadata", Writer::new().text("modified", &modified).end());
        }
        files = files.raw(&id, file.end());
    }
    Writer::new().raw("info", app.device().json(false)).raw("files", files.end()).end()
}

fn read_session(text: &str, most: usize) -> Result<(String, HashMap<String, String>), Bad> {
    let (mut session, mut tokens) = (None, None);
    let mut reader = Reader::new(text);
    reader.object(|r, key| {
        match key {
            "sessionId" => session = Some(r.string()?),
            "files" => {
                let mut all = HashMap::new();
                r.list(most, |r, id| {
                    if let Some(token) = r.maybe_string()?.filter(|token| token.len() <= 512) {
                        all.insert(id.to_string(), token);
                    }
                    Ok(())
                })?;
                tokens = Some(all);
            }
            _ => r.skip()?,
        }
        Ok(())
    })?;
    reader.end()?;
    match (session, tokens) {
        (Some(session), Some(tokens)) if session.len() <= 512 => Ok((session, tokens)),
        _ => Err(Bad("no session")),
    }
}

const SENDING: Times = Times { connect: Duration::from_secs(5), idle: Duration::from_secs(60), within: None };
/// The person on the other side may take a while, and LocalSend puts no end to it.
const PATIENCE: Duration = Duration::from_secs(180);

/// Files of the app asked for in each parcel: the one that goes, and the next ones.
const AHEAD: usize = 4;

fn transfer(app: &App, parcel: &Outgoing, items: &[Item]) -> (&'static str, String) {
    let to = &parcel.to;
    let of = |how| (how, String::new());
    let asked = (|| {
        let (mut talk, shown) = open(app, to, &parcel.line, &SENDING, false)?;
        let sent = post(&mut talk, to, &format!("{API}/prepare-upload"), &offer(app, items));
        // A refusal often comes before all is sent, and says more than the broken connection.
        if sent.is_ok() {
            talk.get_mut().wire().idle = Duration::from_millis(500);
            if let Err(error) = talk.fill_buf().map(drop) {
                if !is_late(&error) {
                    return Err(error);
                }
                parcel.say(&["waits", &parcel.id.to_string()]);
            }
            talk.get_mut().wire().idle = PATIENCE;
        } else {
            talk.get_mut().wire().idle = Duration::from_secs(2);
        }
        let reply = Reply::read(&mut talk, app.limits.json).map_err(|error| sent.err().unwrap_or(error))?;
        Ok((talk, shown, reply))
    })();
    let (first, shown, reply) = match asked {
        Ok(all) => all,
        Err(error) if is_stranger(&error) => return of("stranger"),
        Err(_) => return of("silent"),
    };
    match reply.code {
        200 => {}
        204 => return of("nothing"),
        401 => return ("declined", "pin".into()),
        403 => return of("declined"),
        409 => return of("busy"),
        429 => return of("refused"),
        507 => return of("room"),
        413 => return ("broken", "too many files".into()),
        code => return ("broken", format!("HTTP {code}")),
    }
    let Ok((session, tokens)) = read_session(&reply.text, items.len()) else { return ("broken", "not an answer".into()) };
    *lock(&parcel.session) = Some(session.clone());
    let chosen: Vec<(usize, &String)> = (0..items.len()).filter_map(|i| tokens.get(&i.to_string()).map(|token| (i, token))).collect();
    if chosen.is_empty() {
        return of("nothing");
    }
    // The certificate stays the one that took the offer.
    let to = Target { print: shown, ..to.clone() };
    let mut road = Road { app, to: &to, parcel, talk: reply.stays.then_some(first), used: Instant::now() };
    let mut ahead = VecDeque::new();
    let mut asked = 0;
    // The first thing that went wrong with a file but not with the whole. Access refused here explains more than the rest.
    let mut end = "whole";
    let mut buffer = vec![0; 128 * 1024];
    for (at, (i, token)) in chosen.iter().enumerate() {
        let item = &items[*i];
        // The app needs a moment for each file, so it is asked for the next ones while this one goes.
        while asked < chosen.len().min(at + AHEAD) {
            let ticket = match &items[chosen[asked].0].source {
                Source::Ours(_) => None,
                Source::Apps(path) => match app.wanted.want(app, path, asked == at) {
                    None => break,
                    ticket => ticket,
                },
            };
            ahead.push_back(ticket);
            asked += 1;
        }
        let ticket = ahead.pop_front().flatten();
        let path = format!("{API}/upload?sessionId={}&fileId={i}&token={}", encode(&session), encode(token));
        let mut count = 0;
        let sent = road.upload(item, ticket, &path, &mut buffer, &mut count);
        if !matches!(sent, Ok(200..300)) {
            parcel.meter.bytes.fetch_sub(count, Ordering::Relaxed);
        }
        match sent {
            Ok(200..300) => drop(parcel.meter.files.fetch_add(1, Ordering::Relaxed)),
            Ok(507) => return of("room"),
            Ok(403 | 409) => return of("broken"),
            Ok(_) if end == "unreadable" => {}
            Ok(_) => end = "broken",
            Err(error) if is_unreadable(&error) => end = "unreadable",
            Err(error) if is_changed(&error) => {
                if end == "whole" {
                    end = "changed";
                }
            }
            Err(error) if is_stranger(&error) => return of("stranger"),
            Err(_) => return of("broken"),
        }
        if parcel.line.is_closed() {
            return of("broken");
        }
    }
    of(if end == "whole" && chosen.len() < items.len() { "part" } else { end })
}

/// A file that does not go, which is no fault of the connection.
#[derive(Debug, PartialEq)]
enum Lost {
    /// Not what it was when it was announced, or not there.
    Changed,
    /// The system does not let us read it, or cannot.
    Unreadable,
}

impl std::fmt::Display for Lost {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(if *self == Lost::Changed { "the file has changed" } else { "the file cannot be read" })
    }
}

impl std::error::Error for Lost {}

fn lost(error: &io::Error) -> Option<&Lost> {
    error.get_ref().and_then(|inner| inner.downcast_ref())
}

fn is_changed(error: &io::Error) -> bool {
    lost(error) == Some(&Lost::Changed)
}

fn is_unreadable(error: &io::Error) -> bool {
    lost(error) == Some(&Lost::Unreadable)
}

fn changed<T>() -> io::Result<T> {
    Err(io::Error::other(Lost::Changed))
}

/// An open file, and its date at the time it was opened.
type Opened = (File, Option<SystemTime>);

fn same((file, modified): &Opened, item: &Item) -> bool {
    file.metadata().is_ok_and(|meta| meta.is_file() && meta.len() == item.size && meta.modified().ok() == *modified)
}

fn is_link(error: &io::Error) -> bool {
    #[cfg(unix)]
    return error.raw_os_error() == Some(libc::ELOOP);
    #[cfg(not(unix))]
    {
        let _ = error;
        false
    }
}

/// From the app by this ticket, or by a new one.
fn handed(app: &App, parcel: &Outgoing, path: &str, ticket: Option<Ticket>) -> io::Result<File> {
    let unreadable = || io::Error::other(Lost::Unreadable);
    let ticket = ticket.or_else(|| app.wanted.want(app, path, true)).ok_or_else(unreadable)?;
    let mut file = ticket.wait(app.limits.given, || parcel.is_over() || parcel.line.is_closed()).ok_or_else(unreadable)?;
    // A pipe would never end, and the kind is looked at before anything is read. Somebody may have read some of it.
    if !file.metadata().is_ok_and(|meta| meta.is_file()) || file.rewind().is_err() {
        return Err(unreadable());
    }
    Ok(file)
}

fn open_file(app: &App, parcel: &Outgoing, item: &Item, ticket: Option<Ticket>) -> io::Result<Opened> {
    let path = match &item.source {
        Source::Ours(path) => path,
        Source::Apps(path) => {
            let file = handed(app, parcel, path, ticket)?;
            let modified = file.metadata().and_then(|meta| meta.modified()).ok();
            let opened = (file, modified);
            return if same(&opened, item) { Ok(opened) } else { changed() };
        }
    };
    if !app.limits.opening.is_zero() {
        std::thread::sleep(app.limits.opening);
    }
    let mut options = OpenOptions::new();
    options.read(true);
    // A link in place of the file is not the file, and a pipe would never open.
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::custom_flags(&mut options, libc::O_NOFOLLOW | libc::O_NONBLOCK);
    match options.open(path).map(|file| (file, item.modified)) {
        Ok(opened) if same(&opened, item) => Ok(opened),
        // Gone, or a link now.
        Err(error) if matches!(error.kind(), ErrorKind::NotFound | ErrorKind::NotADirectory) || is_link(&error) => changed(),
        Err(_) => Err(io::Error::other(Lost::Unreadable)),
        _ => changed(),
    }
}

/// The way to the other side: one connection as long as it lasts, and a new one when it does not.
struct Road<'a> {
    app: &'a App,
    to: &'a Target,
    parcel: &'a Outgoing,
    talk: Option<Talk>,
    used: Instant,
}

impl Road<'_> {
    fn upload(&mut self, item: &Item, ticket: Option<Ticket>, path: &str, buffer: &mut [u8], count: &mut u64) -> io::Result<u16> {
        // Before the connection is looked at: it may take a while, and the other side closes one that is quiet.
        let mut file = open_file(self.app, self.parcel, item, ticket);
        if self.parcel.line.is_closed() {
            return Err(ErrorKind::ConnectionAborted.into());
        }
        if let Some(talk) = self.talk.take().filter(|_| self.used.elapsed() < Duration::from_secs(5)) {
            match self.upload_on(talk, item, &mut file, path, buffer, count) {
                // The other side had closed it meanwhile. If it did take the file it will refuse a second one, so nothing is lost by asking.
                Err(error) if lost(&error).is_none() && !is_late(&error) && !self.parcel.line.is_closed() => {
                    self.parcel.meter.bytes.fetch_sub(std::mem::take(count), Ordering::Relaxed);
                    if let Ok((file, _)) = &mut file {
                        file.rewind()?;
                    }
                }
                done => return done,
            }
        }
        let (talk, _) = open(self.app, self.to, &self.parcel.line, &SENDING, false)?;
        self.upload_on(talk, item, &mut file, path, buffer, count)
    }

    fn upload_on(&mut self, mut talk: Talk, item: &Item, file: &mut io::Result<Opened>, path: &str, buffer: &mut [u8], count: &mut u64) -> io::Result<u16> {
        talk.get_mut().wire().idle = SENDING.idle;
        // A file that does not go is begun all the same and cut off: so the other side knows at once that it will not come.
        let length = if file.is_ok() { item.size } else { item.size.max(1) };
        talk.get_mut().write_all(head(self.to, path, "application/octet-stream", length).as_bytes())?;
        let opened = match file {
            Ok(opened) => opened,
            Err(error) => {
                let _ = talk.get_mut().flush();
                return Err(std::mem::replace(error, ErrorKind::Other.into()));
            }
        };
        let mut sent = Ok(());
        while *count < item.size {
            let most = buffer.len().min(usize::try_from(item.size - *count).unwrap_or(usize::MAX));
            let got = match opened.0.read(&mut buffer[..most]) {
                Ok(0) => return changed(),
                Ok(got) => got,
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(_) => return Err(io::Error::other(Lost::Unreadable)),
            };
            // Found out before the last bytes leave: a file that grew must not arrive as a whole one.
            if *count + got as u64 == item.size && !same(opened, item) {
                return changed();
            }
            sent = talk.get_mut().write_all(&buffer[..got]);
            if sent.is_err() {
                break;
            }
            *count += got as u64;
            self.parcel.meter.bytes.fetch_add(got as u64, Ordering::Relaxed);
        }
        let sent = sent.and_then(|()| talk.get_mut().flush());
        if sent.is_err() {
            talk.get_mut().wire().idle = Duration::from_secs(2);
        }
        let whole = sent.is_ok();
        let reply = Reply::read(&mut talk, 64 * 1024).map_err(|error| sent.err().unwrap_or(error))?;
        if reply.stays && whole {
            self.talk = Some(talk);
            self.used = Instant::now();
        }
        Ok(reply.code)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sessions_are_read_with_care() {
        let (session, tokens) = read_session(r#"{"sessionId":"s","files":{"0":"t","1":null,"2":5},"more":[]}"#, 3).unwrap();
        assert_eq!((session.as_str(), tokens.len(), tokens["0"].as_str()), ("s", 1, "t"));
        for bad in ["", "{}", "[]", r#"{"sessionId":5,"files":{}}"#, r#"{"sessionId":"s"}"#, r#"{"sessionId":"s","files":[]}"#, &format!(r#"{{"sessionId":"{}","files":{{}}}}"#, "s".repeat(600))] {
            assert!(read_session(bad, 3).is_err(), "{bad}");
        }
        assert_eq!(sent_name("и\u{306}\\a"), "й_a");
        assert_eq!(apps_name("/../d//и\u{306}\\/./a").as_deref(), Some("d/й_/a"));
        assert_eq!((apps_name("d/.DS_Store"), apps_name("d/._x/a"), apps_name("../."), apps_name("")), (None, None, None, None));
        assert_eq!(apps_name(".DS_Store").as_deref(), Some(".DS_Store"), "chosen by itself");
    }
}
