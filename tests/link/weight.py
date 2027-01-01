"""Much at once: 2 GB, 20,000 files, and how fast it goes."""
import os, time

from rig import tests


def two_gigabytes_take_no_memory(rig):
    a, b = rig.link("A"), rig.link("B", reserve=0)
    size = 2 << 30
    path = f"{rig.folder}/big"
    part = os.urandom(1 << 20)
    with open(path, "wb") as out:
        for _ in range(size >> 20):
            out.write(part)
    peer = a.find(b)
    before = a.memory(), b.memory()
    parcel = a.send(peer, path)
    b.say("accept", b.get("asks")[1])
    begun, most = time.monotonic(), [0, 0]
    while not (ends := a.all("end", parcel)):
        most = [max(most[0], a.memory()), max(most[1], b.memory())]
        time.sleep(0.05)
    took = time.monotonic() - begun
    assert ends[0][2] == "whole"
    b.get("end", None, "whole")
    assert all(now - then < 12 << 20 for now, then in zip(most, before)), (before, most)
    times = [float(when) for when, fields in a.lines if fields[0] == "at"]
    assert all(later - sooner > 0.05 for sooner, later in zip(times[:-2], times[1:-1])), "more often than ten times a second"
    with open(path, "rb") as one, open(f"{b.folder}/big", "rb") as two:
        while (data := one.read(8 << 20)):
            assert data == two.read(8 << 20)
        assert not two.read(1)
    print(f"      2 GB at {size / took / 1e6:.0f} MB/s, memory at most {most[0] >> 20} and {most[1] >> 20} MB")


def twenty_thousand_files(rig):
    a, b = rig.link("A"), rig.link("B", reserve=0)
    for i in range(20_000):
        folder = f"{rig.folder}/many/папка {i // 500}"
        if i % 500 == 0:
            os.makedirs(folder)
        with open(f"{folder}/file {i}.txt", "w") as out:
            out.write(str(i))
    peer = a.find(b)
    begun = time.monotonic()
    parcel = a.send(peer, f"{rig.folder}/many")
    number = b.get("asks", timeout=30)[1]
    offered = time.monotonic() - begun
    b.say("accept", number)
    assert a.get("end", parcel, timeout=300)[2:] == ["whole", "20000", "20000"]
    took = time.monotonic() - begun
    assert b.get("end", number)[2:] == ["whole", "20000", "20000"]
    for i in range(0, 20_000, 7):
        assert open(f"{b.folder}/many/папка {i // 500}/file {i}.txt").read() == str(i)
    print(f"      20,000 files in {took:.1f} s, the list of them in {offered:.1f} s, memory {a.memory() >> 20} and {b.memory() >> 20} MB")


TESTS = tests(globals(), __name__)
