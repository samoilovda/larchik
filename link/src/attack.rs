//! What an independent reviewer tried: certificates shown without their keys, sessions resumed, and a great many broken texts.

use crate::{http, json, messages, names, time, tls, wire::Wire};
use rustls::{
    client::{ResolvesClientCert, Resumption},
    pki_types::*,
    server::{ClientHello, ResolvesServerCert},
    sign::CertifiedKey,
    *,
};
use std::{
    io::{Read, Write},
    net::{TcpListener, TcpStream},
    sync::Arc,
    time::{Duration, Instant},
};
#[derive(Debug)]
struct Any;
impl client::danger::ServerCertVerifier for Any {
    fn verify_server_cert(&self, _: &CertificateDer<'_>, _: &[CertificateDer<'_>], _: &ServerName<'_>, _: &[u8], _: UnixTime) -> Result<client::danger::ServerCertVerified, Error> {
        Ok(client::danger::ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(&self, _: &[u8], _: &CertificateDer<'_>, _: &DigitallySignedStruct) -> Result<client::danger::HandshakeSignatureValid, Error> {
        Ok(client::danger::HandshakeSignatureValid::assertion())
    }
    fn verify_tls13_signature(&self, _: &[u8], _: &CertificateDer<'_>, _: &DigitallySignedStruct) -> Result<client::danger::HandshakeSignatureValid, Error> {
        Ok(client::danger::HandshakeSignatureValid::assertion())
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![SignatureScheme::ECDSA_NISTP256_SHA256]
    }
}
#[derive(Debug)]
struct Fixed(Arc<CertifiedKey>);
impl ResolvesClientCert for Fixed {
    fn resolve(&self, _: &[&[u8]], _: &[SignatureScheme]) -> Option<Arc<CertifiedKey>> {
        Some(self.0.clone())
    }
    fn has_certs(&self) -> bool {
        true
    }
}
impl ResolvesServerCert for Fixed {
    fn resolve(&self, _: ClientHello<'_>) -> Option<Arc<CertifiedKey>> {
        Some(self.0.clone())
    }
}
#[allow(deprecated)]
fn prov() -> Arc<crypto::CryptoProvider> {
    Arc::new(crypto::ring::default_provider())
}
fn mixed(cert: &[u8], key: &[u8]) -> Arc<Fixed> {
    let k = prov().key_provider.load_private_key(PrivateKeyDer::Pkcs8(key.to_vec().into())).unwrap();
    Arc::new(Fixed(Arc::new(CertifiedKey::new(vec![CertificateDer::from(cert.to_vec())], k))))
}
fn wire(s: TcpStream) -> Wire {
    Wire::new(s, Duration::from_secs(3), Some(Instant::now() + Duration::from_secs(3))).unwrap()
}
fn pipe() -> (TcpStream, TcpStream) {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let c = TcpStream::connect(l.local_addr().unwrap()).unwrap();
    (c, l.accept().unwrap().0)
}
#[test]
fn stolen_certificates() {
    let (vk, vc) = tls::make().unwrap();
    let (ok, oc) = tls::make().unwrap();
    for v in [&version::TLS12, &version::TLS13] {
        for honest in [true, false] {
            // client side: shows the certificate of a paired device
            let id = tls::Identity::new(&ok, oc.clone()).unwrap();
            let (c, s) = pipe();
            let t = std::thread::spawn(move || id.accept(wire(s)).map(|x| tls::shown(x.conn.peer_certificates())));
            let cfg = ClientConfig::builder_with_provider(prov())
                .with_protocol_versions(&[v])
                .unwrap()
                .dangerous()
                .with_custom_certificate_verifier(Arc::new(Any))
                .with_client_cert_resolver(mixed(&vc, if honest { &vk } else { &ok }));
            let mut st = StreamOwned::new(ClientConnection::new(Arc::new(cfg), ServerName::from(std::net::IpAddr::from([127, 0, 0, 1]))).unwrap(), c);
            let _ = st.write_all(b"x");
            let _ = st.flush();
            let r = t.join().unwrap();
            println!(
                "{v:?} client honest={honest} accepted={} print_is_victim={}",
                r.is_ok(),
                r.as_ref().ok().cloned().flatten() == Some(tls::Print(tls::sha256(&[&vc])))
            );
            assert_eq!(r.is_ok(), honest);
            // server side: shows the pinned certificate without its key
            let (c, s) = pipe();
            let scfg = ServerConfig::builder_with_provider(prov())
                .with_protocol_versions(&[v])
                .unwrap()
                .with_no_client_auth()
                .with_cert_resolver(mixed(&vc, if honest { &vk } else { &ok }));
            let t = std::thread::spawn(move || {
                let mut s = StreamOwned::new(ServerConnection::new(Arc::new(scfg)).unwrap(), s);
                let mut b = [0; 1];
                let _ = s.read(&mut b);
            });
            let id = tls::Identity::new(&ok, oc.clone()).unwrap();
            let p = tls::Print(tls::sha256(&[&vc]));
            let r = id.connect(wire(c), std::net::Ipv4Addr::LOCALHOST, Some(&p)).is_ok();
            println!("{v:?} server honest={honest} accepted={r}");
            assert_eq!(r, honest);
            t.join().unwrap();
        }
    }
    // resumption: a client that wants it
    for v in [&version::TLS12, &version::TLS13] {
        let id = Arc::new(tls::Identity::new(&ok, oc.clone()).unwrap());
        let mut cfg = ClientConfig::builder_with_provider(prov())
            .with_protocol_versions(&[v])
            .unwrap()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(Any))
            .with_client_cert_resolver(mixed(&vc, &vk));
        cfg.resumption = Resumption::in_memory_sessions(8);
        cfg.enable_early_data = true;
        let cfg = Arc::new(cfg);
        for _ in 0..3 {
            let (c, s) = pipe();
            let id = id.clone();
            let t = std::thread::spawn(move || {
                let mut s = id.accept(wire(s)).unwrap();
                s.write_all(b"hi").unwrap();
                s.flush().unwrap();
                s.conn.handshake_kind()
            });
            let mut st = StreamOwned::new(ClientConnection::new(cfg.clone(), ServerName::from(std::net::IpAddr::from([127, 0, 0, 1]))).unwrap(), c);
            assert!(st.conn.early_data().is_none());
            let mut b = [0; 2];
            st.read_exact(&mut b).unwrap();
            let k = t.join().unwrap();
            println!("{v:?} handshake {k:?}");
            assert!(k != Some(HandshakeKind::Resumed));
        }
    }
}
struct R(u64);
impl R {
    fn n(&mut self, m: usize) -> usize {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        (self.0 % (m as u64)) as usize
    }
}
fn mutate(r: &mut R, seed: &[u8], dict: &[&[u8]]) -> Vec<u8> {
    let mut v = seed.to_vec();
    for _ in 0..1 + r.n(6) {
        let at = r.n(v.len() + 1);
        match r.n(6) {
            0 => {
                if at < v.len() {
                    v[at] = r.n(256) as u8
                }
            }
            1 => {
                let e = (at + r.n(12)).min(v.len());
                v.drain(at..e);
            }
            2 | 3 => {
                let d = dict[r.n(dict.len())];
                v.splice(at..at, d.iter().copied());
            }
            4 => {
                let e = (at + r.n(40)).min(v.len());
                let c = v[at..e].to_vec();
                v.splice(at..at, c);
            }
            _ => v.truncate(at),
        }
    }
    v
}
#[test]
fn fuzz() {
    let mut r = R(0x1234_5678_9abc_def1);
    let end = Instant::now() + Duration::from_secs(2);
    let mut n = 0u64;
    let mut ok = [0u64; 4];
    let j: &[&[u8]] = &[
        b"\"",
        b"{",
        b"}",
        b"[",
        b"]",
        b",",
        b":",
        b"\\u",
        b"\\ud800",
        b"\\udc00",
        b"\\uD83D\\uDE00",
        b"-",
        b"1e999",
        b"9223372036854775807",
        b"18446744073709551615",
        b"null",
        b"true",
        b"../",
        b"..\\",
        b"/",
        b"CON",
        b".",
        b" ",
        b"\xe2\x80\xae",
        b"\xcc\x86",
        b"\xf0\x9f\x98\x80",
        b"9999-12-31T23:59:60+99:99",
        b"0000-01-01T00:00:00Z",
        b".larchik-link-",
    ];
    let h: &[&[u8]] = &[
        b"\r\n",
        b"\n",
        b"\r",
        b":",
        b" ",
        b"\t",
        b"Content-Length: 5\r\n",
        b"Transfer-Encoding: chunked\r\n",
        b"ffffffffffffffff",
        b"fffffffffffffff\r\n",
        b"999999999999999999",
        b"%",
        b"%00",
        b"%ff",
        b"&",
        b"=",
        b"?",
        b"0\r\n\r\n",
        b";",
        b"HTTP/1.1",
    ];
    let offer=br#"{"info":{"alias":"a","version":"2.0","deviceModel":null,"deviceType":"mobile","fingerprint":"x","port":53317,"protocol":"https"},"files":{"1":{"id":"1","fileName":"d/a.txt","size":5,"fileType":"text/plain","preview":"q","metadata":{"modified":"2020-01-01T00:00:00.123456+01:00"}},"2":{"fileName":"D/A.txt","size":6}}}"#;
    let req = b"POST /api/localsend/v2/upload?sessionId=a&fileId=b%20c HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n3;x=y\r\nabc\r\n0\r\n\r\n";
    while Instant::now() < end {
        n += 1;
        if let Ok(t) = String::from_utf8(mutate(&mut r, offer, j)) {
            if let Ok((_, f)) = messages::read_offer(&t, 50, "Text") {
                ok[0] += 1;
                let mut low = std::collections::HashSet::new();
                for x in f {
                    let _ = x.modified.and_then(time::write);
                    assert!(low.insert(x.name.to_lowercase()), "{t}");
                    for (i, p) in x.name.split('/').enumerate() {
                        assert!(
                            !p.is_empty() && p != "." && p != ".." && p.len() <= 215 && !p.ends_with(['.', ' ']) && !p.contains(['\\', ':', '\0', '\n', '\t']) && (i > 0 || !p.starts_with('.')),
                            "{p:?} {t}"
                        );
                    }
                }
            }
            let mut q = json::Reader::new(&t);
            if q.skip().is_ok() {
                ok[1] += 1
            }
        }
        let m = mutate(&mut r, req, h);
        let mut i = &m[..];
        if let Ok(q) = http::Request::read(&mut i) {
            ok[2] += 1;
            if let Ok(mut b) = http::Body::of(&q.head, false) {
                let _ = b.text(&mut i, 1000);
            }
        }
        let mut i = &m[..];
        let _ = http::Reply::read(&mut i, 1000);
        let d = mutate(&mut r, b"2020-02-29T12:34:56.789+01:00", &[b"0", b"9", b"-", b"+", b"Z", b":", b"."]);
        if let Ok(s) = std::str::from_utf8(&d) {
            if let Some(t) = time::read(s) {
                ok[3] += 1;
                let _ = time::write(t);
            }
        }
        let raw: String = (0..r.n(30))
            .map(|_| char::from_u32([46, 47, 92, 32, 0x202e, 0x301, 0xa0, 65, 0x1F600, 58, 0x130, 0xdf][r.n(12)] as u32).unwrap())
            .collect();
        let p = names::safe_path(&raw);
        assert!(p.iter().all(|x| !x.is_empty() && x != ".." && x != "." && !x.contains(['/', '\\'])), "{raw:?} {p:?}");
        let _ = names::safe_text(&raw, 5);
        let _ = tls::Print::read(&raw);
    }
    assert!(n > 1000 && ok.iter().all(|count| *count > 0), "{n} rounds, read {ok:?}");
}
