//! What devices say about themselves and what they offer. Nothing in it is proved: only a print is, once a connection has
//! shown that certificate.

use crate::json::{Bad, Reader, Writer};
use crate::names::{distinct, safe_path, safe_text};
use crate::net::PORT;
use crate::time;
use crate::tls::{Print, unhex};
use std::time::SystemTime;

pub const API: &str = "/api/localsend/v2";
pub const PAIR: &str = "/api/larchik/v1/pair";

#[derive(Clone, Debug, PartialEq)]
pub struct Device {
    pub name: String,
    pub model: String,
    pub mobile: bool,
    pub print: Option<Print>,
    pub port: u16,
    pub secure: bool,
    /// It says so itself, and pairing will show. LocalSend passes over fields it does not know.
    pub larchik: bool,
}

impl Device {
    pub fn read(reader: &mut Reader) -> Result<Self, Bad> {
        let mut device = Self { name: String::new(), model: String::new(), mobile: false, print: None, port: PORT, secure: true, larchik: false };
        reader.object(|r, key| {
            match key {
                "alias" => device.name = safe_text(&r.maybe_string()?.unwrap_or_default(), 60),
                "deviceModel" => device.model = safe_text(&r.maybe_string()?.unwrap_or_default(), 40),
                "deviceType" => device.mobile = r.maybe_string()?.as_deref() == Some("mobile"),
                "fingerprint" => device.print = r.maybe_string()?.as_deref().and_then(Print::read),
                "port" => device.port = r.maybe_whole()?.map_or(Ok(PORT), |port| u16::try_from(port).ok().filter(|port| *port != 0).ok_or(Bad("no such port")))?,
                "protocol" => {
                    device.secure = match r.maybe_string()?.as_deref() {
                        None | Some("https") => true,
                        Some("http") => false,
                        _ => return Err(Bad("an unknown protocol")),
                    }
                }
                "larchik" => device.larchik = r.maybe_whole()?.is_some_and(|version| version > 0),
                _ => r.skip()?,
            }
            Ok(())
        })?;
        if device.name.is_empty() {
            device.name = "?".into();
        }
        Ok(device)
    }

    pub fn json(&self, announce: bool) -> String {
        let mut out = Writer::new().text("alias", &self.name).text("version", "2.0");
        if !self.model.is_empty() {
            out = out.text("deviceModel", &self.model);
        }
        let print = self.print.as_ref().map(Print::to_string).unwrap_or_default();
        out = out.text("deviceType", if self.mobile { "mobile" } else { "desktop" }).text("fingerprint", &print).raw("port", self.port);
        out = out.text("protocol", if self.secure { "https" } else { "http" }).raw("download", false).raw("larchik", 1);
        if announce {
            out = out.raw("announce", true);
        }
        out.end()
    }
}

#[derive(Debug, PartialEq)]
pub struct Announced {
    pub id: String,
    /// As it is shown and saved, folders and all.
    pub name: String,
    pub size: u64,
    pub sha256: Option<Vec<u8>>,
    pub modified: Option<SystemTime>,
}

pub const TOO_MANY: Bad = Bad("too many files");

/// What someone wants to send. A text typed into LocalSend comes as a file with a name of digits, and gets `words` instead.
pub fn read_offer(text: &str, most: usize, words: &str) -> Result<(Device, Vec<Announced>), Bad> {
    let mut device = None;
    let mut files = Vec::new();
    let mut paths = Vec::new();
    let mut message = false;
    let mut total = 0u64;
    let mut reader = Reader::new(text);
    reader.object(|r, key| match key {
        "info" => {
            device = Some(Device::read(r)?);
            Ok(())
        }
        "files" => r.list(usize::MAX, |r, id| {
            if files.len() == most {
                return Err(TOO_MANY);
            }
            if id.is_empty() {
                return Err(Bad("the files"));
            }
            let (mut name, mut size, mut sha256, mut modified) = (None, None, None, None);
            let (mut is_text, mut preview) = (false, false);
            r.object(|r, key| {
                match key {
                    "id" => {
                        if r.maybe_string()?.is_some_and(|own| own != id) {
                            return Err(Bad("the id of a file"));
                        }
                    }
                    "fileName" => name = r.maybe_string()?.as_deref().map(safe_path),
                    "size" => size = r.maybe_whole()?.and_then(|size| u64::try_from(size).ok()),
                    "fileType" => is_text = r.maybe_string()?.is_some_and(|kind| kind.starts_with("text")),
                    "preview" => preview = r.maybe_string()?.is_some_and(|text| !text.is_empty()),
                    "sha256" => {
                        if let Some(sum) = r.maybe_string()?.filter(|sum| !sum.is_empty()) {
                            sha256 = Some(unhex(&sum).filter(|sum| sum.len() == 32).ok_or(Bad("the checksum"))?);
                        }
                    }
                    "metadata" if r.peek()? == b'{' => r.object(|r, key| {
                        if key == "modified" {
                            modified = r.maybe_string()?.as_deref().and_then(time::read);
                            Ok(())
                        } else {
                            r.skip()
                        }
                    })?,
                    _ => r.skip()?,
                }
                Ok(())
            })?;
            let (Some(name), Some(size)) = (name, size) else { return Err(Bad("a file without a name or a size")) };
            total = total.checked_add(size).filter(|total| *total <= i64::MAX as u64).ok_or(Bad("the size"))?;
            message = is_text && preview;
            paths.push(name);
            files.push(Announced { id: id.to_string(), name: String::new(), size, sha256, modified });
            Ok(())
        }),
        _ => r.skip(),
    })?;
    reader.end()?;
    if files.is_empty() {
        return Err(Bad("no files"));
    }
    if message && files.len() == 1 && !words.is_empty() {
        paths = vec![safe_path(&format!("{}.txt", words.replace(['/', '\\'], " ")))];
    }
    for (file, name) in files.iter_mut().zip(distinct(paths)) {
        file.name = name;
    }
    Ok((device.ok_or(Bad("no device"))?, files))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn device(text: &str) -> Result<Device, Bad> {
        Device::read(&mut Reader::new(text))
    }

    #[test]
    fn devices_are_read_with_care() {
        let print = "AB".repeat(32);
        let read = device(&format!(r#"{{"alias":"Ка\u202Eша\n","version":"2.0","deviceModel":null,"deviceType":"fridge","fingerprint":"{print}","port":53317,"protocol":"https","announce":true,"new":[{{}}]}}"#)).unwrap();
        assert_eq!(read, Device { name: "Каша".into(), model: String::new(), mobile: false, print: Some(Print([0xAB; 32])), port: PORT, secure: true, larchik: false });
        let own = device(&read.json(true)).unwrap();
        assert_eq!(own, Device { larchik: true, ..read });
        assert_eq!(device("{}").unwrap().name, "?");
        assert_eq!(device(r#"{"fingerprint":"short"}"#).unwrap().print, None);
        for bad in ["[]", r#"{"port":0}"#, r#"{"port":70000}"#, r#"{"port":"1"}"#, r#"{"protocol":"ftp"}"#, r#"{"alias":"a","alias":"b"}"#] {
            assert!(device(bad).is_err(), "{bad}");
        }
    }

    fn offer(files: &str) -> Result<Vec<Announced>, Bad> {
        read_offer(&format!(r#"{{"info":{{"alias":"a"}},"files":{{{files}}}}}"#), 3, "Text").map(|(_, files)| files)
    }

    #[test]
    fn offers_are_read_with_care() {
        let sum = "0".repeat(64);
        let files = offer(&format!(r#""1":{{"id":"1","fileName":"../x.txt","size":5,"fileType":"text/plain","sha256":"{sum}","preview":"hi"}},"2":{{"fileName":"x.txt","size":0,"metadata":{{"modified":"1970-01-01T00:00:00Z"}}}}"#)).unwrap();
        assert_eq!((files[0].name.as_str(), files[1].name.as_str(), files[0].size), ("x.txt", "x (1).txt", 5));
        assert_eq!((files[1].modified, files[0].sha256.clone()), (Some(SystemTime::UNIX_EPOCH), Some(vec![0; 32])));
        assert_eq!(offer(r#""1":{"fileName":"8f1c.txt","size":5,"fileType":"text/plain","preview":"hello"}"#).unwrap()[0].name, "Text.txt");
        assert_eq!(offer(r#""1":{"fileName":"a.txt","size":5,"fileType":"text/plain","preview":null,"metadata":null}"#).unwrap()[0].name, "a.txt");
        let max = i64::MAX;
        for bad in [
            "", r#""1":{"fileName":"a"}"#, r#""1":{"fileName":"a","size":-1}"#, r#""1":{"fileName":"a","size":1.5}"#, r#""1":{"size":1}"#, r#""1":5"#, r#""1":{"id":"2","fileName":"a","size":1}"#,
            r#""1":{"fileName":"a","size":1,"sha256":"zz"}"#, r#""1":{"fileName":"a","size":99999999999999999999}"#, r#""":{"fileName":"a","size":1}"#, r#""1":{"fileName":"a","size":1},"1":{"fileName":"a","size":1}"#,
            &format!(r#""1":{{"fileName":"a","size":{max}}},"2":{{"fileName":"b","size":1}}"#), &(1..5).map(|i| format!(r#""{i}":{{"fileName":"a","size":1}}"#)).collect::<Vec<_>>().join(","),
        ] {
            assert!(offer(bad).is_err(), "{}", &bad[..bad.len().min(60)]);
        }
    }
}
