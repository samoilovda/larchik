//! The calls std does not have: the list of networks, the room left, files opened in a folder that is held open and not
//! found again by its path, and a look at a pipe. They need `unsafe`, and it is allowed nowhere else.
#![allow(unsafe_code)]
#![cfg_attr(feature = "plain", allow(dead_code))]

use std::ffi::{CStr, CString, c_void};
use std::fs::File;
use std::io;
use std::net::Ipv4Addr;
use std::os::fd::{AsRawFd, FromRawFd, RawFd};
use std::os::unix::ffi::OsStrExt;
use std::path::Path;

/// `Program.run(in, out)` of the addon on Android. Both files are ours from here on. They take the places of stdin and stdout,
/// which lead nowhere in an app, and so nothing else differs from the program on a Mac. It does not come back: the process
/// is there for this alone, and ends with it.
// SAFETY: nothing else in the process has a function of this name.
#[unsafe(no_mangle)]
pub extern "system" fn Java_icu_samoilov_archiver_bridge_Program_run(_env: *mut c_void, _class: *mut c_void, input: libc::c_int, out: libc::c_int) {
    // SAFETY: numbers only. Rust does this for a program and not for a library: writing to who is gone must be an error, not the end.
    unsafe { libc::signal(libc::SIGPIPE, libc::SIG_IGN) };
    // First both out of the way: one of them may be 0 or 1 already.
    // SAFETY: numbers only, and the caller has given both files away.
    let moved = [input, out].map(|fd| {
        let new = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 3) };
        unsafe { libc::close(fd) };
        new
    });
    for (to, from) in moved.into_iter().enumerate() {
        // SAFETY: as above, and `from` is known to nobody else.
        let result = unsafe { libc::dup2(from, to as libc::c_int) };
        if result < 0 {
            stop(4);
        }
        // SAFETY: as above.
        unsafe { libc::close(from) };
    }
    crate::work(None, None)
}

/// A file somebody else has opened for us and given away by its number. None for a number that is no open file, and for
/// those of stdin, stdout and stderr.
pub fn take(fd: RawFd) -> Option<File> {
    // SAFETY: a number, and the call touches no memory. Files we open ourselves are not inherited either.
    if fd <= 2 || unsafe { libc::fcntl(fd, libc::F_SETFD, libc::FD_CLOEXEC) } < 0 {
        return None;
    }
    // SAFETY: it is open, and the line that named it says that it is ours now.
    Some(unsafe { File::from_raw_fd(fd) })
}

pub struct Card {
    pub name: String,
    pub address: Ipv4Addr,
    pub mask: Ipv4Addr,
    pub flags: u32,
}

/// Every IPv4 address of this device. An Android app gets them as well: bionic asks for the addresses alone when the
/// links are forbidden (targetSdk 30 and up), and then for the flags one by one.
pub fn cards() -> io::Result<Vec<Card>> {
    let mut list: *mut libc::ifaddrs = std::ptr::null_mut();
    // SAFETY: getifaddrs writes one pointer there.
    if unsafe { libc::getifaddrs(&mut list) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let mut cards = Vec::new();
    let mut at = list;
    while !at.is_null() {
        // SAFETY: `at` is a member of the list, which is freed only after the loop.
        let one = unsafe { &*at };
        at = one.ifa_next;
        // SAFETY: a name is a C string, an address is null or a sockaddr of its family, and an IPv4 one is a sockaddr_in.
        unsafe {
            if one.ifa_addr.is_null() || one.ifa_name.is_null() || i32::from((*one.ifa_addr).sa_family) != libc::AF_INET {
                continue;
            }
            let ip = |address: *const libc::sockaddr| Ipv4Addr::from(u32::from_be(address.cast::<libc::sockaddr_in>().read_unaligned().sin_addr.s_addr));
            cards.push(Card {
                name: CStr::from_ptr(one.ifa_name).to_string_lossy().into_owned(),
                address: ip(one.ifa_addr),
                mask: if one.ifa_netmask.is_null() { Ipv4Addr::new(255, 255, 255, 0) } else { ip(one.ifa_netmask) },
                flags: one.ifa_flags as u32,
            });
        }
    }
    // SAFETY: the list came from getifaddrs and is not used any more.
    unsafe { libc::freeifaddrs(list) };
    Ok(cards)
}

fn done(result: libc::c_int) -> io::Result<()> {
    if result < 0 { Err(io::Error::last_os_error()) } else { Ok(()) }
}

fn text(name: &str) -> io::Result<CString> {
    CString::new(name).map_err(|_| io::ErrorKind::InvalidInput.into())
}

/// Ends at once, whatever other threads hang in.
pub fn stop(code: i32) -> ! {
    // SAFETY: takes a number and does not return.
    unsafe { libc::_exit(code) }
}

/// Bytes an app may still write there. Asked by path: opening a folder may make a Mac ask the person first.
pub fn room(folder: &Path) -> io::Result<u64> {
    let folder = CString::new(folder.as_os_str().as_bytes()).map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
    // SAFETY: statvfs is a plain struct of numbers, zeros are valid, and the call fills it.
    let mut stat: libc::statvfs = unsafe { std::mem::zeroed() };
    // SAFETY: the C string and `stat` outlive the call.
    done(unsafe { libc::statvfs(folder.as_ptr(), &mut stat) })?;
    Ok((stat.f_bavail as u64).saturating_mul(stat.f_frsize as u64))
}

fn open(folder: &File, name: &str, flags: libc::c_int) -> io::Result<File> {
    let name = text(name)?;
    // SAFETY: an open descriptor and a C string that outlives the call.
    let fd = unsafe { libc::openat(folder.as_raw_fd(), name.as_ptr(), flags | libc::O_NOFOLLOW | libc::O_CLOEXEC, 0o666 as libc::c_uint) };
    done(fd)?;
    // SAFETY: the descriptor is new and nobody else has it.
    Ok(unsafe { File::from_raw_fd(fd) })
}

/// A folder in a folder. A link of that name is an error.
pub fn folder_in(folder: &File, name: &str) -> io::Result<File> {
    open(folder, name, libc::O_RDONLY | libc::O_DIRECTORY)
}

/// A new file. Anything of that name, a link too, is an error.
pub fn new_in(folder: &File, name: &str) -> io::Result<File> {
    open(folder, name, libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL)
}

pub fn make_in(folder: &File, name: &str) -> io::Result<()> {
    let name = text(name)?;
    // SAFETY: as in `open`.
    done(unsafe { libc::mkdirat(folder.as_raw_fd(), name.as_ptr(), 0o777) })
}

pub fn rename_in(from: &File, old: &str, to: &File, new: &str) -> io::Result<()> {
    let (old, new) = (text(old)?, text(new)?);
    // SAFETY: as in `open`.
    done(unsafe { libc::renameat(from.as_raw_fd(), old.as_ptr(), to.as_raw_fd(), new.as_ptr()) })
}

/// As `rename_in`, and an error when something of the new name is there. `Unsupported` where the file system cannot promise
/// it: on the shared storage of Android 11 (16 can), and on some memory sticks.
pub fn rename_new(from: &File, old: &str, to: &File, new: &str) -> io::Result<()> {
    #[cfg(feature = "test")]
    if std::env::var("LARCHIK_LINK_TEST").is_ok_and(|limits| limits.contains("norename=1")) {
        return Err(io::ErrorKind::Unsupported.into());
    }
    let (old, new) = (text(old)?, text(new)?);
    let (from, to) = (from.as_raw_fd(), to.as_raw_fd());
    // SAFETY: as in `open`.
    #[cfg(target_vendor = "apple")]
    let result = unsafe { libc::renameatx_np(from, old.as_ptr(), to, new.as_ptr(), libc::RENAME_EXCL) };
    // SAFETY: as in `open`. Bionic has it since Android 11, and there apps are allowed to call it.
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let result = unsafe { libc::renameat2(from, old.as_ptr(), to, new.as_ptr(), libc::RENAME_NOREPLACE as libc::c_uint) };
    #[cfg(not(any(target_vendor = "apple", target_os = "android", target_os = "linux")))]
    return Err(io::ErrorKind::Unsupported.into());
    done(result).map_err(|error| match error.raw_os_error() {
        Some(libc::EINVAL | libc::ENOSYS | libc::ENOTSUP) => io::ErrorKind::Unsupported.into(),
        _ => error,
    })
}

/// Anything of this name, a link too.
pub fn is_in(folder: &File, name: &str) -> bool {
    let Ok(name) = text(name) else { return false };
    // SAFETY: stat is a plain struct of numbers, zeros are valid, and the call fills it.
    let mut stat: libc::stat = unsafe { std::mem::zeroed() };
    // SAFETY: as in `open`, and `stat` outlives the call.
    unsafe { libc::fstatat(folder.as_raw_fd(), name.as_ptr(), &mut stat, libc::AT_SYMLINK_NOFOLLOW) == 0 }
}

pub fn remove_in(folder: &File, name: &str) -> io::Result<()> {
    let name = text(name)?;
    // SAFETY: as in `open`.
    done(unsafe { libc::unlinkat(folder.as_raw_fd(), name.as_ptr(), 0) })
}

fn poll(fd: RawFd, events: libc::c_short, wait: i32) -> libc::c_short {
    let mut one = libc::pollfd { fd, events, revents: 0 };
    // SAFETY: one struct, and its number is one.
    if unsafe { libc::poll(&mut one, 1, wait) } > 0 { one.revents } else { 0 }
}

/// Somebody is at the door. Closing a listening socket does not wake `accept` everywhere, so it is not waited in.
pub fn ready(socket: &impl AsRawFd, wait: i32) -> bool {
    poll(socket.as_raw_fd(), libc::POLLIN, wait) != 0
}

/// Nobody reads what we say any more. Otherwise it would be noticed only at the next word, and that may be hours away.
pub fn unheard() -> bool {
    // A Mac tells of it only who asks whether there is room.
    poll(1, libc::POLLOUT, 0) & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0
}
