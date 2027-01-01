//! Finds the slices that are still somewhere in the protected files, also at places bytes were cut
//! from or put into: a rolling CRC32 points at a candidate and its MD5 decides, as par2 programs do.

use super::packets::{Hash, md5};
use std::collections::HashMap;
use std::fs::File;
use std::io;
use std::os::unix::fs::FileExt;

/// Where the bytes of an input slice are.
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum At {
    Nowhere,
    /// All zeros, so nothing has to be read.
    Zeros,
    File(usize, u64),
}

/// Fills the buffer from a place in the file; what is past its end reads as zeros.
pub fn read_padded(file: &File, mut at: u64, mut buffer: &mut [u8]) -> io::Result<()> {
    while !buffer.is_empty() {
        match file.read_at(buffer, at) {
            Ok(0) => break,
            Ok(count) => {
                at += count as u64;
                buffer = &mut buffer[count..];
            }
            Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
            Err(error) => return Err(error),
        }
    }
    buffer.fill(0);
    Ok(())
}

/// What one byte leaves in the sum once the window has moved past it.
struct Rolling {
    step: [u32; 256],
    leaving: [u32; 256],
    /// The sum of a window of zeros: the difference between the plain CRC32 and the usual one.
    zeros: u32,
}

impl Rolling {
    fn new(window: u64) -> Self {
        let step: [u32; 256] = std::array::from_fn(|byte| (0..8).fold(byte as u32, |crc, _| (crc >> 1) ^ (0xEDB8_8320 * (crc & 1))));
        let sum_of_zeros = |length: u64| {
            let mut all = crc32fast::Hasher::new();
            let block = [0; 4096];
            let mut power = crc32fast::Hasher::new_with_initial_len(crc32fast::hash(&block), 4096);
            let mut left = length / 4096;
            // Doubling, as a window can be a gigabyte.
            while left > 0 {
                if left & 1 != 0 {
                    all.combine(&power);
                }
                let again = power.clone();
                power.combine(&again);
                left >>= 1;
            }
            all.update(&block[..(length % 4096) as usize]);
            all
        };
        let tail = sum_of_zeros(window);
        let longer = sum_of_zeros(window + 1).finalize();
        let leaving = std::array::from_fn(|byte| {
            let mut first = crc32fast::Hasher::new();
            first.update(&[byte as u8]);
            first.combine(&tail);
            first.finalize() ^ longer
        });
        Self { step, leaving, zeros: tail.finalize() }
    }

    /// The sum of the window one byte further on.
    fn roll(&self, crc: u32, out: u8, into: u8) -> u32 {
        let raw = crc ^ self.zeros;
        let raw = raw >> 8 ^ self.step[usize::from(raw as u8 ^ into)];
        raw ^ self.leaving[usize::from(out)] ^ self.zeros
    }
}

pub struct Wanted<'a> {
    slice: usize,
    sums: &'a HashMap<u32, Vec<(Hash, usize)>>,
    rolling: Rolling,
}

impl<'a> Wanted<'a> {
    pub fn new(slice: usize, sums: &'a HashMap<u32, Vec<(Hash, usize)>>) -> Self {
        Self { slice, sums, rolling: Rolling::new(slice as u64) }
    }

    /// Reads through the whole file and notes in `at` every slice it comes upon.
    pub fn scan(&self, file: &File, number: usize, at: &mut [At], mut read: impl FnMut(u64)) -> io::Result<()> {
        let length = file.metadata()?.len();
        let window = self.slice;
        let mut buffer = vec![0; window + window.max(1 << 20) + 1];
        // Where in the file the buffer starts, and how far it is filled.
        let (mut base, mut filled) = (0u64, 0usize);
        let mut place = 0u64;
        let mut sum = None;
        // Made-up checksums could ask for an MD5 at every byte; real damage costs little.
        let mut patience = 2 * length + (256 << 20);
        while place < length {
            if place < base || place + window as u64 + 1 > base + filled as u64 {
                let keep = if place >= base && place < base + filled as u64 { (base + filled as u64 - place) as usize } else { 0 };
                if keep > 0 {
                    let from = (place - base) as usize;
                    buffer.copy_within(from..from + keep, 0);
                }
                read_padded(file, place + keep as u64, &mut buffer[keep..])?;
                (base, filled) = (place, buffer.len());
                read(place);
            }
            let start = (place - base) as usize;
            let bytes = &buffer[start..start + window];
            let mut crc = sum.unwrap_or_else(|| crc32fast::hash(bytes));
            if let Some(candidates) = self.sums.get(&crc) {
                let hash = md5(&[bytes]);
                let mut matched = false;
                for &(_, slice) in candidates.iter().filter(|(expected, _)| *expected == hash) {
                    matched = true;
                    if at[slice] == At::Nowhere {
                        at[slice] = At::File(number, place);
                    }
                }
                if matched {
                    place += window as u64;
                    sum = None;
                    continue;
                }
                patience = patience.saturating_sub(window as u64);
                if patience == 0 {
                    break;
                }
            }
            // As far as the buffer and the file go without anything to look at.
            let mut index = start;
            let end = (filled - window - 1).min(start + (length - place - 1).min(usize::MAX as u64 / 2) as usize);
            loop {
                crc = self.rolling.roll(crc, buffer[index], buffer[index + window]);
                index += 1;
                if index > end || self.sums.contains_key(&crc) {
                    break;
                }
            }
            place += (index - start) as u64;
            sum = Some(crc);
        }
        read(length);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_sum_rolls() {
        let data: Vec<u8> = (0..20000u32).map(|i| (i.wrapping_mul(2654435761) >> 11) as u8).collect();
        for window in [4, 100, 4096, 9000] {
            let rolling = Rolling::new(window as u64);
            assert_eq!(rolling.zeros, crc32fast::hash(&vec![0; window]));
            let mut crc = crc32fast::hash(&data[..window]);
            for at in 0..200 {
                crc = rolling.roll(crc, data[at], data[at + window]);
                assert_eq!(crc, crc32fast::hash(&data[at + 1..at + 1 + window]), "{window} {at}");
            }
        }
    }
}
