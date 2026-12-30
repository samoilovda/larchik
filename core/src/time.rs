//! ZIP keeps the wall clock of whoever packed it, so the phone's own time zone has to be asked.
#![allow(unsafe_code)]

/// Unix time of a local date and time.
pub fn from_local(year: i32, month: i32, day: i32, hour: i32, minute: i32, second: i32) -> Option<i64> {
    // SAFETY: tm is a plain struct of numbers (and a pointer that mktime only writes), zeros are valid.
    let mut tm: libc::tm = unsafe { std::mem::zeroed() };
    tm.tm_year = year - 1900;
    tm.tm_mon = month - 1;
    tm.tm_mday = day;
    tm.tm_hour = hour;
    tm.tm_min = minute;
    tm.tm_sec = second;
    tm.tm_isdst = -1;
    // SAFETY: tm outlives the call.
    let time = unsafe { libc::mktime(&mut tm) };
    (time != -1).then_some(time as i64)
}

/// Year, month, day, hour, minute, second of the local clock.
pub fn to_local(time: i64) -> Option<[i32; 6]> {
    let time = time as libc::time_t;
    // SAFETY: as above.
    let mut tm: libc::tm = unsafe { std::mem::zeroed() };
    // SAFETY: both pointers are valid for the call, and localtime_r keeps neither.
    let done = unsafe { libc::localtime_r(&time, &mut tm) };
    (!done.is_null()).then_some([tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday, tm.tm_hour, tm.tm_min, tm.tm_sec])
}
