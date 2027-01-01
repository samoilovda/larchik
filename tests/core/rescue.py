"""Check recovery data against damage and against the PAR2 format, and carving on broken inputs.

python3 rescue.py CORE WORK. A `par2` found in PATH is used to check that the two understand each other.
"""
import gzip, hashlib, io, os, random, shutil, sqlite3, struct, subprocess, sys, tempfile, time, zipfile, zlib
from pathlib import Path

core, work = (Path(a).resolve() for a in sys.argv[1:3])
work.mkdir(parents=True, exist_ok=True)
rng = random.Random(7)


def noise(size):
    return rng.randbytes(size)


def run(*args, lines=None, code=None, timeout=120):
    stdin = "".join(f"{line}\n" for line in lines or []).encode()
    result = subprocess.run([core, *map(str, args)], input=stdin, capture_output=True, timeout=timeout)
    assert result.returncode in (0, 1, 2, 3, 4), (args, result.returncode, result.stderr[-2000:])
    assert code is None or result.returncode == code, (args, result.returncode, result.stdout[-2000:], result.stderr[-2000:])
    return result.returncode, [line.split("\t") for line in result.stdout.decode().splitlines()]


def sha(data):
    return hashlib.sha256(data).hexdigest()


# ---- recovery ----

def packets(data):
    at = 0
    while (at := data.find(b"PAR2\0PKT", at)) >= 0:
        size = struct.unpack_from("<Q", data, at + 8)[0]
        yield at, data[at + 32:at + 48], data[at + 48:at + 64], data[at + 64:at + size], data[at + 16:at + 32]
        at += size


def signed(set_id, kind, body):
    rest = set_id + kind + body
    return b"PAR2\0PKT" + struct.pack("<Q", 64 + len(body)) + hashlib.md5(rest).digest() + rest


def gf_mul(a, b):
    product = 0
    while b:
        if b & 1:
            product ^= a
        a <<= 1
        if a & 0x10000:
            a ^= 0x1100B
        b >>= 1
    return product


def gf_power(a, n):
    result = 1
    for _ in range(n):
        result = gf_mul(result, a)
    return result


def check_format(par2, files, percent):
    """Reads the set by the specification alone, the recovery slices worked out a second time."""
    data = par2.read_bytes()
    seen = list(packets(data))
    for at, set_id, kind, body, md5 in seen:
        assert hashlib.md5(set_id + kind + body).digest() == md5 and len(body) % 4 == 0
    main = [body for _, _, kind, body, _ in seen if kind == b"PAR 2.0\0Main\0\0\0\0"]
    assert len(main) == 3 and len(set(main)) == 1
    assert {set_id for _, set_id, *_ in seen} == {hashlib.md5(main[0]).digest()}
    assert any(kind == b"PAR 2.0\0Creator\0" for _, _, kind, _, _ in seen)
    slice_size, count = struct.unpack_from("<QI", main[0])
    ids = [main[0][12 + 16 * i:28 + 16 * i] for i in range(count)]
    assert count == len(files) and ids == sorted(ids, key=lambda i: i[::-1])
    described = {body[:16]: body[16:] for _, _, kind, body, _ in seen if kind == b"PAR 2.0\0FileDesc"}
    sums = {body[:16]: body[16:] for _, _, kind, body, _ in seen if kind == b"PAR 2.0\0IFSC\0\0\0\0"}
    slices = []
    for file_id in ids:
        d = described[file_id]
        length = struct.unpack_from("<Q", d, 32)[0]
        name = d[40:].rstrip(b"\0")
        content = files[name.decode()]
        assert length == len(content) and d[:16] == hashlib.md5(content).digest()
        assert d[16:32] == hashlib.md5(content[:16384]).digest()
        assert file_id == hashlib.md5(d[16:40] + name).digest()
        own = [content[i:i + slice_size].ljust(slice_size, b"\0") for i in range(0, length, slice_size)]
        assert sums[file_id] == b"".join(hashlib.md5(s).digest() + struct.pack("<I", zlib.crc32(s)) for s in own)
        slices += own
    recovery = {struct.unpack_from("<I", body)[0]: body[4:] for _, _, kind, body, _ in seen if kind == b"PAR 2.0\0RecvSlic"}
    assert sorted(recovery) == list(range((len(slices) * percent + 99) // 100))
    constants = [gf_power(2, n) for n in range(1, 2 * len(slices) + 10) if all(n % f for f in (3, 5, 17, 257))][:len(slices)]
    # A few words of a few blocks: enough to catch a wrong order or constant.
    for exponent in sorted(recovery)[:3] + sorted(recovery)[-1:]:
        factors = [gf_power(c, exponent) for c in constants]
        for word in (0, 1, slice_size // 2 - 1):
            expected = 0
            for factor, s in zip(factors, slices):
                expected ^= gf_mul(factor, struct.unpack_from("<H", s, word * 2)[0])
            assert struct.unpack_from("<H", recovery[exponent], word * 2)[0] == expected, (exponent, word)


def protect(folder, files, percent, name="set.par2"):
    folder.mkdir()
    for file, data in files.items():
        (folder / file).write_bytes(data)
    _, out = run("protect", folder / name, percent, lines=[str(folder / f) for f in files], code=0)
    assert out[-1][0] == "R" and any(line[:2] == ["P", "100"] for line in out)
    assert not list(folder.glob(".larchik-*"))
    return folder / name


def states(out):
    return {line[4]: line[1] for line in out if line[0] == "F"}


def answer(out):
    return next(line[1] for line in out if line[0] == "R")


def restore(par2, files, expected, target):
    """Repairs and checks that exactly the expected files come out, right, and nothing else changes."""
    folder = par2.parent
    before = {p.name: p.read_bytes() for p in folder.iterdir() if p.is_file() and not p.is_symlink()}
    _, out = run("inspect", par2, code=1)
    assert answer(out) == "yes", out
    assert {n for n, s in states(out).items() if s != "w"} == set(expected), (states(out), expected)
    shutil.rmtree(target, ignore_errors=True)
    _, out = run("repair", par2, target, code=0)
    assert sorted(line[1] for line in out if line[0] == "W") == sorted(expected)
    assert sorted(p.name for p in target.iterdir()) == sorted(expected)
    for name in expected:
        assert (target / name).read_bytes() == files[name], name
    assert before == {p.name: p.read_bytes() for p in folder.iterdir() if p.is_file() and not p.is_symlink()}


def recovery(root):
    volumes = {f"a.7z.{i:03}": noise(100_000) for i in range(1, 11)}
    mixed = {"photo.bin": noise(300_001), "Отчёт 1.txt": b"line\n" * 4000, "zeros": bytes(50_000), "empty": b"", "tiny": b"x"}
    check_format(protect(root / "format", mixed, 10), mixed, 10)
    check_format(protect(root / "one", {"f": noise(5000)}, 100), {"f": (root / "one" / "f").read_bytes()}, 100)

    # Damage here and there.
    par2 = protect(root / "random", mixed, 20)
    assert run("inspect", par2, code=0)[1]
    data = bytearray(mixed["photo.bin"])
    for _ in range(20):
        at = rng.randrange(len(data) - 100)
        data[at:at + 50] = noise(50)
    (par2.parent / "photo.bin").write_bytes(data)
    (par2.parent / "tiny").write_bytes(b"y")
    restore(par2, mixed, ["photo.bin", "tiny"], root / "out")

    # A whole volume is gone, and then two, which 10 % cannot bring back.
    par2 = protect(root / "volumes", volumes, 10)
    (par2.parent / "a.7z.004").unlink()
    restore(par2, volumes, ["a.7z.004"], root / "out")
    (par2.parent / "a.7z.007").unlink()
    _, out = run("inspect", par2, code=1)
    assert answer(out) == "no", out
    shutil.rmtree(root / "out")
    _, out = run("repair", par2, root / "out", code=1)
    assert answer(out) == "no" and any(line[0] == "X" for line in out) and not list((root / "out").iterdir())
    # A file that only moved needs no recovery slices and comes back all the same.
    (par2.parent / "a.7z.002").write_bytes(b"junk" + volumes["a.7z.002"])
    shutil.rmtree(root / "out")
    _, out = run("repair", par2, root / "out", code=1)
    assert [line for line in out if line[0] == "W"] == [["W", "a.7z.002"]]
    assert [p.name for p in (root / "out").iterdir()] == ["a.7z.002"]
    assert (root / "out" / "a.7z.002").read_bytes() == volumes["a.7z.002"]

    big = {"big": noise(2_000_000)}
    par2 = protect(root / "shifted", big, 10)
    original = big["big"]
    for damaged, most in [
        (original[:1_900_000], 100),
        (original[:1000] + noise(333) + original[1000:], 2),
        (original[:500_000] + original[500_700:], 2),
        (noise(5) + original + noise(9000), 0),
        (original[:1_000_000] + bytes(60_000) + original[1_060_000:], 62),
    ]:
        (par2.parent / "big").write_bytes(damaged)
        _, out = run("inspect", par2, code=1)
        lost = int(next(line[3] for line in out if line[0] == "F"))
        assert lost <= most, (lost, most)
        restore(par2, big, ["big"], root / "out")

    # The recovery file is damaged too: one spot at a time, wherever it is.
    (par2.parent / "big").write_bytes(original[:100_000] + noise(3000) + original[103_000:])
    good = par2.read_bytes()
    for at in [0, 100, len(good) // 2 - 1000, len(good) // 2, len(good) - 5000, rng.randrange(len(good) - 5000)]:
        par2.write_bytes(good[:at] + noise(5000) + good[at + 5000:])
        restore(par2, big, ["big"], root / "out")
    for bad in [good[:len(good) // 3], good[:200] + good[300:]]:
        par2.write_bytes(bad)
        code, out = run("repair", par2, root / "cut-out")
        if code == 0:
            assert (root / "cut-out" / "big").read_bytes() == original
        shutil.rmtree(root / "cut-out", ignore_errors=True)
    par2.write_bytes(noise(100_000))
    assert run("inspect", par2, code=3)[1][-1][0] == "X"
    par2.write_bytes(good)

    # Too much damage: say so and write nothing wrong.
    (par2.parent / "big").write_bytes(noise(2_000_000))
    shutil.rmtree(root / "out")
    _, out = run("repair", par2, root / "out", code=1)
    assert answer(out) == "no" and not list((root / "out").iterdir())

    # The originals are never written over, and what stands in the folder already neither.
    assert run("repair", par2, par2.parent, code=4)
    assert run("repair", par2, par2.parent / ".." / par2.parent.name, code=4)
    (par2.parent / "big").write_bytes(original[:-1])
    (root / "out" / "big").symlink_to(root / "victim")
    run("repair", par2, root / "out", code=4)
    assert not (root / "victim").exists()

    # A link under a protected name is not followed.
    (par2.parent / "big").unlink()
    (root / "elsewhere").write_bytes(original)
    (par2.parent / "big").symlink_to(root / "elsewhere")
    _, out = run("inspect", par2, code=1)
    assert states(out) == {"big": "m"} and answer(out) == "no"

    # Names from the packets are not to be trusted.
    par2 = protect(root / "hostile", {"name-of-16-bytes": noise(3000)}, 100)
    good = par2.read_bytes()
    for name in [b"../escape", b"/tmp/escape", b"a/b", b"..", b".", b"a\\b", b"x\0y", b""]:
        changed = b""
        for _, set_id, kind, body, _ in packets(good):
            if kind == b"PAR 2.0\0FileDesc":
                body = body[:56] + name.ljust(16, b"\0")[:16]
            changed += signed(set_id, kind, body)
        par2.write_bytes(changed)
        (par2.parent / "name-of-16-bytes").write_bytes(b"damaged")
        run("repair", par2, root / "hostile-out", code=4)
        assert not (root / "escape").exists() and not list((root / "hostile-out").glob("*"))

    # Rightly signed packets with nonsense in them must not break the reader.
    seen = list(packets(good))
    for _ in range(300):
        changed = b""
        for _, set_id, kind, body, _ in seen:
            body = bytearray(body)
            if body and rng.random() < 0.5:
                for _ in range(rng.randrange(1, 4)):
                    at = rng.randrange(len(body))
                    body[at:at + 8] = rng.choice([noise(8), bytes(8), b"\xff" * 8, struct.pack("<Q", 1 << rng.randrange(64))])[:len(body) - at]
                body += bytes(-len(body) % 4)
            if kind == b"PAR 2.0\0Main\0\0\0\0" and rng.random() < 0.7:
                set_id = hashlib.md5(body).digest()
                seen_id = set_id
                changed = changed.replace(seen[0][1], seen_id)
            changed += signed(set_id, kind, bytes(body))
        if rng.random() < 0.3:
            changed = changed[:rng.randrange(len(changed))]
        par2.write_bytes(changed)
        shutil.rmtree(root / "hostile-out", ignore_errors=True)
        run("repair", par2, root / "hostile-out", timeout=20)

    # What protect refuses.
    for lines, percent in [([], 10), ([str(root / "missing")], 10), ([str(root / "one" / "f")], 0), ([str(root / "one" / "f")], 101),
                           ([str(root / "one" / "f"), str(root / "random" / "tiny")], 10), ([str(root / "one")], 10)]:
        run("protect", root / "refused.par2", percent, lines=lines, code=4)
        assert not (root / "refused.par2").exists()
    run("protect", root / "one" / "f", 10, lines=[str(root / "one" / "f")], code=4)


def compatibility(root):
    par2cmd = shutil.which("par2")
    if not par2cmd:
        print("rescue.py: no par2 program here, compatibility with it was NOT checked")
        return
    files = {"one.bin": noise(300_000), "two.bin": noise(100_001)}
    ours = protect(root / "ours", files, 20)
    subprocess.run([par2cmd, "verify", "-q", ours], check=True, capture_output=True)
    (ours.parent / "one.bin").write_bytes(files["one.bin"][:1000] + files["one.bin"][1100:])
    (ours.parent / "two.bin").unlink()
    (ours.parent / "one.bin").write_bytes(files["one.bin"][:1000] + files["one.bin"][1100:])
    subprocess.run([par2cmd, "repair", "-q", ours], capture_output=True)
    assert not (ours.parent / "two.bin").exists() or (ours.parent / "two.bin").read_bytes() == files["two.bin"]

    theirs = root / "theirs"
    theirs.mkdir()
    for name, data in files.items():
        (theirs / name).write_bytes(data)
    subprocess.run([par2cmd, "create", "-q", "-r40", "set.par2", *files], cwd=theirs, check=True, capture_output=True)
    run("inspect", theirs / "set.par2", code=0)
    (theirs / "two.bin").unlink()
    restore(theirs / "set.par2", files, ["two.bin"], root / "out-theirs")


# ---- carving ----

def png(width, height):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    rows = b"".join(b"\0" + noise(width * 3) for _ in range(height))
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")


def jpeg(size, thumbnail=b""):
    def segment(marker, data):
        return bytes([0xFF, marker]) + struct.pack(">H", len(data) + 2) + data
    entropy = noise(size).replace(b"\xff", b"\xff\0") + b"\xff\xd3" + noise(100).replace(b"\xff", b"\xff\0")
    exif = segment(0xE1, b"Exif\0\0" + thumbnail) if thumbnail else b""
    return (b"\xff\xd8" + segment(0xE0, b"JFIF\0" + bytes(9)) + exif + segment(0xDB, bytes(65)) + segment(0xC0, bytes(9))
            + segment(0xC4, bytes(20)) + segment(0xDA, bytes(6)) + entropy + b"\xff\xd9")


def gif():
    return b"GIF89a" + struct.pack("<HHBBB", 4, 4, 0x80, 0, 0) + noise(6) + b"!\xf9\4\0\0\0\0\0" + b",\0\0\0\0\4\0\4\0\0\2" + (b"\xc8" + noise(200)) * 5 + b"\0;"


def webp():
    body = b"WEBPVP8 " + struct.pack("<I", 501) + noise(501) + b"\0"
    return b"RIFF" + struct.pack("<I", len(body)) + body


def pdf(updated=False, inner=b""):
    out = b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n"
    offsets = []
    for number, body in enumerate([b"<< /Type /Catalog >>", b"<< /Length %d >>\nstream\n" % len(inner or b"text") + (inner or b"text") + b"\nendstream"], 1):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % number + body + b"\nendobj\n"

    def tail(out, entries):
        table = len(out)
        out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(entries) + 1)
        out += b"".join(b"%010d 00000 n \n" % o for o in entries)
        return out + b"trailer\n<< /Size 3 >>\nstartxref\n%d\n%%%%EOF\n" % table

    out = tail(out, offsets)
    if updated:
        offsets.append(len(out))
        out += b"3 0 obj\n<< >>\nendobj\n"
        out = tail(out, offsets)
    return out


def sqlite(root):
    path = root / "db.sqlite"
    path.unlink(missing_ok=True)
    db = sqlite3.connect(path)
    db.execute("create table t(x)")
    db.executemany("insert into t values (?)", [(noise(500),) for _ in range(100)])
    db.commit()
    db.close()
    return path.read_bytes()


def mp4():
    def box(kind, data):
        return struct.pack(">I", len(data) + 8) + kind + data
    return box(b"ftyp", b"isom\0\0\2\0isomiso2") + box(b"free", b"") + box(b"mdat", noise(3000)) + box(b"moov", noise(200))


def mp3(frames=40, tag=True):
    head = b"ID3\3\0\0\0\0\2\0" + bytes(256) if tag else b""
    return head + b"".join(b"\xff\xfb\x90\x64" + noise(413) for _ in range(frames))


class Unseekable(io.BytesIO):
    def seekable(self): return False
    def seek(self, *args): raise io.UnsupportedOperation()
    def tell(self): raise io.UnsupportedOperation()


def zipped(entries, stream=False):
    out = Unseekable() if stream else io.BytesIO()
    with zipfile.ZipFile(out, "w") as z:
        for name, data, method in entries:
            if name.endswith("64"):
                with z.open(zipfile.ZipInfo(name), "w", force_zip64=True) as f:
                    f.write(data)
            else:
                z.writestr(name, data, method)
    return out.getvalue()


def carve(root, data, name="input"):
    source, target = root / name, root / "carved"
    source.write_bytes(data)
    shutil.rmtree(target, ignore_errors=True)
    code, out = run("carve", source, target, timeout=60)
    assert source.read_bytes() == data
    results = [line for line in out if line[0] == "C"]
    assert sorted(line[5] for line in results) == sorted(p.name for p in target.iterdir())
    return results, [(line, (target / line[5]).read_bytes()) for line in results]


def carving(root):
    root.mkdir()
    photo = jpeg(5000, thumbnail=jpeg(200))
    (root / "text").write_bytes(b"seven " * 10000)
    run("create", root / "a.7z", 5, 0, lines=["", str(root / "text")], code=0)
    entries = [("inside.jpg", photo, zipfile.ZIP_STORED), ("words.txt", b"word " * 3000, zipfile.ZIP_DEFLATED),
               ("pic.png", png(20, 20), zipfile.ZIP_DEFLATED)]
    intact = zipped(entries)
    known = {
        "jpg": photo, "png": png(40, 30), "gif": gif(), "webp": webp(), "pdf": pdf(), "7z": (root / "a.7z").read_bytes(),
        "sqlite": sqlite(root), "mp4": mp4(), "mp3": mp3(), "gz": gzip.compress(b"hello " * 1000) + gzip.compress(noise(100)), "zip": intact,
        "docx": zipped([("word/document.xml", b"<a/>" * 100, zipfile.ZIP_DEFLATED)]),
    }
    extra = [("pdf", pdf(updated=True)), ("pdf", pdf(inner=pdf())), ("mp3", mp3(20, tag=False))]
    # Where sips is, also what a real encoder writes.
    if shutil.which("sips"):
        (root / "p.png").write_bytes(png(64, 48))
        for kind, form in [("jpg", "jpeg"), ("gif", "gif"), ("heic", "heic")]:
            made = subprocess.run(["sips", "-s", "format", form, root / "p.png", "--out", root / f"real.{kind}"], capture_output=True)
            if made.returncode == 0:
                extra.append((kind, (root / f"real.{kind}").read_bytes()))
    parts = list(known.items()) + extra
    image, places = bytearray(noise(1000)), []
    for kind, data in parts:
        places.append((len(image), kind, data))
        image += data + noise(rng.choice([0, 1, 37, 5000]))
    results, files = carve(root, bytes(image))
    got = [(int(line[2]), line[4], sha(data), line[1]) for line, data in files]
    assert got == [(at, kind, sha(data), "w") for at, kind, data in places], [g[:2] for g in got]

    # Cut short, each is reported as a part, and what follows is still found.
    for kind in ["jpg", "png", "gif", "webp", "pdf", "7z", "sqlite", "mp4", "mp3", "gz"]:
        data = known[kind] if kind != "gz" else gzip.compress(noise(3000))
        cut = data[:len(data) * 2 // 3]
        results, files = carve(root, cut)
        mine = [(line, found) for line, found in files if line[4] == kind and line[2] == "0"]
        assert mine and mine[0][0][1] == "p", (kind, [(r[1], r[4], r[2]) for r in results])
        assert cut.startswith(mine[0][1]), kind
        results, files = carve(root, cut + noise(100) + known["png"])
        assert any(line[1] == "w" and found == known["png"] for line, found in files) or kind in ("7z", "mp4", "sqlite"), kind

    # A ZIP without its list of files: every entry comes back by itself.
    for variant, stream in [(False, False), (False, True), (True, False), (True, True)]:
        wanted = entries + [("big64" if variant else "more.bin", noise(70_000), zipfile.ZIP_DEFLATED)]
        if not variant:
            wanted.append(("stored.bin", noise(3000), zipfile.ZIP_STORED))
        data = zipped(wanted, stream)
        data = data[:data.index(b"PK\1\2")]
        results, files = carve(root, data)
        assert [(line[7], sha(found), line[1]) for line, found in files] == [(n, sha(d), "w") for n, d, _ in wanted], (variant, stream, results)
        assert [line[4] for line in results[:3]] == ["jpg", "txt", "png"]
    # Cut inside an entry, and one entry damaged under an intact list.
    data = zipped(entries)
    results, _ = carve(root, data[:data.index(b"words.txt") + 30])
    assert [(line[1], line[7]) for line in results] == [("w", "inside.jpg"), ("p", "words.txt")]
    damaged = bytearray(data)
    damaged[100] ^= 1
    results, files = carve(root, bytes(damaged))
    assert [line[1] for line in results if line[7] == "inside.jpg"] == ["p"]
    assert sha(b"word " * 3000) in {sha(found) for _, found in files}

    # Names in the entries only get reported.
    hostile = zipped([("../../escape.sh", b"x" * 100, zipfile.ZIP_STORED), ("/abs/n.a b", b"y" * 100, zipfile.ZIP_DEFLATED),
                      ("tab\there", b"z" * 100, zipfile.ZIP_STORED)])
    results, _ = carve(root, hostile[:hostile.index(b"PK\1\2")])
    assert [line[5] for line in results] == ["0001.sh", "0002.bin", "0003.bin"]
    assert results[0][7] == "../../escape.sh" and results[2][7] == "tab\u2809here" and not (root.parent / "escape.sh").exists()

    # What is already in the folder stays.
    (root / "carved" / "0001.7z").write_bytes(b"mine")
    run("carve", root / "a.7z", root / "carved", code=0)
    assert (root / "carved" / "0001.7z").read_bytes() == b"mine" and (root / "carved" / "0002.7z").read_bytes() == (root / "a.7z").read_bytes()

    # Many false beginnings must not take forever.
    for mark in [b"%PDF-1.4\n", b"\xff\xd8\xff\xda", b"PK\3\4", b"GIF89a\0\0\0\0\0\0\0", b"\x1f\x8b\x08\0", b"ID3\3\0\0\0\0\0\0"]:
        started = time.monotonic()
        carve(root, mark * (2_000_000 // len(mark)))
        assert time.monotonic() - started < 30, mark

    # Mutations of everything above.
    mixed = bytes(image) + zipped(entries, True)
    names = set(os.listdir(root)) | {"input", "carved"}
    for round_number in range(400):
        data = bytearray(mixed if round_number % 40 == 0 else mixed[rng.randrange(len(mixed)):][:rng.randrange(200, 40_000)])
        if round_number % 3 == 0:
            kind, part = rng.choice(parts)
            data = bytearray(part)
        for _ in range(rng.randrange(1, 12)):
            if not data:
                break
            at = rng.randrange(len(data))
            what = rng.randrange(5)
            if what == 0:
                data[at] ^= 1 << rng.randrange(8)
            elif what == 1:
                data[at:at + 4] = rng.choice([bytes(4), b"\xff" * 4, b"\x7f\xff\xff\xff", noise(4)])
            elif what == 2:
                del data[at:at + rng.randrange(1, 100)]
            elif what == 3:
                data[at:at] = data[rng.randrange(len(data)):][:rng.randrange(1, 200)]
            else:
                del data[at:]
        (root / "fuzz").write_bytes(data)
        shutil.rmtree(root / "carved", ignore_errors=True)
        run("carve", root / "fuzz", root / "carved", timeout=30)
        assert set(os.listdir(root)) <= names | {"fuzz"}, os.listdir(root)
        assert all(p.is_file() and not p.is_symlink() for p in (root / "carved").iterdir())


with tempfile.TemporaryDirectory(dir=work) as tmp:
    root = Path(tmp)
    recovery(root)
    compatibility(root)
    carving(root / "carving")
print("rescue.py: ok")
