"""Checks the safe: round trips, damage, kills at any moment, full disks, and files made to do harm.

The reader and writer of the format here are written from docs/safe-format.md alone, in plain Python, so the document and
the program have to agree. Usage: safe.py archiver-core WORK [KILLS]
"""
import contextlib, hashlib, hmac, os, random, shutil, signal, struct, subprocess, sys, tempfile, threading, time, zlib
from pathlib import Path

core, work = (Path(a).resolve() for a in sys.argv[1:3])
kills = int(sys.argv[3]) if len(sys.argv) > 3 else 400
seed = int(os.environ.get("SAFE_SEED", time.time_ns() % 10**9))
dice = random.Random(seed)
CHEAP = ("65536", "3")
PASSWORD = "пароль 1\\n"
START, BLOCK = 32768, 4096


def log(text): print(f"safe: {text}", flush=True)


def call(command, *args, lines=(), code=0, raw=False):
    text = "".join(line + "\n" for line in lines).encode()
    done = subprocess.run([core, "safe-" + command, *map(str, args)], input=text, capture_output=True, timeout=300)
    if code is not None:
        allowed = code if isinstance(code, tuple) else (code,)
        assert done.returncode in allowed, (command, args, done.returncode, done.stdout[-600:], done.stderr[-600:], "seed", seed)
    assert b"panicked" not in done.stderr, done.stderr
    if raw: return done.returncode, done.stdout
    return done.returncode, [line.split("\t") for line in done.stdout.decode().splitlines()]


def pick(rows, tag): return [row[1:] for row in rows if row[0] == tag]


def create(path):
    rows = call("create", path, *CHEAP, lines=[PASSWORD])[1]
    return pick(rows, "K")[0][0]


def tree(path, key, state=0, code=0):
    return {row[-1]: (row[1], int(row[2])) for row in pick(call("list", path, state, lines=[key], code=code)[1], "E")}


def healthy(path, key):
    """Nothing is lost. A torn spare header after a kill is all right."""
    code, rows = call("verify", path, lines=[key], code=(0, 1))
    assert not pick(rows, "X"), (rows, "seed", seed)
    return code == 0


def clone(source, target):
    target.unlink(missing_ok=True)
    subprocess.run(["cp", "-c", source, target], check=True)
    return target


def digest(folder):
    return {str(p.relative_to(folder)): None if p.is_dir() else hashlib.sha256(p.read_bytes()).digest() for p in folder.rglob("*")}


def extract(path, key, state=0, lines=("\t",), code=0):
    with tempfile.TemporaryDirectory(dir=work) as out:
        rows = call("extract", path, out, state, lines=[key, *lines], code=code)[1]
        return digest(Path(out)), rows


def noise(count): return dice.randbytes(count)


# --- The format, from the document ---

def quarter(s, a, b, c, d):
    for x, y, z, n in ((a, b, d, 16), (c, d, b, 12), (a, b, d, 8), (c, d, b, 7)):
        s[x] = s[x] + s[y] & 0xFFFFFFFF
        v = s[z] ^ s[x]
        s[z] = (v << n | v >> 32 - n) & 0xFFFFFFFF


def rounds(s):
    for _ in range(10):
        for q in ((0, 4, 8, 12), (1, 5, 9, 13), (2, 6, 10, 14), (3, 7, 11, 15), (0, 5, 10, 15), (1, 6, 11, 12), (2, 7, 8, 13), (3, 4, 9, 14)):
            quarter(s, *q)


SIGMA = struct.unpack("<4I", b"expand 32-byte k")


def hchacha(key, nonce):
    s = [*SIGMA, *struct.unpack("<8I", key), *struct.unpack("<4I", nonce)]
    rounds(s)
    return struct.pack("<8I", *s[:4], *s[12:])


def stream(key, nonce, data, counter):
    out = bytearray()
    first = [*SIGMA, *struct.unpack("<8I", key), 0, *struct.unpack("<3I", nonce)]
    for at in range(0, len(data), 64):
        first[12] = counter + at // 64
        s = first[:]
        rounds(s)
        block = struct.pack("<16I", *((a + b) & 0xFFFFFFFF for a, b in zip(s, first)))
        out += bytes(a ^ b for a, b in zip(data[at:at + 64], block))
    return bytes(out)


def tag(key, nonce, aad, sealed):
    one = stream(key, nonce, bytes(64), 0)
    r, s = int.from_bytes(one[:16], "little") & 0x0FFFFFFC0FFFFFFC0FFFFFFC0FFFFFFF, int.from_bytes(one[16:32], "little")
    pad = lambda x: x + bytes(-len(x) % 16)
    text, sum_ = pad(aad) + pad(sealed) + struct.pack("<QQ", len(aad), len(sealed)), 0
    for at in range(0, len(text), 16):
        sum_ = (sum_ + int.from_bytes(text[at:at + 16] + b"\1", "little")) * r % (2**130 - 5)
    return (sum_ + s & 2**128 - 1).to_bytes(16, "little")


def seal(key, nonce, aad, data):
    key, nonce = hchacha(key, nonce[:16]), bytes(4) + nonce[16:]
    sealed = stream(key, nonce, data, 1)
    return sealed + tag(key, nonce, aad, sealed)


def unseal(key, nonce, aad, data):
    key, nonce = hchacha(key, nonce[:16]), bytes(4) + nonce[16:]
    assert tag(key, nonce, aad, data[:-16]) == data[-16:], "seal"
    return stream(key, nonce, data[:-16], 1)


def mac(key, *parts): return hmac.new(key, b"".join(parts), hashlib.sha256).digest()


class Format:
    def __init__(self, raw, master):
        self.raw, self.master = raw, bytes.fromhex(master)
        blocks = [raw[at:at + BLOCK] for at in range(0, START, BLOCK)]
        self.block = max(blocks, key=lambda b: struct.unpack_from("<Q", b, 32))
        self.safe = self.block[16:32]
        assert self.block[:16] == b"LARCHIK\x1a\1" + bytes(7)
        assert mac(self.key("header"), self.block[:4032]) == self.block[4032:4064]
        assert hashlib.sha256(self.block[:4064]).digest() == self.block[4064:]
        self.number, self.end = struct.unpack_from("<QQ", self.block, 32)
        bodies = []
        for which, at in ((b"A", 48), (b"B", 88)):
            offset, size = struct.unpack_from("<QQ", self.block, at)
            bodies.append(unseal(self.key("index"), self.block[at + 16:at + 40], which, raw[offset:offset + size]))
            assert (offset + size) % BLOCK == 0
        assert bodies[0].rstrip(b"\0") == bodies[1].rstrip(b"\0")
        body = bodies[0]
        self.root, self.next, count = body[:32], *struct.unpack_from("<QI", body, 32)
        at, self.snapshots = 44, []
        for _ in range(count):
            fields = struct.unpack_from("<QqQQI", body, at)
            root, size = body[at + 36:at + 68], struct.unpack_from("<H", body, at + 68)[0]
            self.snapshots.append((*fields, root, body[at + 70:at + 70 + size].decode()))
            at += 70 + size
        count, self.records = struct.unpack_from("<I", body, at)[0], {}
        for at in range(at + 4, at + 4 + count * 57, 57):
            self.records[body[at:at + 32]] = struct.unpack_from("<BQQII", body, at + 32)

    def key(self, label): return mac(self.master, b"larchik-safe/1/", label.encode(), b"\0", self.safe)

    def get(self, kind, name, second=False):
        k, offset, copy, stored, plain = self.records[name]
        assert k == kind
        offset = copy if second else offset
        raw = self.raw[offset:offset + stored]
        data = unseal(self.key("chunk"), raw[:24], bytes([kind]) + name + struct.pack("<I", plain), raw[24:])
        data = zlib.decompress(data[1:], -15) if data[0] else data[1:]
        assert len(data) == plain and mac(self.key("name"), bytes([kind]), data) == name
        return data

    def files(self, node, path=""):
        data = self.get(2, node)
        assert data == self.get(2, node, True)
        at = 4
        for _ in range(struct.unpack_from("<I", data)[0]):
            kind, flags, size = struct.unpack_from("<BBH", data, at)
            name = path + data[at + 4:at + 4 + size].decode()
            at += 4 + size + 24
            if kind == 1:
                size, count = struct.unpack_from("<QI", data, at)
                at += 12
                content = b"".join(self.get(1, data[at + i * 32:at + i * 32 + 32]) for i in range(count))
                assert len(content) == size
                yield name, hashlib.sha256(content).digest()
                at += count * 32
            else:
                yield name, None
                yield from self.files(data[at:at + 32], name + "/")
                at += 32


def proven(block, keys):
    block = block[:4032] + mac(keys("header"), block[:4032])
    return block + hashlib.sha256(block).digest()


def forge(path, key, build):
    """Puts a tree of our making into a safe we know the key of, as a hostile sender could."""
    raw = path.read_bytes()
    format = Format(raw, key)
    data, records = bytearray(raw[:format.end]), {}

    def put(kind, plain, body=None, size=None):
        name, size = mac(format.key("name"), bytes([kind]), plain), len(plain) if size is None else size
        nonce = os.urandom(24)
        sealed = nonce + seal(format.key("chunk"), nonce, bytes([kind]) + name + struct.pack("<I", size), body or b"\0" + plain)
        records[name] = struct.pack("<BQQII", kind, len(data), 0, len(sealed), size)
        data.extend(sealed)
        return name

    root = build(put)
    body = root + struct.pack("<QII", 1, 0, len(records)) + b"".join(name + record for name, record in records.items())
    places = b""
    for which in (b"A", b"B"):
        nonce, sealed = os.urandom(24), b""
        sealed = seal(format.key("index"), nonce, which, body)
        places += struct.pack("<QQ", len(data), len(sealed)) + nonce
        data.extend(sealed)
    block = format.block[:32] + struct.pack("<QQ", format.number + 1, len(data)) + places + format.block[128:]
    data[:START] = proven(block, format.key) * 8
    path.write_bytes(data)


def node(*entries):
    """(name, size, pieces) is a file, (name, node) a folder."""
    out = struct.pack("<I", len(entries))
    for name, *rest in entries:
        name = name if isinstance(name, bytes) else name.encode()
        out += struct.pack("<BBH", 3 - len(rest), 0, len(name)) + name + bytes(24)
        out += rest[0] if len(rest) == 1 else struct.pack("<QI", rest[0], len(rest[1])) + b"".join(rest[1])
    return out


# --- The tests ---

def sources(root):
    (root / "docs/deep/er").mkdir(parents=True)
    (root / "docs/empty-folder").mkdir()
    (root / "docs/empty.txt").write_bytes(b"")
    (root / "docs/Отчёт №1.txt").write_text("совершенно секретно MARKER-TEXT\n" * 9000)
    (root / "docs/deep/er/photo.jpg").write_bytes(noise(700_000))
    (root / "docs/deep/big.bin").write_bytes(noise(9_000_000))
    (root / "docs/deep/zeros.bin").write_bytes(bytes(10_000_000))
    for n in range(40): (root / f"docs/deep/er/small{n}.txt").write_bytes(b"MARKER-SMALL %d " % n * (n + 1))
    return root / "docs"


def no_plaintext(path, docs):
    raw = path.read_bytes()
    # Eight bytes at least: shorter ones turn up by chance in this much noise.
    marks = [b"MARKER-TEXT", b"MARKER-SMALL", b"MARKER-FILE", "Отчёт".encode(), "секретно".encode(), b"photo.jpg", b"zeros.bin", b"empty.txt",
             b"empty-folder", b"SECRET-LABEL", str(work).encode()]
    marks += [(docs / "deep/er/photo.jpg").read_bytes()[at:at + 12] for at in (0, 1000, 699_000)]
    marks += [(docs / "deep/big.bin").read_bytes()[at:at + 12] for at in range(0, 9_000_000, 500_000)]
    for mark in marks: assert mark not in raw, (path, mark)


def round_trips(tmp, docs):
    safe = tmp / "round.safe"
    key = create(safe)
    assert call("create", safe, *CHEAP, lines=[PASSWORD], code=24)
    assert pick(call("open", safe, lines=[PASSWORD])[1], "K") == [[key]]
    for wrong in ("", "пароль 1", "Пароль 1\\n"): call("open", safe, lines=[wrong], code=2)
    for wrong in ("", "00" * 32, key[:-2], "я" * 32): call("list", safe, 0, lines=[wrong], code=2)
    rows = call("add", safe, lines=[key, "", str(docs)])[1]
    assert pick(rows, "A") == [[str(docs), "docs"]] and len(pick(rows, "S")) == 1 and pick(rows, "P")[-1][0] == "100"
    want = digest(docs)
    assert extract(safe, key, lines=["docs\t"])[0] == want
    assert extract(safe, key)[0] == {"docs": None} | {"docs/" + name: value for name, value in want.items()}
    no_plaintext(safe, docs)

    # Parts of a file, over the cuts and past the end.
    big = (docs / "deep/big.bin").read_bytes()
    for _ in range(40):
        at, size = dice.randrange(len(big) + 1000), dice.choice((0, 1, 5000, 3_000_000, 2**63))
        assert call("read", safe, 0, at, size, lines=[key, "docs/deep/big.bin"], raw=True)[1] == big[at:at + size]
    assert call("read", safe, 0, 0, 99, lines=[key, "docs/empty.txt"], raw=True)[1] == b""
    for name in ("docs", "docs/none", "docs/empty.txt/x", "../docs", "docs//deep"):
        assert call("read", safe, 0, 0, 99, lines=[key, name], raw=True, code=24)[1] == b""

    # The tree.
    call("folder", safe, lines=[key, "new", "new/inner"])
    call("add", safe, lines=[key, "new/inner", str(docs / "empty.txt"), str(docs / "empty.txt")])
    call("move", safe, lines=[key, "docs/deep\tnew/Deep", "new/Deep\tnew/deep", "docs/Отчёт №1.txt\tотчёт"])
    now = tree(safe, key)
    assert {"new/inner/empty.txt", "new/inner/empty (2).txt", "new/deep/big.bin", "отчёт"} <= set(now) and "docs/deep" not in now
    for bad in ("new\tnew/inner/x", "отчёт\tDOCS", "none\tx", "отчёт\ta/../b", "отчёт\tnone/x", "отчёт\t", "\tx", "отчёт\tx\\ty", "отчёт\ta\\\\b"):
        call("move", safe, lines=[key, bad], code=24)
    for bad in ("new", "NEW", "a/b", "..", "a\\nb"): call("folder", safe, lines=[key, bad], code=24)
    call("remove", safe, lines=[key, "docs", "none"], code=24)
    assert tree(safe, key) == now
    call("remove", safe, lines=[key, "new/deep", "docs"])
    assert set(tree(safe, key)) == {"new", "new/inner", "new/inner/empty.txt", "new/inner/empty (2).txt", "отчёт"}

    size, free, files, _ = map(int, pick(call("info", safe, lines=[key])[1], "I")[0])
    assert size == safe.stat().st_size and files == 3
    call("compact", safe, lines=[key])
    assert abs(size - free - safe.stat().st_size) < 20000, (size, free, safe.stat().st_size)
    assert healthy(safe, key) and [p.name for p in tmp.iterdir() if "larchik" in p.name] == []

    # A link leads nowhere, in or out.
    odd, outside = tmp / "odd", tmp / "outside"
    odd.mkdir(), outside.mkdir()
    (odd / "link").symlink_to(docs), (odd / "fine").write_text("x"), (odd / "bad\nname").write_text("x")
    os.mkfifo(odd / "pipe")
    rows = call("add", safe, lines=[key, "", str(odd)], code=1)[1]
    assert len(pick(rows, "L")) == 1 and len(pick(rows, "X")) == 2
    assert {name for name in tree(safe, key) if name.startswith("odd")} == {"odd", "odd/fine"}
    out = tmp / "linked"
    out.mkdir(), (out / "odd").symlink_to(outside)
    call("extract", safe, out, 0, lines=[key, "odd\todd", "odd/fine\t../../up"])
    assert not any(outside.iterdir()) and (out / "odd_1/fine").exists() and (out / "up").exists() and not (tmp / "up").exists()
    (odd / "pipe").unlink()
    # The safe does not swallow itself.
    call("add", safe, lines=[key, "", str(tmp / "round.safe")], code=(0, 1))
    assert "round.safe" not in tree(safe, key)
    log("round trips")


def document(tmp, docs):
    safe = tmp / "small.safe"
    key = create(safe)
    small = tmp / "little"
    shutil.copytree(docs / "deep/er", small)
    (small / "photo.jpg").write_bytes(noise(30_000))
    call("add", safe, lines=[key, "", str(small)])
    call("snapshot", safe, lines=[key, "SECRET-LABEL", str(small)])
    format = Format(safe.read_bytes(), key)
    want = digest(small)
    assert dict(format.files(format.root)) == {"little": None} | {"little/" + name: value for name, value in want.items()}
    assert [(s[0], s[2], s[4], s[6]) for s in format.snapshots] == [(1, 41, 0, "SECRET-LABEL")] and dict(format.files(format.snapshots[0][5])) == want
    # Both copies of a node never share a sector.
    for kind, offset, copy, stored, _ in format.records.values():
        assert (kind == 2) == (copy > 0) and (kind == 1 or (offset + stored - 1) // BLOCK < copy // BLOCK)
    log("the document reads the file")
    return safe, key, small


def damage(tmp, safe, key, small):
    """Every region: found by verify, and never wrong data."""
    call("compact", safe, lines=[key])
    want, good = digest(small), tree(safe, key)
    raw = safe.read_bytes()
    bad = tmp / "damaged.safe"
    bad.write_bytes(raw)
    count = 0
    places = sorted({*range(0, START, 97), *range(START, len(raw), 53), *(dice.randrange(len(raw)) for _ in range(300)), len(raw) - 1})
    with open(bad, "r+b") as file:
        for at in places:
            file.seek(at), file.write(bytes([raw[at] ^ 1 << dice.randrange(8)])), file.flush()
            code, rows = call("verify", bad, lines=[key], code=(1, 20))
            assert code == 20 or pick(rows, "X") or pick(rows, "W"), (at, rows)
            if count % 8 == 0:
                code, _ = call("list", bad, 0, lines=[key], code=(0, 1, 20))
                got, rows = extract(bad, key, lines=["little\t"], code=(0, 1, 20))
                assert all(want[name] == value for name, value in got.items()), at
                # One byte costs one file at most: everything else is kept twice or more.
                assert code == 0 and len(got) >= len(want) - 1 and (got == want or pick(rows, "X")), (at, code, rows)
            file.seek(at), file.write(raw[at:at + 1]), file.flush()
            count += 1
    for at in range(100, START, BLOCK):
        bad.write_bytes(raw[:at] + bytes([raw[at] ^ 1]) + raw[at + 1:])
        call("trim", bad, lines=[key])
        assert healthy(bad, key) and tree(bad, key) == good
    for _ in range(150):
        # A whole sector, as storage loses it.
        at = dice.randrange(len(raw) // BLOCK) * BLOCK
        bad.write_bytes(raw[:at] + noise(BLOCK) + raw[at + BLOCK:])
        call("verify", bad, lines=[key], code=(1, 20))
        assert tree(bad, key) == good
    for size in [*range(0, START + 9000, 1111), *(dice.randrange(len(raw)) for _ in range(150)), len(raw) - 1]:
        bad.write_bytes(raw[:size])
        call("verify", bad, lines=[key], code=(1, 3, 20))
        got = extract(bad, key, lines=["little\t"], code=(0, 1, 3, 20))[0]
        assert all(want[name] == value for name, value in got.items()), size
        before = bad.read_bytes()
        call("add", bad, lines=[key, "", str(small)], code=(3, 20))
        assert bad.read_bytes() == before

    # Pieces in other places.
    format = Format(raw, key)
    records = sorted(format.records.values(), key=lambda r: r[1])
    for _ in range(60):
        a, b = dice.sample(records, 2)
        size = min(a[3], b[3])
        mixed = bytearray(raw)
        mixed[a[1]:a[1] + size], mixed[b[1]:b[1] + size] = raw[b[1]:b[1] + size], raw[a[1]:a[1] + size]
        bad.write_bytes(mixed)
        call("verify", bad, lines=[key], code=(1, 20))
        got = extract(bad, key, lines=["little\t"], code=(0, 1, 20))[0]
        assert all(want[name] == value for name, value in got.items())

    # A damaged piece is mended when the same file comes again.
    piece = next(r for r in records if r[0] == 1)
    bad.write_bytes(raw[:piece[1] + 30] + noise(20) + raw[piece[1] + 50:])
    assert len(pick(call("verify", bad, lines=[key], code=1)[1], "X")) == 2
    call("compact", bad, lines=[key], code=20)
    call("add", bad, lines=[key, "", str(small)])
    assert healthy(bad, key) and extract(bad, key, lines=["little\t"])[0] == want
    log(f"{count} flips, sectors, truncations, swaps")


def not_silent(tmp):
    """What the second review found: damage that passed for success, and ways back that were closed."""
    safe, folder = tmp / "silent.safe", tmp / "silent"
    folder.mkdir()
    (folder / "a.bin").write_bytes(noise(6_000_000)), (folder / "b.bin").write_bytes(noise(300_000))
    time.sleep(4.1)
    key = create(safe)
    snap = lambda: call("snapshot", safe, lines=[key, "label", str(folder)])
    snap()
    # A byte of a chunk goes bad. The next snapshot has the original at hand, so it must not repeat the loss.
    raw = bytearray(safe.read_bytes())
    raw[START + 400_000] ^= 1
    safe.write_bytes(raw)
    call("verify", safe, lines=[key], code=1)
    snap()
    assert extract(safe, key, 2)[0] == digest(folder)
    assert extract(safe, key, 1)[0] == digest(folder)

    # One lost folder does not hide the rest.
    broken = clone(safe, tmp / "broken.safe")
    forge(broken, key, lambda put: put(2, node(("gone", os.urandom(32)), ("here", put(2, node(("x", 3, [put(1, b"abc")])))))))
    code, rows = call("info", broken, lines=[key], code=1)
    assert pick(rows, "I")[0][1:] == ["0", "1", "3"], rows

    # Another copy with the same number is not taken for this one.
    a, b = clone(safe, tmp / "fork-a.safe"), clone(safe, tmp / "fork-b.safe")
    call("folder", a, lines=[key, "a"]), call("folder", b, lines=[key, "b"])
    _, number, mark = pick(call("open", a, lines=[PASSWORD])[1], "S")[0]
    call("folder", b, lines=[f"{key}\t{number}\t{mark}", "c"], code=22)
    call("folder", a, lines=[f"{key}\t{number}\t{mark}", "c"])
    log("nothing silent")


def copies(tmp, safe, key, small):
    """Two copies of one safe that went different ways, and old states."""
    a, b = clone(safe, tmp / "a.safe"), clone(safe, tmp / "b.safe")
    for path, letter in ((a, b"a"), (b, b"b")):
        (tmp / "one").write_bytes(letter * 5000)
        call("add", path, lines=[key, "", str(tmp / "one")])
    x, y, old = a.read_bytes(), b.read_bytes(), safe.read_bytes()
    assert len(x) == len(y)
    mark = lambda path: pick(call("open", path, lines=[PASSWORD])[1], "S")[0]
    assert mark(a)[:2] == mark(b)[:2] and mark(a)[2] != mark(b)[2]
    mixed = tmp / "mixed.safe"
    for raw in (x[:START] + y[START:], x[:len(old)] + y[len(old):]):
        mixed.write_bytes(raw)
        # The header of one does not take the index of the other.
        call("list", mixed, 0, lines=[key], code=26)
        call("open", mixed, lines=[PASSWORD], code=26)
        again = clone(mixed, tmp / "again.safe")
        call("back", again, "password", lines=["wrong"], code=2)
        assert pick(call("back", again, "password", lines=[PASSWORD])[1], "K")[0][0] == key and tree(again, key) == tree(safe, key)
        call("back", mixed, lines=[key])
        assert tree(mixed, key) == tree(safe, key) and healthy(mixed, key)
    call("back", a, lines=[key], code=24)
    other = tmp / "other.safe"
    stranger = create(other)
    call("add", other, lines=[stranger, "", str(small)])
    z = other.read_bytes()
    mixed.write_bytes(x[:START] + z[START:] + bytes(max(0, len(x) - len(z))))
    call("list", mixed, 0, lines=[key], code=20)

    # Rolled back: a valid old state, unless the app remembers the number.
    number = int(mark(a)[1])
    call("list", a, 0, lines=[f"{key}\t{number}"])
    call("list", safe, 0, lines=[f"{key}\t{number}"], code=22)
    newest = max((0, 1), key=lambda slot: struct.unpack_from("<Q", x, slot * 16384 + 32))
    mixed.write_bytes(x[:newest * 16384] + bytes(16384) + x[newest * 16384 + 16384:])
    assert tree(mixed, key) == tree(safe, key)
    assert pick(call("open", mixed, lines=[PASSWORD])[1], "W")
    call("list", mixed, 0, lines=[f"{key}\t{number}"], code=22)
    call("add", mixed, lines=[f"{key}\t{number}", "", str(small)], code=22)
    # What followed may still be wanted: the next change does not write over it.
    call("add", mixed, lines=[key, "", str(small)])
    assert mixed.read_bytes()[len(old):len(x)] == x[len(old):]
    log("copies and old states")


def hostile(tmp, safe, key):
    raw, bad = safe.read_bytes(), tmp / "hostile.safe"

    def block(change):
        out = bytearray()
        for at in range(0, START, BLOCK):
            one = bytearray(raw[at:at + 4064])
            change(one)
            out += one + hashlib.sha256(one).digest()
        bad.write_bytes(out + raw[START:])

    def cost(kib, passes, lanes=1): return lambda b: struct.pack_into("<III", b, 128 + 4, kib, passes, lanes)
    for numbers in ((2**32 - 1, 3), (1 << 20, 16), (65536, 2**32 - 1), (65536, 0), (0, 3), (8, 1), (65536, 3, 4), (65536, 3, 0)):
        block(cost(*numbers))
        began = time.time()
        call("open", bad, lines=[PASSWORD], code=25)
        assert time.time() - began < 1
        call("list", bad, 0, lines=[key], code=2)
    block(cost(65536, 4)), call("open", bad, lines=[PASSWORD], code=2)
    block(lambda b: struct.pack_into("<Q", b, 32, 2**64 - 1)), call("open", bad, lines=[PASSWORD], code=20)
    block(lambda b: struct.pack_into("<I", b, 8, 2)), call("open", bad, lines=[PASSWORD], code=3)
    block(lambda b: struct.pack_into("<I", b, 128, 2)), call("open", bad, lines=[PASSWORD], code=3)
    for junk in (b"", b"x", b"PK\3\4" * 9000, bytes(50000), b"LARCHIK\x1a" + noise(50000)):
        bad.write_bytes(junk)
        call("open", bad, lines=[PASSWORD], code=(3, 20))
    call("open", tmp, lines=[PASSWORD], code=(3, 4)), call("open", tmp / "none", lines=[PASSWORD], code=4)

    # Now with the key. The header first.
    keys = Format(raw, key).key
    for at, value in ((40, 2**64 - 1), (48, 2**64 - 1), (48, 0), (56, 2**63), (56, 0), (88, START - 1)):
        def change(b):
            struct.pack_into("<Q", b, at, value), struct.pack_into("<Q", b, 88 if at == 48 else 200 + 1000, value if at == 48 else 0)
            b[4032:4064] = mac(keys("header"), bytes(b[:4032]))
        block(change)
        call("list", bad, 0, lines=[key], code=(0, 20))
        call("verify", bad, lines=[key], code=(1, 20))

    def tried(build, codes):
        bad.write_bytes(raw)
        forge(bad, key, build)
        # A list does not look at the pieces.
        call("list", bad, 0, lines=[key], code=(0, 1, 20)), call("info", bad, lines=[key], code=(0, 1, 20)), call("verify", bad, lines=[key], code=codes)
        out = tmp / "hostile"
        before = digest(tmp)
        call("extract", bad, out, 0, lines=[key, "\t"], code=codes)
        stray = {name for name in digest(tmp).keys() - before.keys() if not name.startswith("hostile/") and name != "hostile"}
        assert not stray, stray
        found = digest(out) if out.exists() else {}
        shutil.rmtree(out, ignore_errors=True)
        return found
    fine = tried(lambda put: put(2, node(("a", put(2, node(("b", 2, [put(1, b"hi")])))))), 0)
    assert fine == {"a": None, "a/b": hashlib.sha256(b"hi").digest()}
    for name in ("..", ".", "", "../up", "/up", "a/b", "a\\b", "a\0", "a\nb", "я" * 128, b"\xff\xfe"):
        assert tried(lambda put: put(2, node((name, 2, [put(1, b"hi")]))), (1, 20)) == {}
    tried(lambda put: put(2, node(("b", 0, []), ("a", 0, []))), (1, 20))
    tried(lambda put: put(2, node(("a", 0, []), ("a", 0, []))), (1, 20))
    tried(lambda put: put(2, struct.pack("<I", 2**32 - 1)), (1, 20))
    # Sizes that lie, pieces that are not there, a folder for a piece, more unpacked than promised.
    tried(lambda put: put(2, node(*((name, 2**63, [put(1, b"hi")]) for name in "abc"))), 1)
    tried(lambda put: put(2, node(("a", 2, [bytes(32)]))), 1)
    tried(lambda put: put(2, node(("a", put(1, b"hi")))), 1)
    empty = lambda put: put(2, node())
    tried(lambda put: put(2, node(("a", 4, [empty(put)]))), 1)
    squeeze = zlib.compressobj(9, zlib.DEFLATED, -15)
    bomb = b"\1" + squeeze.compress(bytes(200 << 20)) + squeeze.flush()
    tried(lambda put: put(2, node(("a", len(bomb), [put(1, b"hi", bomb, len(bomb))]))), 1)

    def deep(put, levels, names):
        inner = put(2, node())
        for _ in range(levels): inner = put(2, node(*((name, inner) for name in names)))
        return inner
    tried(lambda put: deep(put, 300, "a"), 20)
    bad.write_bytes(raw)
    forge(bad, key, lambda put: deep(put, 60, "ab"))
    for command in (("verify", bad), ("info", bad)): call(*command, lines=[key], code=20)
    log("files made to do harm")


def snapshots(tmp):
    safe, folder = tmp / "snap.safe", tmp / "phone"
    (folder / "camera/old").mkdir(parents=True)
    for n in range(12): (folder / f"camera/old/{n}.jpg").write_bytes(noise(2_000_000))
    (folder / "report.bin").write_bytes(noise(40_000_000))
    (folder / "notes.txt").write_text("one\n")
    for path in folder.rglob("*"): os.utime(path, (1_700_000_000, 1_700_000_000))
    time.sleep(4.1)
    key = create(safe)
    states = []

    def snap(code=0):
        before = safe.stat().st_size
        began = time.time()
        rows = call("snapshot", safe, lines=[key, "SECRET-LABEL", str(folder)], code=code)[1]
        if not code: states.append(digest(folder))
        return safe.stat().st_size - before, time.time() - began, pick(rows, "N")[0]

    full = snap()[0]
    size, quick, row = snap()
    assert size < 30_000 and row[3] == "64000004", (size, row)
    (folder / "camera/old").rename(folder / "camera/new")
    renamed = snap()[0]
    assert renamed < full / 1000, renamed
    data = (folder / "report.bin").read_bytes()
    (folder / "report.bin").write_bytes(data[:17_000_000] + noise(3000) + data[17_000_000:])
    page = snap()[0]
    assert page < 13_000_000, page
    # Same size and the old date put back: the inode still tells.
    (folder / "notes.txt").write_text("two\n"), os.utime(folder / "notes.txt", (1_700_000_000, 1_700_000_000))
    (folder / "gone").mkdir(), (folder / "gone/x").write_text("x")
    snap()
    (folder / "gone/x").unlink(), (folder / "gone").rmdir(), (folder / "gone").write_text("now a file")
    snap()
    assert call("diff", safe, 1, 2, lines=[key])[1] == []
    D = lambda a, b: {(r[0], r[1], r[-1]) for r in pick(call("diff", safe, a, b, lines=[key])[1], "D")}
    moved = {("-", "d", "camera/old"), ("+", "d", "camera/new")}
    assert D(2, 3) == moved | {(s, "f", f"camera/{w}/{n}.jpg") for s, w in (("-", "old"), ("+", "new")) for n in range(12)}
    assert call("diff", safe, 3, 4, lines=[key])[1] == [["D", "*", "f", "40000000", "40003000", "report.bin"]]
    assert D(4, 5) == {("*", "f", "notes.txt"), ("+", "d", "gone"), ("+", "f", "gone/x")}
    assert D(5, 6) == {("-", "d", "gone"), ("-", "f", "gone/x"), ("+", "f", "gone")}
    for number, state in enumerate(states, 1): assert extract(safe, key, number)[0] == state, number
    call("forget", safe, 3, lines=[key]), call("forget", safe, 3, lines=[key], code=24), call("list", safe, 3, lines=[key], code=24)
    # A file nobody may read is told of, now and later.
    (folder / "notes.txt").chmod(0)
    assert snap(1)[2][4] == "1"
    (folder / "notes.txt").chmod(0o644)
    call("compact", safe, lines=[key])
    rows = pick(call("snapshots", safe, lines=[key])[1], "N")
    assert [row[0] for row in rows] == ["1", "2", "4", "5", "6", "7"] and {row[5] for row in rows} == {"SECRET-LABEL"}
    assert all(extract(safe, key, n)[0] == states[n - 1] for n in (1, 4, 6)) and healthy(safe, key)

    # New key: the old one opens nothing, the snapshots are all there.
    rows = call("password", safe, "all", lines=[PASSWORD, "new"])[1]
    new = pick(rows, "K")[0][0]
    assert new != key
    call("list", safe, 0, lines=[key], code=2), call("open", safe, lines=[PASSWORD], code=2)
    assert all(extract(safe, new, n)[0] == states[n - 1] for n in (1, 4, 6)) and healthy(safe, new)
    log(f"snapshots: 64 MB took {full / 1e6:.1f} MB, a renamed folder {renamed / 1e3:.0f} KB, a page in 40 MB {page / 1e6:.1f} MB")


def restless(tmp):
    """Two writers, readers beside a writer, a file that changes under the reader."""
    safe, big = tmp / "busy.safe", tmp / "busy.bin"
    key = create(safe)
    call("folder", safe, lines=[key, "first"])
    big.write_bytes(noise(1 << 20) * 400)
    run = subprocess.Popen([core, "safe-add", safe], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    run.stdin.write(f"{key}\n\n{big}\n".encode()), run.stdin.close()
    run.stdout.readline()
    call("folder", safe, lines=[key, "second"], code=21)
    call("compact", safe, lines=[key], code=21)
    assert set(tree(safe, key)) == {"first"} and run.poll() is None
    run.stdout.read()
    assert run.wait() == 0 and set(tree(safe, key)) == {"first", "busy.bin"}

    stop = threading.Event()

    def meddle():
        with open(big, "r+b") as file:
            while not stop.is_set():
                file.seek(dice.randrange(400 << 20)), file.write(b"meddled"), file.flush()
                time.sleep(0.001)
    thread = threading.Thread(target=meddle)
    thread.start()
    try:
        rows = call("add", safe, lines=[key, "first", str(big)], code=1)[1]
    finally:
        stop.set(), thread.join()
    assert "changes while it is read" in pick(rows, "X")[0][0] and set(tree(safe, key)) == {"first", "busy.bin"}
    call("trim", safe, lines=[key])
    assert healthy(safe, key)
    big.unlink()
    log("two writers, a changing file")


def torn(tmp, safe, key, small):
    """What a power loss leaves: any part of the new data under the old header, or a part of the new header."""
    before, bad = safe.read_bytes(), tmp / "torn.safe"
    after = clone(safe, tmp / "after.safe")
    (tmp / "extra").write_bytes(noise(60_000))
    call("add", after, lines=[key, "", str(tmp / "extra"), str(small)])
    old, new, late = tree(safe, key), tree(after, key), after.read_bytes()
    assert late[START:len(before)] == before[START:] and sum(late[at:at + 16384] != before[at:at + 16384] for at in (0, 16384)) == 1
    slot = next(at for at in (0, 16384) if late[at:at + 16384] != before[at:at + 16384])

    def check(raw, want):
        bad.write_bytes(raw)
        assert tree(bad, key) == want and not pick(call("verify", bad, lines=[key], code=(0, 1))[1], "X")
        call("add", bad, lines=[key, "", str(tmp / "extra")])
        names = tree(bad, key)
        assert want.items() <= names.items() and not pick(call("verify", bad, lines=[key], code=(0, 1))[1], "X")
        call("trim", bad, lines=[key])
        assert healthy(bad, key) and tree(bad, key) == names
    for _ in range(60): check(before + late[len(before):dice.randrange(len(before), len(late) + 1)], old)
    for _ in range(60):
        pages = [late[at:at + BLOCK] if dice.random() < 0.5 else bytes(BLOCK) for at in range(len(before), len(late), BLOCK)]
        check(before + b"".join(pages), old)
    for cut in range(0, 16385, 512):
        # The first block whole is enough.
        head = late[slot:slot + cut] + before[slot + cut:slot + 16384]
        check(before[:slot] + head + before[slot + 16384:START] + late[START:], new if cut >= BLOCK or cut == 4096 else old)
    # The card said the data was written and it was not.
    for tail in (bytes(len(late) - len(before)), b"", late[len(before):len(before) + 5001]):
        bad.write_bytes(late[:len(before)] + tail)
        call("list", bad, 0, lines=[key], code=26), call("add", bad, lines=[key, "", str(small)], code=26)
        call("back", bad, lines=[key])
        assert tree(bad, key) == old and healthy(bad, key)
        call("add", bad, lines=[key, "", str(small)])
        assert healthy(bad, key)
    log("torn writes")


def killed(tmp, docs):
    """Kills each command at a random moment. What was there before is there after, and the safe takes the next change."""
    base = tmp / "base.safe"
    key = create(base)
    call("add", base, lines=[key, "", str(docs)])
    call("snapshot", base, lines=[key, "SECRET-LABEL", str(docs)])
    call("folder", base, lines=[key, "garbage"]), call("add", base, lines=[key, "garbage", str(docs / "deep/big.bin")])
    extra = tmp / "extra dir"
    extra.mkdir()
    for n in range(30): (extra / f"MARKER-FILE{n}").write_bytes(noise(600_000))
    call("add", base, lines=[key, "garbage", str(extra)]), call("remove", base, lines=[key, "garbage"])
    was, full = tree(base, key), extract(base, key)[0]
    wasted = base.stat().st_size
    target = tmp / "kill" / "kill.safe"
    target.parent.mkdir()
    jobs = {
        "add": (["add"], [key, "", str(extra)]),
        "snapshot": (["snapshot"], [key, "SECRET-LABEL", str(extra)]),
        "compact": (["compact"], [key]),
        "password": (["password", "key"], [PASSWORD, "другой"]),
        "password all": (["password", "all"], [PASSWORD, "другой"]),
    }
    for job, ((command, *args), lines) in jobs.items():
        count = kills if job in ("add", "snapshot", "compact") else kills // 4
        text = "".join(line + "\n" for line in lines).encode()
        clone(base, target)
        began = time.time()
        subprocess.run([core, "safe-" + command, target, *args], input=text, check=True, capture_output=True)
        lasts, ends = time.time() - began, {"old": 0, "new": 0, "left": 0, "done": 0}
        for turn in range(count):
            clone(base, target)
            run = subprocess.Popen([core, "safe-" + command, target, *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
            run.stdin.write(text), run.stdin.close()
            # Half of them near the end, where the switch is.
            time.sleep(dice.uniform(0, lasts * 1.05) if turn % 2 else dice.uniform(lasts * 0.7, lasts * 1.05))
            run.send_signal(signal.SIGKILL)
            said = run.stdout.read()
            ends["done"] += run.wait() == 0
            strays = [p for p in target.parent.iterdir() if p != target]
            for stray in strays:
                assert stray.name.startswith(".larchik-safe-")
                if turn % 10 == 0: no_plaintext(stray, docs)
            ends["left"] += bool(strays)
            now = key
            if command == "password":
                opened = [call("open", target, lines=[word], code=(0, 2)) for word in lines]
                assert sorted(code for code, _ in opened) == [0, 2], (opened, seed)
                # Told that it is done means done.
                assert b"\nS\t" not in said or opened[1][0] == 0
                which, now = "new" if opened[1][0] == 0 else "old", next(pick(rows, "K")[0][0] for code, rows in opened if code == 0)
                assert tree(target, now) == was
            else:
                found, labels = tree(target, key), len(pick(call("snapshots", target, lines=[key])[1], "N"))
                fresh = {"add": len(found) > len(was), "snapshot": labels == 2, "compact": target.stat().st_size < wasted}[command]
                which = "new" if fresh else "old"
                assert was.items() <= found.items() and len(found) in (len(was), len(was) + 31) and labels in (1, 2)
                assert b"\nS\t" not in said or fresh
            ends[which] += 1
            healthy(target, now)
            if turn % 10 == 0:
                # Two changes, so that both headers are new, then everything is read.
                call("folder", target, lines=[now, "after"]), call("trim", target, lines=[now])
                assert healthy(target, now) and list(target.parent.iterdir()) == [target]
                call("compact", target, lines=[now])
                got = extract(target, now)[0]
                assert got.pop("after", 0) is None and full.items() <= got.items()
                assert extract(target, now, 1)[0] == digest(docs)
                no_plaintext(target, docs)
            for stray in strays: stray.unlink(missing_ok=True)
        assert ends["old"] and ends["new"], (job, ends)
        log(f"{count} kills during {job} ({lasts:.2f} s): {ends}")


@contextlib.contextmanager
def disk(tmp, kind, size):
    image, mount = tmp / f"{kind}.dmg", tmp / f"{kind} disk"
    mount.mkdir()
    subprocess.run(["hdiutil", "create", "-quiet", "-size", size, "-fs", kind, "-volname", "safe", image], check=True)
    subprocess.run(["hdiutil", "attach", "-quiet", "-nobrowse", "-mountpoint", mount, image], check=True)
    try:
        yield mount
    finally:
        subprocess.run(["hdiutil", "detach", "-quiet", "-force", mount], check=True)
        image.unlink()


def full_disk(tmp, docs):
    for kind, size in (("APFS", "60m"), ("ExFAT", "60m")):
        with disk(tmp, kind, size) as mount:
            safe, many = mount / "s.safe", tmp / f"many {kind}"
            key = create(safe)
            call("add", safe, lines=[key, "", str(docs)])
            good, before = tree(safe, key), safe.stat().st_size
            many.write_bytes(noise(70_000_000))
            for _ in range(3):
                call("add", safe, lines=[key, "", str(many)], code=23)
                assert tree(safe, key) == good and healthy(safe, key) and safe.stat().st_size == before
            # Fill what is left, to the last byte.
            with open(mount / "filler", "wb", buffering=0) as filler:
                for piece in (1 << 20, 4096, 1):
                    with contextlib.suppress(OSError):
                        while filler.write(bytes(piece)): pass
            for command, *lines in (("add", "", str(docs / "deep/er")), ("folder", "x"), ("compact",), ("remove", "docs")):
                code, _ = call(command, safe, lines=[key, *lines], code=(0, 23))
                # Adding what is already there may still fit.
                good = good if code else tree(safe, key)
                assert tree(safe, key) == good
                healthy(safe, key)
            (mount / "filler").unlink()
            many.unlink()
            call("trim", safe, lines=[key]), call("add", safe, lines=[key, "", str(docs / "empty.txt")]), call("compact", safe, lines=[key])
            assert healthy(safe, key) and {p.name for p in mount.iterdir() if "larchik" in p.name} == set()
    log("full disks")


work.mkdir(parents=True, exist_ok=True)
log(f"seed {seed}")
with tempfile.TemporaryDirectory(dir=work) as tmp:
    tmp = Path(tmp).resolve()
    docs = sources(tmp)
    round_trips(tmp, docs)
    small = document(tmp, docs)
    damage(tmp, *small)
    copies(tmp, *small)
    hostile(tmp, *small[:2])
    not_silent(tmp)
    torn(tmp, *small)
    snapshots(tmp)
    restless(tmp)
    full_disk(tmp, docs)
    killed(tmp, docs)
