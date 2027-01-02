//! Pairing: two people compare six digits, and from then on each device takes files from the other without asking.
//!
//! Who stands between the two has a certificate of its own towards each, so the prints in the digits differ, and it would
//! have to make both sides show the same digits all the same. It cannot aim at them: A is bound by `commit` before it sees
//! the nonce of B, and B has given its nonce before it sees that of A. One try in a million is left, and it is a try only if
//! each one costs something. So every pairing is counted from the moment a nonce was given out, also when the other side
//! then vanishes: it may have left because it did not like the digits. After three none until the next start.
//!
//! All steps go over one TLS 1.3 connection where both showed their certificates, one JSON object each:
//!
//!     A {"step":"commit","commit":…,"info":…}   B {"nonce":…}
//!     A {"step":"show","nonce":…}                B {}                  now both show the digits
//!     A {"step":"wait"}                          B {"match":…}         when the person at B has decided
//!     A {"step":"match"}                         B {}                  when the person at A has said yes too
//!
//! A "no" at A is a closed connection. Each side keeps the print when it knows of both yeses, and that of A is always the
//! first to be kept. If the last message is lost B says the pairing failed, and doing it again mends that.

use crate::app::{App, State, lock, spawn};
use crate::http::{Body, Reply, Request, Talk, refuse, reply};
use crate::json::{Bad, Reader, Writer};
use crate::messages::{Device, PAIR};
use crate::say;
use crate::send::{Target, Times, open, post};
use crate::tls::{Print, hex, random, sha256, unhex};
use crate::wire::{Line, is_late};
use std::io::{self, BufRead};
use std::net::Ipv4Addr;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

type Nonce = [u8; 32];

fn commit(a: &Print, b: &Print, nonce: &Nonce) -> [u8; 32] {
    sha256(&[b"larchik-pair-1", &a.0, &b.0, nonce])
}

fn digits(a: &Print, b: &Print, nonce_a: &Nonce, nonce_b: &Nonce) -> String {
    let sum = sha256(&[b"larchik-code-1", &a.0, &b.0, nonce_a, nonce_b]);
    let number = sum[..8].iter().fold(0u64, |number, byte| number << 8 | u64::from(*byte));
    format!("{:06}", number % 1_000_000)
}

const ASKING: u8 = 0;
const YES: u8 = 1;
const NO: u8 = 2;

pub struct Pairing {
    pub peer: u32,
    print: Print,
    ours: bool,
    line: Line,
    answer: AtomicU8,
    /// 0 before a nonce was given or taken, 1 after, 2 when the other side's request took the place of ours.
    stage: AtomicU8,
}

/// Why it came to nothing.
enum Off {
    /// Somebody said no.
    No,
    Gone,
    Late,
    Busy,
    /// Too many failures, here or there.
    Limit,
    Stranger,
    /// The other side does not keep to the rules.
    Broken,
}

impl Off {
    fn word(&self) -> &'static str {
        match self {
            Off::No => "no",
            Off::Gone => "gone",
            Off::Late => "late",
            Off::Busy => "busy",
            Off::Limit => "limit",
            Off::Stranger => "stranger",
            Off::Broken => "broken",
        }
    }
}

impl From<io::Error> for Off {
    fn from(error: io::Error) -> Self {
        if crate::tls::is_stranger(&error) {
            Off::Stranger
        } else if is_late(&error) {
            Off::Late
        } else if crate::http::refusal(&error).is_some() {
            Off::Broken
        } else {
            Off::Gone
        }
    }
}

impl From<Bad> for Off {
    fn from(_: Bad) -> Self {
        Off::Broken
    }
}

/// What one message says. Each has only some of it.
#[derive(Default)]
struct Step {
    step: String,
    commit: Option<[u8; 32]>,
    nonce: Option<Nonce>,
    matches: Option<bool>,
    info: Option<Device>,
}

fn read(text: &str) -> Result<Step, Bad> {
    let mut step = Step::default();
    let bytes = |text: String| unhex(&text).and_then(|bytes| bytes.try_into().ok()).ok_or(Bad("not 32 bytes")).map(Some);
    let mut reader = Reader::new(text);
    reader.object(|r, key| {
        match key {
            "step" => step.step = r.string()?,
            "commit" => step.commit = bytes(r.string()?)?,
            "nonce" => step.nonce = bytes(r.string()?)?,
            "match" => step.matches = Some(r.is_true()?),
            "info" => step.info = Some(Device::read(r)?),
            _ => r.skip()?,
        }
        Ok(())
    })?;
    reader.end()?;
    Ok(step)
}

const MOST: usize = 16 * 1024;
const TRIES: u32 = 3;

impl State {
    fn is_on(&self, pairing: &Pairing) -> bool {
        self.pairing.as_ref().is_some_and(|now| std::ptr::eq(now.as_ref(), pairing))
    }
}

fn over(app: &App, pairing: &Pairing, off: &Off) {
    let mut state = lock(&app.state);
    // Otherwise the person said no and has the answer, or another pairing took its place.
    if state.is_on(pairing) {
        state.pairing = None;
        state.unmatched = Some(Instant::now());
        say!("unmatched", pairing.peer, off.word());
    }
}

/// Both said yes, and nobody took it back.
fn keep(app: &App, pairing: &Pairing) -> Result<(), Off> {
    let mut state = lock(&app.state);
    if !state.is_on(pairing) || pairing.answer.load(Ordering::Relaxed) != YES {
        return Err(Off::No);
    }
    state.pairing = None;
    state.failed[usize::from(pairing.ours)] = 0;
    let name = state.peers.iter().find(|peer| peer.id == pairing.peer).map(|peer| peer.device.name.clone()).unwrap_or_default();
    state.known.pair(&pairing.print, &name);
    if state.known.write(&app.home).is_err() {
        say!("trouble", "pair", "cannot be kept after this run");
    }
    say!("paired", pairing.peer);
    state.show_all();
    Ok(())
}

fn show(app: &App, pairing: &Pairing, digits: &str) -> Result<(), Off> {
    let state = lock(&app.state);
    if !state.is_on(pairing) {
        return Err(Off::No);
    }
    say!("code", pairing.peer, digits, if pairing.ours { "here" } else { "there" });
    Ok(())
}

/// True when the other side has sent something, false when the person here has decided, whichever is first.
fn watch(pairing: &Pairing, talk: &mut Talk, until: Instant) -> Result<bool, Off> {
    loop {
        if pairing.answer.load(Ordering::Relaxed) != ASKING {
            return Ok(false);
        }
        if Instant::now() >= until {
            return Err(Off::Late);
        }
        let wire = talk.get_mut().wire();
        (wire.idle, wire.until) = (Duration::from_millis(200), None);
        match talk.fill_buf() {
            Ok([]) => return Err(Off::Gone),
            Ok(_) => return Ok(true),
            Err(error) if is_late(&error) => {}
            Err(_) => return Err(Off::Gone),
        }
    }
}

fn till(app: &App, talk: &mut Talk, until: Instant) {
    let wire = talk.get_mut().wire();
    (wire.idle, wire.until) = (app.limits.pair, Some(until));
}

/// A no is good at any time, before the digits and after a yes, and is the end of it here. After a yes on both sides it is too
/// late: then the two are paired.
pub fn decide(app: &App, peer: u32, yes: bool) {
    let mut state = lock(&app.state);
    let Some(pairing) = state.pairing.clone().filter(|pairing| pairing.peer == peer) else { return };
    if yes {
        if pairing.stage.load(Ordering::Relaxed) == 1 {
            let _ = pairing.answer.compare_exchange(ASKING, YES, Ordering::Relaxed, Ordering::Relaxed);
        }
        return;
    }
    let before = pairing.answer.swap(NO, Ordering::Relaxed);
    state.pairing = None;
    state.unmatched = Some(Instant::now());
    say!("unmatched", peer, Off::No.word());
    // The other side is told by a cut connection, but for B that is waited for: it still says so in words.
    if pairing.ours || before == YES {
        pairing.line.close();
    }
}

/// We are A.
pub fn begin(app: &'static App, peer: u32) {
    let mut state = lock(&app.state);
    let Some(found) = state.peers.iter().find(|one| one.id == peer) else {
        say!("trouble", "pair", "no such peer");
        return;
    };
    let Some(print) = found.print.clone().filter(|_| found.device.larchik) else {
        say!("trouble", "pair", "not a Larchik");
        return;
    };
    let to = Target { address: found.address, port: found.device.port, print: Some(print.clone()), secure: true };
    if state.pairing.is_some() {
        say!("unmatched", peer, Off::Busy.word());
        return;
    }
    if state.failed[1] >= TRIES {
        say!("unmatched", peer, Off::Limit.word());
        return;
    }
    let pairing = Arc::new(Pairing { peer, print, ours: true, line: Line::default(), answer: AtomicU8::new(ASKING), stage: AtomicU8::new(0) });
    state.pairing = Some(pairing.clone());
    drop(state);
    let begun = pairing.clone();
    let started = spawn("pair", move || {
        let result = ask(app, &to, &pairing);
        pairing.line.close();
        if matches!(result, Err(Off::Busy)) {
            // Both may have begun at once. Then the request of the other side is about to take the place of ours.
            for _ in 0..20 {
                if pairing.stage.load(Ordering::Relaxed) == 2 {
                    break;
                }
                std::thread::sleep(Duration::from_millis(100));
            }
        }
        if let Err(off) = result {
            over(app, &pairing, &off);
        }
    });
    if !started {
        over(app, &begun, &Off::Gone);
    }
}

fn ask(app: &App, to: &Target, pairing: &Pairing) -> Result<(), Off> {
    let until = Instant::now() + app.limits.pair;
    let times = Times { connect: Duration::from_secs(5), idle: app.limits.head, within: Some(app.limits.pair) };
    let (mut talk, _) = open(app, to, &pairing.line, &times, false)?;
    let say = |talk: &mut Talk, json: String| -> Result<Step, Off> {
        post(talk, to, PAIR, &json)?;
        let answer = Reply::read(talk, MOST)?;
        match answer.code {
            200 => Ok(read(&answer.text)?),
            409 => Err(Off::Busy),
            429 => Err(Off::Limit),
            _ => Err(Off::Broken),
        }
    };
    let (own, print) = (&app.identity.print, &pairing.print);
    let nonce: Nonce = random();
    let step = say(&mut talk, Writer::new().text("step", "commit").text("commit", &hex(&commit(own, print, &nonce))).raw("info", app.device().json(false)).end())?;
    let theirs = step.nonce.ok_or(Off::Broken)?;
    {
        let mut state = lock(&app.state);
        if pairing.stage.swap(1, Ordering::Relaxed) == 2 {
            pairing.stage.store(2, Ordering::Relaxed);
            return Err(Off::Busy);
        }
        state.failed[1] += 1;
    }
    say(&mut talk, Writer::new().text("step", "show").text("nonce", &hex(&nonce)).end())?;
    show(app, pairing, &digits(own, print, &nonce, &theirs))?;
    till(app, &mut talk, until);
    post(&mut talk, to, PAIR, r#"{"step":"wait"}"#)?;
    let mut agreed = false;
    while pairing.answer.load(Ordering::Relaxed) == ASKING || !agreed {
        if pairing.answer.load(Ordering::Relaxed) == NO {
            return Err(Off::No);
        }
        // After a yes here only the other side is waited for.
        if pairing.answer.load(Ordering::Relaxed) == YES || watch(pairing, &mut talk, until)? {
            if agreed {
                return Err(Off::Broken);
            }
            till(app, &mut talk, until);
            let answer = Reply::read(&mut talk, MOST)?;
            if answer.code != 200 || read(&answer.text)?.matches != Some(true) {
                return Err(Off::No);
            }
            agreed = true;
        }
    }
    keep(app, pairing)?;
    // Whether this arrives or not, both have said yes.
    let wire = talk.get_mut().wire();
    (wire.idle, wire.until) = (Duration::from_secs(5), Some(Instant::now() + Duration::from_secs(5)));
    let _ = say(&mut talk, r#"{"step":"match"}"#.into());
    Ok(())
}

/// We are B. The first request is read already, all but its body.
pub fn serve(app: &'static App, talk: &mut Talk, mut body: Body, from: Ipv4Addr, print: &Print) -> io::Result<()> {
    let until = Instant::now() + app.limits.pair;
    let first = read(&body.text(talk, MOST)?).or_else(|_| refuse(400))?;
    let (Some(commitment), Some(mut device), "commit") = (first.commit, first.info, first.step.as_str()) else { return refuse(400) };
    let own = &app.identity.print;
    if print == own || device.print.as_ref().is_some_and(|claimed| claimed != print) || !device.larchik {
        return refuse(403);
    }
    device.secure = true;
    let pairing = {
        let mut state = lock(&app.state);
        if let Some(now) = &state.pairing {
            // Both began at once: the request of the greater print stands, and the other side decides the same.
            let yields = now.ours && now.print == *print && now.stage.load(Ordering::Relaxed) == 0 && own.0 < print.0;
            if !yields {
                return refuse(409);
            }
        }
        // The person may still look at the digits of the last one, and reach for "yes".
        if state.unmatched.is_some_and(|then| then.elapsed() < app.limits.rest) {
            return refuse(409);
        }
        if state.failed[0] >= TRIES {
            return refuse(429);
        }
        let Some(peer) = app.list(&mut state, from, device, Some(print.clone()), false, false) else { return refuse(403) };
        if let Some(ours) = state.pairing.take() {
            ours.stage.store(2, Ordering::Relaxed);
            ours.line.close();
        }
        // From here on the other side knows the digits before we do.
        state.failed[0] += 1;
        let line = Line::default();
        line.hold(talk.get_mut().wire().socket());
        let pairing = Arc::new(Pairing { peer, print: print.clone(), ours: false, line, answer: AtomicU8::new(ASKING), stage: AtomicU8::new(1) });
        state.pairing = Some(pairing.clone());
        pairing
    };
    if let Err(off) = answer(app, talk, &pairing, &commitment, until) {
        over(app, &pairing, &off);
    }
    Ok(())
}

fn answer(app: &App, talk: &mut Talk, pairing: &Pairing, commitment: &[u8; 32], until: Instant) -> Result<(), Off> {
    fn next(talk: &mut Talk, step: &str) -> Result<Step, Off> {
        let request = Request::read(talk)?;
        if request.method != "POST" || request.path != PAIR {
            return Err(Off::Broken);
        }
        let text = Body::of(&request.head, false)?.text(talk, MOST)?;
        read(&text).map_err(Off::from).and_then(|read| if read.step == step { Ok(read) } else { Err(Off::Broken) })
    }
    let (own, print) = (&app.identity.print, &pairing.print);
    let nonce: Nonce = random();
    reply(talk.get_mut(), 200, &Writer::new().text("nonce", &hex(&nonce)).end(), true)?;
    // The machine on the other side needs no time to think.
    talk.get_mut().wire().until = Some(Instant::now() + app.limits.head);
    let theirs = next(talk, "show")?.nonce.ok_or(Off::Broken)?;
    if commit(print, own, &theirs) != *commitment {
        let _ = reply(talk.get_mut(), 403, "", false);
        return Err(Off::Broken);
    }
    reply(talk.get_mut(), 200, "{}", true)?;
    // When the person here has said no already, the other side still hears it in words, below.
    let _ = show(app, pairing, &digits(print, own, &theirs, &nonce));
    next(talk, "wait")?;
    if watch(pairing, talk, until)? {
        return Err(Off::Broken);
    }
    let yes = pairing.answer.load(Ordering::Relaxed) == YES;
    till(app, talk, until);
    reply(talk.get_mut(), 200, &Writer::new().raw("match", yes).end(), yes)?;
    if !yes {
        return Err(Off::No);
    }
    next(talk, "match")?;
    keep(app, pairing)?;
    let _ = reply(talk.get_mut(), 200, "{}", false);
    Ok(())
}

/// What it was sending or getting ends with it.
pub fn unpair(app: &'static App, peer: u32) {
    let print = {
        let mut state = lock(&app.state);
        let mut print = state.peers.iter().find(|one| one.id == peer).and_then(|one| one.print.clone());
        if print.is_none() {
            // One that is not here now, known from `knows`.
            let prints: Vec<Print> = state.known.paired.iter().map(|(print, _)| print.clone()).collect();
            print = prints.into_iter().find(|print| app.name_of(&mut state, &print.to_string()) == peer);
        }
        let Some(print) = print.filter(|print| state.known.unpair(print)) else {
            say!("trouble", "unpair", "no such paired device");
            return;
        };
        if state.known.write(&app.home).is_err() {
            say!("trouble", "unpair", "cannot be forgotten for good");
        }
        print
    };
    crate::receive::cut_off(app, &print);
    crate::send::cut_off(app, &print);
    say!("unpaired", peer);
    lock(&app.state).show_all();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn digits_depend_on_everything() {
        let (a, b) = (Print([1; 32]), Print([2; 32]));
        let (x, y) = ([3; 32], [4; 32]);
        let code = digits(&a, &b, &x, &y);
        assert!(code.len() == 6 && code.bytes().all(|c| c.is_ascii_digit()));
        // Worked out apart from this program, for who writes another one.
        assert_eq!(code, "442491");
        for other in [digits(&b, &a, &x, &y), digits(&a, &b, &y, &x), digits(&a, &a, &x, &y), digits(&a, &b, &x, &x)] {
            assert_ne!(code, other);
        }
        assert_ne!(commit(&a, &b, &x), commit(&b, &a, &x));
    }

    #[test]
    fn steps_are_read_with_care() {
        let nonce = "ab".repeat(32);
        assert_eq!(read(&format!(r#"{{"step":"show","nonce":"{nonce}","new":1}}"#)).ok().and_then(|step| step.nonce), Some([0xAB; 32]));
        for bad in ["", "[]", r#"{"nonce":"ab"}"#, r#"{"nonce":5}"#, r#"{"step":"a","step":"b"}"#, &format!(r#"{{"commit":"{nonce}00"}}"#)] {
            assert!(read(bad).is_err(), "{bad}");
        }
    }
}
