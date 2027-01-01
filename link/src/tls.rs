//! Who a device is: a key and a certificate signed by itself. Local devices have no authority to vouch for them, so what
//! counts is the SHA-256 of the certificate, its print. TLS itself proves that the other side has the key.

use crate::wire::Wire;
use ring::rand::{SecureRandom, SystemRandom};
use ring::signature::{ECDSA_P256_SHA256_ASN1_SIGNING, EcdsaKeyPair, KeyPair};
use ring::digest;
use rustls::client::Resumption;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{CryptoProvider, verify_tls12_signature, verify_tls13_signature};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::{CertificateError, ClientConfig, ClientConnection, DigitallySignedStruct, DistinguishedName, Error, ServerConfig, ServerConnection, SignatureScheme, StreamOwned};
use std::fmt;
use std::io;
use std::net::Ipv4Addr;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

/// The SHA-256 of a certificate.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct Print(pub [u8; 32]);

impl Print {
    /// Some write it in capitals, some put colons in. Anything that is not a SHA-256 is none.
    pub fn read(text: &str) -> Option<Self> {
        let text: String = text.chars().take(200).filter(|c| !matches!(c, ':' | ' ')).collect();
        Some(Self(unhex(&text)?.try_into().ok()?))
    }

    /// The part people can compare by eye: 64 bits, too many to find a second key for by trying.
    pub fn code(&self) -> String {
        let text = hex(&self.0[..8]).to_uppercase();
        format!("{} {} {} {}", &text[..4], &text[4..8], &text[8..12], &text[12..])
    }
}

impl fmt::Display for Print {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&hex(&self.0))
    }
}

pub fn hex(data: &[u8]) -> String {
    data.iter().map(|byte| format!("{byte:02x}")).collect()
}

pub fn unhex(text: &str) -> Option<Vec<u8>> {
    if !text.len().is_multiple_of(2) || !text.bytes().all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    (0..text.len()).step_by(2).map(|at| u8::from_str_radix(&text[at..at + 2], 16).ok()).collect()
}

pub fn sha256(parts: &[&[u8]]) -> [u8; 32] {
    let mut sum = digest::Context::new(&digest::SHA256);
    for part in parts {
        sum.update(part);
    }
    sum.finish().as_ref().try_into().unwrap_or([0; 32])
}

pub fn random<const N: usize>() -> [u8; N] {
    let mut out = [0; N];
    if SystemRandom::new().fill(&mut out).is_err() {
        // Without chance there are no secrets, and nothing here is safe to go on with.
        crate::end(4);
    }
    out
}

/// A piece of DER: a tag, the length, what is inside.
fn der(tag: u8, parts: &[&[u8]]) -> Vec<u8> {
    let inside = parts.concat();
    let mut out = vec![tag];
    match inside.len() {
        n @ 0..128 => out.push(n as u8),
        n @ 128..256 => out.extend([0x81, n as u8]),
        n => out.extend([0x82, (n >> 8) as u8, n as u8]),
    }
    out.extend(inside);
    out
}

/// A new key in PKCS#8 and its certificate: X.509 v3, ECDSA P-256 with SHA-256, a random number, the name Larchik.
pub fn make() -> Option<(Vec<u8>, Vec<u8>)> {
    let chance = SystemRandom::new();
    let key = EcdsaKeyPair::generate_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, &chance).ok()?;
    let pair = EcdsaKeyPair::from_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, key.as_ref(), &chance).ok()?;
    let mut number: [u8; 16] = random();
    // Positive, and not shorter than it looks.
    number[0] = number[0] & 0x7F | 0x40;
    const ECDSA_SHA256: &[u8] = &[0x30, 0x0A, 0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02];
    const P256: &[u8] = &[0x30, 0x13, 0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01, 0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07];
    let name = der(0x30, &[&der(0x31, &[&der(0x30, &[&[0x06, 0x03, 0x55, 0x04, 0x03], &der(0x0C, &[b"Larchik"])])])]);
    // Wide, since the clocks of two devices may disagree.
    let time = der(0x30, &[&der(0x17, &[b"200101000000Z"]), &der(0x17, &[b"491231000000Z"])]);
    let public = der(0x30, &[P256, &der(0x03, &[&[0], pair.public_key().as_ref()])]);
    let body = der(0x30, &[&[0xA0, 3, 2, 1, 2], &der(0x02, &[&number]), ECDSA_SHA256, &name, &time, &name, &public]);
    let signature = pair.sign(&chance, &body).ok()?;
    let certificate = der(0x30, &[&body, ECDSA_SHA256, &der(0x03, &[&[0], signature.as_ref()])]);
    Some((key.as_ref().to_vec(), certificate))
}

pub struct Identity {
    pub print: Print,
    provider: Arc<CryptoProvider>,
    key: PrivateKeyDer<'static>,
    certificate: CertificateDer<'static>,
    server: Arc<ServerConfig>,
}

impl Identity {
    /// None when the two do not belong together.
    pub fn new(key: &[u8], certificate: Vec<u8>) -> Option<Self> {
        // Marked as deprecated for having no defence against quantum computers. The one that has is several times the size of this program.
        #[allow(deprecated)]
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.to_vec()));
        let certificate = CertificateDer::from(certificate);
        let mut server = ServerConfig::builder_with_provider(provider.clone())
            .with_safe_default_protocol_versions()
            .ok()?
            .with_client_cert_verifier(Arc::new(Pin::new(provider.clone(), None)))
            .with_single_cert(vec![certificate.clone()], key.clone_key())
            .ok()?;
        // No resuming: a device has to prove its certificate in this very connection.
        server.send_tls13_tickets = 0;
        server.session_storage = Arc::new(rustls::server::NoServerSessionStorage {});
        Some(Self { print: Print(sha256(&[&certificate])), provider, key, certificate, server: Arc::new(server) })
    }

    pub fn accept(&self, wire: Wire) -> io::Result<StreamOwned<ServerConnection, Wire>> {
        let mut stream = StreamOwned::new(ServerConnection::new(self.server.clone()).map_err(io::Error::other)?, wire);
        while stream.conn.is_handshaking() {
            stream.conn.complete_io(&mut stream.sock)?;
        }
        Ok(stream)
    }

    /// With `expected` any other certificate ends the connection before a word is sent, and the error is `is_stranger`.
    /// Without, whoever is there gets in, and its print is what the person sees: that is how a first meeting works, and
    /// someone on the same network can be the one who is met.
    pub fn connect(&self, wire: Wire, to: Ipv4Addr, expected: Option<&Print>) -> io::Result<(StreamOwned<ClientConnection, Wire>, Print)> {
        let pin = Arc::new(Pin::new(self.provider.clone(), expected.cloned()));
        let mut config = ClientConfig::builder_with_provider(self.provider.clone())
            .with_safe_default_protocol_versions()
            .map_err(io::Error::other)?
            .dangerous()
            .with_custom_certificate_verifier(pin.clone())
            .with_client_auth_cert(vec![self.certificate.clone()], self.key.clone_key())
            .map_err(io::Error::other)?;
        config.resumption = Resumption::disabled();
        let conn = ClientConnection::new(Arc::new(config), ServerName::from(std::net::IpAddr::V4(to))).map_err(io::Error::other)?;
        let mut stream = StreamOwned::new(conn, wire);
        while stream.conn.is_handshaking() {
            if let Err(error) = stream.conn.complete_io(&mut stream.sock) {
                return Err(if pin.wrong.load(Ordering::Relaxed) { io::Error::other(Stranger) } else { error });
            }
        }
        let shown = shown(stream.conn.peer_certificates()).ok_or_else(|| io::Error::other(Stranger))?;
        Ok((stream, shown))
    }
}

pub fn shown(certificates: Option<&[CertificateDer<'_>]>) -> Option<Print> {
    certificates?.first().map(|certificate| Print(sha256(&[certificate])))
}

/// The certificate is not the one that was announced.
#[derive(Debug)]
struct Stranger;

impl fmt::Display for Stranger {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("another certificate")
    }
}

impl std::error::Error for Stranger {}

pub fn is_stranger(error: &io::Error) -> bool {
    error.get_ref().is_some_and(|inner| inner.is::<Stranger>())
}

/// Holds a certificate against the expected print instead of an authority. The signatures are checked as ever: without
/// that anyone could show a certificate that is not his.
#[derive(Debug)]
struct Pin {
    provider: Arc<CryptoProvider>,
    expected: Option<Print>,
    wrong: AtomicBool,
}

impl Pin {
    fn new(provider: Arc<CryptoProvider>, expected: Option<Print>) -> Self {
        Self { provider, expected, wrong: AtomicBool::new(false) }
    }

    fn check(&self, certificate: &CertificateDer<'_>) -> Result<(), Error> {
        if self.expected.as_ref().is_some_and(|expected| expected.0 != sha256(&[certificate])) {
            self.wrong.store(true, Ordering::Relaxed);
            return Err(Error::InvalidCertificate(CertificateError::ApplicationVerificationFailure));
        }
        Ok(())
    }

    fn signed12(&self, message: &[u8], certificate: &CertificateDer<'_>, signature: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        verify_tls12_signature(message, certificate, signature, &self.provider.signature_verification_algorithms)
    }

    fn signed13(&self, message: &[u8], certificate: &CertificateDer<'_>, signature: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        verify_tls13_signature(message, certificate, signature, &self.provider.signature_verification_algorithms)
    }

    fn schemes(&self) -> Vec<SignatureScheme> {
        self.provider.signature_verification_algorithms.supported_schemes()
    }
}

impl ServerCertVerifier for Pin {
    fn verify_server_cert(&self, one: &CertificateDer<'_>, _: &[CertificateDer<'_>], _: &ServerName<'_>, _: &[u8], _: UnixTime) -> Result<ServerCertVerified, Error> {
        self.check(one).map(|()| ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(&self, message: &[u8], one: &CertificateDer<'_>, signature: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        self.signed12(message, one, signature)
    }
    fn verify_tls13_signature(&self, message: &[u8], one: &CertificateDer<'_>, signature: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        self.signed13(message, one, signature)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.schemes()
    }
}

/// Asks for a certificate and lets in who shows none: older LocalSend does not.
impl ClientCertVerifier for Pin {
    fn client_auth_mandatory(&self) -> bool {
        false
    }
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }
    fn verify_client_cert(&self, one: &CertificateDer<'_>, _: &[CertificateDer<'_>], _: UnixTime) -> Result<ClientCertVerified, Error> {
        self.check(one).map(|()| ClientCertVerified::assertion())
    }
    fn verify_tls12_signature(&self, message: &[u8], one: &CertificateDer<'_>, signature: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        self.signed12(message, one, signature)
    }
    fn verify_tls13_signature(&self, message: &[u8], one: &CertificateDer<'_>, signature: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        self.signed13(message, one, signature)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.schemes()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prints_are_read_with_care() {
        let print = Print([0xAB; 32]);
        assert_eq!(print.code(), "ABAB ABAB ABAB ABAB");
        for good in ["ab".repeat(32), "AB".repeat(32), vec!["AB"; 32].join(":")] {
            assert_eq!(Print::read(&good), Some(print.clone()));
        }
        for bad in ["", "ab", &"ab".repeat(33), &"zz".repeat(32), &"я".repeat(32), &"+a".repeat(32)] {
            assert_eq!(Print::read(bad), None, "{bad}");
        }
    }

    #[test]
    fn a_key_fits_its_certificate() {
        let (key, certificate) = make().unwrap();
        let (other, _) = make().unwrap();
        assert!(Identity::new(&key, certificate.clone()).is_some());
        assert!(Identity::new(&other, certificate.clone()).is_none());
        assert!(Identity::new(&key, certificate[1..].to_vec()).is_none());
        assert!(Identity::new(&key[..20], certificate).is_none());
    }
}
