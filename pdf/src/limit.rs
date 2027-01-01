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

struct Heap;

#[global_allocator]
static HEAP: Heap = Heap;
static USED: AtomicUsize = AtomicUsize::new(0);

// SAFETY: forward every allocation and its original layout unchanged. No allocation on failure.
unsafe impl GlobalAlloc for Heap {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        if USED.fetch_add(layout.size(), Relaxed) + layout.size() <= 512 << 20 {
            let ptr = unsafe { System.alloc(layout) };
            if !ptr.is_null() { return ptr; }
        }
        let message = b"X\tThe document is too large.\n";
        unsafe {
            libc::write(1, message.as_ptr().cast(), message.len());
            libc::_exit(4)
        }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) };
        USED.fetch_sub(layout.size(), Relaxed);
    }
}
