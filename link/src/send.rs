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
use crate::wire::{Line, is_late};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufRead, ErrorKind, Read, Write};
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

struct Item {
    path: PathBuf,
    name: String,
    size: u64,
    modified: Option<SystemTime>,
}

/// Names of the files of a folder are sent as "folder/sub/file", the way LocalSend does. Links in a folder are left out: they
/// may lead anywhere, around in a circle too.
struct Walk<'a> {
    app: &'a App,
    items: Vec<Item>,
    /// Links, and what could not be read.
    skipped: usize,
}

impl Walk<'_> {
    fn add(&mut self, path: &Path, name: String, depth: usize) {
        let Ok(meta) = fs::symlink_metadata(path) else {
            self.skipped += 1;
            return;
        };
        if self.items.len() > self.app.limits.files || self.app.home.holds(path) {
            // Our own key is nobody's business.
            self.skipped += 1;
        } else if meta.is_file() {
            self.items.push(Item { path: path.into(), name, size: meta.len(), modified: meta.modified().ok() });
        } else if meta.is_dir() && depth < 100 {
            let Ok(inside) = fs::read_dir(path) else {
                self.skipped += 1;
                return;
            };
            let mut inside: Vec<_> = inside.flatten().map(|entry| entry.file_name()).collect();
            inside.sort();
            for entry in inside {
                let part = entry.to_string_lossy();
                // What Larchik keeps for itself: unfinished work and the trash.
                if !part.starts_with(".larchik-") {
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

/// A parcel on its way out.
pub struct Outgoing {
    pub id: u32,
    pub peer: u32,
    pub address: Ipv4Addr,
    pub line: Line,
    pub session: Mutex<Option<String>>,
    pub theirs: AtomicBool,
}

/// Sends what the person chose. One parcel at a time for a peer: LocalSend takes no more.
pub fn send(app: &'static App, peer: u32, paths: Vec<PathBuf>) {
    let (to, parcel) = {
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
        let parcel = Arc::new(Outgoing { id: app.number(), peer, address: to.address, line: Line::default(), session: Mutex::new(None), theirs: AtomicBool::new(false) });
        state.outgoing.push(parcel.clone());
        (to, parcel)
    };
    let id = parcel.id;
    let started = spawn("send", move || {
        let mut walk = Walk { app, items: Vec::new(), skipped: 0 };
        let mut taken = HashSet::new();
        for path in &paths {
            // The person may have chosen a link. What it leads to is meant, under the name that was seen.
            let Ok(real) = fs::canonicalize(path) else {
                walk.skipped += 1;
                continue;
            };
            let name = sent_name(&path.file_name().or(real.file_name()).map_or("files".into(), |name| name.to_string_lossy()));
            // Two folders of one name from different places must not become one.
            let name = (0..).map(|number| numbered(&name, number)).find(|name| taken.insert(name.to_lowercase())).unwrap_or(name);
            walk.add(&real, name, 0);
        }
        if walk.skipped > 0 {
            say!("trouble", "send", format!("{} left out", walk.skipped));
        }
        let items = walk.items;
        let bytes: u64 = items.iter().map(|item| item.size).sum();
        say!("began", id, "out", peer, items.len(), bytes);
        let meter = app.meters.add(id);
        let end = if items.is_empty() {
            End::of("nothing")
        } else if items.len() > app.limits.files {
            End { text: "too many files".into(), ..End::of("broken") }
        } else {
            transfer(app, &to, &parcel, &meter, &items)
        };
        finish(app, &to, &parcel, &meter, end, items.len());
    });
    if !started {
        lock(&app.state).outgoing.retain(|one| one.id != id);
        say!("trouble", "send", "no thread");
    }
}

struct End {
    how: &'static str,
    done: usize,
    text: String,
}

impl End {
    fn of(how: &'static str) -> Self {
        Self { how, done: 0, text: String::new() }
    }
}

fn finish(app: &App, to: &Target, parcel: &Outgoing, meter: &Meter, mut end: End, count: usize) {
    if matches!(end.how, "broken" | "silent") && !parcel.line.is_closed() && lock(&parcel.session).is_some() {
        // Who stops a parcel cuts the connection first and says so a moment later.
        for _ in 0..15 {
            std::thread::sleep(Duration::from_millis(100));
            if parcel.line.is_closed() {
                break;
            }
        }
    }
    if parcel.line.is_closed() && !matches!(end.how, "whole" | "part") {
        end.how = "cancelled";
        end.text.clear();
        if !parcel.theirs.load(Ordering::Relaxed) {
            // Before the parcel is over for the app: without a session these words would hit the next request too.
            let session = lock(&parcel.session).clone().unwrap_or_default();
            tell_cancel(app, to, &session);
        }
    }
    let mut state = lock(&app.state);
    state.outgoing.retain(|one| one.id != parcel.id);
    app.meters.end(meter);
    let (id, done, count) = (parcel.id.to_string(), end.done.to_string(), count.to_string());
    let mut fields = vec!["end", &id, end.how, &done, &count];
    if !end.text.is_empty() {
        fields.push(&end.text);
    }
    crate::say::raw(&crate::say::line(&fields));
    drop(state);
    if let Some(print) = to.print.as_ref().filter(|_| end.done > 0) {
        app.met(print);
    }
}

pub fn cancel(app: &App, id: u32) {
    if let Some(parcel) = lock(&app.state).outgoing.iter().find(|parcel| parcel.id == id) {
        parcel.line.close();
    }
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

fn read_session(text: &str) -> Result<(String, HashMap<String, String>), Bad> {
    let (mut session, mut tokens) = (None, None);
    let mut reader = Reader::new(text);
    reader.object(|r, key| {
        match key {
            "sessionId" => session = Some(r.string()?),
            "files" => {
                let mut all = HashMap::new();
                r.object(|r, id| {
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

fn transfer(app: &App, to: &Target, parcel: &Outgoing, meter: &Meter, items: &[Item]) -> End {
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
                say!("waits", parcel.id);
            }
            talk.get_mut().wire().idle = PATIENCE;
        } else {
            talk.get_mut().wire().idle = Duration::from_secs(2);
        }
        let reply = Reply::read(&mut talk, 16 << 20).map_err(|error| sent.err().unwrap_or(error))?;
        Ok((talk, shown, reply))
    })();
    let (first, shown, reply) = match asked {
        Ok(all) => all,
        Err(error) if is_stranger(&error) => return End::of("stranger"),
        Err(_) => return End::of("silent"),
    };
    match reply.code {
        200 => {}
        204 => return End::of("nothing"),
        401 => return End { text: "pin".into(), ..End::of("declined") },
        403 => return End::of("declined"),
        409 => return End::of("busy"),
        429 => return End::of("refused"),
        507 => return End::of("room"),
        code => return End { text: format!("HTTP {code}"), ..End::of("broken") },
    }
    let Ok((session, tokens)) = read_session(&reply.text) else { return End { text: "not an answer".into(), ..End::of("broken") } };
    *lock(&parcel.session) = Some(session.clone());
    let chosen: Vec<(usize, &String)> = (0..items.len()).filter_map(|i| tokens.get(&i.to_string()).map(|token| (i, token))).collect();
    if chosen.is_empty() {
        return End::of("nothing");
    }
    // The certificate stays the one that took the offer.
    let to = Target { print: shown, ..to.clone() };
    let mut road = Road { app, to: &to, parcel, talk: reply.stays.then_some(first), used: Instant::now() };
    let mut end = End::of("whole");
    let mut buffer = vec![0; 128 * 1024];
    for (i, token) in &chosen {
        let item = &items[*i];
        let path = format!("{API}/upload?sessionId={}&fileId={i}&token={}", encode(&session), encode(token));
        let mut count = 0;
        let sent = road.upload(item, &path, &mut buffer, meter, &mut count);
        if !matches!(sent, Ok(200..300)) {
            meter.bytes.fetch_sub(count, Ordering::Relaxed);
        }
        match sent {
            Ok(200..300) => {
                end.done += 1;
                meter.files.fetch_add(1, Ordering::Relaxed);
            }
            Ok(507) => return End { how: "room", ..end },
            Ok(403 | 409) => return End { how: "broken", ..end },
            Ok(_) => end.how = "broken",
            Err(error) if is_changed(&error) => {
                if end.how == "whole" {
                    end.how = "changed";
                }
            }
            Err(error) if is_stranger(&error) => return End { how: "stranger", ..end },
            Err(_) => return End { how: "broken", ..end },
        }
        if parcel.line.is_closed() {
            return End { how: "broken", ..end };
        }
    }
    if end.how == "whole" && chosen.len() < items.len() {
        end.how = "part";
    }
    end
}

/// The file is not what it was when it was announced, or cannot be read any more.
#[derive(Debug)]
struct Changed;

impl std::fmt::Display for Changed {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("the file has changed")
    }
}

impl std::error::Error for Changed {}

fn is_changed(error: &io::Error) -> bool {
    error.get_ref().is_some_and(|inner| inner.is::<Changed>())
}

fn changed<T>() -> io::Result<T> {
    Err(io::Error::other(Changed))
}

fn same(file: &File, item: &Item) -> bool {
    file.metadata().is_ok_and(|meta| meta.is_file() && meta.len() == item.size && meta.modified().ok() == item.modified)
}

fn open_file(item: &Item) -> Option<File> {
    let mut options = OpenOptions::new();
    options.read(true);
    // A link in place of the file is not the file, and a pipe would never open.
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::custom_flags(&mut options, libc::O_NOFOLLOW | libc::O_NONBLOCK);
    options.open(&item.path).ok().filter(|file| same(file, item))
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
    fn upload(&mut self, item: &Item, path: &str, buffer: &mut [u8], meter: &Meter, count: &mut u64) -> io::Result<u16> {
        if let Some(talk) = self.talk.take().filter(|_| self.used.elapsed() < Duration::from_secs(5)) {
            match self.upload_on(talk, item, path, buffer, meter, count) {
                // The other side had closed it meanwhile. If it did take the file it will refuse a second one, so nothing is lost by asking.
                Err(error) if !is_changed(&error) && !is_late(&error) && !self.parcel.line.is_closed() => {
                    meter.bytes.fetch_sub(std::mem::take(count), Ordering::Relaxed);
                }
                done => return done,
            }
        }
        let (talk, _) = open(self.app, self.to, &self.parcel.line, &SENDING, false)?;
        self.upload_on(talk, item, path, buffer, meter, count)
    }

    fn upload_on(&mut self, mut talk: Talk, item: &Item, path: &str, buffer: &mut [u8], meter: &Meter, count: &mut u64) -> io::Result<u16> {
        let file = open_file(item);
        talk.get_mut().wire().idle = SENDING.idle;
        // A file that changed is begun all the same and cut off: so the other side knows at once that it will not come.
        let length = if file.is_some() { item.size } else { item.size.max(1) };
        talk.get_mut().write_all(head(self.to, path, "application/octet-stream", length).as_bytes())?;
        let Some(mut file) = file else {
            let _ = talk.get_mut().flush();
            return changed();
        };
        let mut sent = Ok(());
        while *count < item.size {
            let most = buffer.len().min(usize::try_from(item.size - *count).unwrap_or(usize::MAX));
            let got = match file.read(&mut buffer[..most]) {
                Ok(0) => return changed(),
                Ok(got) => got,
                Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                Err(_) => return changed(),
            };
            // Found out before the last bytes leave: a file that grew must not arrive as a whole one.
            if *count + got as u64 == item.size && !same(&file, item) {
                return changed();
            }
            sent = talk.get_mut().write_all(&buffer[..got]);
            if sent.is_err() {
                break;
            }
            *count += got as u64;
            meter.bytes.fetch_add(got as u64, Ordering::Relaxed);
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
        let (session, tokens) = read_session(r#"{"sessionId":"s","files":{"0":"t","1":null,"2":5},"more":[]}"#).unwrap();
        assert_eq!((session.as_str(), tokens.len(), tokens["0"].as_str()), ("s", 1, "t"));
        for bad in ["", "{}", "[]", r#"{"sessionId":5,"files":{}}"#, r#"{"sessionId":"s"}"#, r#"{"sessionId":"s","files":[]}"#, &format!(r#"{{"sessionId":"{}","files":{{}}}}"#, "s".repeat(600))] {
            assert!(read_session(bad).is_err(), "{bad}");
        }
        assert_eq!(sent_name("и\u{306}\\a"), "й_a");
    }
}
