//! Reads and writes 7z, ZIP and tar for the app. It is a separate program, so an archive that
//! breaks it cannot take the app down, and stopping it is just killing it.
//!
//! archiver-core list FILE              stdin: password
//! archiver-core extract FILE DIR       stdin: password, then "index TAB path" for each entry
//! archiver-core test FILE              the same, and nothing is written
//! archiver-core revise SOURCE TARGET   stdin: empty password, "version TAB version", then "keep TAB index TAB key" or "add TAB path TAB name"
//! archiver-core create TARGET LEVEL SIZE   stdin: password, then a path on each line
//!     Level 0 only stores. SIZE cuts the archive into TARGET.001, TARGET.002 and so on, 0 does not.
//!
//! The safe, one encrypted file with folders in it. Its format is in docs/safe-format.md, the output and the
//! exit codes in safe/mod.rs. KEY on stdin is what `safe-open` gave, or "KEY TAB NUMBER" to refuse a safe older than
//! the state of that number. STATE is 0 for the current tree or the number of a snapshot. PATH is a path in the safe,
//! its root is an empty line.
//!
//! archiver-core safe-create FILE [KIB PASSES]   stdin: password. The numbers are for Argon2id
//! archiver-core safe-open FILE                  stdin: password
//! archiver-core safe-info FILE                  stdin: KEY
//! archiver-core safe-list FILE STATE            stdin: KEY
//! archiver-core safe-add FILE                   stdin: KEY, PATH of a folder, then a path on the phone on each line
//! archiver-core safe-folder FILE                stdin: KEY, then PATHs to make
//! archiver-core safe-move FILE                  stdin: KEY, then "PATH TAB PATH" on each line, from and to
//! archiver-core safe-remove FILE                stdin: KEY, then PATHs
//! archiver-core safe-extract FILE DIR STATE     stdin: KEY, then "PATH TAB path in DIR" on each line
//! archiver-core safe-read FILE STATE OFFSET LENGTH   stdin: KEY, PATH. Stdout is the bytes, problems go to stderr
//! archiver-core safe-snapshot FILE              stdin: KEY, label, folder on the phone
//! archiver-core safe-snapshots FILE             stdin: KEY
//! archiver-core safe-diff FILE STATE STATE      stdin: KEY
//! archiver-core safe-forget FILE STATE          stdin: KEY
//! archiver-core safe-verify FILE                stdin: KEY
//! archiver-core safe-password FILE key|all      stdin: old password, new one. "all" also writes everything again with a new key
//! archiver-core safe-compact FILE               stdin: KEY
//! archiver-core safe-trim FILE                  stdin: KEY. Cleans up after a killed change
//! archiver-core safe-back FILE                  stdin: KEY. Returns to the state before, if the newest is damaged
//!
//! The app names the files itself: it knows the encodings, this program only reports the bytes.
//! See `proto.rs` for the output and the exit codes.
#![deny(unsafe_code)]

mod create;
mod out;
mod parallel;
mod proto;
mod revise;
mod safe;
mod sevenz;
mod tarball;
mod time;
mod zipped;

use proto::{Fail, Input};
use std::collections::HashMap;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;
use std::process::ExitCode;

enum Format {
    SevenZ,
    Zip,
    Tar,
}

/// Goes by the content: names lie, and an .apk or .docx is a ZIP too.
fn format(file: &mut File) -> Result<Format, Fail> {
    let mut head = Vec::new();
    file.by_ref().take(8).read_to_end(&mut head)?;
    file.seek(SeekFrom::Start(0))?;
    Ok(if head.starts_with(b"7z\xBC\xAF\x27\x1C") {
        Format::SevenZ
    } else if head.starts_with(b"PK\x03\x04") || head.starts_with(b"PK\x05\x06") {
        Format::Zip
    } else {
        Format::Tar
    })
}

fn run() -> Result<bool, Fail> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let args: Vec<&str> = args.iter().map(String::as_str).collect();
    if let Some(command) = args.first().and_then(|name| name.strip_prefix("safe-")) {
        return safe::run(command, &args[1..]);
    }
    let input = Input::read(args.first() == Some(&"revise"))?;
    match args[..] {
        ["list", path] => {
            let mut file = File::open(path)?;
            match format(&mut file)? {
                Format::SevenZ => sevenz::list(file, &input.password),
                Format::Zip => zipped::list(file),
                Format::Tar => tarball::list(file),
            }
        }
        ["extract", path, ref dir @ ..] | ["test", path, ref dir @ ..] if dir.len() == usize::from(args[0] == "extract") => {
            let mut wanted = HashMap::new();
            for line in &input.lines {
                let (index, name) = line.split_once('\t').ok_or(Fail::Broken("bad request".into()))?;
                wanted.insert(index.parse().map_err(|_| Fail::Broken("bad request".into()))?, name.to_string());
            }
            let mut out = out::Out::new(dir.first().map(Path::new), wanted)?;
            let mut file = File::open(path)?;
            match format(&mut file)? {
                Format::SevenZ => sevenz::extract(file, &input.password, &mut out)?,
                Format::Zip => zipped::extract(file, &input.password, &mut out)?,
                Format::Tar => tarball::extract(file, &mut out)?,
            }
            out.finish();
            Ok(out.whole)
        }
        ["revise", source, target] => {
            revise::run(Path::new(source), Path::new(target), input)?;
            Ok(true)
        }
        ["create", target, level, size] => {
            let level = level.parse().map_err(|_| Fail::Broken("bad level".into()))?;
            let size = size.parse().map_err(|_| Fail::Broken("bad size".into()))?;
            create::create(Path::new(target), level, size, &input.password, &input.lines)?;
            Ok(true)
        }
        _ => Err(Fail::Broken("usage: archiver-core list|extract|test|create|revise".into())),
    }
}

fn main() -> ExitCode {
    match run() {
        Ok(true) => ExitCode::SUCCESS,
        Ok(false) => ExitCode::from(1),
        Err(fail) => {
            if let Some(text) = fail.text() {
                proto::problem(text);
            }
            ExitCode::from(fail.code())
        }
    }
}
