"""Checks grep and logs of the Rust core. Usage: grep.py CORE 7ZZ WORKDIR

Builds text in many encodings, documents and archives with words in known places, and compares what the
core finds with a plain search in Python. Then damages them at random: no crash and no hang.
"""
import bz2, collections, gzip, io, lzma, os, random, re, shutil, subprocess, sys, tarfile, zipfile
from pathlib import Path
from xml.sax.saxutils import escape as xml

core, seven, work = (Path(a).resolve() for a in sys.argv[1:4])
work = work / "grep"
shutil.rmtree(work, ignore_errors=True)
work.mkdir(parents=True)
os.chdir(work)
rng = random.Random(11)
failed = 0


def check(name, good, detail=""):
    global failed
    failed += not good
    print("ok  " if good else "FAIL", name, "" if good else str(detail)[:600])


def esc(s):
    return s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")


def unesc(s):
    return re.sub(r"\\(.)", lambda m: {"n": "\n", "r": "\r", "t": "\t"}.get(m[1], m[1]), s)


Hit = collections.namedtuple("Hit", "path entry inner place snippet match")
Found = collections.namedtuple("Found", "code hits more failed done raw")


def grep(query, paths, limit=100000, timeout=120):
    stdin = "".join(esc(str(line)) + "\n" for line in [query, *paths])
    r = subprocess.run([core, "grep", str(limit)], input=stdin.encode(), capture_output=True, timeout=timeout)
    hits, more, bad, done = [], {}, [], None
    for line in r.stdout.decode().split("\n")[:-1]:
        f = line.split("\t")
        if f[0] == "H":
            path, cs, entry, cs2, inner, place, start, length, snippet = (unesc(x) for x in f[1:])
            units = snippet.encode("utf-16-le")
            match = units[2 * int(start):2 * (int(start) + int(length))].decode("utf-16-le")
            hits.append(Hit(path, entry, inner, place, snippet, match))
        elif f[0] == "M":
            more[unesc(f[1]), unesc(f[3]), unesc(f[5])] = int(f[6])
        elif f[0] == "F":
            bad.append((unesc(f[1]), unesc(f[3]), unesc(f[5]), f[6], unesc(f[7])))
        elif f[0] == "D":
            done = [int(x) for x in f[1:]]
        else:
            assert f[0] == "P" and len(f) == 4 or f[0] == "X", line
    return Found(r.returncode, hits, more, bad, done, r)


def raw(name):
    data = b"".join(bytes([ord(c) - 0x2800]) if 0x2800 <= ord(c) < 0x2900 else c.encode() for c in name)
    return data.decode("utf-8", "replace")


def fold(s):
    s = s.replace("\xad", "").replace("\u200b", "").replace("\ufeff", "")
    s = "".join(c.lower() if len(c.lower()) == 1 else c for c in s).replace("ё", "е")
    return re.sub(r"[\s\x00-\x1f\x7f-\x9f]+", " ", s)


def naive(query, text):
    """Lines of the matches, as the core should count them."""
    flat, lines, line = [], [], 1
    for c in text:
        if c in "\xad\u200b\ufeff":
            continue
        f = fold(c)
        if f == " " and flat and flat[-1] == " ":
            line += c == "\n"
            continue
        flat.append(f)
        lines.append(line)
        line += c == "\n"
    flat, q = "".join(flat), fold(query).strip()
    return [lines[m.start()] for m in re.finditer(re.escape(q), flat)]


RU = "ёлка ежик туман Щука река берёза подъезд объявление Йод это же съешь французских булок чаю жаворонок цапля".split()
EN = "needle Haystack quartz Zephyr river stone the of and value config error".split()


def prose(n, words=RU + EN):
    out = []
    for _ in range(n):
        out.append(rng.choice(words))
        out.append(rng.choice([" "] * 12 + ["  ", "\n", "\n", ". ", ", ", "\t", "\r\n"]))
    return "".join(out)


QUERIES = ["ежик", "ЁЛКА", "щука река", "берёза  подъезд", "needle", "HAYSTACK quartz", "стой", "йод это", "ка", "z", "французских булок", "нет такого слова", "river stone", "ъя"]


def check_hits(name, found, query):
    q = fold(query).strip()
    wrong = [h for h in found.hits if fold(h.match) != q or len(h.snippet) > 125 and len(q) < 100 or re.search(r"[\x00-\x1f]", h.snippet)]
    check(f"{name}: snippets", not wrong, wrong[:3])


# --- plain text in every encoding
texts = {}
ru = prose(3000, RU)
both = prose(3000)
for name, text, codec in [
    ("utf8.txt", both, "utf-8"), ("bom.csv", both, "utf-8-sig"), ("le.log", both, "utf-16"), ("bare.md", prose(3000), "utf-16-le"),
    ("be.json", "\ufeff" + prose(2000), "utf-16-be"), ("win.txt", ru, "cp1251"), ("dos.txt", prose(3000, RU), "cp866"),
    ("koi.txt", prose(3000, RU), "koi8-r"), ("late.txt", "plain ascii line\n" * 9000 + prose(500, RU), "cp1251"),
    ("west.txt", "Le café est très chaud. Needle à côté.\n" * 50, "cp1252"), ("big.xml", "<a>" + prose(150_000) + "</a>", "utf-8"),
    ("big1251.txt", prose(150_000, RU), "cp1251"), ("empty.txt", "", "utf-8"), ("tiny.txt", "ёж needle", "utf-8"),
    ("tab\tand \\ name\n.txt", "needle ежик\n", "utf-8"),
]:
    Path(name).write_bytes(text.encode(codec))
    texts[name] = text.lstrip("\ufeff")
Path("binary.bin").write_bytes(b"needle\0\0\0\x01\x02" + rng.randbytes(100_000))
Path("scan.pdf").write_bytes(b"%PDF-1.7\nneedle\n")
Path("folder").mkdir()
names = [*texts, "binary.bin", "scan.pdf", "folder", "no such file"]

queries = QUERIES + ["café est très"]
for _ in range(12):
    at = rng.randrange(len(both) - 40)
    piece = both[at:at + rng.randint(3, 30)]
    if piece.strip():
        queries.append(piece)
for query in queries:
    found = grep(query, names, limit=10_000_000)
    got = collections.defaultdict(list)
    for h in found.hits:
        got[h.path].append(int(h.place[1:]))
    bad = []
    for name, text in texts.items():
        want = naive(query, text)
        count = len(got[name]) + found.more.get((name, "", ""), 0)
        if got[name] != want[:20] or count != len(want):
            bad.append((name, len(want), count, want[:5], got[name][:5]))
    check(f"text {query!r}", not bad, bad[:3])
    check_hits(f"text {query!r}", found, query)
    check(f"text {query!r}: rest", {f[0] for f in found.failed} == {"scan.pdf", "folder", "no such file"} and found.code == 1 and found.done[3] == 1, (found.failed, found.done))

found = grep("needle", ["utf8.txt", "tiny.txt"], limit=5)
check("limit", len(found.hits) == 5 and found.done[0] == 5 and found.done[5] == 1 and found.code == 0, found.done)
check("no limit", grep("needle", ["tiny.txt"]).done == [1, 1, 1, 0, 0, 0])
check("empty query", grep("  \xad ", ["tiny.txt"]).code == 4)
check("long query", grep("x" * 5000, ["tiny.txt"]).code == 0)

# --- documents: where each word must be found
NS = 'xmlns:w="urn:w" xmlns:a="urn:a" xmlns:r="urn:r" xmlns:text="urn:text" xmlns:table="urn:table" xmlns:office="urn:office"'


def package(name, parts, mime=None):
    with zipfile.ZipFile(name, "w", zipfile.ZIP_DEFLATED) as z:
        if mime:
            z.writestr("mimetype", mime, zipfile.ZIP_STORED)
        for part, data in parts.items():
            z.writestr(part, data)


def runs(text):
    """A paragraph with the text cut into runs in the middle of words."""
    cuts = [text[i:i + 3] for i in range(0, len(text), 3)]
    return "<w:p><w:pPr/>" + "".join(f'<w:r><w:rPr><w:b/></w:rPr><w:t xml:space="preserve">{xml(c)}</w:t></w:r>' for c in cuts) + "</w:p>"


package("doc.docx", {
    "word/document.xml": f"<?xml version='1.0' encoding='UTF-8'?><w:document {NS}><w:body>{runs('первый абзац')}<w:p/>{runs('здесь Синяя Птица & co')}"
                         f"<w:p><w:r><w:instrText>secretfield</w:instrText></w:r></w:p></w:body></w:document>",
    "word/header1.xml": f"<w:hdr {NS}>{runs('колонтитул с синяя птица')}</w:hdr>",
    "word/footnotes.xml": f"<w:footnotes {NS}>{runs('сноска: синяя')}{runs('птица')}</w:footnotes>",
    "word/media/image1.png": b"\x89PNG\r\n\x1a\n" + "синяя птица".encode(),
})
package("sheet.xlsx", {
    "xl/workbook.xml": f'<workbook {NS}><sheets><sheet name="Первый" sheetId="1" r:id="rId7"/><sheet name="Two &amp; co" sheetId="2" r:id="rId8"/></sheets></workbook>',
    "xl/_rels/workbook.xml.rels": '<Relationships><Relationship Id="rId8" Target="worksheets/b.xml"/><Relationship Id="rId7" Target="/xl/worksheets/a.xml"/></Relationships>',
    "xl/sharedStrings.xml": '<sst><si><t>ничего</t></si><si/><si><r><t>Синяя </t></r><r><t>птица</t></r><rPh><t>шум</t></rPh></si></sst>',
    "xl/worksheets/a.xml": '<worksheet><sheetData><row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"/><c r="C1" t="s"><v>2</v></c></row></sheetData></worksheet>',
    "xl/worksheets/b.xml": '<worksheet><sheetData><row r="3"><c r="AA3" t="inlineStr"><is><t>синяя птица тут</t></is></c><c r="AB3"><v>31415.5</v></c>'
                           '<c r="AC3" t="str"><f>CONCAT("формула")</f><v>синяя птица</v></c><c r="AD3" t="s"><v>999</v></c></row></sheetData></worksheet>',
})
package("show.pptx", {
    "ppt/presentation.xml": "<p:presentation/>",
    "ppt/slides/slide10.xml": f"<p:sld {NS}><a:p><a:r><a:t>синяя </a:t></a:r><a:r><a:t>птица</a:t></a:r></a:p></p:sld>",
    "ppt/slides/slide2.xml": f"<p:sld {NS}><a:p><a:r><a:t>Синяя птица</a:t></a:r></a:p></p:sld>",
    "ppt/notesSlides/notesSlide2.xml": f"<p:notes {NS}><a:p><a:r><a:t>заметка: синяя птица</a:t></a:r></a:p></p:notes>",
})
package("text.odt", {"content.xml": f'<office:document-content {NS}><text:h>Заголовок</text:h><text:p>си<text:span>няя</text:span><text:s/>птица</text:p></office:document-content>'},
        "application/vnd.oasis.opendocument.text")
package("calc.ods", {"content.xml": f'<office:document-content {NS}><table:table table:name="Лист1"><table:table-row table:number-rows-repeated="4"><table:table-cell/></table:table-row>'
        '<table:table-row><table:table-cell table:number-columns-repeated="3"/><table:table-cell><text:p>синяя</text:p><text:p>птица</text:p></table:table-cell></table:table-row></table:table></office:document-content>'},
        "application/vnd.oasis.opendocument.spreadsheet")
chapter = lambda body: f'<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><head><style>.x{{}}</style></head><body>{body}</body></html>'
package("book.epub", {"META-INF/container.xml": "<container/>", "OPS/one.xhtml": chapter("<p>раз</p><p>два</p>"),
                      "OPS/two.xhtml": chapter("<p>Си<em>няя</em>&#160;пти&shy;ца</p>")}, "application/epub+zip")
fb2 = ('<?xml version="1.0" encoding="windows-1251"?><FictionBook><description><title-info><book-title>Книга</book-title></title-info></description>'
       '<body><section><p>Жил-был ёжик.</p><p><emphasis>Си</emphasis>няя пти­ца — «это» сказка</p></section></body><binary id="c">0KHQuNC90Y/RjyDQv9GC0LjRhtCw</binary></FictionBook>')
Path("book.fb2").write_bytes(fb2.replace("­", "&shy;").encode("cp1251"))
package("book.fb2.zip", {"book.fb2": Path("book.fb2").read_bytes()})
Path("page.html").write_bytes('<!DOCTYPE html><html><head><meta charset="windows-1251"><script>var s = "<синяя птица>";</script></head>\n<body>\n<p>Вот <b>Син</b>яя\nптица</p></body></html>'.encode("cp1251"))
Path("old.doc").write_bytes(b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1" + bytes(100))

# path -> places of "синяя птица"
documents = {
    "doc.docx": ["p3", "f1", "h1"], "sheet.xlsx": ["cПервый!C1", "cTwo & co!AA3", "cTwo & co!AC3"], "show.pptx": ["s2", "s10", "n2"],
    "text.odt": ["p2"], "calc.ods": ["cЛист1!D5"], "book.epub": ["p3"], "book.fb2": ["p3"], "page.html": ["l3"],
}
found = grep("СИНЯЯ  ПТИЦА", [*documents, "book.fb2.zip", "old.doc"])
got = collections.defaultdict(list)
for h in found.hits:
    got[h.path].append(h.place)
for name, places in documents.items():
    check(f"document {name}", got[name] == places, got[name])
check("fb2.zip", [(h.entry, h.place) for h in found.hits if h.path == "book.fb2.zip"] == [("book.fb2", "p3")], got)
check("old Office", [(f[0], f[3]) for f in found.failed] == [("old.doc", "unsupported")], found.failed)
check_hits("documents", found, "синяя птица")
for query, path, count in [("secretfield", "doc.docx", 0), ("шум", "sheet.xlsx", 0), ("31415", "sheet.xlsx", 1), ("формула", "sheet.xlsx", 0),
                           ("& co", "doc.docx", 1), ("ежик", "book.fb2", 1), ("сказка", "book.fb2.zip", 1), ("первый абзац здесь", "doc.docx", 1), ("var s", "page.html", 0)]:
    found = grep(query, [path])
    check(f"{query!r} in {path}", len(found.hits) == count and found.code == 0, (found.hits, found.failed))

# --- archives: each entry is searched as if it were a file
src = Path("src")
(src / "sub").mkdir(parents=True)
entries = {"utf8.txt": both.encode(), "sub/Отчёт.txt": ru.encode("cp1251"), "wide.txt": prose(500).encode("utf-16"), "noise.bin": b"\0\1" * 5000}
plain = {"utf8.txt": both, "sub/Отчёт.txt": ru, "wide.txt": entries["wide.txt"].decode("utf-16")}
for name, data in entries.items():
    (src / name).write_bytes(data)
for name in documents:
    shutil.copy(name, src / name)
top = sorted(p.name for p in src.iterdir())


def seven_zip(name, *switches, items=top, cwd=src):
    subprocess.run([seven, "a", "-bso0", "-bsp0", *switches, str(work / name), "--", *items], cwd=cwd, check=True)


archives = ["a.zip", "a.7z", "solid.7z", "copy.7z", "a.tar", "a.tar.gz", "a.tar.bz2", "a.tar.xz", "lzma.zip", "ppmd.zip", "bzip2.zip"]
seven_zip("a.7z", "-ms=off")
seven_zip("solid.7z")
seven_zip("copy.7z", "-mx0")
seven_zip("lzma.zip", "-mm=lzma")
seven_zip("ppmd.zip", "-mm=ppmd")
seven_zip("bzip2.zip", "-mm=bzip2")
with zipfile.ZipFile("a.zip", "w", zipfile.ZIP_DEFLATED) as z:
    for p in sorted(src.rglob("*")):
        z.write(p, p.relative_to(src))
for name, mode in [("a.tar", "w"), ("a.tar.gz", "w:gz"), ("a.tar.bz2", "w:bz2"), ("a.tar.xz", "w:xz")]:
    with tarfile.open(name, mode, format=tarfile.PAX_FORMAT) as t:
        for item in top:
            t.add(src / item, item)
try:
    from compression import zstd
    Path("a.tar.zst").write_bytes(zstd.compress(Path("a.tar").read_bytes()))
    archives.append("a.tar.zst")
except ImportError:
    pass

for query in ["ежик", "needle", "синяя птица"]:
    alone = grep(query, [str(src / n) for n in [*plain, *documents]], limit=10_000_000)
    want = sorted((os.path.relpath(h.path, src), h.place, h.snippet) for h in alone.hits)
    found = grep(query, archives, limit=10_000_000)
    for archive in archives:
        got = sorted((raw(h.entry), h.place, h.snippet) for h in found.hits if h.path == archive)
        check(f"{archive} {query!r}", got == want, (len(got), len(want), sorted(set(want) ^ set(got))[:4]))
    check(f"archives {query!r}: code", found.code == 0, found.failed)
for name, text in plain.items():
    got = grep("ежик", [str(src / name)])
    check(f"entry {name} against Python", [int(h.place[1:]) for h in got.hits] == naive("ежик", text)[:20])

# --- archives inside archives, one level
inner = io.BytesIO()
with zipfile.ZipFile(inner, "w") as z:
    z.writestr("deep.txt", "needle inside")
    z.writestr("doc.docx", Path("doc.docx").read_bytes())
middle = io.BytesIO()
with zipfile.ZipFile(middle, "w") as z:
    z.writestr("inner.zip", inner.getvalue())
tgz = io.BytesIO()
with tarfile.open(fileobj=tgz, mode="w:gz") as t:
    info = tarfile.TarInfo("t.txt")
    info.size = 12
    t.addfile(info, io.BytesIO(b"needle in it"))
with zipfile.ZipFile("nest.zip", "w") as z:
    z.writestr("inner.zip", inner.getvalue())
    z.writestr("middle.zip", middle.getvalue())
    z.writestr("t.tar.gz", tgz.getvalue())
    z.writestr("x.txt.gz", gzip.compress(b"needle packed"))
    z.writestr("c.7z", Path("a.7z").read_bytes())
    z.writestr("tab\there.txt", "needle")
Path("log.gz").write_bytes(gzip.compress(b"one\nneedle"))
Path("log.xz").write_bytes(lzma.compress(b"needle"))
Path("log.bz2").write_bytes(bz2.compress(b"needle"))
found = grep("needle", ["nest.zip", "log.gz", "log.xz", "log.bz2"], limit=10_000)
got = {(h.path, raw(h.entry), raw(h.inner)) for h in found.hits}
for want in [("nest.zip", "inner.zip", "deep.txt"), ("nest.zip", "t.tar.gz", "t.txt"), ("nest.zip", "x.txt.gz", ""), ("nest.zip", "c.7z", "utf8.txt"),
             ("nest.zip", "tab\there.txt", ""), ("log.gz", "", ""), ("log.xz", "", ""), ("log.bz2", "", "")]:
    check(f"nested {want}", want in got, sorted(got)[:10])
deep = {(raw(f[1]), raw(f[2])) for f in found.failed if f[3] == "deep"}
check("too deep", ("middle.zip", "inner.zip") in deep, found.failed)
check("document two archives deep", ("inner.zip", "doc.docx") in deep, found.failed)

# --- what cannot be read
seven_zip("locked.7z", "-pSecret")
seven_zip("hidden.7z", "-pSecret", "-mhe=on")
seven_zip("locked.zip", "-pSecret", "-mem=AES256")
data = bytearray(Path("a.zip").read_bytes())
data[200:260] = rng.randbytes(60)
Path("hurt.zip").write_bytes(data)
Path("cut.7z").write_bytes(Path("a.7z").read_bytes()[:3000])
Path("cut.tar.gz").write_bytes(Path("a.tar.gz").read_bytes()[:3000])
for name, reason in [("locked.7z", "locked"), ("hidden.7z", "locked"), ("locked.zip", "locked"), ("hurt.zip", "damaged"), ("cut.7z", "damaged"), ("cut.tar.gz", "damaged")]:
    found = grep("needle", [name, "tiny.txt"])
    check(f"{name} says {reason}", found.code == 1 and reason in {f[3] for f in found.failed} and any(h.path == "tiny.txt" for h in found.hits), (found.code, found.failed[:3], found.done))

# --- memory does not grow with the input
def peak(args, stdin=b""):
    """The largest resident size of one run, in MB."""
    p = subprocess.Popen([core, *args], stdin=subprocess.PIPE, stdout=subprocess.DEVNULL)
    p.stdin.write(stdin)
    p.stdin.close()
    _, status, usage = os.wait4(p.pid, 0)
    p.returncode = os.waitstatus_to_exitcode(status)
    return p.returncode, usage.ru_maxrss / (1 << 20 if sys.platform == "darwin" else 1 << 10)


with open("line.txt", "wb") as f:
    for _ in range(200):
        f.write(b"abcdefg " * (1 << 17))
    f.write(b"needle")
with zipfile.ZipFile("bomb.zip", "w", zipfile.ZIP_DEFLATED) as z:
    with z.open("bomb.txt", "w") as f:
        for _ in range(600):
            f.write(b"a" * (1 << 20))
        f.write(b" needle")
for name in ["line.txt", "bomb.zip"]:
    code, megabytes = peak(["grep", "10"], f"needle\n{name}\n".encode())
    check(f"{name}: {megabytes:.0f} MB", code == 0 and megabytes < 40)
    check(f"{name} found", len(grep("needle", [name]).hits) == 1)
code, megabytes = peak(["logs", "line.txt"])
check(f"logs of one line: {megabytes:.0f} MB", code == 0 and megabytes < 40)
os.remove("line.txt")

# --- logs
def logs(*files, code=0):
    r = subprocess.run([core, "logs", *files], capture_output=True, timeout=120)
    assert r.returncode == code, (r.returncode, r.stdout[-500:], r.stderr)
    return [[unesc(x) for x in line.split("\t")] for line in r.stdout.decode().split("\n")[:-1] if not line.startswith("P\t")]


def log(counts, path):
    lines, t = [], 0
    for message, level, count in counts:
        for i in range(count):
            lines.append((rng.random(), f"{level} {message} id={rng.randrange(10**6)} from 10.{i % 200}.0.1 user 'u{i}'"))
    lines.sort()
    text = "".join(f"2027-01-01 {t // 3600 % 24:02}:{t // 60 % 60:02}:{t % 60:02}.000 {line}\n" for t, (_, line) in enumerate(lines))
    Path(path).write_text(text)
    return len(lines)


old_lines = log([("disk full", "ERROR", 10), ("slow reply", "WARN", 40), ("retrying", "WARN", 30), ("gone away", "ERROR", 5), ("hello", "INFO", 100)], "old.log")
new_lines = log([("disk full", "ERROR", 30), ("slow reply", "WARN", 10), ("retrying", "WARN", 31), ("brand new", "FATAL", 2), ("hello", "INFO", 50), ("noise", "DEBUG", 3)], "new.log")
out = logs("new.log", "old.log")
check("log lines", ["N", "n", str(new_lines)] in out and ["N", "o", str(old_lines)] in out, out[:5])
check("log levels", [l[2:] for l in out if l[:2] == ["C", "n"]] == [["FATAL", "2"], ["ERROR", "30"], ["WARN", "41"], ["INFO", "50"], ["DEBUG", "3"]], out[:9])
check("log times", ["T", "n", "2027-01-01 00:00:00.000", f"2027-01-01 00:{(new_lines - 1) // 60:02}:{(new_lines - 1) % 60:02}.000"] in out, out[:4])
groups = {re.search(r"disk full|slow reply|retrying|gone away|brand new", l[7])[0]: l[1:5] for l in out if l[0] == "G"}
check("log groups", groups == {"disk full": ["more", "ERROR", "30", "10"], "slow reply": ["fewer", "WARN", "10", "40"], "retrying": ["same", "WARN", "31", "30"],
                              "brand new": ["new", "FATAL", "2", "0"], "gone away": ["gone", "ERROR", "0", "5"]}, groups)
new_text = Path("new.log").read_text().split("\n")
numbered = all(new_text[int(l[5]) - 1] == l[8] and "disk full" in new_text[int(l[6]) - 1] for l in out if l[0] == "G" and "disk full" in l[7])
check("log line numbers and example", numbered)
check("one log", [l[1] for l in logs("new.log") if l[0] == "G"] == ["-"] * 4)
for name, codec in [("wide.log", "utf-16"), ("win.log", "cp1251"), ("crlf.log", "utf-8-sig")]:
    Path(name).write_bytes("2027-01-01 10:00:00 ERROR Ошибка номер 5 в 'деле'\r\n".encode(codec))
    out = logs(name)
    check(f"log {codec}", ["G", "-", "ERROR", "1", "", "1", "1", "ERROR Ошибка номер <n> в '…'", "2027-01-01 10:00:00 ERROR Ошибка номер 5 в 'деле'"] in out, out)
with open("unique.log", "w") as f:
    for i in range(400_000):
        f.write(f"ERROR cannot open {''.join(chr(103 + (i >> 4 * k) % 16) for k in range(5))} {'x' * 200}\n")
        if i % 100 == 0:
            f.write("WARN the common one\n")
code, megabytes = peak(["logs", "unique.log", "unique.log"])
check(f"logs of different lines: {megabytes:.0f} MB", code == 0 and megabytes < 120)
out = logs("unique.log")
check("full table is told", ["O", "n"] in out and len([l for l in out if l[0] == "G"]) == 200 and any(l[3] == "4000" for l in out if l[0] == "G"))
check("binary log", logs("binary.bin", code=3)[0][0] == "X")
check("missing log", logs("nothing", code=4)[0][0] == "X")

# --- damage at random: refuse or report, never crash or hang
Path("small.log").write_bytes(Path("new.log").read_bytes()[:3000])
for name, mode in [("s.tar", "w"), ("s.tar.gz", "w:gz"), ("s.tar.xz", "w:xz")]:
    with tarfile.open(name, mode) as t:
        t.add("tiny.txt")
        t.add("doc.docx")
seven_zip("s.7z", items=["doc.docx", "sheet.xlsx", "utf8.txt"])
seeds = [*documents, "nest.zip", "s.7z", "s.tar", "s.tar.gz", "s.tar.xz", "book.fb2.zip", "bare.md", "dos.txt", "log.bz2", "log.xz", "small.log"]
if Path("a.tar.zst").exists():
    seeds.append("a.tar.zst")


def mutate(data):
    data = bytearray(data)
    for _ in range(rng.choice([1, 1, 2, 5, 30])):
        if not data:
            break
        at = rng.randrange(len(data))
        kind = rng.randrange(5)
        if kind == 0:
            data[at] ^= 1 << rng.randrange(8)
        elif kind == 1:
            data[at:at + 8] = rng.choice([b"\xff" * 8, bytes(8), rng.randbytes(8), b"\xff\xff\xff\x7f\0\0\0\0"])
        elif kind == 2:
            del data[at:at + rng.randint(1, 500)]
        elif kind == 3:
            data[at:at] = rng.choice([b"<", b"<![CDATA[", b"<!--", b"&#", b"\"", b"<c t=\"s\"><v>99999999999", data[max(0, at - 300):at]])
        else:
            data = data[:at]
    return bytes(data)


crashes = []
for i in range(600):
    seed = seeds[i % len(seeds)]
    data = Path(seed).read_bytes()
    if zipfile.is_zipfile(seed) and i % 2:
        # Damage the XML itself, past the checksums of the ZIP.
        out = io.BytesIO()
        with zipfile.ZipFile(seed) as z, zipfile.ZipFile(out, "w") as w:
            names = z.namelist()
            hurt = rng.choice(names)
            for n in names:
                w.writestr(n, mutate(z.read(n)) if n == hurt or rng.random() < 0.3 else z.read(n))
        data = out.getvalue()
    else:
        data = mutate(data)
    Path("mutant").write_bytes(data)
    try:
        found = grep("needle", ["mutant"], timeout=30)
        good = found.code in (0, 1) and found.done is not None
        r = subprocess.run([core, "logs", "mutant"], capture_output=True, timeout=30)
        good &= r.returncode in (0, 3, 4)
        detail = (found.code, found.raw.stderr[-300:], r.returncode, r.stderr[-300:])
    except subprocess.TimeoutExpired as error:
        good, detail = False, error
    except Exception as error:
        good, detail = False, repr(error)
    if not good:
        shutil.copy("mutant", f"crash-{i}-{seed}")
        crashes.append((i, seed, detail))
check("600 damaged inputs", not crashes, crashes[:3])

print("failed:", failed)
sys.exit(bool(failed))
