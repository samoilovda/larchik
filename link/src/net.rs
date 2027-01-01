//! The networks of this room, and which addresses belong to them.

use std::net::Ipv4Addr;

pub const PORT: u16 = 53317;

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct Network {
    pub address: Ipv4Addr,
    pub mask: Ipv4Addr,
}

/// A private or link-local address. This device itself is not a peer either.
pub fn is_local(address: Ipv4Addr) -> bool {
    address.is_private() || address.is_link_local() || cfg!(feature = "test") && address.is_loopback()
}

/// Operators give private addresses too, a VPN leads far away, and containers are no devices: none is the Wi-Fi of this room.
#[cfg(unix)]
const DISTANT: &[&str] = &[
    "rmnet", "ccmni", "seth", "sipa", "wwan", "pdp", "clat", "v4-", "ppp", "tun", "utun", "tap", "ipsec", "wg", "zt", "feth", "tailscale", "nordlynx", "docker", "veth", "br-", "virbr", "vmnet", "vboxnet",
];

/// Where to listen and announce. The protocol finds devices over IPv4 only, so that is all that is opened.
#[cfg(unix)]
pub fn networks() -> Vec<Network> {
    #[cfg(feature = "test")]
    return crate::sys::cards().unwrap_or_default().into_iter().filter(|card| card.address.is_loopback()).map(|card| Network { address: card.address, mask: Ipv4Addr::new(255, 255, 255, 0) }).collect();
    #[cfg(not(feature = "test"))]
    near(crate::sys::cards().unwrap_or_default())
}

#[cfg(unix)]
#[cfg_attr(feature = "test", allow(dead_code))]
fn near(cards: Vec<crate::sys::Card>) -> Vec<Network> {
    let has = |flags: u32, flag: libc::c_int| flags & flag as u32 != 0;
    let mut networks: Vec<Network> = Vec::new();
    for card in cards {
        // An Android app may be told of no flag but "broadcast", and that is no reason to think the card is down.
        let down = !has(card.flags, libc::IFF_UP) && card.flags & !(libc::IFF_BROADCAST as u32) != 0;
        if down || has(card.flags, libc::IFF_LOOPBACK) || has(card.flags, libc::IFF_POINTOPOINT) || DISTANT.iter().any(|name| card.name.starts_with(name)) || !is_local(card.address) {
            continue;
        }
        let network = Network { address: card.address, mask: card.mask };
        if !networks.contains(&network) {
            networks.push(network);
        }
    }
    networks
}

/// Without a list of cards: the address the system would announce from. Nothing is sent for the question.
#[cfg(not(unix))]
pub fn networks() -> Vec<Network> {
    let address = std::net::UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).and_then(|socket| socket.connect((crate::discover::GROUP, PORT)).and_then(|()| socket.local_addr()));
    match address {
        Ok(std::net::SocketAddr::V4(address)) if is_local(*address.ip()) => vec![Network { address: *address.ip(), mask: Ipv4Addr::new(255, 255, 255, 0) }],
        _ => Vec::new(),
    }
}

/// "192.168.1.5" or "192.168.1.5:53317". Names are not looked up: that would ask a server on the internet.
pub fn typed(text: &str) -> Option<(Ipv4Addr, u16)> {
    let text = text.trim();
    let (address, port) = match text.split_once(':') {
        Some((address, port)) if port.bytes().all(|c| c.is_ascii_digit()) => (address, port.parse().ok()?),
        Some(_) => return None,
        None => (text, PORT),
    };
    let address = address.parse().ok()?;
    (port != 0 && is_local(address)).then_some((address, port))
}

/// Every other address of our own /24, or of less when the network is smaller. Two networks at most.
pub fn neighbours(networks: &[Network]) -> Vec<Ipv4Addr> {
    let mut blocks: Vec<(u32, u32)> = networks.iter().map(|network| (u32::from(network.address), u32::from(network.mask) | 0xFFFF_FF00)).map(|(address, mask)| (address & mask, mask)).collect();
    blocks.dedup();
    blocks.truncate(2);
    let own: Vec<Ipv4Addr> = networks.iter().map(|network| network.address).collect();
    blocks.into_iter().flat_map(|(first, mask)| (first + 1..first | !mask).map(Ipv4Addr::from)).filter(|address| !own.contains(address)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_local_addresses() {
        for good in ["10.0.0.1", "172.16.0.1", "172.31.255.1", "192.168.1.5", "169.254.3.4"] {
            assert!(is_local(good.parse().unwrap()), "{good}");
        }
        for bad in ["8.8.8.8", "172.32.0.1", "192.169.0.1", "100.64.0.1", "0.0.0.0", "224.0.0.167", "255.255.255.255"] {
            assert!(!is_local(bad.parse().unwrap()), "{bad}");
        }
        assert_eq!(is_local(Ipv4Addr::LOCALHOST), cfg!(feature = "test"));
        assert_eq!(typed(" 192.168.1.5:1234 "), Some((Ipv4Addr::new(192, 168, 1, 5), 1234)));
        assert_eq!(typed("10.0.0.2"), Some((Ipv4Addr::new(10, 0, 0, 2), PORT)));
        for bad in ["", "example.com", "8.8.8.8", "192.168.1", "192.168.1.256", "192.168.1.5:0", "192.168.1.5:70000", "192.168.1.5:+80", "192.168.1.5/24", "192.168.1.5:", "[::1]:80", "fe80::1"] {
            assert_eq!(typed(bad), None, "{bad}");
        }
    }

    #[test]
    fn neighbours_are_near() {
        let network = |address: &str, mask: &str| Network { address: address.parse().unwrap(), mask: mask.parse().unwrap() };
        let all = neighbours(&[network("192.168.1.5", "255.255.0.0")]);
        assert_eq!((all.len(), all[0], all[252]), (253, Ipv4Addr::new(192, 168, 1, 1), Ipv4Addr::new(192, 168, 1, 254)));
        assert_eq!(neighbours(&[network("10.0.0.2", "255.255.255.252")]), [Ipv4Addr::new(10, 0, 0, 1)]);
        assert!(neighbours(&[network("10.0.0.2", "255.255.255.255")]).is_empty());
    }

    #[cfg(unix)]
    #[test]
    fn distant_cards_are_left_out() {
        let card = |name: &str, address: &str, flags: libc::c_int| crate::sys::Card { name: name.into(), address: address.parse().unwrap(), mask: Ipv4Addr::new(255, 255, 255, 0), flags: flags as u32 };
        let up = libc::IFF_UP | libc::IFF_BROADCAST;
        let cards = vec![
            card("wlan0", "192.168.1.2", up), card("wlan0", "192.168.1.2", up), card("rmnet_data1", "10.1.1.1", up), card("tun0", "10.8.0.2", up), card("en5", "10.9.0.2", libc::IFF_UP | libc::IFF_POINTOPOINT),
            card("ap0", "192.168.43.1", libc::IFF_BROADCAST), card("eth1", "192.168.7.2", libc::IFF_BROADCAST | libc::IFF_MULTICAST), card("lo", "127.0.0.1", libc::IFF_UP | libc::IFF_LOOPBACK), card("wlan1", "8.8.8.8", up),
        ];
        let names: Vec<String> = near(cards).iter().map(|network| network.address.to_string()).collect();
        assert_eq!(names, ["192.168.1.2", "192.168.43.1"]);
    }
}
