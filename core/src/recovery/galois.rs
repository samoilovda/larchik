//! Arithmetic in GF(2^16) as PAR2 defines it, on whole buffers of little-endian words.

use std::sync::{Mutex, OnceLock};

const POLYNOMIAL: u32 = 0x1100B;
const ORDER: usize = 65535;
/// A stretch of each buffer that is worked on at once, so that it stays in the processor's cache.
const TILE: usize = 32 << 10;

struct Logs {
    log: Vec<u16>,
    exp: Vec<u16>,
}

fn logs() -> &'static Logs {
    static LOGS: OnceLock<Logs> = OnceLock::new();
    LOGS.get_or_init(|| {
        let mut log = vec![0; ORDER + 1];
        // Twice as long, so that a sum of two logarithms needs no remainder.
        let mut exp = vec![0; ORDER * 2];
        let mut value = 1u32;
        for power in 0..ORDER {
            exp[power] = value as u16;
            exp[power + ORDER] = value as u16;
            log[value as usize] = power as u16;
            value <<= 1;
            if value & 0x10000 != 0 {
                value ^= POLYNOMIAL;
            }
        }
        Logs { log, exp }
    })
}

pub fn mul(a: u16, b: u16) -> u16 {
    if a == 0 || b == 0 {
        return 0;
    }
    let logs = logs();
    logs.exp[logs.log[a as usize] as usize + logs.log[b as usize] as usize]
}

fn inverse(a: u16) -> u16 {
    let logs = logs();
    logs.exp[ORDER - logs.log[a as usize] as usize]
}

pub fn power(a: u16, exponent: u32) -> u16 {
    if exponent == 0 {
        return 1;
    }
    if a == 0 {
        return 0;
    }
    let logs = logs();
    logs.exp[(u64::from(logs.log[a as usize]) * u64::from(exponent) % ORDER as u64) as usize]
}

/// The constant of each input slice: the powers of two whose exponent shares no factor with 65535.
pub fn constants(count: usize) -> Vec<u16> {
    let exp = &logs().exp;
    (1..ORDER).filter(|n| [3, 5, 17, 257].iter().all(|factor| n % factor != 0)).take(count).map(|n| exp[n]).collect()
}

/// target += factor * source. Both have the same even length.
fn mul_add(target: &mut [u8], source: &[u8], factor: u16) {
    match factor {
        0 => {}
        1 => target.iter_mut().zip(source).for_each(|(t, s)| *t ^= s),
        _ => {
            // The product of a word is the products of its two bytes added up.
            let mut low = [0u16; 256];
            let mut high = [0u16; 256];
            for bit in 0..8 {
                let (one, other) = (mul(factor, 1 << bit), mul(factor, 256 << bit));
                for rest in 0..1 << bit {
                    low[(1 << bit) + rest] = low[rest] ^ one;
                    high[(1 << bit) + rest] = high[rest] ^ other;
                }
            }
            let product = |word: u64| u64::from(low[(word & 255) as usize] ^ high[(word >> 8 & 255) as usize]);
            let (eights, tail) = target.as_chunks_mut::<8>();
            let (source_eights, source_tail) = source.as_chunks::<8>();
            for (t, s) in eights.iter_mut().zip(source_eights) {
                let word = u64::from_le_bytes(*s);
                let sum = product(word) | product(word >> 16) << 16 | product(word >> 32) << 32 | product(word >> 48) << 48;
                *t = (u64::from_le_bytes(*t) ^ sum).to_le_bytes();
            }
            for (t, s) in tail.as_chunks_mut::<2>().0.iter_mut().zip(source_tail.as_chunks::<2>().0) {
                *t = (u16::from_le_bytes(*t) ^ product(u64::from(u16::from_le_bytes(*s))) as u16).to_le_bytes();
            }
        }
    }
}

/// outputs[o] += factor(o, i) * inputs[i] for all of them, the outputs shared out among threads.
pub fn combine(outputs: &mut [Vec<u8>], inputs: &[Vec<u8>], factor: impl Fn(usize, usize) -> u16 + Sync) {
    let threads = std::thread::available_parallelism().map_or(1, usize::from).min(outputs.len());
    let Some(length) = outputs.first().map(Vec::len) else { return };
    let queue = Mutex::new(outputs.iter_mut().enumerate());
    let work = || {
        loop {
            let Some((number, output)) = queue.lock().unwrap().next() else { break };
            for start in (0..length).step_by(TILE) {
                let end = length.min(start + TILE);
                for (index, input) in inputs.iter().enumerate() {
                    mul_add(&mut output[start..end], &input[start..end], factor(number, index));
                }
            }
        }
    };
    std::thread::scope(|scope| {
        for _ in 1..threads {
            scope.spawn(work);
        }
        work();
    });
}

/// Solves for the `columns` unknowns of the equations `rows`, which may be more than needed.
/// Returns for each unknown how much of each equation's right side goes into it, or None when the
/// equations do not determine all of them.
pub fn solve(rows: Vec<Vec<u16>>, columns: usize) -> Option<Vec<Vec<u16>>> {
    let count = rows.len();
    if count < columns {
        return None;
    }
    // Each row with, after it, how it was mixed from the rows as they were: words in bytes, so that
    // whole rows are added up as fast as slices are.
    let mut rows: Vec<Vec<u8>> = rows
        .iter()
        .enumerate()
        .map(|(number, row)| {
            let mix = (0..count).map(|column| u16::from(number == column));
            row.iter().copied().chain(mix).flat_map(u16::to_le_bytes).collect()
        })
        .collect();
    let word = |row: &[u8], column: usize| u16::from_le_bytes([row[column * 2], row[column * 2 + 1]]);
    for column in 0..columns {
        let pivot = (column..count).find(|&row| word(&rows[row], column) != 0)?;
        rows.swap(column, pivot);
        let scale = inverse(word(&rows[column], column));
        let mut scaled = vec![0; rows[column].len()];
        mul_add(&mut scaled, &rows[column], scale);
        for (number, row) in rows.iter_mut().enumerate() {
            let factor = word(row, column);
            if number != column && factor != 0 {
                // Everything before this column is zero in the pivot row.
                mul_add(&mut row[column * 2..], &scaled[column * 2..], factor);
            }
        }
        rows[column] = scaled;
    }
    Some(rows[..columns].iter().map(|row| (columns..columns + count).map(|column| word(row, column)).collect()).collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Multiplication bit by bit, which needs no tables to be right.
    fn slow(mut a: u32, mut b: u32) -> u16 {
        let mut product = 0;
        while b > 0 {
            if b & 1 != 0 {
                product ^= a;
            }
            a <<= 1;
            if a & 0x10000 != 0 {
                a ^= POLYNOMIAL;
            }
            b >>= 1;
        }
        product as u16
    }

    #[test]
    fn products_and_buffers() {
        assert_eq!(constants(5), [2, 4, 16, 128, 256]);
        let source: Vec<u8> = (0..1000).map(|i| (i * 37 % 251) as u8).collect();
        for factor in [0, 1, 2, 255, 256, 0x1234, 0xFFFF] {
            let mut target = vec![0x5A; 1000];
            mul_add(&mut target, &source, factor);
            for (at, pair) in target.chunks(2).enumerate() {
                let word = u16::from_le_bytes([source[at * 2], source[at * 2 + 1]]);
                assert_eq!(u16::from_le_bytes([pair[0], pair[1]]), 0x5A5A ^ slow(word.into(), factor.into()), "{factor} {at}");
            }
        }
    }

    #[test]
    fn equations_are_solved() {
        let constants = constants(40);
        let rows: Vec<Vec<u16>> = (0..14).map(|e| constants[3..15].iter().map(|&c| power(c, e)).collect()).collect();
        let mix = solve(rows.clone(), 12).unwrap();
        for (unknown, weights) in mix.iter().enumerate() {
            for column in 0..12 {
                let sum = weights.iter().zip(&rows).fold(0, |sum, (&weight, row)| sum ^ mul(weight, row[column]));
                assert_eq!(sum, u16::from(column == unknown));
            }
        }
        assert!(solve(vec![vec![1, 1], vec![1, 1]], 2).is_none());
    }
}
