//! Recovery data in the PAR2 2.0 format, so that other programs can use it too. The protected files
//! are cut into slices of one size, and each recovery slice is a different sum of all of them in
//! GF(2^16): as many lost slices can be worked out as there are recovery slices left.

mod galois;
mod packets;
mod scan;

use crate::proto::{self, Fail, Progress, available_memory_kb};
use md5::{Digest, Md5};
use packets::{CHECKSUMS, CREATOR, DESCRIPTION, HEADER, Hash, MAIN, RECOVERY, SLICES, Set, folder_of, md5, packet, plain};
pub use scan::read_padded;
use scan::{At, Wanted};
use std::collections::HashMap;
use std::ffi::OsStr;
use std::fs::{self, File, OpenOptions};
use std::io::{self, ErrorKind};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::FileExt;
use std::path::{Path, PathBuf};
use std::sync::mpsc;

/// What is aimed at: fine enough for scattered damage, coarse enough to work out quickly.
const AIM: u64 = 2000;
const SMALLEST: u64 = 1024;
const MARKED_16K: u64 = 16 << 10;
/// How much of the input is gathered before the threads go at it.
const GATHERED: u64 = 64 << 20;

fn memory() -> u64 {
    available_memory_kb().map_or(2 << 30, |kb| kb as u64 * 1024) / 2
}

/// Progress of work that is not simply reading the files once, told in bytes of the files.
struct Meter {
    progress: Progress,
    shown: u64,
    work: u64,
    done: u64,
}

impl Meter {
    fn new(bytes: u64, work: u64) -> Self {
        Self { progress: Progress::new(bytes), shown: 0, work: work.max(1), done: 0 }
    }

    fn add(&mut self, work: u64) {
        self.done = self.done.saturating_add(work).min(self.work);
        let shown = (u128::from(self.done) * u128::from(self.progress.total) / u128::from(self.work)) as u64;
        if shown > self.shown {
            self.progress.add(shown - self.shown);
            self.shown = shown;
        }
    }

    fn end(&mut self) {
        self.add(self.work);
    }
}

// ---- protect ----

struct Source {
    file: File,
    name: Vec<u8>,
    length: u64,
    id: Hash,
    md5: Hash,
    md5_16k: Hash,
    /// MD5 and CRC32 of each slice, as they go into the packet.
    sums: Vec<u8>,
}

fn slice_size(lengths: &[u64]) -> Result<u64, Fail> {
    let total: u64 = lengths.iter().sum();
    let mut slice = total.div_ceil(AIM).max(SMALLEST).next_multiple_of(4);
    // Every file begins a slice of its own, so many files make more slices.
    while lengths.iter().map(|length| length.div_ceil(slice)).sum::<u64>() > SLICES {
        if slice > total {
            return Err(Fail::Broken("too many files".into()));
        }
        slice *= 2;
    }
    Ok(slice)
}

/// The sum of the whole file and of each slice, the two on a core each.
fn hash_file(source: &mut Source, slice: u64, meter: &mut Meter) -> Result<(), Fail> {
    let (send, receive) = mpsc::sync_channel::<Vec<u8>>(4);
    let file = &source.file;
    let length = source.length;
    let mut sums = Vec::new();
    let (md5, md5_16k) = std::thread::scope(|scope| {
        let whole = scope.spawn(move || {
            let (mut whole, mut head) = (Md5::new(), Md5::new());
            let mut left = MARKED_16K;
            for piece in receive {
                whole.update(&piece);
                let count = piece.len().min(left as usize);
                head.update(&piece[..count]);
                left -= count as u64;
            }
            (Hash::from(whole.finalize()), Hash::from(head.finalize()))
        });
        let (mut hasher, mut crc) = (Md5::new(), crc32fast::Hasher::new());
        let mut at = 0;
        let mut in_slice = 0;
        while at < length {
            let mut piece = vec![0; (length - at).min(1 << 20) as usize];
            file.read_exact_at(&mut piece, at)?;
            at += piece.len() as u64;
            let mut rest = &piece[..];
            while !rest.is_empty() {
                let (now, later) = rest.split_at(rest.len().min((slice - in_slice) as usize));
                hasher.update(now);
                crc.update(now);
                in_slice += now.len() as u64;
                rest = later;
                if in_slice == slice || (rest.is_empty() && at == length) {
                    // The last slice counts as if zeros filled it up.
                    let mut missing = slice - in_slice;
                    while missing > 0 {
                        let zeros = [0; 4096];
                        let count = missing.min(4096) as usize;
                        hasher.update(&zeros[..count]);
                        crc.update(&zeros[..count]);
                        missing -= count as u64;
                    }
                    sums.extend_from_slice(&hasher.finalize_reset());
                    sums.extend_from_slice(&std::mem::take(&mut crc).finalize().to_le_bytes());
                    in_slice = 0;
                }
            }
            meter.add(piece.len() as u64);
            send.send(piece).map_err(|_| io::Error::other("hashing stopped"))?;
        }
        drop(send);
        Ok::<_, io::Error>(whole.join().expect("hashing"))
    })?;
    (source.md5, source.md5_16k, source.sums) = (md5, md5_16k, sums);
    Ok(())
}

pub fn protect(target: &Path, percent: &str, names: &[String]) -> Result<(), Fail> {
    let percent: u64 = percent.parse().ok().filter(|p| (1..=100).contains(p)).ok_or(Fail::Broken("bad percent".into()))?;
    protect_within(target, percent, names, memory())
}

fn protect_within(target: &Path, percent: u64, names: &[String], budget: u64) -> Result<(), Fail> {
    let mut sources = Vec::new();
    let mut folder: Option<PathBuf> = None;
    let target_meta = fs::metadata(target).ok();
    for path in names.iter().filter(|name| !name.is_empty()).map(Path::new) {
        let about = |error: io::Error| Fail::Broken(format!("{}: {error}", path.display()));
        let meta = fs::symlink_metadata(path).map_err(about)?;
        if !meta.is_file() {
            return Err(Fail::Broken(format!("{}: not a file", path.display())));
        }
        if target_meta.as_ref().is_some_and(|other| same_file(other, &meta)) {
            return Err(Fail::Broken("a file cannot protect itself".into()));
        }
        let parent = fs::canonicalize(folder_of(path)).map_err(about)?;
        if folder.get_or_insert_with(|| parent.clone()) != &parent {
            return Err(Fail::Broken("the files must be in one folder".into()));
        }
        let name = path.file_name().map(|name| name.as_bytes().to_vec()).unwrap_or_default();
        if !plain(&name) {
            return Err(Fail::Broken(format!("{}: a name that cannot be kept", path.display())));
        }
        if sources.iter().any(|other: &Source| other.name == name) {
            continue;
        }
        let file = File::open(path).map_err(about)?;
        sources.push(Source { file, name, length: meta.len(), id: [0; 16], md5: [0; 16], md5_16k: [0; 16], sums: Vec::new() });
    }
    if sources.is_empty() {
        return Err(Fail::Broken("nothing to protect".into()));
    }

    let lengths: Vec<u64> = sources.iter().map(|source| source.length).collect();
    let slice = slice_size(&lengths)?;
    let slices: u64 = lengths.iter().map(|length| length.div_ceil(slice)).sum();
    let blocks = (slices * percent).div_ceil(100);
    let total: u64 = lengths.iter().sum();
    // Hashing is cheap next to working out the recovery slices; a unit is a byte multiplied once.
    let mut meter = Meter::new(total, total.saturating_mul(8).saturating_add((slices * slice).saturating_mul(blocks)));
    for source in &mut sources {
        let before = meter.done;
        hash_file(source, slice, &mut meter)?;
        meter.done = before;
        meter.add(source.length * 8);
        source.id = md5(&[&source.md5_16k, &source.length.to_le_bytes(), &source.name]);
    }
    // The order of the set: the identifiers as numbers, the low byte first.
    sources.sort_by_key(|source| u128::from_le_bytes(source.id));

    let mut main = [&slice.to_le_bytes()[..], &(sources.len() as u32).to_le_bytes()].concat();
    sources.iter().for_each(|source| main.extend_from_slice(&source.id));
    let set = md5(&[&main]);
    let mut critical = packet(&set, MAIN, &main);
    for source in &sources {
        let mut body = [&source.id[..], &source.md5, &source.md5_16k, &source.length.to_le_bytes(), &source.name].concat();
        body.resize(body.len().next_multiple_of(4), 0);
        critical.extend_from_slice(&packet(&set, DESCRIPTION, &body));
        critical.extend_from_slice(&packet(&set, CHECKSUMS, &[&source.id[..], &source.sums].concat()));
    }
    let mut creator = b"Larchik".to_vec();
    creator.resize(8, 0);
    critical.extend_from_slice(&packet(&set, CREATOR, &creator));

    // The packets that everything depends on stand at the start, in the middle and at the end.
    let size = HEADER as u64 + 4 + slice;
    let copy = critical.len() as u64;
    let half = blocks / 2;
    let place = |block: u64| copy + block * size + if block >= half { copy } else { 0 };
    let middle = copy + half * size;
    let end = 2 * copy + blocks * size;

    let mut name = OsStr::new(".larchik-").to_os_string();
    name.push(format!("par2-{}.tmp", std::process::id()));
    let temporary = folder_of(target).join(name);
    let _ = fs::remove_file(&temporary);
    let output = OpenOptions::new().write(true).create_new(true).open(&temporary)?;
    let written = (|| -> Result<(), Fail> {
        for at in [0, middle, end] {
            output.write_all_at(&critical, at)?;
        }
        encode(&sources, slice, blocks, &set, &output, &place, budget, &mut meter)?;
        for source in &sources {
            if source.file.metadata()?.len() != source.length {
                return Err(Fail::Broken("a file changed while it was read".into()));
            }
        }
        output.sync_all()?;
        fs::rename(&temporary, target)?;
        Ok(())
    })();
    if written.is_err() {
        let _ = fs::remove_file(&temporary);
    }
    written?;
    meter.end();
    proto::say(format_args!("R\t{slice}\t{slices}\t{blocks}\t{}", end + copy));
    Ok(())
}

fn same_file(a: &fs::Metadata, b: &fs::Metadata) -> bool {
    use std::os::unix::fs::MetadataExt;
    a.dev() == b.dev() && a.ino() == b.ino()
}

/// How much of each slice is worked on at a time, and how many input slices are gathered.
fn portions(slice: u64, held: u64, inputs: u64, budget: u64) -> (u64, usize) {
    let chunk = (budget / (held + 4)).min(slice).max(4) / 4 * 4;
    let batch = (GATHERED.min(budget.saturating_sub(held * chunk)) / chunk).clamp(1, inputs.max(1));
    (chunk, batch as usize)
}

/// Writes the recovery slices. When they do not all fit in memory, each pass does a part of every one.
#[allow(clippy::too_many_arguments)]
fn encode(
    sources: &[Source],
    slice: u64,
    blocks: u64,
    set: &Hash,
    output: &File,
    place: &dyn Fn(u64) -> u64,
    budget: u64,
    meter: &mut Meter,
) -> Result<(), Fail> {
    let inputs: Vec<(usize, u64)> = sources
        .iter()
        .enumerate()
        .flat_map(|(file, source)| (0..source.length.div_ceil(slice)).map(move |number| (file, number * slice)))
        .collect();
    let constants = galois::constants(inputs.len());
    let mut sums: Vec<Md5> = (0..blocks)
        .map(|exponent| {
            let mut sum = Md5::new();
            sum.update(set);
            sum.update(RECOVERY);
            sum.update((exponent as u32).to_le_bytes());
            sum
        })
        .collect();
    let (chunk, batch) = portions(slice, blocks, inputs.len() as u64, budget);
    let mut start = 0;
    while start < slice && blocks > 0 {
        let length = chunk.min(slice - start) as usize;
        let mut outputs = vec![vec![0; length]; blocks as usize];
        let mut gathered = vec![vec![0; length]; batch];
        for (round, part) in inputs.chunks(batch).enumerate() {
            gathered.truncate(part.len());
            for (buffer, &(file, at)) in gathered.iter_mut().zip(part) {
                read_padded(&sources[file].file, at + start, buffer)?;
            }
            let first = round * batch;
            galois::combine(&mut outputs, &gathered, |block, input| galois::power(constants[first + input], block as u32));
            meter.add(blocks * (part.len() * length) as u64);
        }
        for (block, data) in outputs.iter().enumerate() {
            sums[block].update(data);
            output.write_all_at(data, place(block as u64) + HEADER as u64 + 4 + start)?;
        }
        start += length as u64;
    }
    for (exponent, sum) in sums.into_iter().enumerate() {
        let mut head = packets::header(set, RECOVERY, 4 + slice, &sum.finalize().into());
        head.extend_from_slice(&(exponent as u32).to_le_bytes());
        output.write_all_at(&head, place(exponent as u64))?;
    }
    Ok(())
}

// ---- inspect and repair ----

#[derive(Clone, Copy, PartialEq)]
enum State {
    Whole,
    Damaged,
    Missing,
}

struct Survey {
    set: Set,
    /// The protected files as they are now; None where there is none.
    present: Vec<Option<File>>,
    states: Vec<State>,
    /// The first slice of each file, and after the last one the number of all.
    first: Vec<usize>,
    at: Vec<At>,
}

impl Survey {
    fn lost(&self, file: usize) -> usize {
        self.at[self.first[file]..self.first[file + 1]].iter().filter(|&&at| at == At::Nowhere).count()
    }

    fn missing(&self) -> Vec<usize> {
        (0..self.at.len()).filter(|&slice| self.at[slice] == At::Nowhere).collect()
    }

    /// The recovery slices to use for the missing ones and how much of each goes into each of them.
    fn solution(&self, missing: &[usize]) -> Option<(Vec<usize>, Vec<Vec<u16>>)> {
        let constants = galois::constants(self.at.len());
        // Nearly any blocks will do; a few extra are for the rare set that does not.
        for extra in [0, 16] {
            let count = (missing.len() + extra).min(self.set.blocks.len());
            let rows = self.set.blocks[..count]
                .iter()
                .map(|block| missing.iter().map(|&slice| galois::power(constants[slice], block.exponent)).collect())
                .collect();
            if let Some(mix) = galois::solve(rows, missing.len()) {
                return Some(((0..count).collect(), mix));
            }
        }
        None
    }

    fn report(&self, repairable: bool) {
        for (number, file) in self.set.files.iter().enumerate() {
            let state = match self.states[number] {
                State::Whole => 'w',
                State::Damaged => 'd',
                State::Missing => 'm',
            };
            let name = proto::escape(&String::from_utf8_lossy(&file.name));
            proto::say(format_args!("F\t{state}\t{}\t{}\t{name}", self.set.slices(file), self.lost(number)));
        }
        let answer = if repairable { "yes" } else { "no" };
        proto::say(format_args!("R\t{answer}\t{}\t{}", self.missing().len(), self.set.blocks.len()));
    }
}

fn digest(file: &File, length: u64, mut read: impl FnMut(u64)) -> io::Result<Hash> {
    let mut hasher = Md5::new();
    let mut buffer = vec![0; 1 << 20];
    let mut at = 0;
    while at < length {
        let count = buffer.len().min((length - at) as usize);
        file.read_exact_at(&mut buffer[..count], at)?;
        hasher.update(&buffer[..count]);
        at += count as u64;
        read(count as u64);
    }
    Ok(hasher.finalize().into())
}

/// Looks at the protected files beside the .par2. Links and folders of their names do not count.
fn survey(path: &Path) -> Result<Survey, Fail> {
    let set = packets::read(path)?;
    let folder = folder_of(path);
    let slice = set.slice as usize;
    let mut first = vec![0];
    for file in &set.files {
        first.push(first[first.len() - 1] + set.slices(file));
    }
    let mut at = vec![At::Nowhere; first[first.len() - 1]];
    let mut present = Vec::new();
    let mut states = Vec::new();
    let total = set.files.iter().map(|file| file.length).fold(0, u64::saturating_add);
    // Every file is gone through once for its sum, and a damaged one once more to find its slices.
    let mut meter = Meter::new(total, total.saturating_mul(2));
    for (number, file) in set.files.iter().enumerate() {
        let path = folder.join(OsStr::from_bytes(&file.name));
        let found = match fs::symlink_metadata(&path) {
            Ok(meta) if meta.is_file() => Some((File::open(&path)?, meta.len())),
            Ok(_) => None,
            Err(error) if error.kind() == ErrorKind::NotFound => None,
            Err(error) => return Err(Fail::Broken(format!("{}: {error}", path.display()))),
        };
        let mut state = State::Missing;
        if let Some((open, length)) = &found {
            state = State::Damaged;
            if *length == file.length && digest(open, file.length, |count| meter.add(count))? == file.md5 {
                state = State::Whole;
                for (index, place) in at[first[number]..first[number + 1]].iter_mut().enumerate() {
                    *place = At::File(number, index as u64 * set.slice);
                }
            }
        }
        present.push(found.map(|(file, _)| file));
        states.push(state);
    }

    // Slices of zeros need no looking for, and the others are first looked for where they belong.
    let mut sums: HashMap<u32, Vec<(Hash, usize)>> = HashMap::new();
    if states.iter().any(|&state| state != State::Whole) {
        let zeros = vec![0; slice];
        let zeros = (md5(&[&zeros]), crc32fast::hash(&zeros));
        let mut buffer = vec![0; slice];
        for (number, file) in set.files.iter().enumerate() {
            for (index, &(hash, crc)) in file.sums.iter().flatten().enumerate() {
                let global = first[number] + index;
                sums.entry(crc).or_default().push((hash, global));
                if at[global] != At::Nowhere {
                    continue;
                }
                if (hash, crc) == zeros {
                    at[global] = At::Zeros;
                } else if let Some(open) = &present[number] {
                    let start = index as u64 * set.slice;
                    let valid = (file.length - start).min(set.slice) as usize;
                    buffer.fill(0);
                    read_padded(open, start, &mut buffer[..valid])?;
                    if crc32fast::hash(&buffer) == crc && md5(&[&buffer]) == hash {
                        at[global] = At::File(number, start);
                    }
                }
            }
        }
    }
    // The rest may have moved: every damaged file is read through.
    if at.contains(&At::Nowhere) && !sums.is_empty() {
        let wanted = Wanted::new(slice, &sums);
        for (number, open) in present.iter().enumerate() {
            if let Some(open) = open
                && states[number] == State::Damaged
                && at.contains(&At::Nowhere)
            {
                let mut seen = 0;
                wanted.scan(open, number, &mut at, |place| {
                    meter.add(place - seen);
                    seen = place;
                })?;
            }
        }
        // A short last slice counts with zeros after it, which the scan does not see when other
        // bytes follow. It is also looked for right after the slice before it.
        let mut buffer = vec![0; slice];
        for (number, file) in set.files.iter().enumerate() {
            let (Some(sums), Some(last)) = (&file.sums, set.slices(file).checked_sub(1)) else { continue };
            let global = first[number] + last;
            let valid = (file.length - last as u64 * set.slice) as usize;
            if valid < slice
                && last > 0
                && at[global] == At::Nowhere
                && let At::File(other, place) = at[global - 1]
                && let Some(open) = &present[other]
            {
                buffer.fill(0);
                read_padded(open, place + set.slice, &mut buffer[..valid])?;
                if md5(&[&buffer]) == sums[last].0 {
                    at[global] = At::File(other, place + set.slice);
                }
            }
        }
    }
    meter.end();
    Ok(Survey { set, present, states, first, at })
}

/// True when nothing is wrong.
pub fn inspect(path: &Path) -> Result<bool, Fail> {
    let survey = survey(path)?;
    let missing = survey.missing();
    survey.report(missing.is_empty() || survey.solution(&missing).is_some());
    Ok(survey.states.iter().all(|&state| state == State::Whole))
}

/// A file being rebuilt, removed again unless it came out right.
struct Rebuilt {
    number: usize,
    file: File,
    temporary: PathBuf,
}

impl Drop for Rebuilt {
    fn drop(&mut self) {
        // Renamed by then if all went well.
        let _ = fs::remove_file(&self.temporary);
    }
}

/// Writes the damaged and missing files into `target`. False when not all of them could be.
pub fn repair(path: &Path, target: &Path) -> Result<bool, Fail> {
    repair_within(path, target, memory())
}

fn repair_within(path: &Path, target: &Path, budget: u64) -> Result<bool, Fail> {
    let survey = survey(path)?;
    let missing = survey.missing();
    let solution = if missing.is_empty() { Some(Default::default()) } else { survey.solution(&missing) };
    survey.report(solution.is_some());
    let broken: Vec<usize> = (0..survey.set.files.len()).filter(|&file| survey.states[file] != State::Whole).collect();
    if broken.is_empty() {
        return Ok(true);
    }
    fs::create_dir_all(target)?;
    // Writing beside the protected files would replace the damaged originals.
    if fs::canonicalize(target)? == fs::canonicalize(folder_of(path))? {
        return Err(Fail::Broken("choose another folder: the originals stay as they are".into()));
    }
    for &number in &broken {
        let name = OsStr::from_bytes(&survey.set.files[number].name);
        if fs::symlink_metadata(target.join(name)).is_ok() {
            return Err(Fail::Broken(format!("{}: already in the folder", name.to_string_lossy())));
        }
    }
    let solved = solution.is_some();
    if !solved {
        proto::problem("not enough recovery data");
    }

    let mut rebuilt = Vec::new();
    for &number in &broken {
        // Without the recovery slices only the files that need none come back.
        if !solved && survey.lost(number) > 0 {
            continue;
        }
        let temporary = target.join(format!(".larchik-repair-{}-{number}.tmp", std::process::id()));
        let file = OpenOptions::new().read(true).write(true).create_new(true).open(&temporary)?;
        rebuilt.push(Rebuilt { number, file, temporary });
        rebuilt.last().unwrap().file.set_len(survey.set.files[number].length)?;
    }
    rebuild(&survey, &missing, &solution.unwrap_or_default(), &rebuilt, budget)?;

    let mut restored = 0;
    for file in &rebuilt {
        let protected = &survey.set.files[file.number];
        let name = OsStr::from_bytes(&protected.name);
        if digest(&file.file, protected.length, |_| {})? != protected.md5 {
            proto::problem(&format!("{}: the result does not match", name.to_string_lossy()));
            continue;
        }
        file.file.sync_all()?;
        fs::rename(&file.temporary, target.join(name))?;
        proto::say(format_args!("W\t{}", proto::escape(&name.to_string_lossy())));
        restored += 1;
    }
    Ok(restored == broken.len())
}

fn rebuild(
    survey: &Survey,
    missing: &[usize],
    (chosen, mix): &(Vec<usize>, Vec<Vec<u16>>),
    rebuilt: &[Rebuilt],
    budget: u64,
) -> Result<(), Fail> {
    let set = &survey.set;
    // The place of every slice: its file and where in it.
    let places: Vec<(usize, u64)> = (0..set.files.len())
        .flat_map(|file| (0..set.slices(&set.files[file])).map(move |index| (file, index as u64 * set.slice)))
        .collect();
    let valid = |slice: usize| (set.files[places[slice].0].length - places[slice].1).min(set.slice);
    let output = |file: usize| rebuilt.iter().find(|out| out.number == file);
    let read_known = |slice: usize, start: u64, buffer: &mut [u8]| -> io::Result<()> {
        buffer.fill(0);
        if let At::File(file, at) = survey.at[slice] {
            let count = valid(slice).saturating_sub(start).min(buffer.len() as u64) as usize;
            read_padded(survey.present[file].as_ref().expect("scanned"), at + start, &mut buffer[..count])?;
        }
        Ok(())
    };
    let write = |slice: usize, start: u64, data: &[u8]| -> io::Result<()> {
        let (file, at) = places[slice];
        let count = valid(slice).saturating_sub(start).min(data.len() as u64) as usize;
        output(file).map_or(Ok(()), |out| out.file.write_all_at(&data[..count], at + start))
    };

    let known: Vec<usize> = (0..places.len()).filter(|&slice| survey.at[slice] != At::Nowhere).collect();
    let bytes = known.iter().map(|&slice| valid(slice)).sum::<u64>();
    let needed = (missing.len() * chosen.len()) as u64 * set.slice;
    let work = bytes.saturating_add((known.len() + missing.len()) as u64 * set.slice * chosen.len() as u64).saturating_add(needed);
    let mut meter = Meter::new(set.files.iter().map(|file| file.length).sum(), work);

    // What is still there is copied as it is.
    let mut buffer = vec![0; 1 << 20];
    for &slice in known.iter().filter(|&&slice| output(places[slice].0).is_some()) {
        for start in (0..valid(slice)).step_by(buffer.len()) {
            let count = (valid(slice) - start).min(buffer.len() as u64) as usize;
            read_known(slice, start, &mut buffer[..count])?;
            write(slice, start, &buffer[..count])?;
            meter.add(count as u64);
        }
    }
    if chosen.is_empty() || missing.is_empty() {
        meter.end();
        return Ok(());
    }

    let constants = galois::constants(places.len());
    let exponents: Vec<u32> = chosen.iter().map(|&block| set.blocks[block].exponent).collect();
    let (chunk, batch) = portions(set.slice, (chosen.len() + missing.len()) as u64, known.len() as u64, budget);
    let mut start = 0;
    while start < set.slice {
        let length = chunk.min(set.slice - start) as usize;
        // The recovery slices, less all that is known, leave sums of the missing slices alone.
        let mut left = Vec::new();
        for &block in chosen {
            let block = &set.blocks[block];
            let mut data = vec![0; length];
            set.sources[block.file].read_exact_at(&mut data, block.at + start)?;
            left.push(data);
        }
        let mut gathered = vec![vec![0; length]; batch];
        for part in known.chunks(batch) {
            gathered.truncate(part.len());
            for (buffer, &slice) in gathered.iter_mut().zip(part) {
                read_known(slice, start, buffer)?;
            }
            galois::combine(&mut left, &gathered, |row, input| galois::power(constants[part[input]], exponents[row]));
            meter.add((chosen.len() * part.len() * length) as u64);
        }
        drop(gathered);
        let mut outputs = vec![vec![0; length]; missing.len()];
        galois::combine(&mut outputs, &left, |unknown, row| mix[unknown][row]);
        for (data, &slice) in outputs.iter().zip(missing) {
            write(slice, start, data)?;
        }
        meter.add((missing.len() * chosen.len() * length) as u64);
        start += length as u64;
    }
    meter.end();
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn noise(length: usize, seed: u64) -> Vec<u8> {
        let mut state = seed | 1;
        (0..length)
            .map(|_| {
                state ^= state << 13;
                state ^= state >> 7;
                state ^= state << 17;
                (state >> 24) as u8
            })
            .collect()
    }

    #[test]
    fn small_memory_gives_the_same_bytes() {
        let root = std::env::temp_dir().join(format!("recovery-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let data = [noise(700_001, 1), noise(90_000, 2), Vec::new()];
        let names: Vec<String> = data
            .iter()
            .enumerate()
            .map(|(number, data)| {
                let path = root.join(format!("{number}.bin"));
                fs::write(&path, data).unwrap();
                path.to_str().unwrap().to_owned()
            })
            .collect();
        let (one, other) = (root.join("one.par2"), root.join("other.par2"));
        protect_within(&one, 20, &names, 1 << 30).ok().unwrap();
        protect_within(&other, 20, &names, 10_000).ok().unwrap();
        assert!(fs::read(&one).unwrap() == fs::read(&other).unwrap());
        assert!(inspect(&one).ok().unwrap());

        let mut damaged = data[0].clone();
        damaged.splice(100_000..100_000, noise(7, 3));
        damaged[400_000..450_000].fill(9);
        fs::write(&names[0], damaged).unwrap();
        fs::remove_file(&names[2]).unwrap();
        assert!(!inspect(&one).ok().unwrap());
        assert!(repair_within(&one, &root.join("out"), 10_000).ok().unwrap());
        assert!(fs::read(root.join("out/0.bin")).unwrap() == data[0]);
        assert!(fs::read(root.join("out/2.bin")).unwrap().is_empty());
        assert_eq!(fs::read_dir(root.join("out")).unwrap().count(), 2);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn only_plain_names() {
        for name in [&b""[..], b".", b"..", b"../a", b"a/b", b"/a", b"a\\b", b"a\0b"] {
            assert!(!plain(name), "{name:?}");
        }
        assert!(plain(b"..a") && plain("\u{444}.7z.001".as_bytes()));
    }
}
