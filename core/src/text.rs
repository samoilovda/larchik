//! What encoding a text is in, and the way from each of them to characters.

use std::io::{self, Read};

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Enc {
    Utf8,
    W1251,
    Cp866,
    Koi8,
    Latin1,
    Utf16Le,
    Utf16Be,
}

/// Those a text can be searched in as it is; UTF-16 is turned into UTF-8 first.
pub const BYTE_ENCODINGS: [Enc; 5] = [Enc::Utf8, Enc::W1251, Enc::Cp866, Enc::Koi8, Enc::Latin1];

const CP1251: &str = "ЂЃ‚ѓ„…†‡€‰Љ‹ЊЌЋЏђ‘’“”•–—\u{FFFD}™љ›њќћџ\u{A0}ЎўЈ¤Ґ¦§Ё©Є«¬\u{AD}®Ї°±Ііґµ¶·ё№є»јЅѕї";
const CP1252: &str = "€\u{FFFD}‚ƒ„…†‡ˆ‰Š‹Œ\u{FFFD}Ž\u{FFFD}\u{FFFD}‘’“”•–—˜™š›œ\u{FFFD}žŸ";
const KOI8: &str = "юабцдефгхийклмнопярстужвьызшэщчъ";

/// The character of one byte in a single-byte encoding.
pub fn char_of(enc: Enc, byte: u8) -> char {
    if byte < 0x80 {
        return byte as char;
    }
    let cyrillic = |offset: u8| char::from_u32(0x410 + u32::from(offset)).unwrap_or('\u{FFFD}');
    match enc {
        Enc::W1251 if byte >= 0xC0 => cyrillic(byte - 0xC0),
        Enc::W1251 => CP1251.chars().nth(usize::from(byte - 0x80)).unwrap_or('\u{FFFD}'),
        Enc::Cp866 => match byte {
            0x80..=0xAF => cyrillic(byte - 0x80),
            0xE0..=0xEF => cyrillic(byte - 0xE0 + 0x30),
            0xF0 => 'Ё',
            0xF1 => 'ё',
            0xFC => '№',
            0xFF => '\u{A0}',
            _ => '\u{FFFD}',
        },
        Enc::Koi8 => match byte {
            0xC0..=0xDF => KOI8.chars().nth(usize::from(byte - 0xC0)).unwrap_or('\u{FFFD}'),
            0xE0..=0xFF => KOI8.chars().nth(usize::from(byte - 0xE0)).and_then(|c| c.to_uppercase().next()).unwrap_or('\u{FFFD}'),
            0xA3 => 'ё',
            0xB3 => 'Ё',
            0x9A => '\u{A0}',
            _ => '\u{FFFD}',
        },
        Enc::Latin1 if byte < 0xA0 => CP1252.chars().nth(usize::from(byte - 0x80)).unwrap_or('\u{FFFD}'),
        _ => byte as char,
    }
}

/// All 256 at once, for decoding in a loop.
pub fn table(enc: Enc) -> [char; 256] {
    std::array::from_fn(|byte| char_of(enc, byte as u8))
}

#[derive(PartialEq, Debug)]
pub enum Guess {
    Binary,
    /// Nothing but ASCII so far: what follows decides.
    Ascii,
    Text(Enc),
}

/// Looks at the beginning of a file.
pub fn guess(sample: &[u8]) -> Guess {
    match sample {
        [0xFF, 0xFE, ..] => return Guess::Text(Enc::Utf16Le),
        [0xFE, 0xFF, ..] => return Guess::Text(Enc::Utf16Be),
        [0xEF, 0xBB, 0xBF, ..] => return Guess::Text(Enc::Utf8),
        _ => {}
    }
    if let Some(enc) = wide(sample) {
        return Guess::Text(enc);
    }
    let control = sample.iter().filter(|&&b| b < 0x20 && !matches!(b, 8..=13 | 27)).count();
    if sample.contains(&0) || control * 50 > sample.len() {
        return Guess::Binary;
    }
    if sample.is_ascii() {
        return Guess::Ascii;
    }
    Guess::Text(narrow(sample))
}

/// UTF-16 without a mark: the high byte of Latin letters is 0 and of Cyrillic ones 4.
fn wide(sample: &[u8]) -> Option<Enc> {
    let pairs = sample.len() / 2;
    if pairs < 2 {
        return None;
    }
    [(1, Enc::Utf16Le), (0, Enc::Utf16Be)].into_iter().find_map(|(high, enc)| {
        let (mut plain, mut zeros, mut low_zeros) = (0, 0, 0);
        for pair in sample.chunks_exact(2) {
            plain += usize::from(matches!(pair[high], 0 | 4));
            zeros += usize::from(pair[high] == 0);
            low_zeros += usize::from(pair[1 - high] == 0);
        }
        // Text has spaces and line ends, whose high byte is 0 even among Cyrillic.
        (plain * 10 >= pairs * 9 && zeros * 20 >= pairs && low_zeros * 20 <= pairs).then_some(enc)
    })
}

/// A text of single bytes, or UTF-8 with a few bad spots.
pub fn narrow(sample: &[u8]) -> Enc {
    let (mut good, mut bad) = (0, 0);
    for (at, chunk) in sample.utf8_chunks().enumerate() {
        good += chunk.valid().chars().filter(|c| !c.is_ascii()).count();
        // The sample may end in the middle of a character.
        let cut = !chunk.invalid().is_empty() && chunk.invalid()[0] >= 0xC0 && at > 0 && sample.ends_with(chunk.invalid());
        bad += usize::from(!chunk.invalid().is_empty() && !cut);
    }
    if bad == 0 || good > bad * 20 {
        return Enc::Utf8;
    }
    // Cyrillic words are runs of high bytes; accented Latin letters stand alone among plain ones.
    let high = sample.iter().filter(|&&b| b >= 0x80).count();
    let paired = sample.windows(2).filter(|pair| pair[0] >= 0x80 && pair[1] >= 0x80).count();
    if paired * 4 < high {
        return Enc::Latin1;
    }
    let mut counts = [0u64; 256];
    sample.iter().for_each(|&b| counts[usize::from(b)] += 1);
    let score = |enc| -> u64 {
        (0x80..=0xFF).map(|b: u8| counts[usize::from(b)] * weight(char_of(enc, b))).sum()
    };
    // The first wins a tie.
    [Enc::Cp866, Enc::Koi8, Enc::W1251].into_iter().max_by_key(|&enc| score(enc)).unwrap_or(Enc::W1251)
}

/// How common a letter is in Russian. Capitals are rare, which tells 1251 from KOI8: their cases are swapped.
fn weight(c: char) -> u64 {
    const LOWER: [u64; 32] = [80, 16, 45, 17, 30, 85, 9, 17, 74, 12, 35, 44, 32, 67, 110, 28, 47, 55, 63, 26, 3, 10, 5, 14, 7, 4, 1, 19, 17, 3, 6, 20];
    match c {
        'а'..='я' => LOWER[c as usize - 'а' as usize] * 10,
        'А'..='Я' => LOWER[c as usize - 'А' as usize],
        _ => 0,
    }
}

/// Reads any encoding as UTF-8.
pub struct Utf8<R> {
    source: R,
    enc: Enc,
    table: [char; 256],
    input: Vec<u8>,
    /// Half of a pair that the last piece ended with.
    surrogate: Option<u16>,
    output: Vec<u8>,
    at: usize,
    first: bool,
    ended: bool,
}

impl<R: Read> Utf8<R> {
    pub fn new(source: R, enc: Enc) -> Self {
        Self { source, enc, table: table(enc), input: Vec::new(), surrogate: None, output: Vec::new(), at: 0, first: true, ended: false }
    }

    fn push(&mut self, c: char) {
        if std::mem::take(&mut self.first) && c == '\u{FEFF}' {
            return;
        }
        self.output.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes());
    }

    fn fill(&mut self) -> io::Result<()> {
        self.output.clear();
        self.at = 0;
        let mut piece = [0; 16 << 10];
        let count = self.source.read(&mut piece)?;
        self.ended = count == 0;
        self.input.extend_from_slice(&piece[..count]);
        let input = std::mem::take(&mut self.input);
        match self.enc {
            Enc::Utf16Le | Enc::Utf16Be => {
                for pair in input.chunks_exact(2) {
                    let pair = [pair[0], pair[1]];
                    let unit = if self.enc == Enc::Utf16Le { u16::from_le_bytes(pair) } else { u16::from_be_bytes(pair) };
                    let units = self.surrogate.take().into_iter().chain([unit]);
                    if (0xD800..0xDC00).contains(&unit) {
                        self.surrogate = Some(unit);
                        continue;
                    }
                    for c in char::decode_utf16(units) {
                        self.push(c.unwrap_or('\u{FFFD}'));
                    }
                }
                self.input.extend_from_slice(&input[input.len() & !1..]);
            }
            Enc::Utf8 => {
                // Passed as it is; only the mark at the start goes.
                let skip = if self.first && input.starts_with(b"\xEF\xBB\xBF") { 3 } else { 0 };
                if self.first && input.len() < 3 && !self.ended {
                    self.input = input;
                    return Ok(());
                }
                self.first = false;
                self.output.extend_from_slice(&input[skip..]);
            }
            _ => {
                for &b in &input {
                    let c = self.table[usize::from(b)];
                    self.push(c);
                }
            }
        }
        Ok(())
    }
}

impl<R: Read> Read for Utf8<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        while self.at == self.output.len() {
            if self.ended {
                return Ok(0);
            }
            self.fill()?;
        }
        let count = buf.len().min(self.output.len() - self.at);
        buf[..count].copy_from_slice(&self.output[self.at..self.at + count]);
        self.at += count;
        Ok(count)
    }
}

/// Fills the buffer unless the source ends first.
pub fn read_full(source: &mut (impl Read + ?Sized), buf: &mut [u8]) -> io::Result<usize> {
    let mut filled = 0;
    while filled < buf.len() {
        match source.read(&mut buf[filled..]) {
            Ok(0) => break,
            Ok(count) => filled += count,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
            Err(error) => return Err(error),
        }
    }
    Ok(filled)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encode(enc: Enc, text: &str) -> Vec<u8> {
        text.chars().map(|c| (0..=255u8).find(|&b| char_of(enc, b) == c).unwrap()).collect()
    }

    #[test]
    fn single_byte_encodings_are_told_apart() {
        let text = "Съешь же ещё этих мягких французских булок, да выпей чаю. Широкая электрификация южных губерний.";
        for enc in [Enc::W1251, Enc::Cp866, Enc::Koi8] {
            assert_eq!(guess(&encode(enc, text)), Guess::Text(enc));
        }
        assert_eq!(guess(&encode(Enc::Latin1, "Un café à côté, très élégant déjà")), Guess::Text(Enc::Latin1));
        assert_eq!(guess(text.as_bytes()), Guess::Text(Enc::Utf8));
        // Cut in the middle of a letter.
        assert_eq!(guess(&text.as_bytes()[..text.len() - 2]), Guess::Text(Enc::Utf8));
        assert_eq!(guess(b"plain"), Guess::Ascii);
        assert_eq!(guess(b"\x7fELF\x02\x01\x01\0\0\0\0\0"), Guess::Binary);
    }

    #[test]
    fn utf16_with_and_without_a_mark() {
        for text in ["hello world\nsecond line\n", "Привет, мир! Это проверка 😀\n"] {
            let units: Vec<u8> = text.encode_utf16().flat_map(u16::to_le_bytes).collect();
            assert_eq!(guess(&units), Guess::Text(Enc::Utf16Le), "{text}");
            let mut marked = vec![0xFF, 0xFE];
            marked.extend_from_slice(&units);
            let mut out = String::new();
            // One byte at a time cuts every pair.
            struct Slow<'a>(&'a [u8]);
            impl Read for Slow<'_> {
                fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
                    let n = self.0.len().min(1).min(buf.len());
                    buf[..n].copy_from_slice(&self.0[..n]);
                    self.0 = &self.0[n..];
                    Ok(n)
                }
            }
            Utf8::new(Slow(&marked), Enc::Utf16Le).read_to_string(&mut out).unwrap();
            assert_eq!(out, text);
        }
    }
}
