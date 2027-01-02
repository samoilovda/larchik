"""Checks the Rust core against 7-Zip. Usage: compare.py CORE 7ZZ WORKDIR (emptied first)

7-Zip packs, the core unpacks, and the other way round: the files must come out the same.
Then archives are damaged at random: the core may refuse them, but not crash, hang, write elsewhere or call spoilt files good.
"""
import gzip, io, os, random, shutil, subprocess, sys, tarfile, time, zipfile, zlib
from pathlib import Path

core, seven, work = (Path(a).resolve() for a in sys.argv[1:4])
shutil.rmtree(work, ignore_errors=True)
work.mkdir(parents=True)
rng = random.Random(7)
failed = 0


def check(name, good, detail=""):
    global failed
    failed += not good
    print("ok  " if good else "FAIL", name, "" if good else detail)


def esc(s):
    return s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")


def run(*args, stdin="", timeout=120):
    r = subprocess.run([core, *map(str, args)], input=stdin.encode(), capture_output=True, timeout=timeout)
    return r.returncode, [l.split("\t") for l in r.stdout.decode().split("\n") if l], r.stderr.decode()


def listing(archive, password=""):
    code, lines, err = run("list", archive, stdin=esc(password) + "\n")
    return code, [l for l in lines if l[0] == "E"], lines, err


def raw(name):
    data = b"".join(bytes([ord(c) - 0x2800]) if 0x2800 <= ord(c) < 0x2900 else c.encode() for c in name)
    return data.decode("utf-8", "replace")


def extract(archive, target, password="", only=None):
    code, entries, lines, err = listing(archive, password)
    if code > 1:
        return code, lines, err
    names = [(e[1], raw(e[10]) if e[9] == "r" else e[10]) for e in entries]
    wanted = [n for n in names if only is None or n[1] in only]
    return run("extract", archive, target, stdin="\n".join([esc(password)] + [f"{i}\t{esc(n)}" for i, n in wanted]) + "\n")


def test(archive, password=""):
    """Reads it all without writing. Returns the code and what is wrong."""
    code, entries, lines, err = listing(archive, password)
    if code > 1:
        return code, [err]
    names = [(e[1], raw(e[10]) if e[9] == "r" else e[10]) for e in entries]
    code, lines, err = run("test", archive, stdin="\n".join([esc(password)] + [f"{i}\t{esc(n)}" for i, n in names]) + "\n")
    return code, [l[1] for l in lines if l[0] == "X"]


def tree(root):
    root = Path(root)
    return {str(p.relative_to(root)): None if p.is_dir() else p.read_bytes() for p in root.rglob("*")}


def times(root):
    root = Path(root)
    return {str(p.relative_to(root)): int(p.stat().st_mtime) for p in root.rglob("*") if p.is_file()}


# --- what to pack
src = work / "src"
words = [bytes(rng.choices(range(97, 123), k=rng.randint(2, 9))) for _ in range(3000)]
def text(n): return b" ".join(rng.choices(words, k=n // 6))[:n]
files = {
    "readme.txt": text(20_000), "пусто.txt": b"", "Документы/Отчёт №5.txt": text(5_000),
    "写真/新しい.jpg": rng.randbytes(300_000), "a/b/c/d/deep.bin": bytes(1_000_000), "one": b"1",
    "big.txt": text(6_000_000), "noise.bin": rng.randbytes(3_000_000), "prog.bin": Path("/bin/bash").read_bytes(),
    "it's 100% [1] = #2.txt": b"odd", "wave.raw": b"".join(int(9000 * (i % 97)).to_bytes(4, "little") for i in range(200_000)),
}
for i in range(300): files[f"many/{i:03}.txt"] = text(rng.randint(1, 3000))
for name, data in files.items():
    p = src / name; p.parent.mkdir(parents=True, exist_ok=True); p.write_bytes(data)
    t = 1_500_000_000 + 2 * rng.randint(0, 100_000_000); os.utime(p, (t, t))
(src / "empty folder").mkdir()
want, want_times = tree(src), times(src)
top = sorted(p.name for p in src.iterdir())


def same(name, target, dates=True):
    got = tree(target)
    bad = [k for k in want.keys() | got.keys() if want.get(k, 0) != got.get(k, 0)]
    check(name, not bad, f"differ: {bad[:5]}")
    if dates and not bad:
        off = [k for k, t in times(target).items() if abs(t - want_times[k]) > 1]
        check(name + " dates", not off, f"{[(k, times(target)[k] - want_times[k]) for k in off[:3]]}")


# --- 7-Zip packs, the core unpacks
made = []
def pack(name, *switches):
    a = work / name
    subprocess.run([seven, "a", "-bso0", "-bsp0", *switches, str(a), "--", *top], cwd=src, check=True)
    made.append(a)
    return a

cases = [
    ("lzma2.7z",), ("lzma2-max.7z", "-mx9"), ("lzma.7z", "-m0=lzma"), ("ppmd.7z", "-m0=ppmd"), ("bzip2.7z", "-m0=bzip2"),
    ("deflate.7z", "-m0=deflate"), ("copy.7z", "-mx0"), ("bcj2.7z", "-m0=bcj2", "-m1=lzma", "-m2=lzma", "-m3=lzma", "-mb0:1", "-mb0s1:2", "-mb0s2:3"),
    ("bcj.7z", "-m0=bcj", "-m1=lzma2"), ("arm64.7z", "-m0=arm64", "-m1=lzma2"), ("arm.7z", "-m0=arm", "-m1=lzma"), ("delta.7z", "-m0=delta:4", "-m1=lzma2"),
    ("nonsolid.7z", "-ms=off"), ("blocks.7z", "-ms=1m"), ("secret.7z", "-pПароль 1"), ("secret-names.7z", "-pПароль 1", "-mhe=on"),
    ("deflate.zip",), ("store.zip", "-mx0"), ("deflate64.zip", "-mm=deflate64"), ("bzip2.zip", "-mm=bzip2"), ("lzma.zip", "-mm=lzma"),
    ("ppmd.zip", "-mm=ppmd"), ("xz.zip", "-mm=xz"), ("aes.zip", "-pPass 1", "-mem=AES256"), ("aes128.zip", "-pPass 1", "-mem=AES128"),
    ("crypto.zip", "-pPass 1", "-mem=ZipCrypto"), ("gnu.tar", "-ttar", "-mm=gnu"), ("pax.tar", "-ttar", "-mm=pax"),
]
for name, *switches in cases:
    a = pack(name, *switches)
    secret = next((s[2:] for s in switches if s.startswith("-p")), "")
    out = work / "out" / name
    code, entries, _, _ = listing(a, secret)
    facts = {raw(e[10]) if e[9] == "r" else e[10]: e for e in entries}["noise.bin"]
    check(f"{name} facts", name.endswith("tar") or (facts[7] == f"{zlib.crc32(files['noise.bin']):08X}" or "aes" in name) and facts[8] and (facts[4] or name.endswith("7z")), str(facts))
    code, lines, err = extract(a, out, secret)
    check(f"{name} code", code == 0, f"{code} {[l for l in lines if l[0] == 'X'][:3]} {err[-300:]}")
    same(name, out)
    percents = [int(l[1]) for l in lines if l[0] == "P"]
    whole, told = sum(map(len, files.values())), [l for l in lines if l[0] == "P"][-1]
    check(f"{name} bytes", int(told[2]) <= whole and int(told[2]) > whole * 0.9 and told[3] == ("" if name.endswith("tar") else str(whole)), str(told))
    check(f"{name} progress", percents == sorted(percents) and percents and percents[-1] >= 99, str(percents[-3:]))
    before = set(work.rglob("*")); check(f"{name} test", test(a, secret) == (0, []) and set(work.rglob("*")) == before, str(test(a, secret)))
    if secret:
        check(f"{name} test with a wrong password", test(a, "wrong")[0] == 2)
        for wrong in ("", "wrong"):
            t = work / "out" / f"{name}-{wrong or 'none'}"
            code, lines, err = extract(a, t, wrong)
            check(f"{name} password '{wrong}'", code == 2 and not any(p.is_file() for p in t.rglob("*")), f"{code} {lines[:2]} {err[-200:]}")

tar = work / "gnu.tar"
packers = {"gz": "gzip -kc", "bz2": "bzip2 -kc", "xz": "xz -kc", "zst": "zstd -qc", "lzma": "xz --format=lzma -kc"}
for ext, command in packers.items():
    if not shutil.which(command.split()[0]): print("skip", ext); continue
    a = work / f"t.tar.{ext}"
    a.write_bytes(subprocess.run([*command.split(), str(tar)], capture_output=True, check=True).stdout)
    made.append(a)
    code, lines, err = extract(a, work / "out" / a.name)
    check(f"{a.name} code", code == 0, f"{code} {lines[-2:]} {err[-300:]}")
    same(a.name, work / "out" / a.name)
    if ext in ("gz", "xz", "zst", "bz2"):  # two streams in a row
        whole = tar.read_bytes(); half = len(whole) // 2 // 512 * 512 + 100; a2 = work / f"two.tar.{ext}"; a2.write_bytes(b"")
        for part in (whole[:half], whole[half:]):
            with open(a2, "ab") as f: f.write(subprocess.run([command.split()[0], "-qc" if ext == "zst" else "-c"], input=part, capture_output=True, check=True).stdout)
        code, lines, err = extract(a2, work / "out" / a2.name); same(a2.name, work / "out" / a2.name)

# one file of many
code, _, _ = extract(work / "lzma2.7z", work / "out/one", only=["many/150.txt", "one"])
check("part of a 7z", code == 0 and {k for k, v in tree(work / "out/one").items() if v is not None} == {"many/150.txt", "one"})
code, _, _ = extract(work / "deflate.zip", work / "out/onezip", only=["Документы/Отчёт №5.txt"])
check("part of a zip", code == 0 and tree(work / "out/onezip").get("Документы/Отчёт №5.txt") == files["Документы/Отчёт №5.txt"])

# tar: links, a hard link is a copy
with tarfile.open(work / "links.tar", "w") as t:
    t.add(src / "one", "one"); i = tarfile.TarInfo("hard"); i.type = tarfile.LNKTYPE; i.linkname = "one"; t.addfile(i)
    i = tarfile.TarInfo("soft"); i.type = tarfile.SYMTYPE; i.linkname = "/etc/passwd"; t.addfile(i)
code, lines, _ = extract(work / "links.tar", work / "out/links")
check("links", code == 1 and tree(work / "out/links") == {"one": b"1", "hard": b"1"} and ["L", "soft"] in lines, str(lines))

# a Shift JIS letter may end in the byte of a backslash: still a file, while an empty "folder\\" is a folder
sjis = {b"@@@@@1": "一覧表".encode("cp932"), b"@@@2": b"dir\\"}
with zipfile.ZipFile(work / "sjis-end.zip", "w") as z:
    for stand_in, data in zip(sjis, (b"budget", b"")):
        i = zipfile.ZipInfo(stand_in.decode()); i.create_system = 0; z.writestr(i, data)
sjis_zip = (work / "sjis-end.zip").read_bytes()
for stand_in, real in sjis.items(): assert sjis_zip.count(stand_in) == 2 and len(stand_in) == len(real); sjis_zip = sjis_zip.replace(stand_in, real)
(work / "sjis-end.zip").write_bytes(sjis_zip)
code, entries, _, _ = listing(work / "sjis-end.zip")
check("a name that ends in a backslash", code == 0 and [e[2] for e in entries] == ["f", "d"], str(entries))

# tar: damage that only the sum at the end shows, and a file cut short
plain = work / "two.tar"
with tarfile.open(plain, "w") as t:
    for name in ("a.txt", "b.txt"): i = tarfile.TarInfo(name); i.size = 15000; t.addfile(i, io.BytesIO(name.encode() * 3000))
stored = bytearray(gzip.compress(plain.read_bytes(), 0)); stored[stored.find(b"a.txta.txt") + 100] ^= 1
packed = gzip.compress(plain.read_bytes())
for name, data, good in (("flipped.tar.gz", stored, False), ("no-sum.tar.gz", packed[:-8], False), ("cut.tar", plain.read_bytes()[:20000], False), ("padded.tar.gz", packed + bytes(512), True)):
    (work / name).write_bytes(data)
    code, entries, _, _ = listing(work / name); check(f"{name} listed", code == (0 if good else 1) and len(entries) == 2, str(code))
    code, lines, _ = extract(work / name, work / "out" / name); check(f"{name} unpacked", code == (0 if good else 1), f"{code} {lines}")
check("a file cut short is not kept", set(tree(work / "out/cut.tar")) == {"a.txt"})

# git archive: a note about the commit is neither a file nor a link
with tarfile.open(work / "git.tar", "w", format=tarfile.PAX_FORMAT, pax_headers={"comment": "0" * 40}) as t:
    i = tarfile.TarInfo("p/a.txt"); i.size = 1; t.addfile(i, io.BytesIO(b"a"))
code, lines, _ = extract(work / "git.tar", work / "out/git")
check("a tar with a comment", code == 0 and set(tree(work / "out/git")) == {"p", "p/a.txt"} and len(listing(work / "git.tar")[1]) == 1, f"{code} {lines}")

# a file and a folder of one name, as on a Linux disk
with zipfile.ZipFile(work / "case.zip", "w") as z:
    for name in ("p/License", "p/license/mit.txt", "p/license/bsd.txt", "p/z.txt", "q/x", "q/X"): z.writestr(name, name)
code, lines, _ = extract(work / "case.zip", work / "out/case")
got = {k: v for k, v in tree(work / "out/case").items() if v is not None}
check("names that differ only in case", code == 0 and sorted(got.values()) == sorted(n.encode() for n in ("p/License", "p/license/mit.txt", "p/license/bsd.txt", "p/z.txt", "q/x", "q/X")), f"{code} {lines} {sorted(got)}")

# one damaged file under a password: the rest comes out, and the password is not to blame
(work / "ten").mkdir()
for n in range(10): (work / f"ten/{n}.bin").write_bytes(rng.randbytes(50_000))
for name, *switches in (("ten-aes.zip", "-mem=AES256", "-mx0"), ("ten-crypto.zip", "-mem=ZipCrypto", "-mx0"), ("ten.7z", "-ms=off", "-mx1"), ("ten-names.7z", "-mhe=on", "-mx1")):
    a = work / name
    subprocess.run([seven, "a", "-bso0", "-bsp0", "-pPass 1", *switches, str(a), "--", "ten"], cwd=work, check=True)
    data = bytearray(a.read_bytes()); data[20_000] ^= 1; a.write_bytes(data)
    code, lines, _ = extract(a, work / "out" / name, "Pass 1")
    whole = sum(v is not None and v == (work / k).read_bytes() for k, v in tree(work / "out" / name).items())
    check(f"{name} damaged", code == 1 and whole == (0 if "names" in name else 9), f"{code} {whole} {lines[:3]}")
    code, lines, _ = extract(a, work / "out" / (name + "-wrong"), "wrong")
    check(f"{name} damaged, wrong password", code == 2 and not any(v is not None for v in tree(work / "out" / (name + "-wrong")).values()), f"{code} {lines[:3]}")

# the first volume alone is for 7-Zip, with a password or without
subprocess.run([seven, "a", "-bso0", "-bsp0", "-pPass 1", "-mhe=on", "-v100k", str(work / "vol.7z"), "--", "ten"], cwd=work, check=True)
for password in ("", "Pass 1"): check(f"volume '{password}'", listing(work / "vol.7z.001", password)[0] == 3)

# --- the core packs, 7-Zip and the system unpack
for name, level, password in [(f"{ext}-{level}{'-p' if p else ''}.{ext}", level, p) for ext in ("7z", "zip") for level in (0, 1, 5, 9) for p in ("", "Пароль 1")]:
    a = work / ("made-" + name)
    code, lines, err = run("create", a, level, 0, stdin="\n".join([esc(password)] + [esc(str(src / n)) for n in top]) + "\n")
    check(f"create {name}", code == 0, f"{code} {lines} {err[-300:]}")
    t = work / "out" / a.name
    r = subprocess.run([seven, "x", "-bsp0", f"-p{password}", f"-o{t}", str(a)], capture_output=True, text=True)
    check(f"7-Zip reads {name}", r.returncode == 0, r.stdout[-500:] + r.stderr[-500:])
    same(f"{name} by 7-Zip", t)
    t = work / "out" / (a.name + "-core")
    extract(a, t, password); same(f"{name} by the core", t)
    if password:
        r = subprocess.run([seven, "t", "-pwrong", str(a)], capture_output=True, text=True); check(f"{name} is locked", r.returncode != 0)
        if name.endswith("7z"): check(f"{name} hides names", "readme" not in subprocess.run([seven, "l", "-p", str(a)], capture_output=True, text=True).stdout)
    elif name.endswith("zip"):
        t = work / "out" / (a.name + "-ditto"); r = subprocess.run(["ditto", "-xk", str(a), str(t)], capture_output=True, text=True)
        check(f"macOS opens {name}", r.returncode == 0, r.stderr); same(f"{name} by macOS", t, dates=False)
    ref = work / f"ref-{level}.{name.rsplit('.')[-1]}"
    if not ref.exists(): subprocess.run([seven, "a", "-bso0", "-bsp0", f"-mx{level}", str(ref), "--", *top], cwd=src, check=True)
    print(f"     size {a.stat().st_size:,} against {ref.stat().st_size:,} by 7-Zip")

# in pieces: 7-Zip puts them together, and one that fits is still a piece
for ext, password in (("7z", "Пароль 1"), ("7z", ""), ("zip", ""), ("zip", "Пароль 1")):
    a = work / f"cut{len(password)}.{ext}"
    code, lines, err = run("create", a, 5, 1_000_000, stdin="\n".join([esc(password)] + [esc(str(src / n)) for n in top]) + "\n")
    pieces = sorted(work.glob(a.name + ".*")); sizes = [p.stat().st_size for p in pieces]
    check(f"create {a.name} in pieces", code == 0 and len(sizes) > 2 and set(sizes[:-1]) == {1_000_000} and 0 < sizes[-1] <= 1_000_000 and not a.exists(), f"{code} {sizes} {lines} {err[-200:]}")
    t = work / "out" / a.name
    r = subprocess.run([seven, "x", "-bsp0", f"-p{password}", f"-o{t}", str(pieces[0])], capture_output=True, text=True)
    check(f"7-Zip reads {a.name} in pieces", r.returncode == 0, r.stdout[-300:] + r.stderr[-300:]); same(f"{a.name} in pieces", t)

# files of one name from different folders, and an archive made inside the folder it packs
for ext in ("7z", "zip"):
    pair = work / f"pair-{ext}"
    for folder, data in (("x", b"first"), ("y", b"second")): (pair / folder).mkdir(parents=True); (pair / folder / "same.txt").write_bytes(data)
    part = pair / "x/.larchik-1.part"; part.mkdir()
    code, lines, err = run("create", part / f"new.{ext}", 5, 0, stdin="\n".join(["", str(pair / "x"), str(pair / "x/same.txt"), str(pair / "y/same.txt")]) + "\n")
    extract(part / f"new.{ext}", work / "out" / pair.name)
    got = {k: v for k, v in tree(work / "out" / pair.name).items() if v is not None}
    check(f"files of one name in a {ext}", code == 0 and got == {"x/same.txt": b"first", "same.txt": b"first", "same (2).txt": b"second"}, f"{code} {got} {err}")

# what is packed already goes in as it is, but not at the highest level
mixed = work / "mixed"; mixed.mkdir(); photo = os.urandom(300_000)
(mixed / "a.JPG").write_bytes(photo); (mixed / "b.txt").write_bytes(b"text " * 60_000); (mixed / "c.mp4").write_bytes(photo[::-1])
for ext, level, password in ((e, l, p) for e in ("7z", "zip") for l in (5, 9) for p in ("", "Пароль 1")):
    a = work / f"mixed-{level}{'-p' if password else ''}.{ext}"
    code, _, err = run("create", a, level, 0, stdin="\n".join([esc(password), esc(str(mixed))]) + "\n")
    listed = subprocess.run([seven, "l", "-slt", "-ba", f"-p{password}", str(a)], capture_output=True, text=True).stdout
    how = {b.split("\n")[0].split("/")[-1]: next(l for l in b.split("\n") if l.startswith("Method")) for b in listed.split("Path = ") if "Method" in b and "Attributes = D" not in b}
    stored = {n: not any(m in how.get(n, "Deflate") for m in ("LZMA", "Deflate")) for n in ("a.JPG", "b.txt", "c.mp4")}
    check(f"{a.name} packs what is worth it", code == 0 and stored == {"a.JPG": level < 9, "b.txt": False, "c.mp4": level < 9}, f"{code} {how} {err}")
    extract(a, work / "out" / a.name, password)
    check(f"{a.name} comes back the same", all((work / "out" / a.name / "mixed" / f.name).read_bytes() == f.read_bytes() for f in mixed.iterdir()))

# names in a new ZIP say what they are written in, so any phone or Windows reads them
named = work / "Имена 日本.txt"; named.write_text("1"); os.utime(named, (1_700_000_000, 1_700_000_000))
run("create", work / "names.zip", 5, 0, stdin=f"\n{esc(str(named))}\n")
with zipfile.ZipFile(work / "names.zip") as z:
    info = z.infolist()[0]
    check("names in a new ZIP are UTF-8", info.filename == named.name and info.flag_bits & 0x800 and info.date_time == time.localtime(1_700_000_000)[:6], str(info))

# folders keep their dates
os.utime(src / "a/b", (1_600_000_000, 1_600_000_000)); os.utime(src / "a", (1_500_000_000, 1_500_000_000))
for name in ("dates.zip", "dates.7z", "dates.tar"):
    subprocess.run([seven, "a", "-bso0", "-bsp0", str(work / name), "--", "a"], cwd=src, check=True)
    extract(work / name, work / "out" / name)
    check(f"{name} folders", [int((work / "out" / name / p).stat().st_mtime) for p in ("a", "a/b")] == [1_500_000_000, 1_600_000_000])

# --- damage
contents = sorted(v for v in want.values() if v is not None)
silent = []
unlike = []
small = [a for a in made if a.stat().st_size < 9_000_000]
outside = set(p.name for p in work.iterdir())
codes, slowest, began = {}, 0, time.time()
rounds = int(os.environ.get("ROUNDS", 400))
for n in range(rounds):
    a = rng.choice(small); data = bytearray(a.read_bytes())
    where = rng.choice(["head", "tail", "any", "cut"])
    if where == "cut": del data[rng.randrange(len(data)):]
    else:
        for _ in range(rng.randint(1, 8)):
            at = {"head": rng.randrange(min(300, len(data))), "tail": len(data) - 1 - rng.randrange(min(4000, len(data))), "any": rng.randrange(len(data))}[where]
            data[at] = rng.randrange(256)
    bad = work / ("bad" + "".join(a.suffixes[-2:])); bad.write_bytes(data)
    secret = "Пароль 1" if "secret" in a.name else "Pass 1" if a.name in ("aes.zip", "aes128.zip", "crypto.zip") else ""
    t0 = time.time(); t = work / "out/bad"
    try: code, lines, err = extract(bad, t, secret)
    except subprocess.TimeoutExpired: code, err = "hang", ""
    if code != "hang" and "duplicate" not in str(lines):
        told, wrong = test(bad, secret); lost = sorted(l[1] for l in lines if l[0] == "X")
        # The test and the real thing say the same, links aside: there is nothing in them to be damaged.
        if (told != code and not (told == 0 and code == 1 and not lost)) or (code < 2 and sorted(wrong) != lost): unlike.append(f"{n} {a.name} {where} {told} {code} {wrong[:2]} {lost[:2]}")
    slowest = max(slowest, time.time() - t0); codes[code] = codes.get(code, 0) + 1
    # A plain tar has no sums, so nobody can tell. Anywhere else no word about damage means whole files.
    if code == 0 and listing(bad, secret)[0] == 0 and a.suffix != ".tar" and sorted(v for v in tree(t).values() if v is not None) != contents:
        silent.append(f"{n} {a.name} {where}"); shutil.copy(bad, work / f"silent-{n}-{a.name}")
    if code not in (0, 1, 2, 3, 4):
        shutil.copy(bad, work / f"crash-{n}-{a.name}"); print("     crash", n, a.name, where, code, err.strip()[:300])
    shutil.rmtree(t, ignore_errors=True)
stray = set(p.name for p in work.iterdir()) - outside - {p.name for p in work.glob("bad*")} - {p.name for p in work.glob("crash*")} - {p.name for p in work.glob("silent*")}
check(f"damage: {rounds} archives, codes {codes}, slowest {slowest:.1f} s", set(codes) <= {0, 1, 2, 3, 4} and not stray, str(stray))
check("the test finds the same damage", not unlike, str(unlike[:5]))
check("damage is never passed over", not silent, str(silent))
print("FAILED" if failed else "ALL GOOD", failed)
sys.exit(bool(failed))
