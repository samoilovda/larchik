# Bridge

Sends and receives files over local Wi-Fi. It speaks the [LocalSend protocol](https://github.com/localsend/protocol) v2, so the other side can be LocalSend on a phone or a computer, or another Bridge. Android 11 or newer.

Larchik has no internet permission on purpose. Everything that touches the network is in this second app, and it asks for that one permission and no other.

## How it works

- **Only while its screen is open.** Leaving the screen stops the server and any transfer, and the app says so.
- **Receiving**: every request shows who asks, the file names and the total size, and waits for Accept. Files go to `Download/Larchik`. A taken name gets a number. Whole files stay if a transfer breaks off, unfinished ones are removed.
- **Sending**: share files to Bridge from any app, or use it from Larchik's tools. Pick a device from the list. The other side may take only some of the files, and Bridge says how many. Files shared during a transfer wait for its end.
- **Finding devices**: Bridge announces itself every four seconds, and others answer over HTTPS. Hearing the announcements of others takes a multicast permission that Bridge does not have, so it may not see a device that does not answer. Then search the whole network or type the address.

## For Larchik and other callers

Start the activity with `icu.samoilov.archiver.addon.FILES`, or `ACTION_SEND` / `ACTION_SEND_MULTIPLE`, with content URIs in `EXTRA_STREAM` or `ClipData` and a read grant. The activity carries the meta-data `icu.samoilov.archiver.addon` = `1`, a label and a description. `file:` addresses and addresses inside Bridge are ignored. At most 1000 files.

## What it protects from

- The connection is encrypted. When sending, the certificate has to match the fingerprint the device announced, or nothing is sent.
- The server listens on private IPv4 addresses of local networks only, and not on mobile data or a VPN. Others are turned away.
- After Accept the sender can write only the files it named, no longer than announced, from the same address, each with its own token. Names are cleaned, lengths, counts and times are bounded, and a SHA-256 is checked when there is one.
- After three requests in a row without a yes (declined, called off, unanswered or too big) an address gets no further ones on the screen until it is reopened.
- A device that says it uses encryption but gives no usable fingerprint is not listed. An announcement cannot turn a listed encrypted device into an unencrypted one.

## What it does not protect from

- **Someone on the same Wi-Fi who takes another device's name at the first meeting.** Names prove nothing. Between two Bridges compare the codes: each is the first 64 bits of the certificate's SHA-256. After a finished transfer Bridge remembers the code and says "You have exchanged files before"; a familiar name marked "New device" is a reason to look twice.
- LocalSend does not show a certificate when it sends, so an incoming request from it is marked as not proved.
- A device with encryption turned off in LocalSend gets files in the clear, after a warning.
- Someone on the same network can see that Bridge is open, its device name and model, and can keep it busy with connections.
- What is inside the files. Bridge does not check them.

LocalSend's PIN, browser downloads and IPv6 are not supported.

## Build

```bash
./gradlew :bridge:testDebugUnitTest :bridge:lintRelease :bridge:assembleRelease
```

The protocol is in `net/` without any Android classes, and the tests run both sides over loopback with real TLS, along with a peer that breaks the rules. They need `keytool`, which comes with the JDK.

`targetSdk` stays at 36 for now: from 37 on Android asks for one more permission to reach the local network.
