"""Check the copy with two other ZIP readers, and compare what they cannot decode as bytes."""
import io, os, stat, struct, subprocess, sys, tempfile, time, zipfile
from pathlib import Path

core, seven, work = (Path(a).resolve() for a in sys.argv[1:4])


def run(source, target, lines="", code=0):
    before = source.read_bytes()
    result = subprocess.run([core, "revise", source, target], input=("\n" + lines).encode(), capture_output=True, timeout=90)
    assert result.returncode == code, (source, result.returncode, result.stdout[-500:], result.stderr)
    assert source.read_bytes() == before
    if code:
        assert not target.exists() and b"X\t" in result.stdout
    else:
        assert b"P\t100\t" in result.stdout
    return target


def check(path):
    with zipfile.ZipFile(path) as z:
        assert z.testzip() is None
    subprocess.run([seven, "t", "-bso0", "-p", path], check=True)


# zipfile writes no CP866 itself, and its insides differ between versions: a plain name of the same length is replaced in the bytes.
PLAIN, CP866 = "@@@@@.txt", "Отчёт.txt".encode("cp866")
assert len(PLAIN) == len(CP866)


class Stream(io.BytesIO):
    def seekable(self): return False
    def seek(self, *args): raise io.UnsupportedOperation()


def central(raw):
    pos = raw.index(b"PK\1\2")
    records = []
    while raw[pos:pos + 4] == b"PK\1\2":
        end = pos + 46 + sum(struct.unpack_from("<HHH", raw, pos + 28))
        records.append(raw[pos:pos + 42] + raw[pos + 46:end])
        pos = end
    return records


with tempfile.TemporaryDirectory(dir=work) as tmp:
    root = Path(tmp)
    source, target = root / "old.apk", root / "new.apk"
    stream = Stream()
    with zipfile.ZipFile(stream, "w") as z:
        z.comment = b"APK\0comment"
        z.writestr("drop", "first")
        info = zipfile.ZipInfo(PLAIN, (2001, 2, 3, 4, 5, 6))
        info.extra, info.comment = b"\xfe\xca\2\0ok", b"kept"
        z.writestr(info, b"old" * 100, zipfile.ZIP_DEFLATED)
        link = zipfile.ZipInfo("link")
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        z.writestr(link, "inside")
        z.writestr("AndroidManifest.xml", "<manifest/>")
    assert stream.getvalue().count(PLAIN.encode()) == 2
    source.write_bytes(stream.getvalue().replace(PLAIN.encode(), CP866))
    listing = subprocess.run([core, "list", source], input=b"\n", capture_output=True, check=True).stdout.decode().splitlines()
    version = next(line[2:] for line in listing if line.startswith("V\t"))
    keys = [line[2:] for line in listing if line.startswith("K\t")]
    run(source, root / "stale", f"version\t{version}0\nkeep\t0\t{keys[0]}\n", 11)
    run(source, root / "wrong-name", f"version\t{version}\nkeep\t0\t{keys[0][:-1]}x\n", 11)
    check(run(source, root / "checked", f"version\t{version}\nkeep\t1\t{keys[1]}\n"))
    text, small = root / "text", root / "small"
    text.write_bytes(b"plain" * 1000)
    small.write_bytes(b"1")
    os.utime(text, (1700000000, 1700000000))
    run(source, target, f"keep\t3\nkeep\t2\nkeep\t1\nadd\t{text}\tНовый\nadd\t{small}\tsmall\nadd\t{root}\tfolder\n")
    check(target)
    with zipfile.ZipFile(source) as a, zipfile.ZipFile(target) as b:
        assert a.comment == b.comment and a.namelist()[1:] == b.namelist()[:3]
        assert b.namelist()[3:] == ["Новый", "small", "folder/"]
        assert b.read("Новый") == text.read_bytes() and b.getinfo("Новый").date_time == time.localtime(1700000000)[:6]
        assert b.getinfo("Новый").compress_type == 8 and b.getinfo("small").compress_type == 0
        assert all(i.flag_bits & 2048 for i in b.infolist()[3:])
        assert source.read_bytes()[a.infolist()[1].header_offset:a.start_dir] == target.read_bytes()[:b.infolist()[3].header_offset]
        assert central(source.read_bytes())[1:] == central(target.read_bytes())[:3]
    empty = run(source, root / "empty.zip")
    assert not zipfile.ZipFile(empty).namelist()
    check(run(empty, root / "added.zip", f"add\t{small}\tone\n"))
    run(source, root / "collision", f"keep\t2\nadd\t{small}\tLINK\n", 10)
    run(source, root / "dos", f"keep\t1\nadd\t{small}\tОТЧЁТ.TXT\n", 10)
    run(work / "crypto.zip", root / "locked", "", 5)
    original = source.read_bytes()
    c = original.index(b"PK\1\2")
    next_c = original.index(b"PK\1\2", c + 4)
    for at, change, code in [(0, b"MZ", 8), (c, b"bad", 7), (len(original) - 22 - len(b"APK\0comment") + 4, b"\1", 6),
                             (next_c + 42, bytes(4), 9)]:
        source.write_bytes(original[:at] + change + original[at + len(change):])
        run(source, root / "bad", "", code)
    data = bytearray(original)
    data[34] ^= 1
    source.write_bytes(data)
    run(source, root / "damaged", "keep\t0\n", 12)
    check(run(source, root / "without-damage", "keep\t1\n"))
    data = bytearray(original)
    data[8] = data[c + 10] = 123
    source.write_bytes(data)
    assert run(source, root / "unknown", "keep\t0\n").read_bytes()[8] == 123
    # ZIP64 in a local header, then a ZIP64 directory even after removing every entry.
    with zipfile.ZipFile(source, "w") as z:
        with z.open("wide", "w", force_zip64=True) as f: f.write(b"data")
    wide = run(source, root / "wide.zip", "keep\t0\n")
    check(wide)
    assert b"PK\6\6" in run(wide, root / "wide-empty.zip").read_bytes()
    with zipfile.ZipFile(source, "w") as z:
        for i in range(65536): z.writestr(str(i), b"")
    large = run(source, root / "many.zip", "".join(f"keep\t{i}\n" for i in range(65536)))
    assert len(zipfile.ZipFile(large).infolist()) == 65536
    check(large)
    # A sparse gap puts the second local header beyond 4 GiB without copying 4 GiB into the test.
    with zipfile.ZipFile(source, "w") as z:
        z.writestr("first", b"one")
        z.start_dir = (1 << 32) + 101
        z.writestr("second", b"two")
    with zipfile.ZipFile(source) as z:
        assert z.getinfo("second").header_offset > (1 << 32)
    moved = root / "moved.zip"
    subprocess.run([core, "revise", source, moved], input=b"\nkeep\t1\n", capture_output=True, check=True)
    check(moved)
    with zipfile.ZipFile(moved) as z:
        assert z.getinfo("second").header_offset == 0 and z.read("second") == b"two"
    # Neither an existing target nor the source itself may be replaced.
    before = moved.read_bytes()
    for old in [moved, empty]:
        assert subprocess.run([core, "revise", old, moved], input=b"\n", capture_output=True).returncode != 0
        assert moved.read_bytes() == before
    # The pipe lets the test stop the writer while it is still busy.
    with text.open("wb") as f: f.truncate(64 << 20)
    for kill in (True, False):
        p = subprocess.Popen([core, "revise", empty, root / "interrupted"], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        p.stdin.write(f"\nadd\t{text}\tbig\n".encode())
        p.stdin.close()
        assert p.stdout.readline().startswith(b"P\t")
        if kill: p.kill()
        else: os.utime(empty, (1000000000, 1000000000))
        p.stdout.read()
        assert p.wait(timeout=30) == (-9 if kill else 11)
        assert not (root / "interrupted").exists()
print("ok   revise")
