//! LZMA2 on several cores. 7-Zip with more than two threads, and this program, cut an LZMA2 stream
//! into units that start with an empty dictionary, and separate blocks are independent anyway. Each
//! unit is decoded by a thread of its own; the files are still written one after another, in order.
//! Anything else (one unit, a unit too big for the memory, filters, encryption) is left to the
//! decoder that reads a block from end to end.

use lzma_rust2::Lzma2Reader;
use sevenz_rust2::{Archive, ArchiveEntry, EncoderMethod, Error};
use std::collections::VecDeque;
use std::fs::File;
use std::io::{self, BufReader, ErrorKind, Read};
use std::os::unix::fs::FileExt;
use std::sync::mpsc::{self, Receiver, Sender};
use std::thread::{self, Scope};

/// What a thread hands over at a time.
const PIECE: usize = 1 << 20;
/// The decoder's buffers besides the dictionary, and the input it reads ahead.
const BUFFERS: u64 = 256 << 10;
const THREADS: usize = 8;
/// What the decoder is asked for at once. On damaged data it loses all that the failing call had
/// already got, so asking for a lot would lose good files before the damage.
const STEP: usize = 4 << 10;

/// What is done with each file of a block; false ends the block.
pub type Each<'a> = dyn FnMut(usize, &ArchiveEntry, &mut dyn Read) -> Result<bool, Error> + 'a;

pub struct Unit {
    at: u64,
    packed: u64,
    unpacked: u64,
    dictionary: u32,
}

impl Unit {
    /// The most a unit holds: all it decodes, should the writing fall behind, and its dictionary.
    fn memory(&self) -> u64 {
        self.unpacked.saturating_add(u64::from(self.dictionary) + PIECE as u64 + BUFFERS)
    }
}

/// The units of a block that is nothing but LZMA2, as far as `needed` bytes of it reach. The headers
/// of the chunks tell where they are; whatever is odd about them is left to the other decoder to report.
fn units(file: &File, archive: &Archive, block: usize, needed: u64) -> Option<Vec<Unit>> {
    let folder = &archive.blocks[block];
    let [coder] = &folder.coders[..] else { return None };
    if coder.encoder_method_id() != EncoderMethod::ID_LZMA2 {
        return None;
    }
    let dictionary = match *coder.properties().first()? {
        bits @ 0..40 => (2 | u32::from(bits & 1)) << (bits / 2 + 11),
        40 => u32::MAX,
        _ => return None,
    };
    let stream = archive.stream_map.block_first_pack_stream_index()[block];
    let mut at = 32u64.checked_add(archive.pack_pos())?.checked_add(*archive.stream_map.pack_stream_offsets().get(stream)?)?;
    let end = at.checked_add(*archive.pack_sizes().get(stream)?)?;
    let mut units: Vec<Unit> = Vec::new();
    let mut total = 0;
    while total < needed {
        let mut head = [0; 5];
        if at >= end {
            return None;
        }
        file.read_exact_at(&mut head[..1], at).ok()?;
        let control = head[0];
        let (header, unpacked, packed) = match control {
            1 | 2 => {
                file.read_exact_at(&mut head[..2], at + 1).ok()?;
                let size = u64::from(u16::from_be_bytes([head[0], head[1]])) + 1;
                (3, size, size)
            }
            0x80.. => {
                file.read_exact_at(&mut head[..4], at + 1).ok()?;
                let low = u64::from(u16::from_be_bytes([head[0], head[1]]));
                let packed = u64::from(u16::from_be_bytes([head[2], head[3]])) + 1;
                (if control >= 0xC0 { 6 } else { 5 }, (u64::from(control & 0x1F) << 16) + low + 1, packed)
            }
            // The stream ends before the block does.
            _ => return None,
        };
        if control == 1 || control >= 0xE0 {
            units.push(Unit { at, packed: 0, unpacked: 0, dictionary: 0 });
        }
        let unit = units.last_mut()?;
        unit.packed += header + packed;
        unit.unpacked += unpacked;
        unit.dictionary = u64::from(dictionary).min(unit.unpacked) as u32;
        at += header + packed;
        total += unpacked;
        if at > end {
            return None;
        }
    }
    (total <= folder.get_unpack_size()).then_some(units)
}

/// Reads one stretch of the archive; threads share the open file this way.
struct Stretch<'a> {
    file: &'a File,
    at: u64,
    left: u64,
}

impl Read for Stretch<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let room = buffer.len().min(usize::try_from(self.left).unwrap_or(usize::MAX));
        let count = self.file.read_at(&mut buffer[..room], self.at)?;
        self.at += count as u64;
        self.left -= count as u64;
        Ok(count)
    }
}

/// Runs until the unit is decoded, or nobody waits for it any more.
fn decode(file: &File, unit: Unit, send: Sender<io::Result<Vec<u8>>>) {
    let input = BufReader::with_capacity(64 << 10, Stretch { file, at: unit.at, left: unit.packed });
    // The end of a stream, which only the last unit of a block has of its own.
    let mut decoder = Lzma2Reader::new(input.chain(&[0][..]), unit.dictionary, None);
    let mut left = unit.unpacked;
    while left > 0 {
        let mut piece = vec![0; left.min(PIECE as u64) as usize];
        let mut filled = 0;
        let mut failed = None;
        while filled < piece.len() && failed.is_none() {
            let end = piece.len().min(filled + STEP);
            match decoder.read(&mut piece[filled..end]) {
                Ok(0) => failed = Some(ErrorKind::UnexpectedEof.into()),
                Ok(count) => filled += count,
                Err(error) if error.kind() == ErrorKind::Interrupted => {}
                Err(error) => failed = Some(error),
            }
        }
        piece.truncate(filled);
        left -= filled as u64;
        if send.send(Ok(piece)).is_err() {
            return;
        }
        if let Some(error) = failed {
            let _ = send.send(Err(error));
            return;
        }
    }
}

struct Job {
    block: usize,
    pieces: Receiver<io::Result<Vec<u8>>>,
    memory: u64,
}

/// Decodes the units of the blocks ahead of the one being written, as many as threads and memory allow.
pub struct Ahead<'scope, 'env> {
    scope: &'scope Scope<'scope, 'env>,
    file: &'env File,
    waiting: VecDeque<(usize, Unit)>,
    running: VecDeque<Job>,
    used: u64,
    budget: u64,
    threads: usize,
}

impl<'scope, 'env> Ahead<'scope, 'env> {
    /// `wanted` is each block and how many bytes from its start are needed, in the order of blocks.
    pub fn new(scope: &'scope Scope<'scope, 'env>, file: &'env File, archive: &Archive, wanted: &[(usize, u64)], budget: u64) -> Self {
        let threads = thread::available_parallelism().map_or(1, usize::from).min(THREADS);
        let mut waiting = VecDeque::new();
        if threads > 1 {
            for &(block, needed) in wanted {
                let found = units(file, archive, block, needed).filter(|units| units.iter().all(|unit| unit.memory() <= budget));
                waiting.extend(found.into_iter().flatten().map(|unit| (block, unit)));
            }
        }
        // One unit gains nothing from a thread.
        if waiting.len() < 2 {
            waiting.clear();
        }
        Self { scope, file, waiting, running: VecDeque::new(), used: 0, budget, threads }
    }

    fn start(&mut self) {
        while self.running.len() < self.threads && self.waiting.front().is_some_and(|(_, unit)| self.used + unit.memory() <= self.budget) {
            let Some((block, unit)) = self.waiting.pop_front() else { return };
            let memory = unit.memory();
            let (send, pieces) = mpsc::channel();
            let file = self.file;
            self.scope.spawn(move || decode(file, unit, send));
            self.used += memory;
            self.running.push_back(Job { block, pieces, memory });
        }
    }

    fn next(&mut self) {
        if let Some(job) = self.running.pop_front() {
            self.used -= job.memory;
        }
        self.start();
    }

    /// Whether this block is decoded here.
    pub fn has(&mut self, block: usize) -> bool {
        self.start();
        self.running.front().is_some_and(|job| job.block == block)
    }

    /// Calls `each` for every file of a block up to `last`, as `BlockDecoder::for_each_entries` does.
    pub fn for_each_entry(
        &mut self,
        archive: &Archive,
        block: usize,
        last: usize,
        each: &mut Each<'_>,
    ) -> Result<(), Error> {
        let mut data = Blocks { ahead: self, block, piece: Vec::new(), at: 0 };
        let first = archive.stream_map.block_first_file_index[block];
        let mut result = Ok(());
        for index in first..=last {
            let entry = &archive.files[index];
            if !entry.has_stream || archive.stream_map.file_block_index[index] != Some(block) {
                continue;
            }
            let mut file = Checked { data: &mut data, left: entry.size, crc: entry.has_crc.then(|| (crc32fast::Hasher::new(), entry.crc)) };
            result = match each(index, entry, &mut file) {
                // What was not read still has to be passed by, and checked.
                Ok(true) => io::copy(&mut file, &mut io::sink()).map(drop).map_err(|error| Error::Io(error, "".into())),
                Ok(false) => break,
                Err(error) => Err(error),
            };
            if result.is_err() {
                break;
            }
        }
        // Whatever is left of the block is of no use: its threads stop at their next piece.
        self.waiting.retain(|&(waiting, _)| waiting != block);
        while self.running.front().is_some_and(|job| job.block == block) {
            self.next();
        }
        result
    }
}

/// The decoded bytes of one block.
struct Blocks<'a, 'scope, 'env> {
    ahead: &'a mut Ahead<'scope, 'env>,
    block: usize,
    piece: Vec<u8>,
    at: usize,
}

impl Read for Blocks<'_, '_, '_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        while self.at == self.piece.len() {
            let Some(job) = self.ahead.running.front().filter(|job| job.block == self.block) else { return Ok(0) };
            match job.pieces.recv() {
                Ok(piece) => (self.piece, self.at) = (piece?, 0),
                Err(_) => self.ahead.next(),
            }
        }
        let count = buffer.len().min(self.piece.len() - self.at);
        buffer[..count].copy_from_slice(&self.piece[self.at..self.at + count]);
        self.at += count;
        Ok(count)
    }
}

/// One file out of a block, with its checksum.
struct Checked<'a> {
    data: &'a mut dyn Read,
    left: u64,
    crc: Option<(crc32fast::Hasher, u64)>,
}

impl Read for Checked<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let room = buffer.len().min(usize::try_from(self.left).unwrap_or(usize::MAX));
        if room == 0 {
            return Ok(0);
        }
        let count = self.data.read(&mut buffer[..room])?;
        if count == 0 {
            return Err(ErrorKind::UnexpectedEof.into());
        }
        self.left -= count as u64;
        if let Some((hasher, _)) = &mut self.crc {
            hasher.update(&buffer[..count]);
        }
        if self.left == 0
            && let Some((hasher, expected)) = self.crc.take()
            && u64::from(hasher.finalize()) != expected
        {
            return Err(io::Error::other("checksum mismatch"));
        }
        Ok(count)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::out::Out;
    use sevenz_rust2::encoder_options::Lzma2Options;
    use sevenz_rust2::{ArchiveWriter, Password, SourceReader};
    use std::io::Cursor;
    use std::path::{Path, PathBuf};

    /// Two blocks of three files, each block in several units.
    fn sample(folder: &Path) -> (PathBuf, Vec<Vec<u8>>) {
        let mut seed = 1u32;
        let data: Vec<Vec<u8>> = (0..6)
            .map(|_| {
                (0..3 << 20)
                    .map(|_| {
                        seed = seed.wrapping_mul(1103515245).wrapping_add(12345);
                        b'a' + (seed >> 28) as u8
                    })
                    .collect()
            })
            .collect();
        let path = folder.join("sample.7z");
        let mut writer = ArchiveWriter::new(File::create(&path).unwrap()).unwrap();
        let mut options = Lzma2Options::from_level_mt(1, 2, 1 << 20);
        options.set_dictionary_size(1 << 20);
        writer.set_content_methods(vec![options.into()]);
        for (block, files) in data.chunks(3).enumerate() {
            let entries = (0..3).map(|file| ArchiveEntry::new_file(&format!("{}", block * 3 + file))).collect();
            let readers: Vec<_> = files.iter().map(|data| SourceReader::new(Cursor::new(data.clone()))).collect();
            writer.push_archive_entries(entries, readers).unwrap();
        }
        writer.finish().unwrap();
        (path, data)
    }

    fn temporary(name: &str) -> PathBuf {
        let folder = std::env::temp_dir().join(format!("parallel-{name}-{}", std::process::id()));
        std::fs::create_dir(&folder).unwrap();
        folder
    }

    fn extract(archive: &Path, target: &Path, wanted: &[usize]) -> bool {
        let mut out = Out::new(Some(target), wanted.iter().map(|&i| (i, i.to_string())).collect()).ok().unwrap();
        assert!(crate::sevenz::extract(File::open(archive).unwrap(), "", &mut out).is_ok());
        assert_eq!(out.left(), 0);
        out.whole
    }

    fn found(archive: &Path) -> Vec<Vec<Unit>> {
        let file = File::open(archive).unwrap();
        let read = Archive::read(&mut File::open(archive).unwrap(), &Password::empty()).unwrap();
        (0..read.blocks.len()).map(|block| units(&file, &read, block, read.blocks[block].get_unpack_size()).unwrap()).collect()
    }

    #[test]
    fn units_come_out_in_order() {
        let folder = temporary("order");
        let (archive, data) = sample(&folder);
        assert!(found(&archive).iter().all(|units| units.len() > 3));
        assert!(extract(&archive, &folder.join("all"), &[0, 1, 2, 3, 4, 5]));
        for (index, data) in data.iter().enumerate() {
            assert!(std::fs::read(folder.join("all").join(index.to_string())).unwrap() == *data, "{index}");
        }
        // The files before and after the one asked for are left alone.
        assert!(extract(&archive, &folder.join("one"), &[4]));
        assert!(std::fs::read(folder.join("one/4")).unwrap() == data[4]);
        assert_eq!(std::fs::read_dir(folder.join("one")).unwrap().count(), 1);
        std::fs::remove_dir_all(folder).unwrap();
    }

    #[test]
    fn damage_stays_in_its_block() {
        let folder = temporary("damage");
        let (archive, data) = sample(&folder);
        // The middle of the second file of the first block.
        let unit = &found(&archive)[0];
        let at = (unit[unit.len() / 2].at + unit[unit.len() / 2].packed / 2) as usize;
        let mut bytes = std::fs::read(&archive).unwrap();
        bytes[at..at + 64].iter_mut().for_each(|byte| *byte ^= 0x5A);
        std::fs::write(&archive, bytes).unwrap();
        assert!(!extract(&archive, &folder.join("out"), &[0, 1, 2, 3, 4, 5]));
        for index in [0, 3, 4, 5] {
            assert!(std::fs::read(folder.join("out").join(index.to_string())).unwrap() == data[index], "{index}");
        }
        for index in [1, 2] {
            assert!(!folder.join("out").join(index.to_string()).exists(), "{index}");
        }
        std::fs::remove_dir_all(folder).unwrap();
    }
}
