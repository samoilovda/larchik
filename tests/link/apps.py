"""The files the app opens for the program, and the library the addon on Android has."""
import os, threading, time

from pairing import both
from rig import tests
from transfer import data


def chosen(path, name=None, size=None):
    meta = os.stat(path) if size is None else None
    return "=", meta.st_size if meta else size, int(meta.st_mtime) if meta else 1, name or os.path.basename(path), "app:" + path


def start(a, peer, *files):
    a.say("send", peer)
    for file in files:
        a.say(*file)
    a.say("go")
    return a.get("began", None, "out")[1]


def open_all(a, limit=None):
    """An app that opens what it is asked for, at once and in any order."""
    def run():
        seen = 0
        while a.process.poll() is None:
            for fields in a.all("wants")[seen:]:
                seen += 1
                try:
                    a.give(fields[1], fields[2].removeprefix("app:"))
                except (OSError, ValueError):
                    return
            time.sleep(0.002)
    threading.Thread(target=run, daemon=True).start()


def many_kinds(rig, library):
    a, b = rig.link("A", library=library), rig.link("B", library=library)
    peer = a.find(b)
    small = [rig.file(f"s/{i}", str(i).encode(), mtime=1_000_000_000) for i in range(300)]
    big = rig.file("big", data(5_000_000))
    empty = rig.file("empty")
    before = a.files()
    open_all(a)
    parcel = start(a, peer, *(chosen(path, f"папка/{i}") for i, path in enumerate(small)), chosen(big, "../б/./и\u0306\\"), chosen(empty), chosen(big, "папка/.DS_Store"), ("=", "x", "1", "n", "p"))
    a.get("skipped", parcel, "1", since=0)
    b.say("accept", b.get("asks")[1])
    assert a.get("end", parcel, timeout=30)[2:] == ["whole", "302", "302"]
    tree = b.tree()
    assert tree.pop("б/й_") == data(5_000_000) and tree.pop("empty") == b""
    assert tree == {f"папка/{i}": str(i).encode() for i in range(300)}
    assert os.stat(f"{b.folder}/папка/7").st_mtime == 1_000_000_000
    time.sleep(0.3)
    assert a.files() <= before + 1, "left open"


def files_come_from_the_app(rig):
    many_kinds(rig, False)


def the_library_does_the_same(rig):
    many_kinds(rig, True)
    a, b = rig.all
    both(a, b)
    a.say("unpair", a.all("paired")[0][1])
    a.get("unpaired")
    for one in a, b:
        assert one.close() == 0
    home, code = a.home, a.code
    again = rig.link("A", home=home, library=True, start=False)
    again.say("forget-all")
    assert again.process.wait(5) == 0
    assert rig.link("A", home=home, library=True).code != code
    # One that runs keeps its key.
    second = rig.link("A", home=home, library=True, start=False)
    second.say("forget-all")
    second.get("off", "key")
    assert second.process.wait(5) == 4


def what_is_handed_over_is_looked_at(rig):
    a, b = rig.link("A"), rig.link("B")
    peer, good = a.find(b), rig.file("good", b"12345")
    pipe = f"{rig.folder}/pipe"
    os.mkfifo(pipe)
    writer = os.open(pipe, os.O_RDWR)
    for answer, size, result in (rig.file("longer", b"123456"), 5, "changed"), (rig.folder, 5, "unreadable"), (pipe, 5, "unreadable"), (None, 5, "unreadable"), ("999", 5, "unreadable"), ("1", 5, "unreadable"), ("-1", 5, "unreadable"):
        # Alone: nobody over there is asked.
        mark = b.mark()
        parcel = start(a, peer, chosen("x", size=size))
        a.give(a.get("wants")[1], answer)
        assert a.get("end", parcel)[2:] == [result, "0", "1"], answer
        assert not b.all("offer", since=mark)
        # Among others: those arrive.
        parcel = start(a, peer, chosen(good), chosen("x", size=size))
        a.give(a.get("wants", None, "app:" + good)[1], good)
        b.say("accept", b.get("asks")[1])
        mark = a.mark()
        for _ in range(2):
            token, path = a.get("wants")[1:]
            a.give(token, good if path == "app:" + good else answer)
        assert a.get("end", parcel)[2:] == [result, "1", "2"], answer
        b.get("end", None, "broken", "1", "2")
    os.close(writer)
    a.find(b)


def no_answer_holds_up_nothing(rig):
    a, b, c = rig.link("A", given=1500), rig.link("B"), rig.link("C")
    path = rig.file("x", b"1")
    to_b, to_c = a.find(b), a.find(c)
    before = a.files()
    stuck = start(a, to_b, *(chosen(path, f"d/{i}") for i in range(20)))
    late = a.get("wants")[1]
    # Another parcel goes meanwhile.
    parcel = start(a, to_c, chosen(path))
    a.give(a.get("wants")[1], path)
    c.say("accept", c.get("asks")[1])
    a.give(a.get("wants")[1], path)
    a.get("end", parcel, "whole")
    a.say("cancel", stuck)
    a.get("end", stuck, "cancelled")
    # Too late, twice, and for nobody: closed.
    for token in late, late, "77777", "x":
        a.give(token, path)
    time.sleep(0.5)
    assert a.files() <= before + 1
    # Never answered at all.
    stuck = start(a, to_b, chosen(path))
    a.get("end", stuck, "unreadable", "0", "1")
    # Twice while it is wanted: the first counts.
    parcel = start(a, to_b, chosen(path), chosen(path, "y"))
    token = a.get("wants")[1]
    a.give(token, path)
    b.say("accept", b.get("asks")[1])
    first, second = a.get("wants")[1], a.get("wants")[1]
    a.give(second, path)
    a.give(second, rig.folder)
    a.give(first, path)
    a.get("end", parcel, "whole", "2", "2")
    time.sleep(0.3)
    assert a.files() <= before + 2
    # The end does not wait for an answer either.
    start(a, to_b, chosen(path))
    begun = time.monotonic()
    assert a.close() == 0 and time.monotonic() - begun < 1


def only_a_few_are_open(rig):
    a = rig.link("A")
    peers = [rig.link(f"B{i}") for i in range(3)]
    path = rig.file("x", b"1")
    parcels = []
    for b in peers:
        parcels.append(start(a, a.find(b), *(chosen(path, f"d/{i}") for i in range(50))))
        a.give(a.get("wants")[1], path)
        b.say("accept", b.get("asks")[1])
    time.sleep(0.5)
    # None of these is answered.
    waiting = len(a.all("wants")) - 3
    assert 3 <= waiting <= 10, waiting
    for parcel in parcels:
        a.say("cancel", parcel)
        a.get("end", parcel, "cancelled", since=0)


TESTS = tests(globals(), __name__)
