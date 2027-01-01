# Sending between devices

`link/` is one program in Rust for every system Larchik runs on: it finds devices in the local network, receives files and sends them.
It speaks LocalSend protocol v2, so the other side may be LocalSend. The app starts it, talks to it in lines and shows what it says.
It ends when its stdin closes, so nothing stays listening after the app.

    larchik-link run HOME FOLDER     HOME keeps the key and the paired devices, FOLDER is where files come to
    larchik-link forget-all HOME     a new key and no paired devices

Lines are fields with tabs between them, escaped as in `core/src/proto.rs` (`\t`, `\n`, `\r`, `\\`). Unknown lines are passed over by both sides.

## The first lines the app sends

    name TEXT                this device as others see it
    kind mobile|desktop [MODEL]
    words TEXT               names a received text gets, such as "Text"
    start                    only now does it begin to listen and to announce

## Commands

    scan                     ask every address of the network, once
    find ADDRESS[:PORT]      a typed address; only addresses of local networks
    send PEER                then `+ PATH` for each file or folder, then `go`. One parcel at a time for a peer
    accept OFFER [N,N,...]   the numbers of the files to take, all when left out
    decline OFFER
    cancel PARCEL            a parcel coming or going
    pair PEER                begin; the answer is a `code` line on both sides
    match PEER yes|no        the person has compared the codes
    unpair PEER
    folder PATH              where files come to from now on
    networks                 look at the networks again, after a change

## What it says

    ready CODE PORT                          listening; CODE is this device's own code
    off REASON                               not listening: no-network, port, key
    peer PEER NAME KIND MODEL ADDRESS CODE STATE SPEAKS
                                             STATE: new, met (files were exchanged), paired, open (no encryption)
                                             SPEAKS: larchik or localsend. The same PEER again replaces the line before
    gone PEER
    offer OFFER PEER NAME CODE PROVED COUNT BYTES    PROVED: paired, met, shown (a certificate, but a new one), none
    file OFFER N BYTES NAME                  for each, then `asks OFFER`. A paired device is not asked about: no `asks`
    withdrawn OFFER
    began PARCEL in|out PEER COUNT BYTES     for `in` PARCEL is the OFFER; for `out` it answers `go`
    waits PARCEL                             the other person has not answered yet
    at PARCEL BYTES FILES                    progress, at most ten times a second
    kept PARCEL PATH                         a received file, whole and under its final name
    end PARCEL RESULT DONE COUNT [TEXT]      RESULT: whole, part (the other side did not take the rest), nothing, declined,
                                             busy, refused (too many requests), cancelled, broken, room, changed (a file changed
                                             while it was sent), stranger (another certificate), silent (no answer)
    code PEER NNNNNN                         to compare on both screens
    paired PEER | unmatched PEER REASON
    trouble WHAT TEXT                        find, scan, pair, folder: a command that did not work

PEER, OFFER and PARCEL are short names of the program's own, good until it ends.

## Rules

- **The network.** It listens on private IPv4 addresses of local networks only, never on mobile data or a VPN, and turns others away.
  It makes no connection to any other address and looks up no names.
- **Encryption.** TLS with a certificate made on the first start. An encrypted peer is known by the SHA-256 of its certificate: another
  certificate means nothing is sent. A peer without encryption is `open`, and the app warns before sending.
- **Receiving.** Nothing is written before `accept`, except from a paired device. Only the named files, no longer than announced, from the same
  address, each with its own token. Names are cleaned, folders in them too; nothing leaves FOLDER, and no link is followed or made.
  A file is written beside under `.larchik-…` and gets its name when it is whole, never over another. A SHA-256 is checked when there is one.
- **Bounds.** Connections, requests, names, lengths and times all have a limit. After three unanswered or declined requests an address is not
  asked about again until the next start, unless it is paired.

## Pairing

Between two Larchiks, over TLS where both show their certificates, at `/api/larchik/v1/pair`:

1. A sends `commit = SHA-256("larchik-pair-1" | print A | print B | nonce A)`, B answers with nonce B, A shows nonce A, and B checks it.
2. Both show six digits out of `SHA-256("larchik-code-1" | print A | print B | nonce A | nonce B)`.
3. Each person says whether they match. Each side keeps the other's print only when both said yes.

Nonces are 32 random bytes. One pairing at a time, two minutes at most, and after three failures none until the next start. Whoever stands between
the two cannot choose the digits: the nonces are fixed before either is seen.

A paired device sends without being asked about, and only when it has proved its certificate in that very connection.
