use crate::out::{Miss, Out};
use crate::parallel::Ahead;
use crate::proto::{Fail, Kind, Listed, Name, memory_limit_kb};
use sevenz_rust2::{Archive, ArchiveEntry, ArchiveReader, BlockDecoder, EncoderMethod, Error, NtTime, Password};
use std::fs::File;
use std::io::{BufReader, Read, Seek, SeekFrom};

/// Methods this program unpacks, and what people call them.
const READABLE: [(&[u8], &str); 17] = [
    (EncoderMethod::ID_COPY, "Store"),
    (EncoderMethod::ID_LZMA, "LZMA"),
    (EncoderMethod::ID_LZMA2, "LZMA2"),
    (EncoderMethod::ID_PPMD, "PPMd"),
    (EncoderMethod::ID_BZIP2, "BZip2"),
    (EncoderMethod::ID_DEFLATE, "Deflate"),
    (EncoderMethod::ID_BCJ_X86, "BCJ"),
    (EncoderMethod::ID_BCJ2, "BCJ2"),
    (EncoderMethod::ID_BCJ_ARM, "ARM"),
    (EncoderMethod::ID_BCJ_ARM64, "ARM64"),
    (EncoderMethod::ID_BCJ_ARM_THUMB, "ARMT"),
    (EncoderMethod::ID_BCJ_PPC, "PPC"),
    (EncoderMethod::ID_BCJ_IA64, "IA64"),
    (EncoderMethod::ID_BCJ_SPARC, "SPARC"),
    (EncoderMethod::ID_BCJ_RISCV, "RISCV"),
    (EncoderMethod::ID_DELTA, "Delta"),
    (EncoderMethod::ID_AES256_SHA256, "AES"),
];

fn name(method: &[u8]) -> Option<&'static str> {
    READABLE.iter().find(|(id, _)| *id == method).map(|(_, name)| *name)
}

/// The first volume of a split archive, or a download that broke off: its list of files is further on.
fn is_cut(source: &mut BufReader<File>) -> std::io::Result<bool> {
    let mut head = [0; 32];
    source.seek(SeekFrom::Start(0))?;
    source.read_exact(&mut head)?;
    let length = source.get_ref().metadata()?.len();
    source.seek(SeekFrom::Start(0))?;
    let number = |at: usize| u64::from_le_bytes(head[at..at + 8].try_into().unwrap());
    Ok(number(12).saturating_add(number(20)).saturating_add(32) > length)
}

fn open(source: &mut BufReader<File>, password: &str) -> Result<Archive, Fail> {
    // Said before any word about the password: with one, whatever goes wrong looks like a wrong one.
    if is_cut(source)? {
        return Err(Fail::Foreign("cut short".into()));
    }
    let limit = memory_limit_kb();
    let archive = match ArchiveReader::new_with_memory_limit(source, Password::from(password), limit) {
        Ok(reader) => reader.archive().clone(),
        Err(Error::PasswordRequired | Error::MaybeBadPassword(_)) => return Err(Fail::Password),
        // A wrong password turns the encrypted list of files into noise, and noise fails in many ways.
        Err(_) if !password.is_empty() => return Err(Fail::Password),
        Err(Error::UnsupportedCompressionMethod(name)) => return Err(Fail::Foreign(name)),
        Err(Error::Unsupported(what)) => return Err(Fail::Foreign(what.into_owned())),
        Err(error) => return Err(Fail::Broken(text(&error))),
    };
    let foreign = archive.blocks.iter().flat_map(|block| &block.coders).find(|coder| name(coder.encoder_method_id()).is_none());
    match foreign {
        Some(coder) => Err(Fail::Foreign(format!("method {:X?}", coder.encoder_method_id()))),
        None => Ok(archive),
    }
}

fn text(error: &Error) -> String {
    match error {
        Error::ChecksumVerificationFailed | Error::NextHeaderCrcMismatch => "checksum mismatch".into(),
        Error::Io(error, _) | Error::MaybeBadPassword(error) => error.to_string(),
        Error::Other(what) => what.to_string(),
        Error::MaxMemLimited { actaul_kb, .. } => format!("needs {} MB of memory", actaul_kb / 1024),
        other => format!("{other:?}"),
    }
}

fn kind(entry: &ArchiveEntry) -> Kind {
    let attributes = entry.windows_attributes();
    let unix_link = attributes & 0x8000 != 0 && attributes >> 16 & 0o170000 == 0o120000;
    let windows_link = attributes & 0x8000 == 0 && attributes & 0x400 != 0;
    if unix_link || windows_link {
        Kind::Link
    } else if entry.is_directory() {
        Kind::Folder
    } else {
        Kind::File
    }
}

fn modified(entry: &ArchiveEntry) -> Option<i64> {
    let ticks = u64::from(entry.last_modified_date());
    (ticks != 0).then(|| ticks as i64 / 10_000_000 - u64::from(NtTime::UNIX_EPOCH) as i64 / 10_000_000)
}

pub fn list(file: File, password: &str) -> Result<bool, Fail> {
    let archive = open(&mut BufReader::new(file), password)?;
    let methods: Vec<String> = archive.blocks.iter().map(|block| {
        block.coders.iter().rev().filter_map(|coder| name(coder.encoder_method_id())).collect::<Vec<_>>().join(" ")
    }).collect();
    let mut together = vec![0; methods.len()];
    archive.stream_map.file_block_index.iter().flatten().for_each(|&block| together[block] += 1);
    for (index, entry) in archive.files.iter().enumerate().filter(|(_, entry)| !entry.is_anti_item()) {
        let block = archive.stream_map.file_block_index[index];
        Listed {
            index,
            kind: kind(entry),
            size: entry.size(),
            packed: block.filter(|&block| together[block] == 1).map(|_| entry.compressed_size),
            modified: modified(entry),
            encrypted: archive.is_file_encrypted(index),
            crc: entry.has_crc.then_some(entry.crc as u32),
            method: block.map_or("", |block| &methods[block]),
            name: Name::Declared(entry.name()),
        }
        .print();
    }
    Ok(true)
}

/// Blocks that may fail before the password counts as wrong.
const TRIES: usize = 8;

pub fn extract(file: File, password: &str, out: &mut Out) -> Result<(), Fail> {
    let mut source = BufReader::with_capacity(256 * 1024, file);
    let archive = open(&mut source, password)?;
    let wanted: Vec<usize> = (0..archive.files.len()).filter(|&i| out.wants(i)).collect();
    if password.is_empty() && wanted.iter().any(|&i| archive.is_file_encrypted(i)) {
        return Err(Fail::Password);
    }
    out.progress.total = wanted.iter().map(|&i| archive.files[i].size()).sum();

    // Folders and empty files have no data and belong to no block. They wait until the password proves right.
    let mut plain = Vec::new();
    let mut blocks: Vec<Vec<usize>> = vec![Vec::new(); archive.blocks.len()];
    for index in wanted {
        let entry = &archive.files[index];
        match (kind(entry), archive.stream_map.file_block_index[index]) {
            (Kind::File, Some(block)) => blocks[block].push(index),
            _ => plain.push(index),
        }
    }

    let key = Password::from(password);
    // A list of files that only opens with the password has proved it already.
    let mut key_works = !password.is_empty() && matches!(open(&mut source, ""), Err(Fail::Password));
    source.seek(SeekFrom::Start(0))?;
    let mut failed = 0;
    // The blocks with something to write, and how far into each one it is.
    let reach: Vec<(usize, u64)> = blocks.iter().enumerate().filter_map(|(block, wanted)| {
        let first = archive.stream_map.block_first_file_index[block];
        let files = (first..=*wanted.last()?).filter(|&i| archive.stream_map.file_block_index[i] == Some(block));
        Some((block, files.map(|i| archive.files[i].size()).sum()))
    }).collect();
    let shared = source.get_ref().try_clone()?;
    let budget = (memory_limit_kb() as u64 * 1024 / 2).min(1 << 30);
    std::thread::scope(|scope| {
        let mut ahead = Ahead::new(scope, &shared, &archive, &reach, budget);
        for (block, wanted) in blocks.iter().enumerate() {
            let Some(&last) = wanted.last() else { continue };
            let mut stop = None;
            let mut each = |current: usize, entry: &ArchiveEntry, data: &mut dyn Read| {
                if out.wants(current) {
                    match out.file(current, modified(entry), data) {
                        Ok(_) => key_works = true,
                        Err(Miss::Read(error)) => return Err(Error::Io(error, "".into())),
                        Err(Miss::Stop(fail)) => {
                            stop = Some(fail);
                            return Ok(false);
                        }
                    }
                }
                Ok(current < last)
            };
            let fast = ahead.has(block).then(|| ahead.for_each_entry(&archive, block, last, &mut each));
            let result = match fast {
                Some(Ok(())) => Ok(()),
                // What is already out is not wanted any more. Near the damage the decoder that goes file by file
                // gets a little further, so it has the last word, and the time is only lost on a bad archive.
                _ => {
                    let mut index = archive.stream_map.block_first_file_index[block];
                    let decoder = BlockDecoder::new(1, block, &archive, &key, &mut source);
                    decoder.for_each_entries(&mut |entry, data| {
                        index += 1;
                        each(index - 1, entry, data)
                    }).map(drop)
                }
            };
            if let Some(fail) = stop {
                return Err(fail);
            }
            if let Err(error) = result {
                // The rest of a block cannot be decoded without the part that is broken.
                // One damaged block is no proof of a wrong password, but each try costs a while.
                if !key_works && archive.is_file_encrypted(last) && !matches!(error, Error::MaxMemLimited { .. }) {
                    failed += 1;
                    if failed == TRIES {
                        return Err(Fail::Password);
                    }
                }
                for &index in wanted {
                    if out.wants(index) {
                        out.problem(index, &text(&error));
                    }
                }
            }
        }
        Ok(())
    })?;

    if failed > 0 && !key_works {
        return Err(Fail::Password);
    }

    for index in plain {
        let entry = &archive.files[index];
        match kind(entry) {
            Kind::Link => out.link(index),
            Kind::Folder => out.folder(index, modified(entry))?,
            Kind::File => match out.file(index, modified(entry), &mut std::io::empty()) {
                Ok(_) => {}
                Err(Miss::Read(error)) => out.problem(index, &error.to_string()),
                Err(Miss::Stop(fail)) => return Err(fail),
            },
        }
    }
    Ok(())
}
