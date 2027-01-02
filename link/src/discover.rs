//! Finds other devices. We say that we are there, and others answer over HTTP, straight to our server; and we hear others and
//! answer them. Android drops what comes by multicast unless the app holds a lock for it, so what we say matters more.
//!
//! What a datagram says is only words. Before a device gets on the list we connect to it, and it has to show the certificate
//! it named.

use crate::app::{App, lock, spawn};
use crate::json::Reader;
use crate::messages::Device;
use crate::net::{Network, PORT, is_local, neighbours, networks, typed};
use crate::receive;
use crate::say;
use crate::send::{Target, meet};
use crate::wire::{Line, is_late};
use socket2::{Domain, Protocol, Socket, Type};
use std::collections::{HashMap, VecDeque};
use std::io;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, PoisonError};
use std::time::{Duration, Instant};

pub const GROUP: Ipv4Addr = Ipv4Addr::new(224, 0, 0, 167);

/// Three announcements may get lost before a device is taken for gone.
const SILENT: Duration = Duration::from_secs(35);

/// Announcements may be forged by the thousand: four at a time get an answer, a few wait, the rest are dropped.
#[derive(Default)]
pub struct Answers(Mutex<Waiting>, Condvar);

#[derive(Default)]
struct Waiting {
    queue: VecDeque<(Ipv4Addr, Device)>,
    /// When we last went to a place somebody named.
    gone: HashMap<(Ipv4Addr, u16), Vec<Instant>>,
}

/// Services of the system and printers: a printer puts on paper whatever it is told. No device of ours listens there.
fn is_foreign(port: u16) -> bool {
    port < 1024 || (9100..=9109).contains(&port)
}

impl Answers {
    /// Anyone can announce in the name of another address, so that we knock there. `listed` is a device that answered there
    /// before: each has its own count, and all unknown ones of an address have one together.
    pub fn ask(&self, address: Ipv4Addr, device: Device, listed: bool, visits: usize) {
        if is_foreign(device.port) {
            return;
        }
        let mut now = lock(&self.0);
        let Waiting { queue, gone } = &mut *now;
        if queue.len() >= 32 || queue.iter().any(|(waits, other)| *waits == address && other.port == device.port) {
            return;
        }
        let recent = |times: &Vec<Instant>| times.last().is_some_and(|last| last.elapsed() < Duration::from_secs(10));
        if gone.len() >= 1000 {
            gone.retain(|_, times| recent(times));
            if gone.len() >= 1000 {
                return;
            }
        }
        let times = gone.entry((address, if listed { device.port } else { 0 })).or_default();
        times.retain(|time| time.elapsed() < Duration::from_secs(10));
        if times.len() >= visits {
            return;
        }
        times.push(Instant::now());
        queue.push_back((address, device));
        self.1.notify_one();
    }

    fn next(&self) -> (Ipv4Addr, Device) {
        let mut now = lock(&self.0);
        loop {
            if let Some(next) = now.queue.pop_front() {
                return next;
            }
            now = self.1.wait(now).unwrap_or_else(PoisonError::into_inner);
        }
    }
}

/// Wakes the announcer before its time.
#[derive(Default)]
pub struct Ticks(Mutex<bool>, Condvar);

impl Ticks {
    pub fn now(&self) {
        *lock(&self.0) = true;
        self.1.notify_all();
    }

    fn wait(&self, time: Duration) {
        let guard = lock(&self.0);
        let (mut woken, _) = self.1.wait_timeout_while(guard, time, |woken| !*woken).unwrap_or_else(PoisonError::into_inner);
        *woken = false;
    }
}

/// Listens, announces, and follows the networks as they come and go.
pub fn run(app: &'static App) {
    for _ in 0..4 {
        spawn("answer", move || {
            loop {
                let (address, device) = app.answers.next();
                let to = Target { address, port: device.port, print: device.print, secure: device.secure };
                if let Ok((device, shown)) = meet(app, &to, Duration::from_secs(3), false) {
                    app.list(&mut lock(&app.state), address, device, shown, false, false);
                }
            }
        });
    }
    let mut said = String::new();
    let mut before = Vec::new();
    let mut ear: Option<Arc<AtomicBool>> = None;
    let mut rounds = 0;
    loop {
        let networks = networks();
        let open = receive::listen(app, &networks);
        let now = if open {
            crate::say::line(&["ready", &app.identity.print.code(), &app.port.load(Ordering::Relaxed).to_string()])
        } else {
            crate::say::line(&["off", if networks.is_empty() { "no-network" } else { "port" }])
        };
        if now != said {
            crate::say::raw(&now);
            said = now;
        }
        if networks != before || ear.as_ref().is_none_or(|shut| shut.load(Ordering::Relaxed)) {
            if let Some(shut) = ear.take() {
                shut.store(true, Ordering::Relaxed);
            }
            ear = if networks.is_empty() { None } else { listen(app, &networks) };
            if networks != before {
                rounds = 0;
            }
            before = networks;
        }
        if open {
            let words = app.device().json(true);
            for network in &before {
                // A Mac that refuses us the local network says "no route to host", and so it does for a VPN or a firewall that
                // blocks it. Nothing tells them apart, so nothing is said about it.
                let _ = announce(network, words.as_bytes(), app.limits.group_port);
            }
        }
        lock(&app.state).forget_silent(SILENT);
        // Often at first, when somebody is looking at the screen, and then as often as keeps us on the lists of others.
        rounds += 1;
        app.ticks.wait(Duration::from_secs(if rounds < 6 { 4 } else { 10 }));
    }
}

fn announce(network: &Network, words: &[u8], port: u16) -> io::Result<usize> {
    let socket = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    socket.bind(&SocketAddr::V4(SocketAddrV4::new(network.address, 0)).into())?;
    socket.set_multicast_if_v4(&network.address)?;
    // Not past this network. A LocalSend on this same device hears us too.
    socket.set_multicast_ttl_v4(1)?;
    socket.set_multicast_loop_v4(true)?;
    socket.send_to(words, &SocketAddr::V4(SocketAddrV4::new(GROUP, port)).into())
}

fn ear(networks: &[Network], port: u16) -> io::Result<UdpSocket> {
    let socket = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    // A LocalSend on this device listens there as well.
    socket.set_reuse_address(true)?;
    #[cfg(unix)]
    let _ = socket.set_reuse_port(true);
    #[cfg(target_os = "linux")]
    let _ = socket.set_multicast_all_v4(false);
    // Bound to the group and not to this device, so nothing but multicast gets in. Windows does not know that.
    let to = if cfg!(windows) { Ipv4Addr::UNSPECIFIED } else { GROUP };
    socket.bind(&SocketAddr::V4(SocketAddrV4::new(to, port)).into())?;
    for network in networks {
        let _ = socket.join_multicast_v4(&GROUP, &network.address);
    }
    socket.set_read_timeout(Some(Duration::from_secs(2)))?;
    Ok(socket.into())
}

/// None when another program holds the port for itself. Announcing still works.
fn listen(app: &'static App, networks: &[Network]) -> Option<Arc<AtomicBool>> {
    let socket = ear(networks, app.limits.group_port).ok()?;
    let shut = Arc::new(AtomicBool::new(false));
    let seen = shut.clone();
    let listens = spawn("ear", move || {
        let mut data = [0; 4096];
        while !seen.load(Ordering::Relaxed) {
            match socket.recv_from(&mut data) {
                Ok((count, SocketAddr::V4(from))) => {
                    if let Some((device, asks)) = hear(app, &data[..count], *from.ip()) {
                        let same = lock(&app.state).touch(*from.ip(), &device);
                        if asks || !same {
                            app.answers.ask(*from.ip(), device, same, app.limits.visits);
                        }
                    }
                }
                Ok(_) => {}
                Err(error) if is_late(&error) => {}
                Err(_) => std::thread::sleep(Duration::from_millis(200)),
            }
        }
    });
    listens.then_some(shut)
}

/// The device in a datagram, and whether it wants an answer.
fn hear(app: &App, data: &[u8], from: Ipv4Addr) -> Option<(Device, bool)> {
    let text = std::str::from_utf8(data).ok()?;
    let mut reader = Reader::new(text);
    let device = Device::read(&mut reader).ok()?;
    reader.end().ok()?;
    let mut asks = false;
    Reader::new(text).object(|r, key| if key == "announce" { r.is_true().map(|yes| asks = yes) } else { r.skip() }).ok()?;
    if !is_local(from) || device.secure && device.print.is_none() || device.print.as_ref() == Some(&app.identity.print) {
        return None;
    }
    Some((device, asks))
}

/// Whoever is there: encrypted first, and plain only where that failed. None for nobody, else whether it is new on the list.
fn look_at(app: &App, address: Ipv4Addr, port: u16, connect: Duration, asked: bool) -> Option<bool> {
    // Most addresses are empty: find that out once.
    Line::default().connect(address, port, connect, connect, None).ok()?;
    let to = |secure| Target { address, port, print: None, secure };
    let (device, shown) = meet(app, &to(true), connect, true).or_else(|_| meet(app, &to(false), connect, true)).ok()?;
    let mut state = lock(&app.state);
    let before: Vec<u32> = state.peers.iter().map(|peer| peer.id).collect();
    app.list(&mut state, address, device, shown, true, asked).map(|id| !before.contains(&id))
}

pub fn find(app: &'static App, text: String) {
    let Some((address, port)) = typed(&text) else {
        say!("trouble", "find", "not an address of a local network");
        return;
    };
    spawn("find", move || {
        if look_at(app, address, port, Duration::from_secs(3), true).is_none() {
            say!("trouble", "find", format!("nobody at {address}"));
        }
    });
}

/// Asks all addresses, for networks that swallow multicast.
pub fn scan(app: &'static App) {
    if std::mem::replace(&mut lock(&app.state).scanning, true) {
        say!("trouble", "scan", "already at it");
        return;
    }
    let begun = spawn("scan", move || {
        let addresses = neighbours(&networks());
        let port = if app.limits.port == 0 { PORT } else { app.limits.port };
        let (next, found) = (AtomicUsize::new(0), AtomicUsize::new(0));
        std::thread::scope(|scope| {
            for _ in 0..32 {
                let _ = std::thread::Builder::new().stack_size(256 * 1024).spawn_scoped(scope, || {
                    while let Some(address) = addresses.get(next.fetch_add(1, Ordering::Relaxed)) {
                        if look_at(app, *address, port, Duration::from_millis(700), false) == Some(true) {
                            found.fetch_add(1, Ordering::Relaxed);
                        }
                    }
                });
            }
        });
        lock(&app.state).scanning = false;
        say!("scanned", found.load(Ordering::Relaxed));
    });
    if !begun {
        lock(&app.state).scanning = false;
        say!("scanned", 0);
    }
}
