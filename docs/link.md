# Sending between devices

`link/` is one program in Rust for every system Larchik runs on: it finds devices in the local network, receives files and sends them.
It speaks LocalSend protocol v2, so the other side may be LocalSend. The app starts it, talks to it in lines and shows what it says.
It ends when its stdin closes, so nothing stays listening after the app.

    larchik-link run HOME FOLDER     HOME keeps the key and the paired devices, FOLDER is where files come to
    larchik-link forget-all HOME     a new key and no paired devices

Lines are fields with tabs between them, escaped as in `core/src/proto.rs` (`\t`, `\n`, `\r`, `\\`). Unknown lines are passed over by both sides.
`native/build-link.sh` builds it, `tests/link/run.sh` checks it.

## The first lines the app sends

    name TEXT                this device as others see it
    kind mobile|desktop [MODEL]
    words TEXT               names a received text gets, such as "Text"
    start                    only now does it begin to listen and to announce

`name`, `kind` and `words` may come again later.

## Commands

    scan                     ask every address of the network, once
    find ADDRESS[:PORT]      a typed address; only addresses of local networks
    send PEER                then `+ PATH` for each file or folder, then `go`. One parcel at a time for a peer.
                             The answer to `go` is `began`, or `trouble send` and nothing else
    accept OFFER [N,N,...]   the numbers of the files to take, all when left out, none when the field is empty
    decline OFFER
    cancel PARCEL            a parcel coming or going; for an OFFER that still asks it is `decline`
    pair PEER                begin; the answer is a `code` line on both sides
    match PEER yes|no        the person has compared the codes. `no` is good at any time, before `code` and after a yes too
    unpair PEER              also one that is only known from `knows`
    folder PATH              where files come to from now on. It is made when the first file comes
    networks                 look at the networks again, after a change

## What it says

    ready CODE PORT                          listening; CODE is this device's own code
    off REASON                               not listening: no-network, port, key. The first two are tried again by itself, after
                                             `key` only `forget-all` helps: the key is damaged or gone, and a new one is not made silently
    knows PEER NAME CODE                     before `ready`: a paired device, here or not. Without it a lost one could not be unpaired
    peer PEER NAME KIND MODEL ADDRESS CODE STATE SPEAKS
                                             STATE: new, met (files were exchanged), paired, open (no encryption)
                                             SPEAKS: larchik or localsend. The same PEER again replaces the line before.
                                             ADDRESS has a port when it is not 53317; CODE is empty for `open`
    gone PEER
    offer OFFER PEER NAME CODE PROVED COUNT BYTES    PROVED: paired, met, shown (a certificate, but a new one), none.
                                             CODE is empty for `none`, and PEER is `-` when who asks is not on the list
    file OFFER N BYTES NAME                  for each, N from 1, then `asks OFFER`. A paired device is not asked about: no `asks`.
                                             NAME may have folders in it, with "/". An offer there is no room for has neither:
                                             `end OFFER room 0 COUNT` follows at once
    withdrawn OFFER                          called off, or not answered in two minutes
    began PARCEL in|out PEER COUNT BYTES     for `in` PARCEL is the OFFER; for `out` it answers `go`.
                                             COUNT is what was accepted, or what is offered. For `out` it comes before any file
                                             is opened; where listing the folders takes long, first with 0 and 0 and then again
    skipped PARCEL COUNT                     links, and folders that could not be read, left out of what is sent
    waits PARCEL                             the other person has not answered yet
    at PARCEL BYTES FILES                    progress, at most ten times a second
    kept PARCEL PATH                         a received file, whole and under its final name
    end PARCEL RESULT DONE COUNT [TEXT]      RESULT: whole, part (the other side did not take the rest), nothing, declined,
                                             busy, refused (too many requests), cancelled, broken, room, changed (a file changed
                                             while it was sent), unreadable (a file here could not be read, the rest went), stranger (another certificate), silent (no answer).
                                             TEXT: `pin` after declined when the other side wants one, HTTP 500 and the like
    code PEER NNNNNN here|there              to compare on both screens, and on which side it was begun
    paired PEER | unmatched PEER REASON      REASON: no (somebody said no), gone, late, busy, limit, stranger, broken
    unpaired PEER                            after the `end … cancelled` of what was coming from it or asking, without a question too
    scanned COUNT                            the scan is over, and so many new ones were found, often 0
    trouble WHAT TEXT                        find, scan, pair, folder, send: a command that did not work, `unpair` too. For `send`: no such peer,
                                             no such path, one parcel at a time

PEER, OFFER and PARCEL are short names of the program's own, good until it ends.

## On Android it is an addon

Larchik itself has no permission for the network and gets none. The addon "Bridge" (`bridge/`) has it, and has no permission for files. It is
an APK with the same key, a service without a window: Larchik binds to it and gets the two ends of this program's stdin and stdout. All the
screens are Larchik's. Without the addon nothing of this is offered.

The program is a library there, `liblink.so`, with one function: `run(in, out)`, both numbers of open files. It has no arguments, so two
more lines come before the others: `home PATH` and `folder PATH`. `forget-all` instead of `start` makes a new key, says `renewed` and ends; if it cannot, it says `off key` before. It runs in a process
of its own, which ends with it.

The addon may write only what it makes itself in `Download`, which is enough for what comes in. What goes out it cannot read, so Larchik opens it:

    send PEER                then for each file `= BYTES TIME NAME PATH` in place of `+ PATH`, then `go`. TIME is in seconds since 1970,
                             NAME is what the other side sees, with "/" for folders; PATH means something to Larchik only
    wants TOKEN PATH         the program says this when it comes to a file, and for the next three ahead; one of each parcel before the other
                             person is asked, so a file may be wanted twice
    given TOKEN [FD]         the answer: an open file to read, the program closes it; without a number it cannot be read.
                             Larchik hands the file over to the service, is told its number there, and writes this line: nobody
                             else writes into that pipe, and the service keeps no copy of it. What is no file of BYTES bytes ends
                             as `changed`, what is none at all or not given in a minute as `unreadable`. One nobody waits for any more is closed

So the part that speaks with the network sees no file but those a person has sent. Larchik hands each out three times at most, and none
after its parcel has ended or six hours have passed.

The Mac app does the same: a service of its own with the network runs `liblink.dylib`, and the window opens the files.

Only an app with the same key can bind to the service: both declare the permission `icu.samoilov.archiver.permission.LINK` for that.

## Rules

- **The network.** It listens on private IPv4 addresses of local networks only, never on mobile data or a VPN, and turns others away.
  It makes no connection to any other address and looks up no names.
- **Encryption.** TLS with a certificate made on the first start. An encrypted peer is known by the SHA-256 of its certificate: another
  certificate means nothing is sent. A peer without encryption is `open`, and the app warns before sending.
- **Receiving.** Nothing is written before `accept`, except from a paired device. Only the named files, no longer than announced, from the same
  address, each with its own token, and under the certificate that asked if it showed one. Names are cleaned, folders in them too; nothing
  leaves FOLDER, and no link is followed or made. A file is written in FOLDER under `.larchik-link-…` and gets its name when it is whole, never
  over another. A SHA-256 is checked when there is one. What lands in FOLDER itself has no dot in front, and a folder is made anew,
  "Photos (1)" when there is one: a parcel does not mix with what was there. What a killed program left half written goes at the next start,
  in the folders of that time too: HOME has a list of them while the program runs. A file of 1 MB or more is on the disk before `kept`; smaller
  ones are not waited for, and a power cut right after may take them.
- **Sending.** A folder goes as names with "/" in them, as LocalSend does it. Links in it are left out, `.DS_Store`, `._*` and `.larchik-*` too, and empty
  folders do not exist for the protocol. An `.app` is a folder like others, and without its links it may not start on the other side.
  Names go in NFC. A file of each folder is opened before the other person is asked, since a Mac may have to ask the person here first.
- **The end.** When stdin closes, commands already given are carried out and the program is gone within three seconds, whatever hangs.
- **Who is listed.** At most five devices of one address that are not paired, unless the person looks for them. Announcements lead us to no port below
  1024 and to no printer (9100 to 9109), and to one address three times in ten seconds at most.
- **Finding.** It announces itself every four seconds at first, then every ten. What others announce is only words: a device is listed when
  a connection to it has shown the certificate it named. A Larchik adds `"larchik": 1` to what it says of itself; LocalSend passes over it.
- **A Mac that refuses the local network** (macOS 15 and newer) is not told apart: sending fails with "no route to host", and so it does
  behind some VPNs and firewalls. The app gets `ready` all the same. When nobody is found it should point to the setting itself.
- **Bounds.** At most 10,000 files in a parcel and 8 MB for the list of them: more gets HTTP 413, and a Larchik that sends says
  `broken`, `too many files`. Connections, requests, names, lengths and times all have a limit. A parcel that brings neither 64 KB nor ten files in
  a minute is ended. Room is counted with what other open parcels may still bring. Whatever strangers send, all together cost less than 100 MB of
  memory (`tests/link/hostile.py`): one long list is read at a time, and it counts as a request from its first byte. After three unanswered or declined requests an address is not
  asked about again until the next start, unless it is paired.

## Pairing

Between two Larchiks, over one TLS 1.3 connection where both show their certificates, at `/api/larchik/v1/pair`:

1. A sends `commit = SHA-256("larchik-pair-1" | print A | print B | nonce A)`, B answers with nonce B, A shows nonce A, and B checks it.
2. Both show six digits out of `SHA-256("larchik-code-1" | print A | print B | nonce A | nonce B)`.
3. Each person says whether they match. Each side keeps the other's print only when both said yes.

Prints are the 32 bytes of the SHA-256, nonces 32 random bytes, and the digits the first 8 bytes of the sum as a big-endian number modulo
1,000,000. The messages are in `link/src/pair.rs`. One pairing at a time, two minutes at most. Whoever stands between the two cannot choose the
digits: the nonces are fixed before either is seen. But it knows the digits of B before B shows them and may leave when they do not suit, so
every pairing counts as a failure from the moment a nonce is out until both have said yes. After three failures there are none until the
next start, counted apart for those begun here and those begun by others. When both begin at once, the request of the greater print stands.
After a pairing that came to nothing others can begin none for ten seconds (`busy`), so that nobody cuts one and stands in its place while the
person still looks at the digits. When `code` says `there`, the app should say that the other device asked.

A paired device sends without being asked about, and only when it has proved its certificate in that very connection.

## What it does not protect from

- **Someone on the same network at a first meeting.** A name proves nothing, and anyone may take one. What helps is comparing CODE on both
  screens, or pairing. `new` beside a familiar name is a reason to look twice.
- **Saying yes without comparing.** A man in the middle gets through a pairing when both people confirm digits they did not read, and
  otherwise once in a million, with three tries on each side.
- **A paired device in other hands.** It may fill the folder down to the reserve of 64 MB until it is unpaired here. Unpairing is not told to the other side.
- **Who can read HOME.** The key lies there in a file, and whoever copies it is this device. It is not in the key store of the system.
- **A nuisance.** Someone on the network can see that a Larchik is there, its name and model, can keep it busy with connections, come to the
  screen three times from each address, and use up the three pairings others may begin.
- A LocalSend with encryption turned off gets files in the clear, and an older one does not prove who it is when it sends.
- A recording of the traffic kept until there are quantum computers: the key exchange is X25519 or P-256.
- What is inside the files. Nothing is checked, and on a Mac they get no quarantine mark.
- On Windows a link put into the folder in the very moment a file is saved: there the program looks before each step, and elsewhere it holds
  the folder open.
