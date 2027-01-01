use crate::out::{Miss, Out};
use crate::proto::{Fail, Kind, Listed, Name};
use crate::time;
use std::fs::File;
use std::io::{BufReader, Read};
use zip::read::{ZipFile, ZipReadOptions};
use zip::result::ZipError;
use zip::{CompressionMethod, ExtraField, System, ZipArchive};

const UTF8_FLAG: u16 = 1 << 11;
const STRONG_ENCRYPTION_FLAG: u16 = 1 << 6;

fn open(file: File) -> Result<ZipArchive<BufReader<File>>, Fail> {
    let archive = ZipArchive::new(BufReader::with_capacity(64 * 1024, file)).map_err(fail)?;
    // The library keeps one file of each name, and the other one would be lost without a word.
    if archive.has_duplicate_names() {
        return Err(Fail::Foreign("duplicate names".into()));
    }
    for index in 0..archive.len() {
        let entry = archive.by_index_data(index).map_err(fail)?;
        if method(entry.compression()).is_empty() || entry.flags().as_u16() & STRONG_ENCRYPTION_FLAG != 0 {
            return Err(Fail::Foreign(format!("method {:?}", entry.compression())));
        }
    }
    Ok(archive)
}

fn fail(error: ZipError) -> Fail {
    match error {
        ZipError::InvalidPassword => Fail::Password,
        ZipError::UnsupportedArchive(what) => Fail::Foreign(what.into()),
        ZipError::CompressionMethodNotSupported(method) => Fail::Foreign(format!("method {method}")),
        other => Fail::Broken(other.to_string()),
    }
}

fn kind<R: Read>(entry: &ZipFile<R>) -> Kind {
    // Windows programs may end a folder with a backslash, but in Shift JIS, GBK and Big5 it is also
    // the second half of a letter, as in 表: with something inside it is a file.
    let backslash = entry.name_raw().ends_with(b"\\") && entry.system() != System::Unix;
    if entry.is_symlink() {
        Kind::Link
    } else if entry.name_raw().ends_with(b"/") || backslash && entry.size() == 0 {
        Kind::Folder
    } else {
        Kind::File
    }
}

pub fn method(method: CompressionMethod) -> &'static str {
    match method {
        CompressionMethod::Stored => "Store",
        CompressionMethod::Deflated => "Deflate",
        CompressionMethod::Deflate64 => "Deflate64",
        CompressionMethod::Bzip2 => "BZip2",
        CompressionMethod::Lzma => "LZMA",
        CompressionMethod::Xz => "xz",
        CompressionMethod::Ppmd => "PPMd",
        _ => "",
    }
}

fn modified<R: Read>(entry: &ZipFile<R>) -> Option<i64> {
    let exact = entry.extra_data_fields().find_map(|field| match field {
        ExtraField::ExtendedTimestamp(times) => times.mod_time().map(|time| time as i32 as i64),
        ExtraField::Ntfs(times) if times.mtime() > 0 => Some((times.mtime() / 10_000_000) as i64 - 11_644_473_600),
        _ => None,
    });
    exact.or_else(|| {
        let t = entry.last_modified()?;
        time::from_local(t.year() as i32, t.month() as i32, t.day() as i32, t.hour() as i32, t.minute() as i32, t.second() as i32)
    })
}

/// A name is known to be UTF-8 when the archive says so, one way or the other.
fn name<'a, R: Read>(entry: &'a ZipFile<R>, extra: &'a [u8]) -> Name<'a> {
    let bytes = entry.name_raw();
    let declared = if entry.flags().as_u16() & UTF8_FLAG != 0 { Some(bytes) } else { unicode_path(extra, bytes) };
    declared.and_then(|name| std::str::from_utf8(name).ok()).map_or(Name::Raw(bytes), Name::Declared)
}

/// The Info-ZIP field with the name in UTF-8. It is stale when the sum of the plain name differs.
fn unicode_path<'a>(mut extra: &'a [u8], name: &[u8]) -> Option<&'a [u8]> {
    while let [id0, id1, size0, size1, rest @ ..] = extra {
        let (field, next) = rest.split_at_checked(u16::from_le_bytes([*size0, *size1]) as usize)?;
        if let (0x7075, [1, a, b, c, d, path @ ..]) = (u16::from_le_bytes([*id0, *id1]), field) {
            return (u32::from_le_bytes([*a, *b, *c, *d]) == crc(name)).then_some(path);
        }
        extra = next;
    }
    None
}

fn crc(bytes: &[u8]) -> u32 {
    let mut crc = flate2::Crc::new();
    crc.update(bytes);
    crc.sum()
}

pub fn list(file: File) -> Result<bool, Fail> {
    let version = crate::revise::version(&file.metadata()?);
    let mut archive = open(file)?;
    crate::proto::say(format_args!("V\t{version}"));
    for index in 0..archive.len() {
        let entry = archive.by_index_raw(index).map_err(fail)?;
        let file = kind(&entry) == Kind::File;
        let extra = entry.extra_data().unwrap_or_default();
        Listed {
            index,
            kind: kind(&entry),
            size: entry.size(),
            packed: file.then(|| entry.compressed_size()),
            modified: modified(&entry),
            encrypted: entry.encrypted(),
            // AES archives may leave the sum out and write a zero.
            crc: (file && entry.crc32() != 0).then(|| entry.crc32()),
            method: if file { method(entry.compression()) } else { "" },
            name: name(&entry, &extra),
        }
        .print();
        let key = crate::revise::identity(entry.name_raw(), entry.header_start(), entry.size(), entry.compressed_size(), entry.crc32());
        crate::proto::say(format_args!("K\t{key}"));
    }
    Ok(true)
}

pub fn extract(file: File, password: &str, out: &mut Out) -> Result<(), Fail> {
    let mut archive = open(file)?;
    let mut files = Vec::new();
    for index in 0..archive.len() {
        if !out.wants(index) {
            continue;
        }
        let entry = archive.by_index_raw(index).map_err(fail)?;
        if entry.encrypted() && password.is_empty() {
            return Err(Fail::Password);
        }
        match kind(&entry) {
            Kind::Link => out.link(index),
            Kind::Folder => out.folder(index, modified(&entry))?,
            Kind::File => {
                out.progress.total += entry.size();
                let aes = entry.extra_data_fields().any(|field| matches!(field, ExtraField::AeXEncryption(_)));
                files.push((index, modified(&entry), entry.encrypted(), aes, entry.size()));
            }
        }
    }

    // The locked ones go first: nothing is written before the password proves right. A single damaged
    // file is no proof that it is wrong, so all of them get their chance.
    files.sort_by_key(|&(_, _, encrypted, ..)| !encrypted);
    let locked = files.iter().filter(|(_, _, encrypted, ..)| *encrypted).count();
    let mut key_works = locked == 0;
    // AES checks two bytes of the password before the data: one wrong password in 65536 gets through for a file.
    let (mut damaged, mut refused) = (false, false);
    for (tried, (index, modified, encrypted, aes, size)) in files.into_iter().enumerate() {
        if tried == locked {
            key_works |= damaged && !refused;
            if !key_works {
                return Err(Fail::Password);
            }
        }
        let options = ZipReadOptions::new().password(Some(password.as_bytes()));
        let why = match archive.by_index_with_options(index, options) {
            Ok(mut data) => match out.file(index, modified, &mut data) {
                Ok(_) => {
                    key_works |= size > 0;
                    continue;
                }
                Err(Miss::Stop(fail)) => return Err(fail),
                Err(Miss::Read(error)) => {
                    // The old encryption lets one wrong password in 256 through, and then the data is noise.
                    damaged |= encrypted && aes;
                    error.to_string()
                }
            },
            Err(error) => {
                refused |= encrypted;
                error.to_string()
            }
        };
        out.problem(index, &why);
    }
    if key_works || damaged && !refused { Ok(()) } else { Err(Fail::Password) }
}
