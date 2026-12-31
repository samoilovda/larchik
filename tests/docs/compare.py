"""Exercise the command line, then ask PDFKit and CoreGraphics to read the results."""
import os, random, subprocess, tempfile, time, zlib
from pathlib import Path

binary = Path("build/rust-docs/release/larchik-docs")
book = Path("build/pdf-samples/book.pdf")
long = book.with_name("long.pdf")
scratch = tempfile.TemporaryDirectory(dir="build")
folder = Path(scratch.name)


def run(*args, lines="", code=0):
    result = subprocess.run([binary, *args], input=lines.encode(), capture_output=True, timeout=10)
    assert result.returncode == code, (args, result.returncode, result.stdout[:300], result.stderr[:300])
    if code in (3, 4):
        assert b"X\t" in result.stdout
    return result.stdout.decode().splitlines()


def check(*args):
    subprocess.run(["build/docs-check", *map(str, args)], check=True, timeout=120)


def build(name, order):
    target = folder / (name + ".pdf")
    lines = "".join(f"{source}\t{page}\t{turn}\n" for source, page, turn in order)
    assert run("build", target, lines=lines)[-1].startswith("P\t100\t")
    return target


def stream(data, attrs=b""):
    return b"<< /Length %d %s >>\nstream\n" % (len(data), attrs) + data + b"\nendstream"


def generate(name, change=None):
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R /Names << /EmbeddedFiles << /Names [(file) 12 0 R] >> "
        b"/Dests << /Names [(last) [7 0 R /Fit]] >> >> /AcroForm << /Fields [10 0 R] >> /Lang (es) >>",
        b"<< /Type /Pages /Kids [3 0 R 4 0 R 5 0 R 6 0 R 7 0 R] /Count 5 /MediaBox [-10 -20 400 450] "
        b"/CropBox [40 30 240 330] /Rotate 90 /Resources 9 0 R >>",
        *[b"<< /Type /Page /Parent 2 0 R /Contents 8 0 R " + rotate + b" >>" for rotate in (
            b"/Rotate 0 /Annots [10 0 R 14 0 R]", b"", b"/Rotate 180", b"/Rotate -90", b"/Rotate 0")],
        stream(b"0 1 0 rg 42 32 10 10 re f 2 0 0 2 100 100 cm"),
        b"<< /XObject << /Stamp1 11 0 R >> >>",
        b"<< /Type /Annot /Subtype /Widget /FT /Sig /T (sign) /Rect [50 40 70 50] /P 3 0 R /AP << /N 11 0 R >> >>",
        stream(b"0 0 1 rg 0 0 20 10 re f", b"/Type /XObject /Subtype /Form /BBox [0 0 20 10]"),
        b"<< /Type /Filespec /F (does-not-exist) /EF << /F 13 0 R >> >>",
        stream(b"file", b"/Type /EmbeddedFile"),
        b"<< /Type /Annot /Subtype /Link /Rect [60 80 90 100] /A << /S /GoTo /D (last) >> >>",
        b"<< /Title (private-title) /Author (private-author) >>"
    ]
    if change:
        change(objects)
    data = bytearray(b"%PDF-1.7\n%\xff\xff\xff\xff\n")
    offsets = []
    for i, value in enumerate(objects, 1):
        offsets.append(len(data))
        data += b"%d 0 obj\n" % i + value + b"\nendobj\n"
    xref = len(data)
    data += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1)
    for offset in offsets:
        data += b"%010d 00000 n \n" % offset
    data += b"trailer\n<< /Root 1 0 R /Info 15 0 R /Size %d >>\nstartxref\n%d\n%%%%EOF\n" % (len(objects)+1, xref)
    path = folder / (name + ".pdf")
    path.write_bytes(data)
    return path


count = int(run("info", book)[0].split("\t")[1])
assert count >= 7
for order in [[1], [1, 3, 7], [7, 2, 7, 4], list(range(1, count + 1))]:
    result = build("book" + str(len(order)), [(book, page, 0) for page in order])
    check("pages", book, result, *order)
    if order == sorted(order):
        check("links", book, result)
    if len(order) < count:
        assert result.stat().st_size < book.stat().st_size
assert run("info", long)[0].startswith("I\t620\t")
modern = Path("build/docs-formats/modern.pdf")
check("pages", modern, build("modern", [(modern, 1, 0)]), 1)
for cipher in ["rc4", "aes"]:
    secret = Path(f"build/docs-formats/{cipher}.pdf")
    run("info", secret, code=2)
    run("build", folder / "no.pdf", lines=f"{secret}\t1\t0", code=2)

sample = generate("sample")
info = run("info", sample)
assert info == ["I\t5\t1\t1\t0\t1", "E\t200\t300\t0", "E\t300\t200\t90", "E\t200\t300\t180",
                "E\t300\t200\t270", "E\t200\t300\t0"], info
kept = build("kept", [(sample, 1, 0), (sample, 5, 0)])
check("pages", sample, kept, 1, 5)
data = kept.read_bytes()
assert b"private-title" in data and b"/Lang" in data and b"/Link" in data and b"/Widget" in data and b"/AP" in data
assert b"/Link" not in build("gone", [(sample, 1, 0)]).read_bytes()
mixed = build("mix", [(sample, 2, 180), (book, 1, 90), (sample, 2, 270)])
assert run("info", mixed)[1:] == ["E\t300\t200\t270", "E\t792\t612\t90", "E\t200\t300\t0"]
assert all(key not in mixed.read_bytes() for key in [b"private-", b"/Info", b"/Lang", b"/Metadata"])
raw = folder / "ink"
raw.write_bytes(b"RGBA 1 2\n" + bytes([255, 0, 0, 255, 0, 0, 255, 128]))
stamped = folder / "stamped.pdf"
lines = "".join(f"{page}\t.1\t.2\t.3\t.4\t{raw}\n" for page in range(1, 5))
run("stamp", sample, stamped, lines=lines)
check("stamp", sample, stamped)
assert stamped.read_bytes().count(b"/SMask") == 1
before = stamped.read_bytes()
run("stamp", sample, stamped, lines=lines, code=4)
assert stamped.read_bytes() == before
raw.write_bytes(b"RGBA 400 600\nx")
run("stamp", sample, folder / "no.pdf", lines=lines, code=4)
assert not (folder / "no.pdf").exists()

for name, index, old, new in [("kids", 1, b"[3 ", b"[2 "), ("parent", 2, b"Parent 2", b"Parent 3")]:
    broken = generate(name, lambda o: o.__setitem__(index, o[index].replace(old, new)))
    run("info", broken, code=3)
    run("build", folder / "no.pdf", lines=f"{broken}\t1\t0", code=3)
def outline_cycle(objects):
    objects[0] = objects[0].replace(b"/Lang", b"/Outlines 16 0 R /Lang")
    objects.append(b"<< /Type /Outlines /First 17 0 R /Last 17 0 R >>")
    objects.append(b"<< /Parent 16 0 R /Title (loop) /Dest [3 0 R /Fit] /Next 17 0 R >>")


cycle = generate("cycle", outline_cycle)
run("build", folder / "no.pdf", lines=f"{cycle}\t1\t0", code=3)
assert not (folder / "no.pdf").exists()
bomb = generate("large", lambda o: o.append(stream(zlib.compress(bytes((64 << 20) + 1)), b"/Filter /FlateDecode")))
run("info", bomb, code=3)
block = stream(zlib.compress(bytes(44 << 20)), b"/Filter /FlateDecode")
many = generate("many", lambda o: o.extend([block] * 6))
run("info", many, code=3)
bad = folder / "bad.pdf"
for size in (0, 10, 1000, sample.stat().st_size - 60):
    bad.write_bytes(sample.read_bytes()[:size])
    run("info", bad, code=3)

rng = random.Random(54)
originals = [sample.read_bytes(), book.read_bytes(), modern.read_bytes()]
for i in range(600):
    data = bytearray(originals[i % len(originals)])
    for j in range(rng.randint(1, 12)):
        data[rng.randrange(len(data))] ^= rng.randrange(1, 256)
    bad.write_bytes(data)
    target = folder / f"mutation-{i}"
    args = ["info", bad] if i % 2 else ["build", target]
    test = subprocess.run([binary, *args], input=f"{bad}\t1\t0".encode(), capture_output=True, timeout=10)
    assert test.returncode in (0, 2, 3, 4), (i, test.returncode)
    if test.returncode in (3, 4):
        assert b"X\t" in test.stdout and not target.exists()
print("600 mutations, no timeout or signal")

for action in ["info", "build"]:
    request = folder / "request"
    request.write_text("".join(f"{long}\t{i}\t0\n" for i in range(1, 621)))
    with request.open() as lines:
        start = time.perf_counter()
        target = folder / "long.pdf"
        proc = subprocess.Popen([binary, action, long if action == "info" else target], stdin=lines, stdout=subprocess.DEVNULL)
        _, status, usage = os.wait4(proc.pid, 0)
        proc.returncode = os.waitstatus_to_exitcode(status)
        assert proc.returncode == 0
        print(f"long.pdf {action}: {(time.perf_counter() - start)*1000:.1f} ms, peak RSS {usage.ru_maxrss / 2**20:.2f} MiB")
assert run("info", target)[0].startswith("I\t620\t")
check("pages", long, target, *range(1, 621))
