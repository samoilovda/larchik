fn authority(uri: &str) -> (&str, &str) {
    let Some(rest) = uri.strip_prefix("//") else { return ("", uri) };
    uri.split_at(rest.find('/').map_or(uri.len(), |i| i + 2))
}

// Merge paths before dropping the source catalog. Never normalise a query or fragment.
pub fn resolve(base: &str, link: &str) -> Option<String> {
    if link.split(['/', '?', '#']).next()?.contains(':') { return None; }
    let base = base.split('#').next()?;
    let (scheme, rest) = base.split_once(':')?;
    if link.is_empty() || link.starts_with('#') { return Some(format!("{base}{link}")); }
    if link.starts_with('?') { return Some(format!("{}{link}", base.split('?').next()?)); }
    let (path, suffix) = link.split_at(link.find(['?', '#']).unwrap_or(link.len()));
    let (host, path) = if path.starts_with("//") {
        let (host, path) = authority(path);
        (host, path.to_owned())
    } else {
        let (host, old) = authority(rest.split('?').next()?);
        let dir = old.rsplit_once('/').map_or("", |(dir, _)| dir);
        (host, if path.starts_with('/') { path.to_owned() } else { format!("{dir}/{path}") })
    };
    let mut parts = Vec::new();
    for part in path.split('/') {
        match part {
            "." => (),
            ".." => { if parts.len() > 1 { parts.pop(); } }
            _ => parts.push(part),
        }
    }
    if path.ends_with("/.") || path.ends_with("/..") { parts.push(""); }
    Some(format!("{scheme}:{host}{}{suffix}", parts.join("/")))
}
