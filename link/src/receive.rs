//! The server side of LocalSend v2. Every peer is taken for hostile: it can make a request appear on the screen, and nothing
//! more until the person accepts. After that it can write exactly the files it named, no longer than it said, from the
//! address that asked, and under the certificate it had then, if it showed one.

use crate::app::{App, Meter, lock, spawn};
use crate::http::{Body, Request, Stream, Talk, refusal, refuse, reply, talk};
use crate::json::{Bad, Reader, Writer};
use crate::messages::{API, Announced, Device, PAIR, TOO_MANY, read_offer};
use crate::net::{Network, is_local};
use crate::say;
use crate::send::{self, Target};
use crate::store::{Shelf, Tops, is_full, room};
use crate::tls::{self, Print, hex, random};
use crate::wire::{Wire, is_late};
use ring::digest;
use socket2::{Domain, Protocol, Socket, Type};
use std::collections::{HashMap, HashSet};
use std::io::{self, BufRead, ErrorKind, Read, Write};
use std::net::{Ipv4Addr, Shutdown, SocketAddr, SocketAddrV4, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub struct Door {
    address: Ipv4Addr,
    shut: Arc<AtomicBool>,
}

fn open(address: Ipv4Addr, port: u16, again: bool) -> io::Result<TcpListener> {
    let socket = Socket::new(Domain::IPV4, Type::STREAM, Some(Protocol::TCP))?;
    if again {
        socket.set_reuse_address(true)?;
    }
    socket.bind(&SocketAddr::V4(SocketAddrV4::new(address, port)).into())?;
    socket.listen(64)?;
    socket.set_nonblocking(true)?;
    Ok(socket.into())
}

/// A port whose last connections are still fading away may be taken again. Linux allows that only when they were made with the
/// same wish, and never while somebody listens. On a Mac the wish would let us take the port away from a LocalSend that
/// listens on all addresses, so there first see whether anybody is there.
fn bind(address: Ipv4Addr, port: u16) -> io::Result<TcpListener> {
    if cfg!(any(target_os = "android", target_os = "linux")) {
        return open(address, port, true);
    }
    match open(address, port, false) {
        Err(error) if error.kind() == ErrorKind::AddrInUse && cfg!(unix) => {
            let to = SocketAddr::V4(SocketAddrV4::new(address, port));
            if TcpStream::connect_timeout(&to, Duration::from_millis(300)).is_ok() { Err(error) } else { open(address, port, true) }
        }
        opened => opened,
    }
}

/// Listens on these networks and no others. Calling it again follows a change of networks. False when no port was free.
pub fn listen(app: &'static App, networks: &[Network]) -> bool {
    let mut doors = lock(&app.doors);
    doors.retain(|door| {
        let stays = networks.iter().any(|network| network.address == door.address) && !door.shut.load(Ordering::Relaxed);
        if !stays {
            door.shut.store(true, Ordering::Relaxed);
        }
        stays
    });
    if doors.is_empty() {
        app.port.store(0, Ordering::Relaxed);
    }
    for network in networks {
        if doors.iter().any(|door| door.address == network.address) {
            continue;
        }
        let ports = match (app.port.load(Ordering::Relaxed), app.limits.port) {
            (0, 0) => 0..=0,
            (0, first) => first..=first.saturating_add(9),
            // One port for all networks: announcements name only one.
            (port, _) => port..=port,
        };
        let Some(listener) = ports.into_iter().find_map(|port| bind(network.address, port).ok()) else { continue };
        let Ok(at) = listener.local_addr() else { continue };
        app.port.store(at.port(), Ordering::Relaxed);
        let shut = Arc::new(AtomicBool::new(false));
        let seen = shut.clone();
        if spawn("door", move || stand(app, &listener, &seen)) {
            doors.push(Door { address: network.address, shut });
        }
    }
    !doors.is_empty()
}

fn stand(app: &'static App, listener: &TcpListener, shut: &AtomicBool) {
    while !shut.load(Ordering::Relaxed) {
        #[cfg(unix)]
        if !crate::sys::ready(listener, 2000) {
            continue;
        }
        let (socket, from) = match listener.accept() {
            Ok((socket, SocketAddr::V4(from))) => (socket, *from.ip()),
            Ok(_) => continue,
            Err(error) if matches!(error.kind(), ErrorKind::WouldBlock | ErrorKind::Interrupted | ErrorKind::ConnectionAborted) => {
                std::thread::sleep(Duration::from_millis(if cfg!(unix) { 1 } else { 50 }));
                continue;
            }
            Err(error) if error.kind() == ErrorKind::InvalidInput => break,
            // Out of descriptors, most likely.
            Err(_) => {
                std::thread::sleep(Duration::from_millis(100));
                continue;
            }
        };
        if !is_local(from) || socket.set_nonblocking(false).is_err() {
            continue;
        }
        if let Some(guest) = Guest::enter(app, from) {
            spawn("guest", move || {
                let _ = serve(app, socket, guest.0);
                drop(guest);
            });
        }
    }
    // The network went away, and `listen` finds out on its next round.
    shut.store(true, Ordering::Relaxed);
}

/// One connection, counted as long as it lasts.
struct Guest(Ipv4Addr, &'static App);

impl Guest {
    fn enter(app: &'static App, from: Ipv4Addr) -> Option<Self> {
        let mut each = lock(&app.each);
        let count = each.entry(from).or_insert(0);
        if *count >= app.limits.per_address || app.connections.load(Ordering::Relaxed) >= app.limits.connections {
            return None;
        }
        *count += 1;
        app.connections.fetch_add(1, Ordering::Relaxed);
        Some(Self(from, app))
    }
}

impl Drop for Guest {
    fn drop(&mut self) {
        let mut each = lock(&self.1.each);
        if let Some(count) = each.get_mut(&self.0) {
            *count -= 1;
            if *count == 0 {
                each.remove(&self.0);
            }
        }
        self.1.connections.fetch_sub(1, Ordering::Relaxed);
    }
}

/// Who is on the other end of a connection.
struct Guesswork {
    from: Ipv4Addr,
    shown: Option<Print>,
    /// TLS 1.3, which pairing insists on.
    newest: bool,
}

fn serve(app: &'static App, socket: TcpStream, from: Ipv4Addr) -> io::Result<()> {
    // One clock for the handshake, the headers and a short body: a byte now and then does not stop it.
    let wire = Wire::new(socket, app.limits.read, Some(Instant::now() + app.limits.head))?;
    let stream = app.identity.accept(wire)?;
    let who = Guesswork { from, shown: tls::shown(stream.conn.peer_certificates()), newest: stream.conn.protocol_version() == Some(rustls::ProtocolVersion::TLSv1_3) };
    let mut talk = talk(Stream::Server(Box::new(stream)));
    loop {
        let (code, text, stays) = match answer(app, &mut talk, &who) {
            Ok(Some(answer)) => answer,
            Ok(None) => return Ok(()),
            Err(error) => match refusal(&error) {
                Some(code) => {
                    turn_away(&mut talk, code);
                    return Ok(());
                }
                None => return Err(error),
            },
        };
        let wire = talk.get_mut().wire();
        (wire.idle, wire.until) = (app.limits.read, Some(Instant::now() + app.limits.head));
        reply(talk.get_mut(), code, &text, stays)?;
        if !stays {
            if let Stream::Server(stream) = talk.get_mut() {
                stream.conn.send_close_notify();
                let _ = stream.flush();
                let _ = stream.sock.socket().shutdown(Shutdown::Write);
            }
            return Ok(());
        }
        // The next request has as long as the first.
        talk.get_mut().wire().until = Some(Instant::now() + app.limits.head);
    }
}

/// Closing with unread bytes would throw the answer away, so a little of what still comes is read first.
fn turn_away(talk: &mut Talk, code: u16) {
    let wire = talk.get_mut().wire();
    (wire.idle, wire.until) = (Duration::from_millis(300), Some(Instant::now() + Duration::from_secs(1)));
    if reply(talk.get_mut(), code, "", false).is_ok() {
        let mut buffer = [0; 16 * 1024];
        while talk.read(&mut buffer).is_ok_and(|count| count > 0) {}
    }
}

fn bad<T>(read: Result<T, Bad>) -> io::Result<T> {
    read.or_else(|_| refuse(400))
}

type Answer = io::Result<Option<(u16, String, bool)>>;

fn answer(app: &'static App, talk: &mut Talk, who: &Guesswork) -> Answer {
    let request = Request::read(talk)?;
    let mut body = Body::of(&request.head, false)?;
    let known = |path: &str| matches!(path, "/info" | "/register" | "/prepare-upload" | "/upload" | "/cancel");
    let path = match request.path.strip_prefix(API) {
        Some(path) if known(path) => path,
        None if request.path == PAIR => PAIR,
        _ => return refuse(404),
    };
    if request.method != if path == "/info" { "GET" } else { "POST" } {
        return refuse(405);
    }
    if request.head.has("expect", "100-continue") {
        talk.get_mut().write_all(b"HTTP/1.1 100 Continue\r\n\r\n")?;
        talk.get_mut().flush()?;
    }
    match path {
        "/info" => Ok(Some((200, app.device().json(false), false))),
        "/register" => {
            let text = body.text(talk, 16 * 1024)?;
            let mut reader = Reader::new(&text);
            let device = bad(Device::read(&mut reader).and_then(|device| reader.end().map(|()| device)))?;
            hello(app, who, device);
            Ok(Some((200, app.device().json(false), false)))
        }
        "/prepare-upload" => {
            let (code, text) = prepare(app, &mut body, who, talk)?;
            Ok(Some((code, text, request.stays() && code == 200)))
        }
        "/upload" => {
            let wire = talk.get_mut().wire();
            wire.until = None;
            let socket = wire.socket();
            upload(app, &request, &mut body, talk, &socket, who)?;
            Ok(Some((200, String::new(), request.stays())))
        }
        "/cancel" => {
            cancelled(app, who.from, request.query("sessionId"));
            Ok(Some((200, String::new(), false)))
        }
        _ => {
            let Some(shown) = who.shown.as_ref().filter(|_| who.newest) else { return refuse(403) };
            crate::pair::serve(app, talk, body, who.from, shown)?;
            Ok(None)
        }
    }
}

/// Someone says it is there, mostly in answer to our announcement.
fn hello(app: &'static App, who: &Guesswork, device: Device) {
    if device.print.as_ref() == Some(&app.identity.print) {
        return;
    }
    let mut state = lock(&app.state);
    match &who.shown {
        // Not its own words: a name that goes with another certificate is a lie.
        Some(shown) if device.secure => {
            if device.print.as_ref() == Some(shown) {
                app.list(&mut state, who.from, device, Some(shown.clone()), false, false);
            }
        }
        // Without a certificate these are only words. Go and see.
        _ => {
            if !state.touch(who.from, &device) {
                drop(state);
                app.answers.ask(who.from, device, false, app.limits.visits);
            }
        }
    }
}

const SHORT: u64 = 256 * 1024;

/// Reads what is offered, and how long the text of it was. A long one costs memory and time before anybody knows what it is
/// worth, so there is one at a time until it is read through, and it is a try from its first byte.
fn read(app: &App, body: &mut Body, who: &Guesswork, talk: &mut Talk) -> io::Result<(Device, Vec<Announced>, usize)> {
    if body.length.is_some_and(|length| length > app.limits.json as u64) {
        return refuse(413);
    }
    let is_long = body.length.is_none_or(|length| length > SHORT);
    {
        let mut state = lock(&app.state);
        if !who.shown.as_ref().is_some_and(|shown| state.known.is_paired(shown)) {
            let tries = state.tries.entry(who.from).or_insert(0);
            if *tries >= app.limits.tries {
                return refuse(429);
            }
            *tries += u32::from(is_long);
        }
    }
    let _long = if is_long {
        let Ok(long) = app.long.try_lock() else {
            // Not its fault.
            if let Some(tries) = lock(&app.state).tries.get_mut(&who.from) {
                *tries = tries.saturating_sub(1);
            }
            return refuse(409);
        };
        let wire = talk.get_mut().wire();
        wire.until = wire.until.map(|until| until + app.limits.head * 3);
        Some(long)
    } else {
        None
    };
    let text = body.text(talk, app.limits.json)?;
    let words = lock(&app.me).words.clone();
    match read_offer(&text, app.limits.files, &words) {
        Ok((device, files)) => Ok((device, files, if is_long { text.len() } else { 0 })),
        Err(bad) if bad == TOO_MANY => refuse(413),
        Err(_) => refuse(400),
    }
}

pub struct Offer {
    pub id: u32,
    from: Ipv4Addr,
    device: Device,
    /// What the certificate of who asked proved. Older LocalSend shows none.
    proved: Option<Print>,
    /// Its name on the list.
    pub peer: Option<u32>,
    files: Vec<Announced>,
    /// The length of a long request: about as much memory as this takes while it is open.
    weight: usize,
}

impl Offer {
    fn peer_name(&self) -> String {
        self.peer.map_or("-".into(), |peer| peer.to_string())
    }

    /// One request and one parcel at a time for each. Who shows a certificate is not held up by others at the same address.
    fn is_from(&self, from: Ipv4Addr, proved: &Option<Print>) -> bool {
        if self.proved.is_some() || proved.is_some() { self.proved == *proved } else { self.from == from }
    }
}

#[derive(Clone)]
enum Verdict {
    None,
    No,
    /// To these numbers of files, None for all. What follows is done by the thread of the connection: opening the folder may
    /// take as long as a Mac asks the person whether we may.
    Yes(Option<HashSet<usize>>),
}

/// A request on the screen. When it is no longer on the list, it was called off.
pub struct Question {
    offer: Arc<Offer>,
    verdict: Verdict,
}

impl Question {
    pub fn offer(&self) -> &Offer {
        &self.offer
    }
}

struct Progress {
    /// Of each accepted file: 0 not begun, 1 coming, 2 dealt with.
    states: Vec<u8>,
    left: usize,
    saved: usize,
    over: bool,
    sockets: Vec<(usize, Arc<TcpStream>)>,
    touched: Instant,
    /// How far it was the last time it had really moved.
    mark: (u64, u64, Instant),
    tops: Tops,
}

/// An accepted parcel.
pub struct Incoming {
    offer: Arc<Offer>,
    session: String,
    /// By the id of the file: which one it is, and its token.
    accepted: HashMap<String, (usize, String)>,
    bytes: u64,
    shelf: Arc<Shelf>,
    meter: Arc<Meter>,
    progress: Mutex<Progress>,
}

fn secret() -> String {
    hex(&random::<16>())
}

/// Takes the same time however much of it is right.
fn same(a: &str, b: &str) -> bool {
    a.len() == b.len() && a.bytes().zip(b.bytes()).fold(0, |all, (a, b)| all | (a ^ b)) == 0
}

/// Bytes that fit in the folder beside what open parcels may still bring.
fn left(state: &crate::app::State, free: u64, app: &App) -> u64 {
    let coming: u64 = state.incoming.iter().map(|one| one.bytes.saturating_sub(one.meter.bytes.load(Ordering::Relaxed))).sum();
    free.saturating_sub(app.limits.reserve).saturating_sub(coming)
}

fn prepare(app: &'static App, body: &mut Body, who: &Guesswork, talk: &mut Talk) -> io::Result<(u16, String)> {
    let (mut device, files, weight) = read(app, body, who, talk)?;
    if device.print.as_ref() == Some(&app.identity.print) || who.shown.as_ref() == Some(&app.identity.print) {
        return refuse(403);
    }
    if let Some(shown) = &who.shown {
        if device.print.as_ref().is_some_and(|claimed| claimed != shown) {
            return refuse(403);
        }
        device.print = Some(shown.clone());
        device.secure = true;
    }
    let bytes: u64 = files.iter().map(|file| file.size).sum();
    let free = room(&lock(&app.folder).clone());
    let id = app.number();
    let offer;
    {
        let mut state = lock(&app.state);
        let paired = who.shown.as_ref().is_some_and(|shown| state.known.is_paired(shown));
        let busy = state.asking.iter().any(|question| question.offer.is_from(who.from, &who.shown)) || state.incoming.iter().any(|one| one.offer.is_from(who.from, &who.shown));
        let fits = bytes < left(&state, free, app);
        let held: usize = state.asking.iter().map(|question| &question.offer).chain(state.incoming.iter().map(|one| &one.offer)).map(|offer| offer.weight).sum();
        if busy || !paired && (state.asking.len() + state.incoming.len() >= app.limits.at_once || weight > 0 && held + weight > app.limits.json * 2) {
            return refuse(409);
        }
        if !paired {
            // Declined, called off, unanswered or too big: after three in a row without a yes, this address does not get to the screen again.
            let tries = state.tries.entry(who.from).or_insert(0);
            if weight == 0 && *tries >= app.limits.tries {
                return refuse(429);
            }
            // A long one has been counted.
            *tries += u32::from(weight == 0);
        }
        let peer = match &who.shown {
            Some(shown) => app.list(&mut state, who.from, device.clone(), Some(shown.clone()), false, false),
            // Only words, so it is taken for the one on the list just when all fits, and never for a paired one.
            None => state.peers.iter().find(|peer| peer.address == who.from && peer.print == device.print && !peer.print.as_ref().is_some_and(|print| state.known.is_paired(print))).map(|peer| peer.id),
        };
        offer = Arc::new(Offer { id, from: who.from, device, proved: who.shown.clone(), peer, files, weight });
        let proved = match &offer.proved {
            None => "none",
            Some(_) if paired => "paired",
            Some(print) if state.known.is_met(print) => "met",
            Some(_) => "shown",
        };
        let code = offer.proved.as_ref().map(Print::code).unwrap_or_default();
        let number = id.to_string();
        let mut lines = crate::say::line(&["offer", &number, &offer.peer_name(), &offer.device.name, &code, proved, &offer.files.len().to_string(), &bytes.to_string()]);
        if !fits {
            lines += &crate::say::line(&["end", &number, "room", "0", &offer.files.len().to_string()]);
            crate::say::raw(&lines);
            return refuse(507);
        }
        for (i, file) in offer.files.iter().enumerate() {
            lines += &crate::say::line(&["file", &number, &(i + 1).to_string(), &file.size.to_string(), &file.name]);
        }
        let verdict = if paired {
            crate::say::raw(&lines);
            Verdict::Yes(None)
        } else {
            lines += &crate::say::line(&["asks", &number]);
            crate::say::raw(&lines);
            Verdict::None
        };
        state.asking.push(Question { offer: offer.clone(), verdict });
    }
    let wire = talk.get_mut().wire();
    (wire.idle, wire.until) = (Duration::from_millis(100), None);
    let chosen = wait(app, &offer, talk)?;
    if chosen.as_ref().is_some_and(|chosen| !chosen.iter().any(|n| (1..=offer.files.len()).contains(n))) {
        drop_question(&mut lock(&app.state), &offer);
        // Agreed, with nothing ticked. LocalSend says so too.
        return Ok((204, String::new()));
    }
    let shelf = app.shelf();
    // Other parcels may have been accepted since it was asked.
    let free = room(&lock(&app.folder).clone());
    let incoming = {
        let mut state = lock(&app.state);
        // It may have been declined, or called off, while the folder was opened.
        if !drop_question(&mut state, &offer) {
            return refuse(403);
        }
        let Some(shelf) = shelf else {
            say!("end", id, "broken", 0, offer.files.len());
            return refuse(500);
        };
        let bytes: u64 = offer.files.iter().enumerate().filter(|(i, _)| chosen.as_ref().is_none_or(|chosen| chosen.contains(&(i + 1)))).map(|(_, file)| file.size).sum();
        if bytes >= left(&state, free, app) {
            say!("end", id, "room", 0, offer.files.len());
            return refuse(507);
        }
        begin(app, &mut state, &offer, shelf, chosen.as_ref(), bytes)
    };
    let mut tokens = Writer::new();
    for (id, (_, token)) in &incoming.accepted {
        tokens = tokens.text(id, token);
    }
    Ok((200, Writer::new().text("sessionId", &incoming.session).raw("files", tokens.end()).end()))
}

/// Takes the question off the list. False when it was not there, or the last word was no.
fn drop_question(state: &mut crate::app::State, offer: &Offer) -> bool {
    let Some(at) = state.asking.iter().position(|question| question.offer.id == offer.id) else { return false };
    matches!(state.asking.swap_remove(at).verdict, Verdict::Yes(_))
}

/// What the person chose. The connection is watched meanwhile, or the question would outlive the one who asked.
fn wait(app: &App, offer: &Arc<Offer>, talk: &mut Talk) -> io::Result<Option<HashSet<usize>>> {
    let until = Instant::now() + app.limits.answer;
    loop {
        {
            let mut state = lock(&app.state);
            let Some(question) = state.asking.iter().find(|question| question.offer.id == offer.id) else { return refuse(403) };
            match question.verdict.clone() {
                Verdict::Yes(chosen) => return Ok(chosen),
                Verdict::No => {
                    drop_question(&mut state, offer);
                    return refuse(403);
                }
                Verdict::None if Instant::now() > until => {
                    drop_question(&mut state, offer);
                    say!("withdrawn", offer.id);
                    return refuse(403);
                }
                Verdict::None => {}
            }
        }
        let gone = match talk.fill_buf() {
            // Words before the answer make no sense either.
            Ok(_) => true,
            Err(error) => !is_late(&error),
        };
        if gone {
            let mut state = lock(&app.state);
            // Unless it was declined in this very moment, the app waits for a word.
            if state.asking.iter().any(|question| question.offer.id == offer.id && !matches!(question.verdict, Verdict::No)) {
                say!("withdrawn", offer.id);
            }
            drop_question(&mut state, offer);
            return Err(ErrorKind::ConnectionAborted.into());
        }
    }
}

/// The only way to a session.
fn begin(app: &App, state: &mut crate::app::State, offer: &Arc<Offer>, shelf: Arc<Shelf>, chosen: Option<&HashSet<usize>>, bytes: u64) -> Arc<Incoming> {
    let mut accepted = HashMap::new();
    for (i, file) in offer.files.iter().enumerate() {
        if chosen.is_none_or(|chosen| chosen.contains(&(i + 1))) {
            accepted.insert(file.id.clone(), (i, secret()));
        }
    }
    let count = accepted.len();
    say!("began", offer.id, "in", offer.peer_name(), count, bytes);
    let progress = Progress { states: vec![0; offer.files.len()], left: count, saved: 0, over: false, sockets: Vec::new(), touched: Instant::now(), mark: (0, 0, Instant::now()), tops: Tops::default() };
    let meter = Meter::new(offer.id);
    app.meters.add(&meter);
    let incoming = Arc::new(Incoming { offer: offer.clone(), session: secret(), accepted, bytes, shelf, meter, progress: Mutex::new(progress) });
    state.incoming.push(incoming.clone());
    incoming
}

/// The person's decision. `chosen` are numbers of files, None for all. A no is still good after a yes, until the parcel begins.
pub fn decide(app: &App, id: u32, yes: bool, chosen: Option<HashSet<usize>>) {
    let mut state = lock(&app.state);
    let Some(question) = state.asking.iter_mut().find(|question| question.offer.id == id) else { return };
    match (&question.verdict, yes) {
        (Verdict::None, true) => {
            question.verdict = Verdict::Yes(chosen);
            let from = question.offer.from;
            state.tries.remove(&from);
        }
        (_, false) => question.verdict = Verdict::No,
        _ => {}
    }
}

fn upload(app: &App, request: &Request, body: &mut Body, talk: &mut Talk, socket: &Arc<TcpStream>, who: &Guesswork) -> io::Result<()> {
    let found = lock(&app.state).incoming.iter().find(|one| one.offer.from == who.from && same(&one.session, request.query("sessionId"))).cloned();
    let Some(incoming) = found.filter(|one| one.offer.proved.is_none() || one.offer.proved == who.shown) else { return refuse(403) };
    let Some((number, _)) = incoming.accepted.get(request.query("fileId")).filter(|(_, token)| same(token, request.query("token"))) else { return refuse(403) };
    let number = *number;
    {
        let mut progress = lock(&incoming.progress);
        if progress.over || progress.states[number] != 0 {
            return refuse(403);
        }
        progress.states[number] = 1;
        progress.sockets.push((number, socket.clone()));
    }
    let mut count = 0;
    let mut full = false;
    let result = incoming.save(number, body, talk, &mut count, &mut full);
    if result.is_err() {
        incoming.meter.bytes.fetch_sub(count, Ordering::Relaxed);
    }
    let end = {
        let mut progress = lock(&incoming.progress);
        progress.states[number] = 2;
        progress.left -= 1;
        progress.sockets.retain(|(one, _)| *one != number);
        progress.touched = Instant::now();
        if full {
            // The next file has no better chance.
            Some("room")
        } else if progress.left > 0 {
            None
        } else if progress.saved == incoming.accepted.len() {
            Some("whole")
        } else {
            Some("broken")
        }
    };
    if let Some(end) = end {
        incoming.finish(app, end);
    }
    result
}

impl Incoming {
    pub fn offer(&self) -> &Offer {
        &self.offer
    }

    fn save(&self, number: usize, body: &mut Body, talk: &mut Talk, count: &mut u64, full: &mut bool) -> io::Result<()> {
        let file = &self.offer.files[number];
        match body.length {
            Some(length) if length > file.size => return refuse(413),
            Some(length) if length < file.size => return refuse(400),
            _ => {}
        }
        let mut failed = |error: io::Error| {
            *full = is_full(&error);
            refuse(if *full { 507 } else { 500 })
        };
        let mut half = match self.shelf.begin() {
            Ok(half) => half,
            Err(error) => return failed(error),
        };
        let mut sum = file.sha256.as_ref().map(|_| digest::Context::new(&digest::SHA256));
        let mut buffer = vec![0; usize::try_from(file.size).unwrap_or(usize::MAX).clamp(1, 128 * 1024)];
        loop {
            // TLS hands out 16 KB at a time, and the phone's storage likes more.
            let mut filled = 0;
            let mut over = false;
            while filled < buffer.len() && !over {
                let got = body.read(talk, &mut buffer[filled..])?;
                over = got == 0;
                filled += got;
                if *count + filled as u64 > file.size {
                    return refuse(413);
                }
            }
            if filled > 0 {
                if let Err(error) = half.write(&buffer[..filled]) {
                    return failed(error);
                }
                if let Some(sum) = &mut sum {
                    sum.update(&buffer[..filled]);
                }
                *count += filled as u64;
                self.meter.bytes.fetch_add(filled as u64, Ordering::Relaxed);
            }
            if over {
                break;
            }
        }
        if *count != file.size {
            return refuse(400);
        }
        if let (Some(sum), Some(expected)) = (sum, &file.sha256)
            && sum.finish().as_ref() != expected.as_slice()
        {
            return refuse(422);
        }
        // Cancelling waits for this: a file is either on the list of the saved ones or not there.
        let mut progress = lock(&self.progress);
        if progress.over {
            return refuse(403);
        }
        match half.finish(&mut progress.tops, &file.name, file.modified) {
            Ok(path) => {
                progress.saved += 1;
                self.meter.files.fetch_add(1, Ordering::Relaxed);
                say!("kept", self.offer.id, path.display());
                Ok(())
            }
            Err(error) => failed(error),
        }
    }

    /// Files that had arrived whole stay. False when it is over already.
    fn finish(&self, app: &App, how: &str) -> bool {
        let saved = {
            let mut progress = lock(&self.progress);
            if progress.over {
                return false;
            }
            progress.over = true;
            if how != "whole" {
                for (_, socket) in &progress.sockets {
                    let _ = socket.shutdown(Shutdown::Both);
                }
            }
            progress.saved
        };
        let mut state = lock(&app.state);
        state.incoming.retain(|one| one.offer.id != self.offer.id);
        app.meters.end(&self.meter);
        say!("end", self.offer.id, how, saved, self.accepted.len());
        drop(state);
        if let Some(print) = self.offer.proved.as_ref().filter(|_| how == "whole") {
            app.met(print);
        }
        true
    }
}

/// The other side stops: what it asked, what it was sending, or what we were sending to it.
fn cancelled(app: &'static App, from: Ipv4Addr, session: &str) {
    let mut state = lock(&app.state);
    if let Some(parcel) = state.outgoing.iter().find(|parcel| parcel.address == from && lock(&parcel.session).as_ref().is_some_and(|own| same(own, session))).cloned() {
        parcel.theirs.store(true, Ordering::Relaxed);
        parcel.line.close();
        drop(state);
        send::stop(app, parcel);
        return;
    }
    if let Some(incoming) = state.incoming.iter().find(|one| one.offer.from == from && same(&one.session, session)).cloned() {
        drop(state);
        incoming.finish(app, "cancelled");
        return;
    }
    // Before the answer the other side has no session to name yet.
    if let Some(at) = state.asking.iter().position(|question| question.offer.from == from && !matches!(question.verdict, Verdict::No)) {
        say!("withdrawn", state.asking.swap_remove(at).offer.id);
    }
}

/// The person stops what is coming. The other side is told: a broken connection alone looks like an accident.
pub fn cancel(app: &'static App, id: u32) {
    let found = lock(&app.state).incoming.iter().find(|one| one.offer.id == id).cloned();
    let Some(incoming) = found else { return };
    call_off(app, incoming);
}

/// This device is not trusted any more: what it was about to send, or sends, stops before the next byte.
pub fn cut_off(app: &'static App, print: &Print) {
    let (asked, coming) = {
        let mut state = lock(&app.state);
        let is_its = |offer: &Offer| offer.proved.as_ref() == Some(print);
        let mut asked = Vec::new();
        state.asking.retain(|question| {
            if is_its(&question.offer) {
                asked.push(question.offer.clone());
            }
            !is_its(&question.offer)
        });
        (asked, state.incoming.iter().filter(|one| is_its(&one.offer)).cloned().collect::<Vec<_>>())
    };
    for offer in asked {
        say!("end", offer.id, "cancelled", 0, offer.files.len());
    }
    for incoming in coming {
        call_off(app, incoming);
    }
}

fn call_off(app: &'static App, incoming: Arc<Incoming>) {
    if incoming.finish(app, "cancelled") {
        let device = &incoming.offer.device;
        let target = Target { address: incoming.offer.from, port: device.port, print: device.print.clone(), secure: device.secure };
        spawn("cancel", move || send::tell_cancel(app, &target, &incoming.session));
    }
}

/// A connection that brings less than this in the time of `Limits::idle` is not sending, it is holding its place.
const SLOWEST: (u64, u64) = (64 * 1024, 10);

/// Once a second.
pub fn reap(app: &App) {
    let idle: Vec<Arc<Incoming>> = lock(&app.state).incoming.clone();
    for incoming in idle {
        let left = {
            let mut progress = lock(&incoming.progress);
            let (bytes, files) = (incoming.meter.bytes.load(Ordering::Relaxed), incoming.meter.files.load(Ordering::Relaxed));
            let (old_bytes, old_files, since) = progress.mark;
            if bytes >= old_bytes + SLOWEST.0 || files >= old_files + SLOWEST.1 {
                progress.mark = (bytes, files, Instant::now());
            } else if bytes < old_bytes {
                // A file that broke off is taken out of the count.
                progress.mark = (bytes, files, since);
            }
            progress.sockets.is_empty() && progress.touched.elapsed() > app.limits.idle || progress.mark.2.elapsed() > app.limits.idle
        };
        if left {
            incoming.finish(app, "broken");
        }
    }
}

