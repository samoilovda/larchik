//! A socket with a clock. A timeout of the socket alone does not stop who sends one byte a second, so each call here gets
//! the smaller of what is left for it and what is left for the whole.

use crate::app::lock;
use std::io::{self, ErrorKind, Read, Write};
use std::net::{Ipv4Addr, Shutdown, SocketAddr, SocketAddrV4, TcpStream};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub struct Wire {
    socket: Arc<TcpStream>,
    /// The longest silence.
    pub idle: Duration,
    /// When all has to be over.
    pub until: Option<Instant>,
    set: [Option<Duration>; 2],
}

impl Wire {
    pub fn new(socket: TcpStream, idle: Duration, until: Option<Instant>) -> io::Result<Self> {
        socket.set_nodelay(true)?;
        Ok(Self { socket: Arc::new(socket), idle, until, set: [None; 2] })
    }

    pub fn socket(&self) -> Arc<TcpStream> {
        self.socket.clone()
    }

    fn time(&mut self, side: usize) -> io::Result<()> {
        let time = match self.until {
            None => self.idle,
            Some(until) => until.saturating_duration_since(Instant::now()).min(self.idle),
        };
        if time.is_zero() {
            return Err(ErrorKind::TimedOut.into());
        }
        let time = time.max(Duration::from_millis(1));
        if self.set[side] != Some(time) {
            if side == 0 { self.socket.set_read_timeout(Some(time))? } else { self.socket.set_write_timeout(Some(time))? }
            self.set[side] = Some(time);
        }
        Ok(())
    }
}

impl Read for Wire {
    fn read(&mut self, to: &mut [u8]) -> io::Result<usize> {
        self.time(0)?;
        (&*self.socket).read(to)
    }
}

impl Write for Wire {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        self.time(1)?;
        (&*self.socket).write(data)
    }
    fn write_vectored(&mut self, data: &[io::IoSlice<'_>]) -> io::Result<usize> {
        self.time(1)?;
        (&*self.socket).write_vectored(data)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub fn is_late(error: &io::Error) -> bool {
    matches!(error.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut)
}

/// Shutting the socket is the only thing that ends a blocked read or write, so whoever may have to stop a call holds this.
#[derive(Default)]
pub struct Line(Mutex<(bool, Option<Arc<TcpStream>>)>);

impl Line {
    pub fn close(&self) {
        let mut now = lock(&self.0);
        now.0 = true;
        if let Some(socket) = now.1.take() {
            let _ = socket.shutdown(Shutdown::Both);
        }
    }

    /// For a connection that came in.
    pub fn hold(&self, socket: Arc<TcpStream>) {
        lock(&self.0).1 = Some(socket);
    }

    pub fn is_closed(&self) -> bool {
        lock(&self.0).0
    }

    pub fn connect(&self, to: Ipv4Addr, port: u16, connect: Duration, idle: Duration, until: Option<Instant>) -> io::Result<Wire> {
        let connect = until.map_or(connect, |until| until.saturating_duration_since(Instant::now()).min(connect));
        if self.is_closed() || connect.is_zero() {
            return Err(ErrorKind::TimedOut.into());
        }
        let socket = TcpStream::connect_timeout(&SocketAddr::V4(SocketAddrV4::new(to, port)), connect)?;
        let wire = Wire::new(socket, idle, until)?;
        let mut now = lock(&self.0);
        if now.0 {
            return Err(ErrorKind::ConnectionAborted.into());
        }
        now.1 = Some(wire.socket());
        Ok(wire)
    }
}
