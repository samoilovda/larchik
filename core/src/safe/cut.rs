//! Cuts files where their content says, so that a page put in the middle moves no cut but the nearest.

use super::crypt::{Key, hmac};

pub const LEAST: usize = 256 << 10;
const USUAL: usize = 1 << 20;
pub const MOST: usize = 4 << 20;
/// The hash remembers this many bytes.
const WINDOW: usize = 64;

pub struct Cutter([u64; 256]);

impl Cutter {
    /// The table is secret: with a known one the sizes of the chunks would tell which known file it is.
    pub fn new(key: &Key) -> Self {
        Self(std::array::from_fn(|byte| {
            let [a, b, c, d, e, f, g, h, ..] = hmac(key, &[&[byte as u8]]);
            u64::from_le_bytes([a, b, c, d, e, f, g, h])
        }))
    }

    /// Where the first chunk ends. The data is the rest of the file or at least MOST bytes of it.
    pub fn cut(&self, data: &[u8]) -> usize {
        let data = &data[..data.len().min(MOST)];
        if data.len() <= LEAST {
            return data.len();
        }
        let roll = |hash: u64, byte: u8| (hash << 1).wrapping_add(self.0[byte as usize]);
        let mut hash = data[LEAST - WINDOW..LEAST].iter().fold(0, |hash, &byte| roll(hash, byte));
        for (at, &byte) in data.iter().enumerate().skip(LEAST) {
            hash = roll(hash, byte);
            // Harder to cut before the usual size and easier after: sizes stay close to it.
            if hash >> (64 - if at < USUAL { 22 } else { 18 }) == 0 {
                return at + 1;
            }
        }
        data.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use zeroize::Zeroizing;

    fn noise(count: usize) -> Vec<u8> {
        let mut state = 1u64;
        (0..count)
            .map(|_| {
                state ^= state << 13;
                state ^= state >> 7;
                state ^= state << 17;
                (state >> 32) as u8
            })
            .collect()
    }

    fn chunks<'a>(cutter: &Cutter, mut data: &'a [u8]) -> Vec<&'a [u8]> {
        let mut out = Vec::new();
        while !data.is_empty() {
            let (chunk, rest) = data.split_at(cutter.cut(data));
            out.push(chunk);
            data = rest;
        }
        out
    }

    #[test]
    fn an_insertion_changes_little() {
        let cutter = Cutter::new(&Zeroizing::new([1; 32]));
        let data = noise(40 << 20);
        let whole = chunks(&cutter, &data);
        assert!((25..70).contains(&whole.len()), "{}", whole.len());
        assert!(whole.iter().rev().skip(1).all(|chunk| (LEAST..=MOST).contains(&chunk.len())));
        let more = [&data[..15 << 20], b"a page", &data[15 << 20..]].concat();
        let new = chunks(&cutter, &more).iter().filter(|chunk| !whole.contains(chunk)).count();
        assert!(new <= 3, "{new}");
        let other = Cutter::new(&Zeroizing::new([2; 32]));
        let sizes = |cutter| chunks(cutter, &data).iter().map(|chunk| chunk.len()).collect::<Vec<_>>();
        assert_ne!(sizes(&cutter), sizes(&other));
    }

    #[test]
    fn sameness_ends_at_the_limit() {
        let cutter = Cutter::new(&Zeroizing::new([1; 32]));
        assert_eq!(cutter.cut(&[]), 0);
        assert_eq!(cutter.cut(&[0; LEAST]), LEAST);
        assert!(cutter.cut(&vec![0; MOST + 5]) <= MOST);
    }
}
