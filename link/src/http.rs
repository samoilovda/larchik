//! The piece of HTTP/1.1 both sides need. Every length is bounded here; the time is bounded by the `Wire` below, since a
//! header sent one byte a second never looks too long. A connection is kept for the next request where both sides can: a
//! handshake for each of 20,000 small files would take longer than the files.

use crate::wire::Wire;
use rustls::{ClientConnection, ServerConnection, StreamOwned};
use std::collections::HashMap;
use std::fmt;
use std::io::{self, BufRead, BufReader, ErrorKind, Read, Write};

pub enum Stream {
    /// To a LocalSend with encryption turned off.
    Plain(Wire),
    Client(Box<StreamOwned<ClientConnection, Wire>>),
    Server(Box<StreamOwned<ServerConnection, Wire>>),
}

impl Stream {
    pub fn wire(&mut self) -> &mut Wire {
        match self {
            Stream::Plain(wire) => wire,
            Stream::Client(stream) => &mut stream.sock,
            Stream::Server(stream) => &mut stream.sock,
        }
    }
}

impl Read for Stream {
    fn read(&mut self, to: &mut [u8]) -> io::Result<usize> {
        match self {
            Stream::Plain(wire) => wire.read(to),
            Stream::Client(stream) => stream.read(to),
            Stream::Server(stream) => stream.read(to),
        }
    }
}

impl Write for Stream {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        match self {
            Stream::Plain(wire) => wire.write(data),
            Stream::Client(stream) => stream.write(data),
            Stream::Server(stream) => stream.write(data),
        }
    }
    fn flush(&mut self) -> io::Result<()> {
        match self {
            Stream::Plain(wire) => wire.flush(),
            Stream::Client(stream) => stream.flush(),
            Stream::Server(stream) => stream.flush(),
        }
    }
}

pub type Talk = BufReader<Stream>;

pub fn talk(stream: Stream) -> Talk {
    BufReader::with_capacity(64 * 1024, stream)
}

/// Ends a request with this HTTP code.
#[derive(Debug)]
pub struct Refusal(pub u16);

impl fmt::Display for Refusal {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "HTTP {}", self.0)
    }
}

impl std::error::Error for Refusal {}

pub fn refuse<T>(code: u16) -> io::Result<T> {
    Err(io::Error::other(Refusal(code)))
}

pub fn refusal(error: &io::Error) -> Option<u16> {
    error.get_ref().and_then(|inner| inner.downcast_ref::<Refusal>()).map(|refusal| refusal.0)
}

const LINE: usize = 8192;
const LINES: usize = 64;
const HEAD: usize = 32 * 1024;

fn line(input: &mut impl BufRead, most: usize) -> io::Result<String> {
    let mut out = Vec::new();
    loop {
        let data = input.fill_buf()?;
        if data.is_empty() {
            return Err(ErrorKind::UnexpectedEof.into());
        }
        let end = data.iter().position(|c| *c == b'\n');
        let part = &data[..end.unwrap_or(data.len())];
        if out.len() + part.len() > most + 1 {
            return refuse(431);
        }
        out.extend_from_slice(part);
        let used = part.len() + usize::from(end.is_some());
        input.consume(used);
        if end.is_some() {
            if out.last() == Some(&b'\r') {
                out.pop();
            }
            if out.len() > most {
                return refuse(431);
            }
            if out.contains(&0) {
                return refuse(400);
            }
            return String::from_utf8(out).or_else(|_| refuse(400));
        }
    }
}

pub struct Head {
    pub first: String,
    fields: HashMap<String, String>,
}

impl Head {
    pub fn read(input: &mut impl BufRead) -> io::Result<Self> {
        let first = line(input, LINE)?;
        let mut fields = HashMap::new();
        let mut size = first.len();
        let mut count = 0;
        loop {
            let line = line(input, LINE)?;
            if line.is_empty() {
                return Ok(Self { first, fields });
            }
            size += line.len();
            count += 1;
            if size > HEAD || count > LINES {
                return refuse(431);
            }
            let Some((name, value)) = line.split_once(':') else { return refuse(400) };
            if name.is_empty() || name.contains([' ', '\t']) {
                return refuse(400);
            }
            let name = name.to_ascii_lowercase();
            // A length given twice is a way to make two programs see two different requests.
            let length = matches!(name.as_str(), "content-length" | "transfer-encoding");
            if fields.insert(name, value.trim().to_string()).is_some() && length {
                return refuse(400);
            }
        }
    }

    pub fn has(&self, field: &str, word: &str) -> bool {
        self.fields.get(field).is_some_and(|value| value.split(',').any(|part| part.trim().eq_ignore_ascii_case(word)))
    }
}

pub struct Request {
    pub method: String,
    pub path: String,
    query: Vec<(String, String)>,
    pub head: Head,
}

impl Request {
    pub fn read(input: &mut impl BufRead) -> io::Result<Self> {
        let head = Head::read(input)?;
        let parts: Vec<&str> = head.first.split(' ').collect();
        let [method, target, "HTTP/1.1" | "HTTP/1.0"] = parts[..] else { return refuse(400) };
        if !target.starts_with('/') {
            return refuse(400);
        }
        let (path, query) = target.split_once('?').unwrap_or((target, ""));
        let mut pairs = Vec::new();
        for pair in query.split('&').filter(|pair| !pair.is_empty()) {
            let (name, value) = pair.split_once('=').unwrap_or((pair, ""));
            pairs.push((decode(name)?, decode(value)?));
            if pairs.len() > 16 {
                return refuse(400);
            }
        }
        Ok(Self { method: method.into(), path: path.into(), query: pairs, head })
    }

    pub fn query(&self, name: &str) -> &str {
        self.query.iter().find(|(key, _)| key == name).map_or("", |(_, value)| value)
    }

    pub fn stays(&self) -> bool {
        self.head.first.ends_with("HTTP/1.1") && !self.head.has("connection", "close")
    }
}

pub fn encode(text: &str) -> String {
    text.bytes().map(|c| if c.is_ascii_alphanumeric() || b"-._~".contains(&c) { (c as char).to_string() } else { format!("%{c:02X}") }).collect()
}

fn decode(text: &str) -> io::Result<String> {
    let mut out = Vec::new();
    let mut bytes = text.bytes();
    while let Some(c) = bytes.next() {
        out.push(match c {
            b'+' => b' ',
            b'%' => {
                let mut digit = || bytes.next().and_then(|d| (d as char).to_digit(16));
                let (Some(high), Some(low)) = (digit(), digit()) else { return refuse(400) };
                (high * 16 + low) as u8
            }
            c => c,
        });
    }
    String::from_utf8(out).or_else(|_| refuse(400))
}

/// The body, and nothing after it. If the other side stops early that is an error, never a shorter file.
pub struct Body {
    /// None when it is not told beforehand.
    pub length: Option<u64>,
    chunked: bool,
    begun: bool,
    over: bool,
    left: u64,
}

impl Body {
    pub fn of(head: &Head, reply: bool) -> io::Result<Self> {
        let length = head.fields.get("content-length");
        let chunked = match head.fields.get("transfer-encoding") {
            None => false,
            Some(coding) if coding.eq_ignore_ascii_case("chunked") && length.is_none() => true,
            Some(_) => return refuse(400),
        };
        let length = match length {
            Some(text) if (1..=18).contains(&text.len()) && text.bytes().all(|c| c.is_ascii_digit()) => text.parse().ok(),
            Some(_) => return refuse(400),
            None if chunked || reply => None,
            None => Some(0),
        };
        Ok(Self { length, chunked, begun: false, over: false, left: length.unwrap_or(0) })
    }

    /// The end of a reply that tells no length is the end of the connection.
    fn is_open(&self) -> bool {
        self.length.is_none() && !self.chunked
    }

    pub fn read(&mut self, input: &mut impl BufRead, to: &mut [u8]) -> io::Result<usize> {
        if self.is_open() {
            return input.read(to);
        }
        if self.chunked && self.left == 0 && !self.over {
            self.next(input)?;
        }
        if self.left == 0 {
            return Ok(0);
        }
        let most = to.len().min(usize::try_from(self.left).unwrap_or(usize::MAX));
        let count = input.read(&mut to[..most])?;
        if count == 0 {
            return Err(ErrorKind::UnexpectedEof.into());
        }
        self.left -= count as u64;
        Ok(count)
    }

    fn next(&mut self, input: &mut impl BufRead) -> io::Result<()> {
        if self.begun && !line(input, 2)?.is_empty() {
            return refuse(400);
        }
        self.begun = true;
        let size = line(input, 256)?;
        let size = size.split(';').next().unwrap_or("").trim();
        if !(1..=15).contains(&size.len()) || !size.bytes().all(|c| c.is_ascii_hexdigit()) {
            return refuse(400);
        }
        self.left = u64::from_str_radix(size, 16).or_else(|_| refuse(400))?;
        if self.left == 0 {
            self.over = true;
            for count in 0.. {
                if line(input, 1024)?.is_empty() {
                    break;
                }
                if count == 16 {
                    return refuse(400);
                }
            }
        }
        Ok(())
    }

    pub fn text(&mut self, input: &mut impl BufRead, most: usize) -> io::Result<String> {
        if self.length.is_some_and(|length| length > most as u64) {
            return refuse(413);
        }
        let mut out = Vec::new();
        let mut buffer = vec![0; 16 * 1024];
        loop {
            let count = self.read(input, &mut buffer)?;
            if count == 0 {
                return String::from_utf8(out).or_else(|_| refuse(400));
            }
            if out.len() + count > most {
                return refuse(413);
            }
            if out.capacity() - out.len() < count {
                // Doubling, but not past the limit: what is asked for beyond it would count against us as well.
                out.reserve_exact(out.len().max(buffer.len()).min(most - out.len()));
            }
            out.extend_from_slice(&buffer[..count]);
        }
    }
}

pub fn reply(out: &mut impl Write, code: u16, json: &str, stays: bool) -> io::Result<()> {
    let word = match code {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        413 => "Content Too Large",
        422 => "Unprocessable Content",
        429 => "Too Many Requests",
        431 => "Request Header Fields Too Large",
        507 => "Insufficient Storage",
        _ => "Internal Server Error",
    };
    let kind = if json.is_empty() { "" } else { "Content-Type: application/json\r\n" };
    let length = if code == 204 { String::new() } else { format!("Content-Length: {}\r\n", json.len()) };
    let stays = if stays { "keep-alive" } else { "close" };
    out.write_all(format!("HTTP/1.1 {code} {word}\r\n{kind}{length}Connection: {stays}\r\n\r\n{json}").as_bytes())?;
    out.flush()
}

#[derive(Debug)]
pub struct Reply {
    pub code: u16,
    pub text: String,
    /// The connection may be used again.
    pub stays: bool,
}

impl Reply {
    pub fn read(input: &mut impl BufRead, most: usize) -> io::Result<Self> {
        for _ in 0..5 {
            let head = Head::read(input)?;
            let mut parts = head.first.splitn(3, ' ');
            let version = parts.next().unwrap_or("");
            let code = parts.next().filter(|code| code.len() == 3 && version.starts_with("HTTP/1.")).and_then(|code| code.parse::<u16>().ok());
            let Some(code) = code else { return Err(io::Error::other("not an answer")) };
            if code < 200 {
                continue;
            }
            let stays = version == "HTTP/1.1" && !head.has("connection", "close");
            if code == 204 {
                return Ok(Self { code, text: String::new(), stays });
            }
            let mut body = Body::of(&head, true)?;
            let text = body.text(input, most)?;
            return Ok(Self { code, text, stays: stays && !body.is_open() });
        }
        Err(io::Error::other("no answer"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn code(text: &str) -> u16 {
        let mut input = text.as_bytes();
        let all = Request::read(&mut input).and_then(|request| Body::of(&request.head, false)?.text(&mut input, 100));
        all.map_or_else(|error| refusal(&error).unwrap_or(0), |_| 200)
    }

    #[test]
    fn requests_are_read_with_care() {
        let many: String = (0..200).map(|i| format!("a{i}: b\r\n")).collect();
        for (text, expected) in [
            ("GET /a?b=%20c&d HTTP/1.1\r\n\r\n", 200), ("GET /a HTTP/1.1\nA: b\n\n", 200), ("\r\n\r\n", 400), ("GET\r\n\r\n", 400), ("POST / SPDY/3\r\n\r\n", 400),
            ("POST http://x/ HTTP/1.1\r\n\r\n", 400), ("GET  / HTTP/1.1\r\n\r\n", 400), ("GET /?a=%zz HTTP/1.1\r\n\r\n", 400), ("GET /?a=%f HTTP/1.1\r\n\r\n", 400),
            ("GET / HTTP/1.1\r\nno colon\r\n\r\n", 400), ("GET / HTTP/1.1\r\n a: b\r\n\r\n", 400), ("GET / HTTP/1.1\r\na : b\r\n\r\n", 400), ("GET / HTTP/1.1\r\na\0: b\r\n\r\n", 400),
            ("P / HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc", 200), ("P / HTTP/1.1\r\nContent-Length: 3\r\n\r\nab", 0), ("P / HTTP/1.1\r\nContent-Length: -1\r\n\r\n", 400),
            ("P / HTTP/1.1\r\nContent-Length: +1\r\n\r\na", 400), ("P / HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 1\r\n\r\na", 400),
            ("P / HTTP/1.1\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n", 400), ("P / HTTP/1.1\r\nTransfer-Encoding: gzip\r\n\r\n", 400), ("P / HTTP/1.1\r\nContent-Length: 101\r\n\r\n", 413),
            ("P / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n3;x=y\r\nabc\r\n0\r\nT: x\r\n\r\n", 200), ("P / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n", 400),
            ("P / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabcd\r\n0\r\n\r\n", 400), ("P / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n", 0),
            ("GET / HTTP/1.1\r\n", 0), ("", 0), (&format!("GET /{} HTTP/1.1\r\n\r\n", "a".repeat(20_000)), 431), (&format!("GET / HTTP/1.1\r\n{many}\r\n"), 431),
            (&format!("GET / HTTP/1.1\r\n{}\r\n", "a: b\r\n".repeat(200)), 431), (&format!("GET /?{} HTTP/1.1\r\n\r\n", "a&".repeat(20)), 400),
        ] {
            assert_eq!(code(text), expected, "{}", &text[..text.len().min(70)]);
        }
        let request = Request::read(&mut "GET /x?a=%D1%8F+b&c=1 HTTP/1.1\r\nConnection: Close\r\n\r\n".as_bytes()).unwrap();
        assert_eq!((request.query("a"), request.query("c"), request.query("d"), request.stays()), ("я b", "1", "", false));
        assert_eq!(encode("a b/я"), "a%20b%2F%D1%8F");
    }

    #[test]
    fn replies_are_read_with_care() {
        let read = |text: &str| Reply::read(&mut text.as_bytes(), 100);
        let reply = read("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}").unwrap();
        assert!(reply.code == 200 && reply.text == "{}" && reply.stays);
        assert!(!read("HTTP/1.1 200 OK\r\n\r\nto the end").unwrap().stays);
        assert!(!read("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n").unwrap().stays);
        for bad in ["", "hello\r\n\r\n", "HTTP/1.1 2000 OK\r\n\r\n", "HTTP/1.1 200 OK\r\nContent-Length: 9999999999\r\n\r\n", "HTTP/2 200\r\n\r\n", &"HTTP/1.1 100 C\r\n\r\n".repeat(9)] {
            assert!(read(bad).is_err(), "{bad}");
        }
    }
}
