//! Reads and writes 7z, ZIP and tar for the app. It is a separate program, so an archive that
//! breaks it cannot take the app down, and stopping it is just killing it.
//!
//! archiver-core list FILE              stdin: password
//! archiver-core extract FILE DIR       stdin: password, then "index TAB path" for each entry
//! archiver-core test FILE              the same, and nothing is written
//! archiver-core revise SOURCE TARGET   stdin: empty password, "version TAB version", then "keep TAB index TAB key" or "add TAB path TAB name"
//! archiver-core create TARGET LEVEL SIZE   stdin: password, then a path on each line
//!     Level 0 only stores. SIZE cuts the archive into TARGET.001, TARGET.002 and so on, 0 does not.
//! archiver-core grep LIMIT             stdin: the words to find, then a path on each line; see grep.rs
//! archiver-core logs FILE [OLD]        what a log says in short, compared with an older one; see logs.rs
//! archiver-core protect TARGET.par2 PERCENT    stdin: a file on each line (no password line), all in one folder
//!     Writes PAR2 2.0 recovery data, PERCENT (1 to 100) of the input slices, and at the end
//!     `R slice_size input_slices recovery_slices par2_bytes`. Exit 0, or 4 and nothing is written.
//! archiver-core inspect FILE.par2      looks at the protected files beside it, and beside it only
//!     `F state slices lost name` for each: state is w (whole), d (damaged) or m (missing); slices is
//!     how many it has, lost how many of them are nowhere in the files. Then
//!     `R yes|no needed available` - whether repair can work, slices to work out, recovery slices at hand.
//!     Exit 0 all whole, 1 something is not, 3 not a PAR2 file, 4 the PAR2 data is too damaged or unsafe.
//! archiver-core repair FILE.par2 DIR   writes the damaged and missing files into DIR, never over anything
//!     The F and R lines of inspect (progress starts from 0 again after them), then `W name` for each
//!     file written and checked. With too little recovery data: `X text`, and only the files that need
//!     none are written. Exit 0 all are whole now (or were), 1 some are not, 3 and 4 as above; 4 also
//!     when DIR is the folder of the originals or has a file of such a name already.
//! archiver-core carve FILE DIR         saves what can be recognised in FILE as DIR/0001.jpg and so on
//!     `C state offset size type file charset name` for each: state is w (whole) or p (part), offset is
//!     where it begins in FILE, type is the ending of `file`. Name is the one the ZIP entry or gzip had,
//!     to be shown only, and may be empty; charset is u or r as in `list`. Numbers already taken in
//!     DIR are passed over. Exit 0 done (even with nothing found), 1 done but something was left out
//!     (see `X`), 4 failed.
//!     The recovery and carving commands may leave `.larchik-*.tmp` files behind when killed.
//!
//! Only in a build with the feature "safe", which has these commands and no others.
//! The safe, one encrypted file with folders in it. Its format is in docs/safe-format.md, the output and the
//! exit codes in safe/mod.rs. KEY on stdin is what `safe-open` gave, or "KEY TAB NUMBER" to refuse a safe older than
//! the state of that number, or "KEY TAB NUMBER TAB MARK" to refuse also another copy of the same number. STATE is 0 for the current tree or the number of a snapshot. PATH is a path in the safe,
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
//! archiver-core safe-back FILE [password]       stdin: KEY, or the password. Returns to the state before, if the newest is damaged
//!
//! The app names the files itself: it knows the encodings, this program only reports the bytes.
//! See `proto.rs` for the output and the exit codes.
#![deny(unsafe_code)]
#![cfg_attr(feature = "safe", allow(dead_code, unused_imports))]

mod carve;
mod create;
mod docs;
mod find;
mod grep;
mod logs;
mod out;
mod parallel;
mod proto;
mod recovery;
mod revise;
#[cfg(feature = "safe")]
mod safe;
mod sevenz;
mod tarball;
mod text;
mod time;
mod xml;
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

#[cfg(feature = "safe")]
fn run() -> Result<bool, Fail> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let args: Vec<&str> = args.iter().map(String::as_str).collect();
    match args.split_first() {
        Some((name, rest)) if name.starts_with("safe-") => safe::run(&name[5..], rest),
        _ => Err(Fail::Broken("usage: see core/src/main.rs".into())),
    }
}

#[cfg(not(feature = "safe"))]
fn run() -> Result<bool, Fail> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let args: Vec<&str> = args.iter().map(String::as_str).collect();
    // `logs` is told everything by its arguments and must not wait for stdin to close.
    if let ["logs", file, ref old @ ..] = args[..]
        && old.len() <= 1
    {
        logs::run(Path::new(file), old.first().map(Path::new))?;
        return Ok(true);
    }
    let input = Input::read(args.first() == Some(&"revise"), args.first() != Some(&"protect"))?;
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
        ["grep", limit] => {
            let limit = limit.parse().map_err(|_| Fail::Broken("bad limit".into()))?;
            grep::run(limit, &input.password, &input.lines)
        }
        ["protect", target, percent] => {
            recovery::protect(Path::new(target), percent, &input.lines)?;
            Ok(true)
        }
        ["inspect", path] => recovery::inspect(Path::new(path)),
        ["repair", path, dir] => recovery::repair(Path::new(path), Path::new(dir)),
        ["carve", path, dir] => carve::carve(Path::new(path), Path::new(dir)),
        _ => Err(Fail::Broken("usage: archiver-core list|extract|test|create|revise|grep|logs|protect|inspect|repair|carve".into())),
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
