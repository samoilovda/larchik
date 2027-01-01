//! What the program and the app say to each other: lines of fields with tabs between them, see docs/link.md.

use std::io::{self, Write};

pub fn unescape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars();
    while let Some(c) = chars.next() {
        out.push(match c {
            '\\' => match chars.next() {
                Some('n') => '\n',
                Some('r') => '\r',
                Some('t') => '\t',
                Some(other) => other,
                None => '\\',
            },
            c => c,
        });
    }
    out
}

pub fn escape(text: &str, out: &mut String) {
    for c in text.chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c => out.push(c),
        }
    }
}

pub fn line(fields: &[&str]) -> String {
    let mut out = String::with_capacity(64);
    for (i, field) in fields.iter().enumerate() {
        if i > 0 {
            out.push('\t');
        }
        escape(field, &mut out);
    }
    out.push('\n');
    out
}

/// Whole lines, written at once.
pub fn raw(text: &str) {
    let mut out = io::stdout().lock();
    if out.write_all(text.as_bytes()).and_then(|()| out.flush()).is_err() {
        // The app went away: there is nobody to work for.
        crate::end(4);
    }
}

/// `say!("gone", peer)`: anything that can be shown, one field each.
#[macro_export]
macro_rules! say {
    ($($field:expr),+ $(,)?) => { $crate::say::raw(&$crate::say::line(&[$(&$field.to_string()),+])) };
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fields_come_back() {
        let text = "a\tb\\n\nc\r\\";
        let mut out = String::new();
        escape(text, &mut out);
        assert!(!out.contains(['\t', '\n', '\r']));
        assert_eq!(unescape(&out), text);
        assert_eq!(line(&["a", "", "b\tc"]), "a\t\tb\\tc\n");
    }
}
