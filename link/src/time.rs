//! The times in the protocol: RFC 3339, "2021-01-01T12:34:56Z".

use std::time::{Duration, SystemTime, UNIX_EPOCH};

pub fn write(time: SystemTime) -> Option<String> {
    let (seconds, nanos) = match time.duration_since(UNIX_EPOCH) {
        Ok(since) => (i64::try_from(since.as_secs()).ok()?, since.subsec_nanos()),
        // Before 1970 the fraction counts backwards. Nobody misses it.
        Err(before) => (-i64::try_from(before.duration().as_secs()).ok()?, 0),
    };
    let (day, second) = (seconds.div_euclid(86400), seconds.rem_euclid(86400));
    let (year, month, date) = date(day);
    if !(0..=9999).contains(&year) {
        return None;
    }
    let fraction = if nanos == 0 { String::new() } else { format!(".{:06}", nanos / 1000) };
    Some(format!("{year:04}-{month:02}-{date:02}T{:02}:{:02}:{:02}{fraction}Z", second / 3600, second / 60 % 60, second % 60))
}

pub fn read(text: &str) -> Option<SystemTime> {
    let b = text.as_bytes();
    if b.len() < 20 || b.len() > 40 || !text.is_ascii() || b[4] != b'-' || b[7] != b'-' || !matches!(b[10], b'T' | b't' | b' ') || b[13] != b':' || b[16] != b':' {
        return None;
    }
    let number = |from: usize, to: usize| b[from..to].iter().try_fold(0i64, |n, d| d.is_ascii_digit().then(|| n * 10 + i64::from(d - b'0')));
    let (year, month, date) = (number(0, 4)?, number(5, 7)?, number(8, 10)?);
    let (hour, minute, second) = (number(11, 13)?, number(14, 16)?, number(17, 19)?);
    if !(1..=12).contains(&month) || !(1..=31).contains(&date) || hour > 23 || minute > 59 || second > 60 {
        return None;
    }
    let mut at = 19;
    let mut nanos = 0;
    if b[at] == b'.' {
        at += 1;
        let from = at;
        let mut unit = 100_000_000;
        while at < b.len() && b[at].is_ascii_digit() {
            nanos += u32::from(b[at] - b'0') * unit;
            unit /= 10;
            at += 1;
        }
        if at == from {
            return None;
        }
    }
    let shift = match b.get(at)? {
        b'Z' | b'z' if at + 1 == b.len() => 0,
        sign @ (b'+' | b'-') if at + 6 == b.len() && b[at + 3] == b':' => {
            let minutes = number(at + 1, at + 3)? * 60 + number(at + 4, at + 6)?;
            if *sign == b'+' { -minutes } else { minutes }
        }
        _ => return None,
    };
    let seconds = days(year, month, date) * 86400 + hour * 3600 + minute * 60 + second + shift * 60;
    let whole = Duration::from_secs(seconds.unsigned_abs());
    let time = if seconds < 0 { UNIX_EPOCH.checked_sub(whole)? } else { UNIX_EPOCH.checked_add(whole)? };
    time.checked_add(Duration::from_nanos(u64::from(nanos)))
}

/// Days since 1970 in the Gregorian calendar, by the well-known arithmetic on years that begin in March.
fn days(year: i64, month: i64, date: i64) -> i64 {
    let year = if month <= 2 { year - 1 } else { year };
    let era = year.div_euclid(400);
    let of_era = year.rem_euclid(400);
    let of_year = (153 * ((month + 9) % 12) + 2) / 5 + date - 1;
    era * 146_097 + of_era * 365 + of_era / 4 - of_era / 100 + of_year - 719_468
}

fn date(day: i64) -> (i64, i64, i64) {
    let day = day + 719_468;
    let era = day.div_euclid(146_097);
    let of_era = day.rem_euclid(146_097);
    let year = (of_era - of_era / 1460 + of_era / 36524 - of_era / 146_096) / 365;
    let of_year = of_era - (365 * year + year / 4 - year / 100);
    let month = (5 * of_year + 2) / 153;
    let date = of_year - (153 * month + 2) / 5 + 1;
    let month = if month < 10 { month + 3 } else { month - 9 };
    (era * 400 + year + i64::from(month <= 2), month, date)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn times_come_back() {
        for (text, seconds) in [("1970-01-01T00:00:00Z", 0), ("2000-02-29T12:00:00Z", 951_825_600), ("2027-01-01T00:00:00Z", 1_798_761_600), ("2100-03-01T00:00:00Z", 4_107_542_400)] {
            let time = UNIX_EPOCH + Duration::from_secs(seconds);
            assert_eq!(read(text), Some(time), "{text}");
            assert_eq!(write(time).as_deref(), Some(text));
        }
        assert_eq!(read("2000-01-01T01:00:00+01:00"), read("2000-01-01T00:00:00Z"));
        assert_eq!(read("1969-12-31T23:59:59Z"), Some(UNIX_EPOCH - Duration::from_secs(1)));
        let fine = UNIX_EPOCH + Duration::new(1_600_000_000, 123_456_000);
        assert_eq!(read(&write(fine).unwrap()), Some(fine));
        for bad in ["", "yesterday", "2000-01-01T00:00:00", "2000-13-01T00:00:00Z", "2000-01-01T00:00:00.Z", "2000-01-01T00:00:00+1", "2000-01-01T25:00:00Z", "2000-01-01T00:00:00Zjunk", "+200-01-01T00:00:00Z", "２０００-01-01T00:00"] {
            assert_eq!(read(bad), None, "{bad}");
        }
    }
}
