//! Files the app opens for us. On Android the addon that speaks with the network may read none of the person's files, so it
//! asks for each when its turn comes: `wants TOKEN PATH`, and the app answers `given TOKEN FD`.

use crate::app::{App, lock};
use crate::say;
use std::collections::HashMap;
use std::fs::File;
use std::sync::{Arc, Condvar, Mutex, PoisonError};
use std::time::{Duration, Instant};

/// Together, asked for or open. Each parcel gets the file it has come to all the same, or one that stands still would stop
/// the others.
const MOST: usize = 8;

#[derive(Default)]
pub struct Wanted(Mutex<HashMap<u32, Arc<Slot>>>);

/// Some(None) when the app says that it cannot be read.
#[derive(Default)]
struct Slot(Mutex<Option<Option<File>>>, Condvar);

/// One file we asked for. Dropped, it is not wanted any more: an answer that comes later is closed unread.
pub struct Ticket<'a> {
    token: u32,
    slot: Arc<Slot>,
    from: &'a Wanted,
}

impl Wanted {
    /// None when enough are open already, unless it is needed `now`.
    pub fn want<'a>(&'a self, app: &App, path: &str, now: bool) -> Option<Ticket<'a>> {
        let slot = Arc::new(Slot::default());
        let token = app.number();
        {
            let mut all = lock(&self.0);
            if all.len() >= MOST && !now {
                return None;
            }
            all.insert(token, slot.clone());
        }
        say!("wants", token, path);
        Some(Ticket { token, slot, from: self })
    }

    /// The answer. One for nobody, or a second one, closes the file with it.
    pub fn given(&self, token: u32, file: Option<File>) {
        let Some(slot) = lock(&self.0).get(&token).cloned() else { return };
        let mut answer = lock(&slot.0);
        if answer.is_none() {
            *answer = Some(file);
            slot.1.notify_all();
        }
    }
}

impl Ticket<'_> {
    /// None when it cannot be read, is not given in time, or is not wanted any more, which `over` tells.
    pub fn wait(&self, time: Duration, over: impl Fn() -> bool) -> Option<File> {
        let until = Instant::now() + time;
        let mut answer = lock(&self.slot.0);
        loop {
            if let Some(file) = answer.as_mut() {
                return file.take();
            }
            let left = until.saturating_duration_since(Instant::now());
            if left.is_zero() || over() {
                return None;
            }
            (answer, _) = self.slot.1.wait_timeout(answer, left.min(Duration::from_millis(100))).unwrap_or_else(PoisonError::into_inner);
        }
    }
}

impl Drop for Ticket<'_> {
    fn drop(&mut self) {
        lock(&self.from.0).remove(&self.token);
    }
}
