//! What stays between two runs: the key of this device, and the devices it knows. Both are in HOME, which no other app reads.

use crate::tls::{self, Identity, Print, hex, unhex};
use ring::digest;
use std::fs::{self, File, OpenOptions};
use std::io::{self, ErrorKind, Write};
use std::path::{Path, PathBuf};
use zeroize::Zeroizing;

const KEY: &str = "link-key";
const KNOWN: &str = "link-devices";
const LOCK: &str = "link-lock";
/// Devices files were exchanged with. They get a word on the screen, nothing more, so old ones may be forgotten.
const MET: usize = 200;
const PAIRED: usize = 100;

pub struct Home(PathBuf);

/// A whole file or the one before, also when the power goes in the middle.
fn write(path: &Path, data: &[u8]) -> io::Result<()> {
    let new = path.with_extension("new");
    let _ = fs::remove_file(&new);
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut options, 0o600);
    let mut file = options.open(&new)?;
    file.write_all(data)?;
    file.sync_all()?;
    drop(file);
    fs::rename(&new, path)?;
    if let Some(folder) = path.parent().and_then(|folder| File::open(folder).ok()) {
        let _ = folder.sync_all();
    }
    Ok(())
}

fn sum(text: &str) -> String {
    hex(digest::digest(&digest::SHA256, text.as_bytes()).as_ref())
}

impl Home {
    pub fn new(path: &Path) -> io::Result<Self> {
        let mut builder = fs::DirBuilder::new();
        builder.recursive(true);
        #[cfg(unix)]
        std::os::unix::fs::DirBuilderExt::mode(&mut builder, 0o700);
        builder.create(path)?;
        Ok(Self(fs::canonicalize(path)?))
    }

    pub fn recover(&self) -> crate::store::Leftovers {
        crate::store::recover(&self.0)
    }

    pub fn holds(&self, path: &Path) -> bool {
        path.starts_with(&self.0)
    }

    /// Held until the program ends. None when another one with this HOME does not go away.
    pub fn lock(&self) -> Option<File> {
        let file = OpenOptions::new().write(true).create(true).truncate(false).open(self.0.join(LOCK)).ok()?;
        for _ in 0..30 {
            match file.try_lock() {
                Ok(()) => return Some(file),
                Err(fs::TryLockError::WouldBlock) => std::thread::sleep(std::time::Duration::from_millis(100)),
                Err(fs::TryLockError::Error(_)) => return None,
            }
        }
        None
    }

    /// The key, made on the first start. One that is damaged, or gone while paired devices are still on record, is an error and
    /// is left as it is: a new one in its place would make this device a stranger to all that know it, without a word.
    pub fn identity(&self) -> io::Result<Identity> {
        let path = self.0.join(KEY);
        let text = match fs::read_to_string(&path) {
            Ok(text) => Zeroizing::new(text),
            Err(error) if error.kind() == ErrorKind::NotFound && !self.0.join(KNOWN).exists() => return self.new_key(),
            Err(error) => return Err(error),
        };
        let damaged = || io::Error::new(ErrorKind::InvalidData, "the key file is damaged");
        let (body, end) = text.trim_end().rsplit_once('\n').ok_or_else(damaged)?;
        let lines: Vec<&str> = body.split('\n').collect();
        if lines.len() != 3 || lines[0] != "larchik-link key 1" || sum(body) != end {
            return Err(damaged());
        }
        let key = Zeroizing::new(unhex(lines[1]).ok_or_else(damaged)?);
        // A copy from a backup may come with other rights.
        #[cfg(unix)]
        let _ = fs::set_permissions(&path, std::os::unix::fs::PermissionsExt::from_mode(0o600));
        Identity::new(&key, unhex(lines[2]).ok_or_else(damaged)?).ok_or_else(damaged)
    }

    fn new_key(&self) -> io::Result<Identity> {
        let (key, certificate) = tls::make().ok_or_else(|| io::Error::other("no key"))?;
        let body = Zeroizing::new(format!("larchik-link key 1\n{}\n{}", *Zeroizing::new(hex(&key)), hex(&certificate)));
        write(&self.0.join(KEY), Zeroizing::new(format!("{}\n{}\n", *body, sum(&body))).as_bytes())?;
        Identity::new(&key, certificate).ok_or_else(|| io::Error::other("no key"))
    }

    pub fn forget_all(&self) -> io::Result<()> {
        // The devices first: if this stops half way, an old key without them harms nobody.
        match fs::remove_file(self.0.join(KNOWN)) {
            Err(error) if error.kind() != ErrorKind::NotFound => return Err(error),
            _ => {}
        }
        self.new_key().map(drop)
    }
}

/// Devices known by their certificates.
#[derive(Default)]
pub struct Known {
    /// With the name each had when it was paired.
    pub paired: Vec<(Print, String)>,
    met: Vec<Print>,
}

impl Known {
    /// Lines that make no sense are left out, and the second value tells that there were some. Losing a pairing is safe: the person is asked again.
    pub fn read(home: &Home) -> (Self, bool) {
        let mut known = Self::default();
        let text = match fs::read_to_string(home.0.join(KNOWN)) {
            Ok(text) => text,
            Err(error) => return (known, error.kind() != ErrorKind::NotFound),
        };
        let mut lines = text.lines();
        let mut whole = lines.next() == Some("larchik-link devices 1");
        for line in lines {
            let mut fields = line.split('\t');
            match (fields.next(), fields.next().and_then(Print::read), fields.next()) {
                (Some("paired"), Some(print), Some(name)) => known.paired.push((print, crate::say::unescape(name))),
                (Some("met"), Some(print), None) => known.met.push(print),
                _ => whole = false,
            }
        }
        (known, !whole)
    }

    pub fn write(&self, home: &Home) -> io::Result<()> {
        let mut text = String::from("larchik-link devices 1\n");
        for (print, name) in &self.paired {
            text += &crate::say::line(&["paired", &print.to_string(), name]);
        }
        for print in &self.met {
            text += &crate::say::line(&["met", &print.to_string()]);
        }
        write(&home.0.join(KNOWN), text.as_bytes())
    }

    pub fn is_paired(&self, print: &Print) -> bool {
        self.paired.iter().any(|(paired, _)| paired == print)
    }

    pub fn is_met(&self, print: &Print) -> bool {
        self.met.contains(print)
    }

    /// False when nothing is new.
    pub fn meet(&mut self, print: &Print) -> bool {
        if self.is_met(print) {
            return false;
        }
        self.met.push(print.clone());
        let over = self.met.len().saturating_sub(MET);
        self.met.drain(..over);
        true
    }

    pub fn pair(&mut self, print: &Print, name: &str) {
        self.unpair(print);
        self.paired.push((print.clone(), name.to_string()));
        let over = self.paired.len().saturating_sub(PAIRED);
        self.paired.drain(..over);
    }

    pub fn unpair(&mut self, print: &Print) -> bool {
        let before = self.paired.len();
        self.paired.retain(|(paired, _)| paired != print);
        before != self.paired.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_key_stays_or_is_missed() {
        let path = std::env::temp_dir().join(format!("larchik-link-home-{}", std::process::id()));
        let _ = fs::remove_dir_all(&path);
        let home = Home::new(&path).unwrap();
        let first = home.identity().unwrap().print;
        assert!(home.identity().unwrap().print == first);
        #[cfg(unix)]
        assert_eq!(std::os::unix::fs::PermissionsExt::mode(&fs::metadata(path.join(KEY)).unwrap().permissions()) & 0o777, 0o600);
        let text = fs::read_to_string(path.join(KEY)).unwrap();
        for bad in ["".to_string(), text[..text.len() / 2].to_string(), text.replacen('3', "4", 1), "junk\n".repeat(4)] {
            fs::write(path.join(KEY), &bad).unwrap();
            assert!(home.identity().is_err());
            assert_eq!(fs::read_to_string(path.join(KEY)).unwrap(), bad, "left as it was");
        }
        let (mut known, damaged) = Known::read(&home);
        assert!(!damaged);
        known.pair(&first, "a\tb");
        assert!(known.meet(&first) && !known.meet(&first));
        known.write(&home).unwrap();
        let (again, damaged) = Known::read(&home);
        assert!(!damaged && again.is_paired(&first) && again.is_met(&first) && again.paired[0].1 == "a\tb");
        fs::remove_file(path.join(KEY)).unwrap();
        assert!(home.identity().is_err(), "the key is gone and the devices are not");
        home.forget_all().unwrap();
        assert!(home.identity().unwrap().print != first);
        assert!(!Known::read(&home).0.is_paired(&first));
        fs::write(path.join(KNOWN), "larchik-link devices 1\npaired\tzz\tx\nmet\n").unwrap();
        assert!(Known::read(&home).1);
        fs::remove_dir_all(&path).unwrap();
    }
}
