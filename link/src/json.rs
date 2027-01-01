//! Just enough JSON for the protocol. It is read in one pass into what is wanted, and the rest is stepped over without
//! being kept: a tree of a hostile text takes many times its length. Nesting stops at `DEPTH`, or brackets from a stranger
//! would be followed until the stack runs out. Two equal keys are an error, not a surprise.

use std::collections::HashSet;

const DEPTH: u32 = 8;

#[derive(Debug, PartialEq)]
pub struct Bad(pub &'static str);

type Result<T> = std::result::Result<T, Bad>;

pub struct Reader<'a> {
    text: &'a [u8],
    at: usize,
    depth: u32,
}

impl<'a> Reader<'a> {
    pub fn new(text: &'a str) -> Self {
        Self { text: text.as_bytes(), at: 0, depth: 0 }
    }

    pub fn end(&mut self) -> Result<()> {
        self.space();
        if self.at == self.text.len() { Ok(()) } else { Err(Bad("text after the end")) }
    }

    fn space(&mut self) {
        while matches!(self.text.get(self.at), Some(b' ' | b'\t' | b'\r' | b'\n')) {
            self.at += 1;
        }
    }

    pub fn peek(&mut self) -> Result<u8> {
        self.space();
        self.text.get(self.at).copied().ok_or(Bad("cut short"))
    }

    fn expect(&mut self, sign: u8) -> Result<()> {
        if self.peek()? != sign {
            return Err(Bad("unexpected sign"));
        }
        self.at += 1;
        Ok(())
    }

    fn deeper(&mut self) -> Result<()> {
        self.depth += 1;
        if self.depth > DEPTH { Err(Bad("too deep")) } else { Ok(()) }
    }

    /// Calls `field` with each key. It has to read the value, or `skip` it.
    pub fn object(&mut self, mut field: impl FnMut(&mut Self, &str) -> Result<()>) -> Result<()> {
        self.expect(b'{')?;
        self.deeper()?;
        let mut keys = HashSet::new();
        if self.peek()? == b'}' {
            self.at += 1;
        } else {
            loop {
                let key = self.string()?;
                self.expect(b':')?;
                field(self, &key)?;
                if !keys.insert(key) {
                    return Err(Bad("a key twice"));
                }
                if self.peek()? == b',' {
                    self.at += 1;
                } else {
                    self.expect(b'}')?;
                    break;
                }
            }
        }
        self.depth -= 1;
        Ok(())
    }

    pub fn skip(&mut self) -> Result<()> {
        match self.peek()? {
            b'{' => self.object(|reader, _| reader.skip()),
            b'[' => {
                self.at += 1;
                self.deeper()?;
                if self.peek()? == b']' {
                    self.at += 1;
                } else {
                    loop {
                        self.skip()?;
                        if self.peek()? == b',' {
                            self.at += 1;
                        } else {
                            self.expect(b']')?;
                            break;
                        }
                    }
                }
                self.depth -= 1;
                Ok(())
            }
            b'"' => self.string().map(drop),
            b't' => self.word("true"),
            b'f' => self.word("false"),
            b'n' => self.word("null"),
            b'-' | b'0'..=b'9' => self.number().map(drop),
            _ => Err(Bad("unexpected sign")),
        }
    }

    fn word(&mut self, word: &str) -> Result<()> {
        if !self.text[self.at..].starts_with(word.as_bytes()) {
            return Err(Bad("unexpected word"));
        }
        self.at += word.len();
        Ok(())
    }

    /// None for any other kind of value, which is stepped over.
    pub fn maybe_string(&mut self) -> Result<Option<String>> {
        if self.peek()? == b'"' { self.string().map(Some) } else { self.skip().map(|()| None) }
    }

    pub fn is_true(&mut self) -> Result<bool> {
        let yes = self.peek()? == b't';
        self.skip().map(|()| yes)
    }

    /// None for null. A number that is not whole, or does not fit, is an error.
    pub fn maybe_whole(&mut self) -> Result<Option<i64>> {
        match self.peek()? {
            b'n' => self.word("null").map(|()| None),
            b'-' | b'0'..=b'9' => self.number()?.map(Some).ok_or(Bad("not a whole number")),
            _ => Err(Bad("not a number")),
        }
    }

    /// None for one with a fraction or an exponent, or too big.
    fn number(&mut self) -> Result<Option<i64>> {
        let from = self.at;
        while matches!(self.text.get(self.at), Some(b'0'..=b'9' | b'+' | b'-' | b'.' | b'e' | b'E')) {
            self.at += 1;
        }
        let part = std::str::from_utf8(&self.text[from..self.at]).unwrap_or("");
        if part.len() > 40 {
            return Err(Bad("a number too long"));
        }
        if let Ok(whole) = part.parse() {
            return Ok(Some(whole));
        }
        part.parse::<f64>().map(|_| None).map_err(|_| Bad("not a number"))
    }

    pub fn string(&mut self) -> Result<String> {
        self.expect(b'"')?;
        let mut out = Vec::new();
        loop {
            let from = self.at;
            while matches!(self.text.get(self.at), Some(c) if *c >= b' ' && *c != b'"' && *c != b'\\') {
                self.at += 1;
            }
            out.extend_from_slice(&self.text[from..self.at]);
            let sign = *self.text.get(self.at).ok_or(Bad("cut short"))?;
            self.at += 1;
            match sign {
                b'"' => return String::from_utf8(out).map_err(|_| Bad("not text")),
                b'\\' => {
                    let c = match self.text.get(self.at).ok_or(Bad("cut short"))? {
                        b'b' => '\u{8}',
                        b'f' => '\u{c}',
                        b'n' => '\n',
                        b'r' => '\r',
                        b't' => '\t',
                        c @ (b'"' | b'\\' | b'/') => *c as char,
                        b'u' => {
                            self.at += 1;
                            let c = self.unicode()?;
                            out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes());
                            continue;
                        }
                        _ => return Err(Bad("an unknown escape")),
                    };
                    self.at += 1;
                    out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes());
                }
                _ => return Err(Bad("a control character")),
            }
        }
    }

    /// Half of a pair without the other half becomes U+FFFD, which `names` takes out.
    fn unicode(&mut self) -> Result<char> {
        let first = self.hex()?;
        if (0xD800..0xDC00).contains(&first) && self.text[self.at..].starts_with(b"\\u") {
            let back = self.at;
            self.at += 2;
            let second = self.hex()?;
            if (0xDC00..0xE000).contains(&second) {
                return Ok(char::from_u32(0x10000 + ((first - 0xD800) << 10) + (second - 0xDC00)).unwrap_or('\u{FFFD}'));
            }
            self.at = back;
        }
        Ok(char::from_u32(first).unwrap_or('\u{FFFD}'))
    }

    fn hex(&mut self) -> Result<u32> {
        let digits = self.text.get(self.at..self.at + 4).ok_or(Bad("a broken escape"))?;
        self.at += 4;
        digits.iter().try_fold(0, |n, d| (*d as char).to_digit(16).map(|d| n * 16 + d)).ok_or(Bad("a broken escape"))
    }
}

/// Writes one object.
pub struct Writer(String);

impl Writer {
    pub fn new() -> Self {
        Self("{".into())
    }

    pub fn key(&mut self, key: &str) -> &mut String {
        if !self.0.ends_with('{') {
            self.0.push(',');
        }
        quote(key, &mut self.0);
        self.0.push(':');
        &mut self.0
    }

    pub fn text(mut self, key: &str, value: &str) -> Self {
        quote(value, self.key(key));
        self
    }

    /// A number, a boolean or an object written already.
    pub fn raw(mut self, key: &str, value: impl std::fmt::Display) -> Self {
        use std::fmt::Write;
        let _ = write!(self.key(key), "{value}");
        self
    }

    pub fn end(mut self) -> String {
        self.0.push('}');
        self.0
    }
}

fn quote(text: &str, out: &mut String) {
    out.push('"');
    for c in text.chars() {
        match c {
            '"' | '\\' => out.extend(['\\', c]),
            c if c < ' ' || c == '\u{7f}' || c == '\u{2028}' || c == '\u{2029}' => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
}

#[cfg(test)]
mod tests {
    use super::*;

    fn skip(text: &str) -> Result<()> {
        let mut reader = Reader::new(text);
        reader.skip()?;
        reader.end()
    }

    #[test]
    fn reads_what_it_writes() {
        let odd = "q\"\\\n\u{1}я😀\u{2028}";
        let text = Writer::new().text("a", odd).raw("b", -2).raw("c", Writer::new().end()).raw("d", true).end();
        let mut seen = Vec::new();
        let mut reader = Reader::new(&text);
        reader
            .object(|r, key| {
                seen.push(key.to_string());
                match key {
                    "a" => assert_eq!(r.string()?, odd),
                    "b" => assert_eq!(r.maybe_whole()?, Some(-2)),
                    "d" => assert!(r.is_true()?),
                    _ => r.skip()?,
                }
                Ok(())
            })
            .unwrap();
        reader.end().unwrap();
        assert_eq!(seen, ["a", "b", "c", "d"]);
        assert_eq!(Reader::new("\"\\/\\u00e9\\ud83d\\ude00\\ud800x\"").string().unwrap(), "/é😀\u{FFFD}x");
    }

    #[test]
    fn turns_bad_text_away() {
        let deep = "[".repeat(100_000);
        let long = "1".repeat(50);
        for bad in ["", "{", "[1,]", "{\"a\":1,}", "{\"a\":1,\"a\":2}", "{\"a\":{\"b\":1,\"b\":1}}", "{a:1}", "\"\\x\"", "\"\\u12\"", "\"\\u+123\"", "\"\n\"", "tru", "1 2", "--1", "NaN", "{\"a\" 1}", "[1", "\"\\", "\"\\ud800\\u", &deep, &long] {
            assert!(skip(bad).is_err(), "{}", &bad[..bad.len().min(20)]);
        }
        for good in ["[[[[[[[[]]]]]]]]", " {\"a\" : [1, 2.5e3, null] } ", "\"\"", "-0"] {
            assert!(skip(good).is_ok(), "{good}");
        }
        assert!(Reader::new("1.5").maybe_whole().is_err());
        assert!(Reader::new("99999999999999999999").maybe_whole().is_err());
        assert!(Reader::new("\"1\"").maybe_whole().is_err());
    }
}
