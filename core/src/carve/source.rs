//! The file being carved, read through a window: it may be many gigabytes, and parts of it unreadable.

use crate::recovery::read_padded;
use std::fs::File;
use std::io::{self, BufRead, Read};

const WINDOW: usize = 1 << 20;
/// The most that can be asked for at once.
pub const MOST: usize = 64 << 10;

pub struct Source {
    file: File,
    length: u64,
    window: Vec<u8>,
    base: u64,
    /// Nothing at or past this is given out: where a look ahead has to stop.
    pub limit: u64,
    /// The furthest anything was asked for, to know what a look has cost.
    pub reached: u64,
    pub unreadable: bool,
}

impl Source {
    pub fn new(file: File, length: u64) -> Self {
        Self { file, length, window: Vec::new(), base: 0, limit: length, reached: 0, unreadable: false }
    }

    /// Up to `count` bytes from `at`, fewer only at the end.
    pub fn get(&mut self, at: u64, count: usize) -> &[u8] {
        let end = at.saturating_add(count.min(MOST) as u64).min(self.limit);
        if at >= end {
            return &[];
        }
        self.reached = self.reached.max(end);
        if at < self.base || end > self.base + self.window.len() as u64 {
            self.base = at;
            self.window.resize((self.length - at).min(WINDOW as u64) as usize, 0);
            if read_padded(&self.file, at, &mut self.window).is_err() {
                // A bad sector: take what can be had around it and go on with zeros in its place.
                self.unreadable = true;
                for (number, block) in self.window.chunks_mut(4096).enumerate() {
                    if read_padded(&self.file, at + number as u64 * 4096, block).is_err() {
                        block.fill(0);
                    }
                }
            }
        }
        &self.window[(at - self.base) as usize..(end - self.base) as usize]
    }

    pub fn array<const N: usize>(&mut self, at: u64) -> Option<[u8; N]> {
        self.get(at, N).try_into().ok()
    }

    pub fn byte(&mut self, at: u64) -> Option<u8> {
        self.get(at, 1).first().copied()
    }

    pub fn starts(&mut self, at: u64, with: &[u8]) -> bool {
        self.get(at, with.len()) == with
    }

    pub fn be16(&mut self, at: u64) -> Option<u16> {
        self.array(at).map(u16::from_be_bytes)
    }

    pub fn be32(&mut self, at: u64) -> Option<u32> {
        self.array(at).map(u32::from_be_bytes)
    }

    pub fn le16(&mut self, at: u64) -> Option<u16> {
        self.array(at).map(u16::from_le_bytes)
    }

    pub fn le32(&mut self, at: u64) -> Option<u32> {
        self.array(at).map(u32::from_le_bytes)
    }

    pub fn le64(&mut self, at: u64) -> Option<u64> {
        self.array(at).map(u64::from_le_bytes)
    }

    /// The CRC32 of a stretch, None when it does not all lie before the limit.
    pub fn crc(&mut self, mut at: u64, length: u64, sum: &mut crc32fast::Hasher) -> Option<()> {
        let end = at.checked_add(length).filter(|&end| end <= self.limit)?;
        while at < end {
            let piece = self.get(at, (end - at).min(MOST as u64) as usize);
            sum.update(piece);
            at += piece.len() as u64;
        }
        Some(())
    }
}

/// Reads the source from one place on, for the decoders; `at` tells how much they have taken.
pub struct From<'a> {
    pub source: &'a mut Source,
    pub at: u64,
    pub end: u64,
}

impl Read for From<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let piece = self.fill_buf()?;
        let count = piece.len().min(buffer.len());
        buffer[..count].copy_from_slice(&piece[..count]);
        self.consume(count);
        Ok(count)
    }
}

impl BufRead for From<'_> {
    fn fill_buf(&mut self) -> io::Result<&[u8]> {
        let count = self.end.saturating_sub(self.at).min(MOST as u64) as usize;
        Ok(self.source.get(self.at, count))
    }

    fn consume(&mut self, count: usize) {
        self.at += count as u64;
    }
}
