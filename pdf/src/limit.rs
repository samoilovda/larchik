#![allow(unsafe_code)]

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};

pub fn memory() -> std::io::Result<()> {
    // Android's allocator reserves many gigabytes of addresses it never touches, so RLIMIT_AS would kill it at the start.
    #[cfg(not(target_os = "macos"))]
    {
        let limit = libc::rlimit { rlim_cur: 1024 << 20, rlim_max: 1024 << 20 };
        // SAFETY: the kernel only reads this initialized structure during the call.
        if unsafe { libc::setrlimit(libc::RLIMIT_DATA, &limit) } != 0 {
            return Err(std::io::Error::last_os_error());
        }
    }
    Ok(())
}

const MOST: usize = 512 << 20;

fn take(size: usize) -> bool {
    USED.fetch_add(size, Relaxed).checked_add(size).is_some_and(|used| used <= MOST)
}

fn refuse() -> ! {
    let message = b"X\tThe document is too large.\n";
    // SAFETY: the message outlives the call, and nothing runs after the exit.
    unsafe {
        libc::write(1, message.as_ptr().cast(), message.len());
        libc::_exit(4)
    }
}

struct Heap;

#[global_allocator]
static HEAP: Heap = Heap;
static USED: AtomicUsize = AtomicUsize::new(0);

// SAFETY: forward every allocation and its original layout unchanged. No allocation on failure.
unsafe impl GlobalAlloc for Heap {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        if take(layout.size()) {
            let ptr = unsafe { System.alloc(layout) };
            if !ptr.is_null() { return ptr; }
        }
        refuse()
    }

    // Without this a growing buffer would count, and take, its old and its new size at once.
    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        if take(size.saturating_sub(layout.size())) {
            let new = unsafe { System.realloc(ptr, layout, size) };
            if !new.is_null() {
                USED.fetch_sub(layout.size().saturating_sub(size), Relaxed);
                return new;
            }
        }
        refuse()
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) };
        USED.fetch_sub(layout.size(), Relaxed);
    }
}
