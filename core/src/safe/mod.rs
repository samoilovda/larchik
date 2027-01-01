//! The safe: an encrypted file with folders in it and snapshots of folders. The format and what it protects from
//! are in docs/safe-format.md, the commands at the top of main.rs.
//!
//! Output, besides `P`, `L` and `X` of proto.rs:
//! `K key` - the session key, in hex. It opens the safe like the password does.
//! `S id number mark` - the safe and the state it is in now. The app keeps the three: a smaller number later means an
//! old copy, the same number with another mark means a copy that went its own way.
//! `W text` - nothing is lost, but something is not as it should be: a spare copy is damaged, a change was cut short.
//! `E ...` - an entry, the same line as for archives. The name is the whole path, the index means nothing.
//! `A source PATH` - where an added file or folder went: a taken name gets a number.
//! `N number made files bytes missed label` - a snapshot. Missed files could not be read.
//! `D sign kind size size path` - a difference: + new, - gone, * other content. Sizes are before and after, empty where there is none.
//! `I size free files bytes` - size of the safe, what compaction would free, files and their bytes in the current tree.
//!
//! Exit codes: 0 to 4 as in proto.rs (1 with `W` alone: nothing is lost), 20 damaged, 21 another change is under way,
//! 22 older than asked for, 23 no room, 24 the request makes no sense for this safe (no such path, a taken or bad name),
//! 25 Argon2 parameters out of bounds or not enough memory for them, 26 the newest state is damaged and safe-back would help.
//! After any of them, and after a kill, the safe is in the state before the change or after it.

mod check;
mod crypt;
mod cut;
mod header;
mod renew;
mod scan;
mod store;
mod tree;

use crate::create::own_name;
use crate::out::{Miss, Out};
use crate::proto::{self, Fail, Kind, Listed, Name, escape, say, unescape};
use crypt::{Cost, Key, random, unwrap, wrap};
use scan::Scan;
use std::collections::HashMap;
use std::fs;
use std::io::{self, ErrorKind, Read, Write};
use std::os::fd::AsFd;
use std::path::Path;
use store::{Id, Safe, Snapshot};
use tree::{Body, Entry, Node, Reader, Walk, good_name, parts};
use zeroize::Zeroizing;

pub type Result<T> = std::result::Result<T, Fail>;

fn damaged(text: &str) -> Fail {
    Fail::Safe(20, text.into())
}

fn refused(text: &str) -> Fail {
    Fail::Safe(24, text.into())
}

fn failed(text: impl Into<String>) -> Fail {
    Fail::Broken(text.into())
}

/// For writing to the safe.
fn room(error: io::Error) -> Fail {
    match error.kind() {
        // The last is the 4 GB of a FAT card.
        ErrorKind::StorageFull | ErrorKind::QuotaExceeded | ErrorKind::FileTooLarge => Fail::Safe(23, error.to_string()),
        _ => error.into(),
    }
}

/// Reads numbers and names off the front.
struct Bytes<'a>(&'a [u8]);

impl<'a> Bytes<'a> {
    fn take(&mut self, count: usize) -> Result<&'a [u8]> {
        let (taken, rest) = self.0.split_at_checked(count).ok_or(damaged("it ends too soon"))?;
        self.0 = rest;
        Ok(taken)
    }

    fn array<const N: usize>(&mut self) -> Result<[u8; N]> {
        let taken = self.take(N)?;
        Ok(std::array::from_fn(|i| taken[i]))
    }

    fn u8(&mut self) -> Result<u8> {
        Ok(self.array::<1>()?[0])
    }

    fn u32(&mut self) -> Result<u32> {
        Ok(u32::from_le_bytes(self.array()?))
    }

    fn u64(&mut self) -> Result<u64> {
        Ok(u64::from_le_bytes(self.array()?))
    }

    fn name(&mut self) -> Result<String> {
        let length = u16::from_le_bytes(self.array()?);
        String::from_utf8(self.take(length as usize)?.to_vec()).map_err(|_| damaged("a name is not text"))
    }
}

/// What came on stdin. The first line is a secret.
struct Request {
    secret: Zeroizing<String>,
    lines: Vec<Zeroizing<String>>,
}

impl Request {
    fn read() -> Result<Self> {
        // Past the buffer of stdin, which nobody would wipe.
        let mut input = fs::File::from(io::stdin().as_fd().try_clone_to_owned()?);
        let mut text = Zeroizing::new(vec![0; 64 << 10]);
        let mut size = 0;
        loop {
            // By hand: a vector that grows by itself leaves what it held lying about.
            if size == text.len() {
                let mut more = Zeroizing::new(vec![0; size * 4]);
                more[..size].copy_from_slice(&text);
                text = more;
            }
            match input.read(&mut text[size..])? {
                0 => break,
                count => size += count,
            }
        }
        text.truncate(size);
        let text = std::str::from_utf8(&text).map_err(|_| failed("bad request"))?;
        let mut lines = text.lines().map(|line| Zeroizing::new(line.to_string()));
        Ok(Self { secret: lines.next().unwrap_or_default(), lines: lines.collect() })
    }

    fn password(text: &str) -> Result<Zeroizing<String>> {
        let password = Zeroizing::new(unescape(text));
        if password.is_empty() { Err(Fail::Password) } else { Ok(password) }
    }

    fn open(&self, path: &str, change: bool) -> Result<Safe> {
        let (key, least) = self.key()?;
        let safe = Safe::with_key(Path::new(path), &key, least, change)?;
        let mark = self.secret.split('\t').nth(2);
        if safe.header.number == least && mark.is_some_and(|mark| *mark != **hex(&safe.proof[..8])) {
            return Err(Fail::Safe(22, "another copy of the safe, changed on its own".into()));
        }
        Ok(safe)
    }

    fn key(&self) -> Result<(Key, u64)> {
        let (text, least) = self.secret.split_once('\t').unwrap_or((&self.secret, "0"));
        let mut key = Zeroizing::new([0; 32]);
        if text.len() != 64 || !text.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            return Err(Fail::Password);
        }
        for (at, byte) in key.iter_mut().enumerate() {
            *byte = u8::from_str_radix(&text[at * 2..at * 2 + 2], 16).map_err(|_| Fail::Password)?;
        }
        Ok((key, number(least.split('\t').next().unwrap_or("0"))?))
    }

    fn line(&self, at: usize) -> Result<String> {
        self.lines.get(at).map(|line| unescape(line)).ok_or(failed("bad request"))
    }

    fn pairs(&self) -> Result<Vec<(String, String)>> {
        let pair = |line: &Zeroizing<String>| line.split_once('\t').map(|(a, b)| (unescape(a), unescape(b)));
        self.lines.iter().map(|line| pair(line).ok_or(failed("bad request"))).collect()
    }
}

fn number(text: &str) -> Result<u64> {
    text.parse().map_err(|_| failed("bad request"))
}

fn hex(bytes: &[u8]) -> Zeroizing<String> {
    let mut out = Zeroizing::new(String::with_capacity(bytes.len() * 2));
    for byte in bytes {
        for half in [byte >> 4, byte & 15] {
            out.push(char::from_digit(half as u32, 16).unwrap_or('0'));
        }
    }
    out
}

fn tell_key(safe: &Safe) {
    say(format_args!("K\t{}", *hex(&safe.master[..])));
}

fn tell_state(safe: &Safe) {
    say(format_args!("S\t{}\t{}\t{}", *hex(&safe.header.safe), safe.header.number, *hex(&safe.proof[..8])));
}

fn worn(text: &str) {
    say(format_args!("W\t{}", escape(text)));
}

/// False when something was left out, and a line of output said what.
pub fn run(command: &str, args: &[&str]) -> Result<bool> {
    let request = Request::read()?;
    match (command, args) {
        ("create", [path, cost @ ..]) => {
            let cost = match cost {
                [] => Cost::usual(),
                [memory, passes] => Cost { memory_kib: number(memory)?.try_into().unwrap_or(0), passes: number(passes)?.try_into().unwrap_or(0) },
                _ => return Err(failed("bad request")),
            };
            create(Path::new(path), &Request::password(&request.secret)?, cost)
        }
        ("open", [path]) => {
            let safe = Safe::with_password(Path::new(path), Request::password(&request.secret)?.as_bytes(), false)?;
            tell_key(&safe);
            tell_state(&safe);
            if safe.worn {
                worn(check::WORN);
            }
            Ok(true)
        }
        ("info", [path]) => check::info(&request.open(path, false)?),
        ("list", [path, state]) => list(&request.open(path, false)?, number(state)?),
        ("add", [path]) => add(request.open(path, true)?, &request),
        ("folder", [path]) => folders(request.open(path, true)?, &request),
        ("move", [path]) => moves(request.open(path, true)?, &request),
        ("remove", [path]) => remove(request.open(path, true)?, &request),
        ("extract", [path, dir, state]) => extract(&request.open(path, false)?, Path::new(dir), number(state)?, &request),
        ("read", [path, state, offset, length]) => {
            // Stdout is taken by the bytes.
            let done = request.open(path, false).and_then(|safe| read(&safe, &request.line(0)?, number(state)?, number(offset)?, number(length)?));
            if let Err(fail) = &done {
                eprintln!("{}", fail.text().unwrap_or("wrong key"));
                std::process::exit(fail.code().into());
            }
            Ok(true)
        }
        ("snapshot", [path]) => snapshot(request.open(path, true)?, &request.line(0)?, Path::new(&request.line(1)?)),
        ("snapshots", [path]) => {
            request.open(path, false)?.index.snapshots.iter().for_each(tell_snapshot);
            Ok(true)
        }
        ("diff", [path, old, new]) => {
            let safe = request.open(path, false)?;
            diff(&safe, "", Some(&tree::root(&safe, number(old)?)?), Some(&tree::root(&safe, number(new)?)?), 0)?;
            Ok(true)
        }
        ("forget", [path, state]) => {
            let mut safe = request.open(path, true)?;
            let number = tree::snapshot(&safe, number(state)?)?.number;
            safe.index.snapshots.retain(|snapshot| snapshot.number != number);
            done(safe)
        }
        ("verify", [path]) => check::verify(&request.open(path, false)?),
        ("password", [path, how @ ("key" | "all")]) => {
            let (old, new) = (Request::password(&request.secret)?, Request::password(request.lines.first().map_or("", |line| line))?);
            password(Path::new(path), old.as_bytes(), new.as_bytes(), *how == "all")
        }
        ("compact", [path]) => {
            let safe = request.open(path, true)?;
            let (master, slots) = (safe.master.clone(), safe.header.slots);
            tell_state(&renew::renew(safe, master, slots)?);
            Ok(true)
        }
        ("trim", [path]) => {
            let mut safe = request.open(path, true)?;
            renew::clean(&safe.path);
            if safe.worn {
                // Whichever slot it is.
                safe.switch()?;
                safe.switch()?;
            }
            safe.trim()?;
            tell_state(&safe);
            Ok(true)
        }
        ("back", [path]) => {
            tell_state(&Safe::back(Path::new(path), &request.key()?.0)?);
            Ok(true)
        }
        // When it is needed, safe-open has no key to give.
        ("back", [path, "password"]) => {
            let path = Path::new(path);
            let safe = Safe::back(path, &Safe::master(path, Request::password(&request.secret)?.as_bytes())?)?;
            tell_key(&safe);
            tell_state(&safe);
            Ok(true)
        }
        _ => Err(failed("usage: see the top of main.rs")),
    }
}

/// Commits the change and tells the new state.
fn done(mut safe: Safe) -> Result<bool> {
    safe.commit()?;
    tell_state(&safe);
    Ok(true)
}

fn create(path: &Path, password: &str, cost: Cost) -> Result<bool> {
    let id = random()?;
    let master = Zeroizing::new(random()?);
    let mut slots = [[0; crypt::SLOT]; 8];
    // The slow part comes before the file, so a kill hardly ever leaves half a safe.
    slots[0] = wrap(&master, password.as_bytes(), &id, cost)?;
    if path.exists() {
        return Err(refused("there is a file of this name"));
    }
    let mut safe = Safe::fresh(path, id, master, slots, 0)?;
    let made = (|| {
        safe.index.root = tree::save(&mut safe, &Node::new())?;
        safe.commit()?;
        // Into the other slot too: from the start there are two.
        safe.switch()
    })();
    if let Err(fail) = made {
        let _ = fs::remove_file(path);
        return Err(fail);
    }
    renew::sync_folder(path);
    tell_key(&safe);
    tell_state(&safe);
    Ok(true)
}

fn password(path: &Path, old: &[u8], new: &[u8], all: bool) -> Result<bool> {
    let mut safe = Safe::with_password(path, old, true)?;
    let id = safe.header.safe;
    let master = if all { Zeroizing::new(random()?) } else { safe.master.clone() };
    let slot = wrap(&master, new, &id, Cost::usual())?;
    // The old password is gone for good after this, so make sure of the new one.
    if unwrap(&slot, new, &id)?.as_ref() != Some(&master) {
        return Err(failed("the new password does not open the key"));
    }
    if all {
        let mut slots = [[0; crypt::SLOT]; 8];
        slots[0] = slot;
        safe = renew::renew(safe, master, slots)?;
    } else {
        safe.header.slots[safe.opened] = slot;
        // Both headers: the old password must not open the spare one.
        safe.switch()?;
        safe.switch()?;
    }
    tell_key(&safe);
    tell_state(&safe);
    Ok(true)
}

fn tell_entry(path: &str, entry: &Entry) {
    let kind = if matches!(entry.body, Body::Folder(_)) { Kind::Folder } else { Kind::File };
    let name = Name::Declared(path);
    Listed { index: 0, kind, size: entry.size(), packed: None, modified: Some(entry.modified.0), encrypted: true, crc: None, method: "", name }.print();
}

fn lost(path: &str) {
    proto::problem(&format!("{}: the folder is damaged", if path.is_empty() { "/" } else { path }));
}

fn list(safe: &Safe, state: u64) -> Result<bool> {
    let root = Entry::folder(tree::root(safe, state)?, (0, 0));
    let mut whole = true;
    Walk::new(safe, &mut tell_entry, &mut |path| {
        whole = false;
        lost(path);
    })
    .entry("", &root, 0)?;
    Ok(whole)
}

fn add(mut safe: Safe, request: &Request) -> Result<bool> {
    let place = request.line(0)?;
    let place = parts(&place)?;
    let root = safe.index.root;
    let Body::Folder(folder) = tree::find(&safe, &root, &place)?.body else { return Err(refused("not a folder")) };
    let mut taken = tree::load(&safe, &folder)?.keys().map(|name| name.to_lowercase()).collect();
    let mut scan = Scan::new(&safe)?;
    let mut found = Vec::new();
    for line in &request.lines[1..] {
        let source = unescape(line);
        let Some(one) = scan.look(Path::new(&source), place.len() + 1) else { continue };
        // Of a path that ends with .. there is no name.
        let name = Path::new(&source).file_name().and_then(|name| name.to_str()).unwrap_or("");
        let name = own_name(name, one.is_folder(), &mut taken);
        if !good_name(&name) {
            return Err(refused(&format!("{source}: not a name for the safe")));
        }
        found.push((source, name, one));
    }
    let mut new = Vec::new();
    for (source, name, one) in &found {
        if let Some(entry) = scan.take(&mut safe, one, None)? {
            let path: Vec<_> = place.iter().copied().chain([name.as_str()]).collect();
            new.push((name.clone(), entry, format!("A\t{}\t{}", escape(source), escape(&path.join("/")))));
        }
    }
    safe.index.root = tree::edit(&mut safe, &root, &place, &mut |_, node| {
        node.extend(new.iter().map(|(name, entry, _)| (name.clone(), entry.clone())));
        Ok(())
    })?;
    safe.commit()?;
    // Only what is really in the safe is told: the app may now delete the source.
    new.iter().for_each(|(_, _, line)| say(format_args!("{line}")));
    tell_state(&safe);
    Ok(scan.whole)
}

/// Puts an entry where nothing of the name is yet.
fn place(safe: &mut Safe, path: &str, entry: Entry) -> Result<()> {
    let parts = parts(path)?;
    let Some((name, folder)) = parts.split_last() else { return Err(refused("the root has no name")) };
    let root = safe.index.root;
    safe.index.root = tree::edit(safe, &root, folder, &mut |_, node| {
        // Phones take Report.pdf and report.pdf for the same name.
        if node.keys().any(|other| other.to_lowercase() == name.to_lowercase()) {
            return Err(refused(&format!("{path}: the name is taken")));
        }
        node.insert(name.to_string(), entry.clone());
        Ok(())
    })?;
    Ok(())
}

fn take_out(safe: &mut Safe, path: &str) -> Result<Entry> {
    let parts = parts(path)?;
    let Some((name, folder)) = parts.split_last() else { return Err(refused("the root stays")) };
    let root = safe.index.root;
    let mut out = None;
    safe.index.root = tree::edit(safe, &root, folder, &mut |_, node| {
        out = node.remove(*name);
        Ok(())
    })?;
    out.ok_or_else(|| refused(&format!("{path}: not there")))
}

fn folders(mut safe: Safe, request: &Request) -> Result<bool> {
    let empty = tree::save(&mut safe, &Node::new())?;
    for line in &request.lines {
        place(&mut safe, &unescape(line), Entry::folder(empty, (scan::now().0, 0)))?;
    }
    done(safe)
}

fn moves(mut safe: Safe, request: &Request) -> Result<bool> {
    for (from, to) in request.pairs()? {
        // Taken out first, so a folder cannot go into itself: that place is no longer there.
        let entry = take_out(&mut safe, &from)?;
        place(&mut safe, &to, entry)?;
    }
    // Now deeper than the limit, it would not be listed.
    let root = Entry::folder(safe.index.root, (0, 0));
    Walk::new(&safe, &mut |_, _| {}, &mut |_| {}).entry("", &root, 0)?;
    done(safe)
}

fn remove(mut safe: Safe, request: &Request) -> Result<bool> {
    for line in &request.lines {
        take_out(&mut safe, &unescape(line))?;
    }
    done(safe)
}

fn extract(safe: &Safe, dir: &Path, state: u64, request: &Request) -> Result<bool> {
    let root = tree::root(safe, state)?;
    let mut out = Out::new(Some(dir), HashMap::new())?;
    let mut entries = Vec::new();
    let mut holes = Vec::new();
    for (path, name) in request.pairs()? {
        let entry = tree::find(safe, &root, &parts(&path)?)?;
        if name.is_empty() && matches!(entry.body, Body::File { .. }) {
            return Err(failed("bad request"));
        }
        let mut see = |path: &str, entry: &Entry| entries.push((path.to_string(), entry.clone()));
        let mut lost = |path: &str| holes.push(path.to_string());
        Walk::new(safe, &mut see, &mut lost).entry(&name, &entry, 0)?;
    }
    out.progress.total = entries.iter().fold(0, |sum: u64, (_, entry)| sum.saturating_add(entry.size()));
    for (index, (name, entry)) in entries.into_iter().enumerate() {
        out.want(index, name);
        match &entry.body {
            Body::Folder(_) => out.folder(index, Some(entry.modified.0))?,
            Body::File { size, pieces } => {
                let done = match Reader::new(safe, *size, pieces, 0) {
                    Ok(mut data) => out.file(index, Some(entry.modified.0), &mut data),
                    Err(fail) => Err(Miss::Read(io::Error::other(fail.text().unwrap_or("damaged").to_string()))),
                };
                match done {
                    Ok(_) => {}
                    Err(Miss::Read(error)) => out.problem(index, &error.to_string()),
                    Err(Miss::Stop(fail)) => return Err(fail),
                }
            }
        }
    }
    out.finish();
    holes.iter().for_each(|path| lost(path));
    Ok(out.whole && holes.is_empty())
}

fn read(safe: &Safe, path: &str, state: u64, offset: u64, length: u64) -> Result<()> {
    let entry = tree::find(safe, &tree::root(safe, state)?, &parts(path)?)?;
    let Body::File { size, pieces } = &entry.body else { return Err(refused("not a file")) };
    let mut data = Reader::new(safe, *size, pieces, offset)?.take(length);
    let mut buffer = vec![0; 256 << 10];
    let mut out = io::stdout().lock();
    loop {
        match data.read(&mut buffer) {
            Ok(0) => break,
            Ok(count) => out.write_all(&buffer[..count])?,
            Err(error) => return Err(damaged(&error.to_string())),
        }
    }
    Ok(out.flush()?)
}

fn tell_snapshot(snapshot: &Snapshot) {
    let Snapshot { number, made, files, bytes, missed, label, .. } = snapshot;
    say(format_args!("N\t{number}\t{made}\t{files}\t{bytes}\t{missed}\t{}", escape(label)));
}

fn snapshot(mut safe: Safe, label: &str, source: &Path) -> Result<bool> {
    if !good_name(label) {
        return Err(refused("not a name for a snapshot"));
    }
    if !fs::metadata(source)?.is_dir() {
        return Err(refused("not a folder"));
    }
    // The folder itself may be given through a link, as /sdcard is. Inside links are not followed.
    let source = fs::canonicalize(source)?;
    let mut scan = Scan::new(&safe)?;
    let found = scan.look(&source, 0).ok_or(failed("cannot read the folder"))?;
    let before = safe.index.snapshots.iter().rev().find(|snapshot| snapshot.label == label).map(|snapshot| Entry::folder(snapshot.root, (0, 0)));
    let Some(Entry { body: Body::Folder(root), .. }) = scan.take(&mut safe, &found, before.as_ref())? else {
        return Err(refused("not a folder"));
    };
    let mut bytes = 0u64;
    Walk::new(&safe, &mut |_, entry| bytes = bytes.saturating_add(entry.size()), &mut |_| {}).entry("", &Entry::folder(root, (0, 0)), 0)?;
    let number = safe.index.next;
    safe.index.next = number.checked_add(1).ok_or(damaged("the index makes no sense"))?;
    let new = Snapshot { number, made: scan::now().0, files: scan.files, bytes, missed: scan.missed, root, label: label.into() };
    safe.index.snapshots.push(new.clone());
    safe.commit()?;
    tell_snapshot(&new);
    tell_state(&safe);
    Ok(scan.whole)
}

/// Only names and contents count, not times.
fn diff(safe: &Safe, path: &str, old: Option<&Id>, new: Option<&Id>, depth: usize) -> Result<()> {
    if old == new {
        return Ok(());
    }
    if depth > tree::DEPTH {
        return Err(damaged("folders are too deep"));
    }
    let load = |id: Option<&Id>| id.map_or(Ok(Node::new()), |id| tree::load(safe, id));
    let (old, mut new) = (load(old)?, load(new)?);
    let mut pairs: Vec<_> = old.into_iter().map(|(name, entry)| { let other = new.remove(&name); (name, Some(entry), other) }).collect();
    pairs.extend(new.into_iter().map(|(name, entry)| (name, None, Some(entry))));
    pairs.sort_by(|a, b| a.0.cmp(&b.0));
    for (name, old, new) in pairs {
        let path = if path.is_empty() { name } else { format!("{path}/{name}") };
        let tell = |sign: char, kind: char, old: &str, new: &str| say(format_args!("D\t{sign}\t{kind}\t{old}\t{new}\t{}", escape(&path)));
        let size = |entry: &Entry| entry.size().to_string();
        if let (Some(Entry { body: a @ Body::File { .. }, .. }), Some(Entry { body: b @ Body::File { .. }, .. })) = (&old, &new) {
            if a != b {
                let [a, b] = [&old, &new].map(|entry| entry.as_ref().map(size).unwrap_or_default());
                tell('*', 'f', &a, &b);
            }
            continue;
        }
        let folder = |entry: &Option<Entry>| entry.as_ref().and_then(|entry| if let Body::Folder(id) = entry.body { Some(id) } else { None });
        let (a, b) = (folder(&old), folder(&new));
        // Gone before new: a file may have become a folder.
        if let Some(entry) = old.as_ref().filter(|_| a.is_none()) {
            tell('-', 'f', &size(entry), "");
        }
        if a.is_some() && b.is_none() {
            tell('-', 'd', "", "");
        }
        if b.is_some() && a.is_none() {
            tell('+', 'd', "", "");
        }
        diff(safe, &path, a.as_ref(), b.as_ref(), depth + 1)?;
        if let Some(entry) = new.as_ref().filter(|_| b.is_none()) {
            tell('+', 'f', "", &size(entry));
        }
    }
    Ok(())
}
