# The safe: format 1

A safe is one encrypted file that holds a tree of files and folders, and snapshots of folders on the phone.
The code is in `core/src/safe/`, the commands are listed at the top of `core/src/main.rs`.
Where this page and the code disagree, one of them has a bug.

All numbers are little-endian. `HMAC` is HMAC-SHA-256, `seal` is XChaCha20-Poly1305 (24-byte nonce, 16-byte tag at the end).
Nonces are always new random bytes from the system, never counters: two copies of one safe may be changed on
different days, and counters would then repeat.

## Layout

| Offset | Size | What |
|---|---|---|
| 0 | 16384 | header slot 0: one 4096-byte header block, four times |
| 16384 | 16384 | header slot 1, the same |
| 32768 | to the end | records, one after another |

The file only grows, apart from the two header slots. Every change, called a commit, does this:

1. cuts off what an unfinished change left after the committed end (if one header slot is broken, it is not known whose bytes those are:
   they stay, and the change goes after them);
2. appends new chunks and folder nodes, then index A, a second copy of the new nodes, index B;
3. syncs the file;
4. writes the header slot that is **not** the current one, with the next sequence number;
5. syncs again.

Nothing the current state uses is ever overwritten. The reader takes the valid header block with the highest sequence
number, so a kill or a power loss before step 4 leaves the old state, and after it the new one. During step 4 each block
is either valid or not; one valid new block is enough, because its data was synced in step 3.

### Header block, 4096 bytes

| Offset | Size | What |
|---|---|---|
| 0 | 8 | `LARCHIK` 0x1A |
| 8 | 4 | format version, 1 |
| 12 | 4 | zero |
| 16 | 16 | safe id, random, for life |
| 32 | 8 | sequence number, grows by one with every header written |
| 40 | 8 | committed end: where the next commit starts |
| 48 | 40 | index A: offset (8), length (8), nonce (24) |
| 88 | 40 | index B, the same |
| 128 | 1024 | 8 key slots of 128 bytes |
| 1152 | 2880 | zero |
| 4032 | 32 | `HMAC(header key, bytes 0..4032)` |
| 4064 | 32 | SHA-256 of bytes 0..4064 |

The SHA-256 has no key and protects from nobody. It tells a torn or damaged block from a wrong password before the
password is known. The HMAC is what proves the header.

### Key slot, 128 bytes

| Offset | Size | What |
|---|---|---|
| 0 | 4 | 0 empty (then all 128 bytes are zero), 1 Argon2id |
| 4 | 4 | memory, KiB |
| 8 | 4 | passes |
| 12 | 4 | lanes, always 1 |
| 16 | 16 | salt |
| 32 | 24 | nonce |
| 56 | 48 | the sealed master key |
| 104 | 24 | zero |

Format 1 writes only slot 0. A reader tries every used slot, so that more passwords can be added without a new format.

### Records

A chunk or node is `nonce (24) | seal(method (1) | data)`. Method 0 is data as it is, 1 is raw deflate. Lengths are not
written beside the records, only in the index: without the key the records are one run of random-looking bytes, and where
one ends cannot be seen.

An index is `seal(body)`, its nonce is in the header. The body:

- root node of the current tree (32), number for the next snapshot (8);
- count of snapshots (4), then for each: number (8), Unix time (8), files (8), bytes (8), files left out (4), root node (32), label length (2), label;
- count of records (4), then for each: name (32), kind (1: 1 data, 2 node), offset (8), offset of the second copy or 0 (8), stored length (4), plain length (4);
- zeros. They end both indexes at a multiple of 4096, and make index A at least 4096 long.

Nodes and the index are kept twice because one bad byte there would otherwise cost a folder or the whole safe. Between the
two copies there is always at least one 4096-byte sector. Data is kept once.

A node is one folder: count (4), then entries sorted by the bytes of their names, without repeats:
kind (1: 1 file, 2 folder), flags (1), name length (2), name, modified (8 seconds, 4 nanoseconds), changed (the same), then
for a file its size (8), the count of chunks (4) and their names (32 each), and for a folder its node (32).
"Changed" is the inode time and flag 1 says that both times were at least three seconds old when the file was read. Only
snapshots use them: they decide if a file may be skipped next time.

### Limits

Data chunk 4 MiB, node 256 MiB, name 255 bytes, depth 200 folders, 4 million entries in one walk. Every length is checked
before memory is taken for it, and unpacking stops at the plain length from the index.

## Keys

```
password key  = Argon2id(password, salt, memory, passes, 1 lane, version 0x13), 32 bytes
wrap key      = HMAC(password key, "larchik-safe/1/wrap" | 0 | safe id)
master key    = 32 random bytes
sealed master = seal(wrap key, nonce, master key, aad = "larchik-safe/1/wrap" | 0 | safe id | bytes 0..32 of the key slot)

X key         = HMAC(master key, "larchik-safe/1/X" | 0 | safe id)      X = header, index, chunk, name, cut
```

| Key | Use |
|---|---|
| header | HMAC of the header block |
| index | seals the indexes; aad = `A` or `B` |
| chunk | seals chunks and nodes; aad = kind (1), name (32), plain length (4) |
| name | name of a record = `HMAC(name key, kind | plain data)` |
| cut | the table for cutting files: entry i = first 8 bytes of `HMAC(cut key, i as one byte)` |

The password is the UTF-8 bytes that come in. The app should give it in one Unicode form (NFC), or the same letters typed on
another keyboard may not open the safe.

**Session key.** `safe-open` gives out the master key in hex, and later commands take it. It opens the safe for good, whatever
happens to the password, so it belongs only in the memory of the app.

**Argon2id.** 256 MiB and 3 passes when twice that memory is free, otherwise 128 MiB and 6, or 64 MiB and 12. A file may ask for
64 MiB to 1 GiB, 3 to 16 passes, and not more than 4 GiB of memory times passes. Anything else is refused before any work.

## Cutting

FastCDC with a rolling 64-bit gear hash, its table made from the cut key: at least 256 KiB, at most 4 MiB, around 1 MiB. Up to
1 MiB a cut needs 22 zero top bits, after that 18. The hash starts 64 bytes before the minimum.
A chunk is stored once, whatever file it comes from. Before a chunk already present is trusted again, it is read back; a
damaged one is replaced, which mends every file that uses it. This goes also for a file a snapshot skips because its size and
times are the same: its chunks are read, and if one is damaged the file is read again.
Files and folders named `.larchik-…`, which are the unfinished work and the trash of Larchik, and the safe itself are left out of what
is put in, without a word. After a change of the key the chunks keep their old boundaries, so a file added again then takes its room anew.

Chunks are compressed one by one (deflate), and only if the first 64 KiB show that it helps.

## What each thing protects

| Attack or accident | What catches it |
|---|---|
| Changed byte in a record | Poly1305 tag |
| A record put in place of another | its name is in the aad, and the name is checked again against the data |
| Chunks reordered, removed or added in a file | the node lists them in order, and the node is named by its content |
| A node from another state | its parent, and at the top the index, names it |
| An index from another state or another copy of this safe | its random nonce is in the header, under the HMAC |
| A piece of another safe | every key comes from that safe's own master key and id |
| Truncation | lengths and offsets are in the index; the committed end is in the header |
| Weaker Argon2 parameters written into the file | floor on the parameters, and they are in the aad of the master key |
| Torn header | four blocks with a checksum, and the other slot |
| Two writers | `flock` on the file; after locking, the path must still lead to the same file. Android's shared storage has no locks: there the program locks `safe.lock` in the folder it was started in, so only one Larchik is kept from disturbing itself, not another program or device |

## Threats

**A stolen phone or a stolen file.** The thief sees that this is a safe, its size, the Argon2 parameters, how many passwords
it has, the sequence number (how many changes there were), and where the two latest commits end. Names, sizes, the number of files, labels and content
are sealed. What is left is guessing the password, each guess at the price of Argon2. A weak password will be found.

**An altered file.** Nothing altered is ever given out as data: it is an error. Whoever can write to the file can always
destroy it. Keep a copy elsewhere.

**A rolled-back file.** An old copy of the whole file is a valid safe, and so is the file with its newest header slot destroyed: then the
state before the last change opens. The file alone cannot prove that it is the newest. So every command reports the sequence
number and a mark (the first 8 bytes of the header HMAC), the app keeps them in its own storage, and gives the number with the
session key: an older safe is then refused. An equal number with a different mark means a copy that went its own way, and is refused too
when the mark was given.

**Two copies from different days.** Comparing them shows which bytes were added and when, so roughly how much. It does not show
what. Nonces are random, so changes made separately in two copies do not repeat one. Pieces of one copy put into
the other do not fit: see the table. Copies cannot be merged.

**A kill or power loss at any point.** One of the two states, as above. An unfinished change may leave its bytes after the
committed end, sealed, until the next change or `safe-trim`. An unfinished compaction leaves
`.larchik-safe-…` beside the safe, a sealed copy like the safe itself; the next compaction or `safe-trim` removes it.

**Storage that lies about syncing.** Some SD cards do. Then the newest header may be there without its data. The earlier state is
still in the other slot, and `safe-back` returns to it by the key or the password, only when asked and only when the newest cannot be read.

**No room.** The change is undone by cutting the file back. A full disk cannot be freed from inside the safe: even removing needs
a few kilobytes, and compaction needs room for a whole new file.

**A hostile safe** made by someone who knows its password. Names are checked when read, as on the way in: no `..`, no separators, no
control characters. Extraction goes through the same code as for archives. Sizes, depth and counts are limited.

### What it does not protect from

- A program that controls the phone while the safe is open, or records the password.
- A forgotten password. There is no way around it.
- The originals. After adding, they stay on the phone until deleted, and in flash memory for some time after that. The same goes for extracted files.
- Removed data and forgotten snapshots stay in the file, sealed, until compaction, and in flash memory for some time after that.
- **An old password together with an old copy.** Changing the password seals the same master key anew. Whoever knew the old password and has, or
  recovers from flash, an old copy of the header gets the master key, which opens every later state as well. If a password has leaked, use
  `safe-password FILE all`: it makes a new master key and writes everything again. What the old copy holds is lost to them anyway.
- Size. A commit grows by the compressed size of what was new. Whoever can put files of their choice into the safe and watch it grow learns if
  the same content was already there. Keyed cutting does not help with that; it only keeps a list of chunk sizes, should one leak, from naming known files.
- Traces elsewhere: recent files, thumbnails, the memory of the programs that showed a file. Keys and passwords are wiped after use where
  the code owns them; file contents and the system's pipe buffers are not.
- Loss of the phone or the file.

## Changing the password

Reads the master key with the old password, seals it with the new, and writes the header twice, so that both slots have it. After a kill
in between, the new password is already the one that opens the safe; the old header goes with the next change. The command says it is done
only after both.

## Compaction

Goes through the current tree and every snapshot, reads and checks each record in use, and writes them into a new file beside. The new
file is synced, opened again and read through. Only then it replaces the old one by a rename. If anything
in use is damaged, compaction stops and the old file stays. The sequence number goes on from the old one.

## A hidden second volume

Not in format 1. Could it be added honestly?

What a hidden volume needs is a place that looks the same whether it is used or not. Here there is none: the file has no free space, it only
grows, every byte after the header belongs to some commit, and empty key slots are zeros. One would have to fill the empty slots with random bytes, and
give **every** safe a random area of a fixed size, paid for by everyone.

Even so, this would give it away:

- **Copies from different days.** If the random area changed between two backups while the outer safe did not, something is in it. Cloud backups
  and synced folders make such copies by themselves.
- **Growth.** A hidden part that grows makes the file grow. A fixed one has a size limit, and its owner keeps running into it.
- **Flash memory.** Wear levelling and copy-on-write file systems keep old versions of blocks, so one seized phone may hold several "copies from different
  days". The program cannot prevent or even see that.
- **Damage.** The outer safe, opened with the outer password, does not know of the hidden part and compaction destroys it. A warning would confess it.
- **Traces outside**: recent files, thumbnails, the app's own remembered sequence numbers, a decoy that has not been touched for a year.
- **The feature itself.** The code is public. Whoever can press for one password can press for the second, also when there is none.

Recommendation: do not add it to this format, and do not promise deniability in an app for everyone. The ordinary need, showing
one thing and not the other, is met more honestly by two separate safes. If it is ever
built, then as another format: a container of a fixed size, filled with random bytes when made, every change rewriting all of it, kept away from backups, with
the limits above told to the user first, and reviewed by someone who has broken such things.
