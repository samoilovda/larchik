//! What all parts share: who we are, which devices are seen, what is asked, coming, going and being paired.
//!
//! Lines about one thing are said under the lock that changes it, so the app hears them in the order they happened.
//! The locks are taken in this order and never the other way: `state`, one parcel, `meters`, the halves of files in `store`.

use crate::keep::{Home, Known};
use crate::messages::Device;
use crate::pair::Pairing;
use crate::receive::{Door, Incoming, Question};
use crate::say;
use crate::send::Outgoing;
use crate::store::Shelf;
use crate::tls::{Identity, Print};
use std::collections::{HashMap, HashSet};
use std::net::Ipv4Addr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU16, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

/// A thread that died with the lock left everything as it was: nothing here is half done between two lines that can fail.
pub fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

pub fn spawn(name: &str, work: impl FnOnce() + Send + 'static) -> bool {
    std::thread::Builder::new().name(name.into()).stack_size(512 * 1024).spawn(work).is_ok()
}

pub struct Limits {
    /// For the handshake, the headers and a short body together.
    pub head: Duration,
    /// The longest silence of who is receiving from us or sending to us.
    pub read: Duration,
    /// For the person to answer.
    pub answer: Duration,
    /// A sender that left without a word must not keep others out.
    pub idle: Duration,
    /// For a whole pairing.
    pub pair: Duration,
    /// After one that failed, before others may begin the next: whoever cut it must not be on the screen in its place while
    /// the person still looks at the digits.
    pub rest: Duration,
    /// The longest offer. 10,000 files with long names in Cyrillic fit, and no reader of it takes much more memory than this.
    pub json: usize,
    pub files: usize,
    pub connections: usize,
    pub per_address: u32,
    /// Requests without a yes before an address is not heard any more.
    pub tries: u32,
    /// Requests on the screen, and parcels coming in.
    pub at_once: usize,
    /// A phone filled to the last byte stops working.
    pub reserve: u64,
    /// The first port to try, the next nine after it. 0 for any.
    pub port: u16,
    /// Where announcements go.
    pub group_port: u16,
    /// How many devices we go and see in ten seconds because an address announced them.
    pub visits: usize,
    /// For the app to open a file we want. Some come from far away.
    pub given: Duration,
    /// Opening a file to send takes so long. Only for tests.
    pub opening: Duration,
}

impl Limits {
    pub fn new() -> Self {
        let seconds = Duration::from_secs;
        #[cfg_attr(not(feature = "test"), allow(unused_mut))]
        let mut limits = Self {
            head: seconds(15),
            read: seconds(20),
            answer: seconds(120),
            idle: seconds(60),
            pair: seconds(120),
            rest: seconds(10),
            json: 8 << 20,
            files: 10_000,
            connections: 24,
            per_address: 8,
            tries: 3,
            at_once: 8,
            reserve: 64 << 20,
            port: crate::net::PORT,
            group_port: crate::net::PORT,
            visits: 3,
            given: seconds(60),
            opening: Duration::ZERO,
        };
        #[cfg(feature = "test")]
        for (name, value) in std::env::var("LARCHIK_LINK_TEST").unwrap_or_default().split(',').filter_map(|pair| pair.split_once('=')) {
            let number: u64 = value.parse().unwrap();
            match name {
                "head" => limits.head = Duration::from_millis(number),
                "read" => limits.read = Duration::from_millis(number),
                "answer" => limits.answer = Duration::from_millis(number),
                "idle" => limits.idle = Duration::from_millis(number),
                "pair" => limits.pair = Duration::from_millis(number),
                "given" => limits.given = Duration::from_millis(number),
                "rest" => limits.rest = Duration::from_millis(number),
                "tries" => limits.tries = number as u32,
                "visits" => limits.visits = number as usize,
                "json" => limits.json = number as usize,
                "files" => limits.files = number as usize,
                "reserve" => limits.reserve = number,
                "port" => limits.port = number as u16,
                // Seen to in `sys`.
                "norename" => {}
                "opening" => limits.opening = Duration::from_millis(number),
                "group" => limits.group_port = number as u16,
                _ => panic!("{name}"),
            }
        }
        limits
    }
}

pub struct Me {
    pub name: String,
    pub model: String,
    pub mobile: bool,
    pub words: String,
}

pub struct Peer {
    pub id: u32,
    pub device: Device,
    /// Proved by a connection. None for one without encryption.
    pub print: Option<Print>,
    pub address: Ipv4Addr,
    /// Found on the person's word, so it is not expected to answer announcements.
    stays: bool,
    at: Instant,
    said: String,
}

#[derive(Default)]
pub struct State {
    pub peers: Vec<Peer>,
    pub known: Known,
    names: HashMap<String, u32>,
    pub asking: Vec<Question>,
    pub incoming: Vec<Arc<Incoming>>,
    pub outgoing: Vec<Arc<Outgoing>>,
    /// How often an address has come to the screen without being accepted.
    pub tries: HashMap<Ipv4Addr, u32>,
    pub pairing: Option<Arc<Pairing>>,
    /// Pairings that came to nothing: begun by others, and by us.
    pub failed: [u32; 2],
    /// When the last one did.
    pub unmatched: Option<Instant>,
    pub scanning: bool,
}

pub struct App {
    pub limits: Limits,
    pub home: Home,
    pub identity: Identity,
    pub me: Mutex<Me>,
    /// Where files come to.
    pub folder: Mutex<PathBuf>,
    pub state: Mutex<State>,
    pub doors: Mutex<Vec<Door>>,
    pub port: AtomicU16,
    pub connections: AtomicUsize,
    pub each: Mutex<HashMap<Ipv4Addr, u32>>,
    /// One long request at a time: many of them together would take all memory.
    pub long: Mutex<()>,
    pub meters: Meters,
    pub wanted: crate::wanted::Wanted,
    pub answers: crate::discover::Answers,
    pub ticks: crate::discover::Ticks,
    next: AtomicU32,
}

const MOST_PEERS: usize = 50;
/// A computer with a LocalSend and a Larchik for each of its people. Otherwise one could keep all others off the list.
const MOST_AT_ONE_ADDRESS: usize = 5;

impl App {
    pub fn new(limits: Limits, home: Home, identity: Identity, known: Known, me: Me, folder: PathBuf) -> Self {
        Self {
            limits,
            home,
            identity,
            me: Mutex::new(me),
            folder: Mutex::new(folder),
            state: Mutex::new(State { known, ..State::default() }),
            doors: Mutex::new(Vec::new()),
            port: AtomicU16::new(0),
            connections: AtomicUsize::new(0),
            each: Mutex::new(HashMap::new()),
            long: Mutex::new(()),
            meters: Meters::default(),
            wanted: Default::default(),
            answers: Default::default(),
            ticks: Default::default(),
            next: AtomicU32::new(1),
        }
    }

    /// Opened anew for each parcel, and made if need be: the person may have deleted or moved it since the last one.
    /// May take as long as a Mac asks the person whether we may, so no lock is held meanwhile.
    pub fn shelf(&self) -> Option<Arc<Shelf>> {
        let folder = lock(&self.folder).clone();
        match Shelf::open(&folder, &self.identity.print.to_string()) {
            Ok(shelf) => Some(Arc::new(shelf)),
            Err(error) => {
                say!("trouble", "folder", error);
                None
            }
        }
    }

    /// Says at once if the folder is no good. One that is not there is made when the first file comes.
    pub fn look_at_folder(&'static self) {
        spawn("folder", || {
            let folder = lock(&self.folder).clone();
            let there = std::fs::metadata(&folder).map_or_else(|error| error.kind() != std::io::ErrorKind::NotFound, |_| true);
            if there {
                self.shelf();
            }
        });
    }

    pub fn number(&self) -> u32 {
        self.next.fetch_add(1, Ordering::Relaxed)
    }

    pub fn device(&self) -> Device {
        let me = lock(&self.me);
        let port = match self.port.load(Ordering::Relaxed) {
            0 => crate::net::PORT,
            port => port,
        };
        Device { name: me.name.clone(), model: me.model.clone(), mobile: me.mobile, print: Some(self.identity.print.clone()), port, secure: true, larchik: true }
    }

    /// Puts a device on the list, or what is new about it. `print` is what its certificate proved just now. None when it is not listed.
    /// With `asked` the person looked for it, and it is said again even if nothing changed.
    pub fn list(&self, state: &mut State, address: Ipv4Addr, mut device: Device, print: Option<Print>, stays: bool, asked: bool) -> Option<u32> {
        if print.as_ref() == Some(&self.identity.print) {
            return None;
        }
        device.secure = print.is_some();
        // A Larchik always has encryption. What says otherwise is not one.
        device.larchik &= device.secure;
        let same_place = |peer: &Peer| peer.address == address && peer.device.port == device.port;
        if !device.secure && !stays && state.peers.iter().any(|peer| peer.print.is_some() && (same_place(peer) || device.print.is_some() && peer.print == device.print)) {
            // Anyone can say in a device's name that it gave up encryption.
            return None;
        }
        let is_it = |peer: &Peer| if print.is_some() { peer.print == print } else { peer.print.is_none() && same_place(peer) };
        // Another certificate in the same place: who was there is not any more.
        if print.is_some() {
            let gone: Vec<u32> = state.peers.iter().filter(|peer| same_place(peer) && !is_it(peer)).map(|peer| peer.id).collect();
            state.remove(|peer| gone.contains(&peer.id));
        }
        let at = match state.peers.iter().position(&is_it) {
            Some(at) => at,
            None => {
                // Invented devices must not grow the list without end.
                let paired = |state: &State, print: &Option<Print>| print.as_ref().is_some_and(|print| state.known.is_paired(print));
                let here = state.peers.iter().filter(|peer| peer.address == address && !paired(state, &peer.print)).count();
                if (state.peers.len() >= MOST_PEERS || here >= MOST_AT_ONE_ADDRESS) && !stays && !paired(state, &print) {
                    return None;
                }
                let id = self.name_of(state, &print.as_ref().map_or_else(|| format!("{address}:{}", device.port), Print::to_string));
                state.peers.push(Peer { id, device: device.clone(), print: print.clone(), address, stays, at: Instant::now(), said: String::new() });
                state.peers.len() - 1
            }
        };
        let peer = &mut state.peers[at];
        peer.device = device;
        peer.address = address;
        peer.stays |= stays;
        peer.at = Instant::now();
        if asked {
            peer.said.clear();
        }
        let id = peer.id;
        state.show(at);
        Some(id)
    }

    /// The short name of a device, the same as long as we run, or of an invented one until there are 5000 of them. One that is
    /// listed, paired, or has something open with us is never forgotten.
    pub fn name_of(&self, state: &mut State, key: &str) -> u32 {
        if state.names.len() > 5000 {
            let State { names, peers, known, asking, incoming, outgoing, pairing, .. } = state;
            let mut keep: HashSet<u32> = peers.iter().map(|peer| peer.id).collect();
            keep.extend(asking.iter().map(Question::offer).chain(incoming.iter().map(|one| one.offer())).filter_map(|offer| offer.peer));
            keep.extend(outgoing.iter().map(|parcel| parcel.peer).chain(pairing.iter().map(|pairing| pairing.peer)));
            let paired: HashSet<String> = known.paired.iter().map(|(print, _)| print.to_string()).collect();
            names.retain(|key, id| keep.contains(id) || paired.contains(key));
        }
        *state.names.entry(key.to_string()).or_insert_with(|| self.number())
    }

    /// Files were exchanged with it, and it proved who it is.
    pub fn met(&self, print: &Print) {
        let mut state = lock(&self.state);
        if state.known.meet(print) {
            let _ = state.known.write(&self.home);
            state.show_all();
        }
    }
}

impl State {
    fn state_of(&self, print: Option<&Print>) -> &'static str {
        match print {
            None => "open",
            Some(print) if self.known.is_paired(print) => "paired",
            Some(print) if self.known.is_met(print) => "met",
            Some(_) => "new",
        }
    }

    fn show(&mut self, at: usize) {
        let state = self.state_of(self.peers[at].print.as_ref());
        let peer = &mut self.peers[at];
        let device = &peer.device;
        let port = if device.port == crate::net::PORT { String::new() } else { format!(":{}", device.port) };
        let line = crate::say::line(&[
            "peer",
            &peer.id.to_string(),
            &device.name,
            if device.mobile { "mobile" } else { "desktop" },
            &device.model,
            &format!("{}{port}", peer.address),
            &peer.print.as_ref().map(Print::code).unwrap_or_default(),
            state,
            if device.larchik { "larchik" } else { "localsend" },
        ]);
        if line != peer.said {
            crate::say::raw(&line);
            peer.said = line;
        }
    }

    pub fn show_all(&mut self) {
        for at in 0..self.peers.len() {
            self.show(at);
        }
    }

    pub fn remove(&mut self, which: impl Fn(&Peer) -> bool) {
        self.peers.retain(|peer| {
            let gone = which(peer);
            if gone {
                say!("gone", peer.id);
            }
            !gone
        });
    }

    /// Devices answer every announcement, so one that was silent for a while has left.
    pub fn forget_silent(&mut self, after: Duration) {
        let busy: Vec<u32> = self.outgoing.iter().map(|parcel| parcel.peer).chain(self.pairing.iter().map(|pairing| pairing.peer)).collect();
        self.remove(|peer| !peer.stays && peer.at.elapsed() > after && !busy.contains(&peer.id));
    }

    /// The listed device in this place, if it says the same as before. Then there is nothing to ask it about.
    pub fn touch(&mut self, address: Ipv4Addr, device: &Device) -> bool {
        let found = self.peers.iter_mut().find(|peer| {
            peer.address == address && peer.device.port == device.port && peer.device.name == device.name && peer.device.model == device.model && peer.print.is_some() == device.secure && (!device.secure || peer.print == device.print)
        });
        found.map(|peer| peer.at = Instant::now()).is_some()
    }
}

/// How far one parcel is.
pub struct Meter {
    pub id: u32,
    pub bytes: AtomicU64,
    pub files: AtomicU64,
    said: Mutex<(u64, u64)>,
}

impl Meter {
    pub fn new(id: u32) -> Arc<Self> {
        Arc::new(Self { id, bytes: AtomicU64::new(0), files: AtomicU64::new(0), said: Mutex::new((0, 0)) })
    }

    fn say(&self) {
        let now = (self.bytes.load(Ordering::Relaxed), self.files.load(Ordering::Relaxed));
        let mut said = lock(&self.said);
        if now != *said {
            *said = now;
            say!("at", self.id, now.0, now.1);
        }
    }
}

#[derive(Default)]
pub struct Meters(Mutex<Vec<Arc<Meter>>>, Condvar);

impl Meters {
    pub fn add(&self, meter: &Arc<Meter>) {
        let mut all = lock(&self.0);
        if !all.iter().any(|one| one.id == meter.id) {
            all.push(meter.clone());
            self.1.notify_all();
        }
    }

    /// The last word about progress. None comes after it.
    pub fn end(&self, meter: &Meter) {
        let mut all = lock(&self.0);
        all.retain(|one| one.id != meter.id);
        meter.say();
    }

    /// Ten times a second while something moves, else once a second, which is how often the rest is looked after.
    pub fn run(&self, mut each_second: impl FnMut()) {
        let mut last = Instant::now();
        let mut spoke = last;
        loop {
            {
                let all = lock(&self.0);
                let wait = Duration::from_millis(if all.is_empty() { 1000 } else { 100 });
                let (all, _) = self.1.wait_timeout(all, wait).unwrap_or_else(PoisonError::into_inner);
                // A new parcel wakes this up before its time.
                if spoke.elapsed() >= Duration::from_millis(100) {
                    spoke = Instant::now();
                    for meter in all.iter() {
                        meter.say();
                    }
                }
            }
            if last.elapsed() >= Duration::from_millis(900) {
                last = Instant::now();
                each_second();
            }
        }
    }
}
