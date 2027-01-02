"""What an independent reviewer did to the program, and what it must not do any more."""
import json, os, random, shutil, socket, threading, time
from concurrent.futures import ThreadPoolExecutor

from pairing import commitment, digits, larchik, rig_print
from rig import API, PAIR, Nothing, Talk, about, announce, offer, post, tests


def friend(b, name="Friend", man=None):
    """A stranger that got an honest yes."""
    own, nonce = rig_print(b), os.urandom(32)
    with Talk(b.port, man) as talk:
        theirs = bytes.fromhex(json.loads(talk.post(PAIR, {"step": "commit", "commit": commitment(man.print, own, nonce), "info": larchik(name, man)})[1])["nonce"])
        talk.post(PAIR, {"step": "show", "nonce": nonce.hex()})
        _, peer, code, who = b.get("code")
        assert (code, who) == (digits(man.print, own, nonce, theirs), "there")
        b.say("match", peer, "yes")
        assert json.loads(talk.post(PAIR, {"step": "wait"})[1])["match"]
        talk.post(PAIR, {"step": "match"})
    b.get("paired", peer)
    return peer


def begin(b, man, *files):
    """A parcel of a paired one: how to upload its files."""
    told = json.loads(post(b.port, f"{API}/prepare-upload", offer(*files, info=larchik("Friend", man)), identity=man)[1])
    return [f"{API}/upload?sessionId={told['sessionId']}&fileId={i}&token={told['files'][str(i)]}" for i in range(len(files))]


def unpairing_ends_what_is_open(rig):
    b, man = rig.link("B"), rig.identity("man")
    peer = friend(b, man=man)
    paths = begin(b, man, ("big", 1000), *((f"f{i}", 3) for i in range(5)))
    number = b.get("began")[1]
    half = Talk(b.port, man).write(f"POST {paths[0]} HTTP/1.1\r\nContent-Length: 1000\r\n\r\nabc")
    time.sleep(0.3)
    b.say("unpair", peer)
    assert b.get("end", number)[2:] == ["cancelled", "0", "6"]
    b.get("unpaired", peer)
    assert half.answer()[0] != 200
    assert [post(b.port, path, b"abc", identity=man)[0] for path in paths[1:]] == [403] * 5 and b.tree() == {}
    # The other way: what is going to it.
    a, c = rig.link("A"), rig.link("C")
    peer = a.find(c)
    a.say("pair", peer)
    a.get("code", peer, None, "here")
    a.say("match", peer, "yes")
    c.say("match", c.get("code", None, None, "there")[1], "yes")
    a.get("paired")
    c.get("paired")
    c.say("unpair", c.all("paired")[0][1])
    parcel = a.send(peer, rig.file("x", b"1"))
    asked = c.get("asks")[1]
    a.say("unpair", peer)
    a.get("end", parcel, "cancelled")
    a.get("unpaired", peer, since=0)
    c.get("withdrawn", asked)
    a.say("unpair", peer)
    a.get("trouble", "unpair")
    a.say("unpair", "999")
    a.get("trouble", "unpair")


def a_byte_now_and_then_is_not_sending(rig):
    b, man = rig.link("B"), rig.identity("man")
    friend(b, man=man)
    path, = begin(b, man, ("big", 1000))
    number = b.get("began")[1]
    talk = Talk(b.port, man).write(f"POST {path} HTTP/1.1\r\nContent-Length: 1000\r\n\r\n")
    begun = time.monotonic()
    while not b.all("end", number):
        assert time.monotonic() - begun < 6, "still waiting"
        talk.write("x")
        time.sleep(0.2)
    assert b.all("end", number)[0][2] == "broken"


def memory_has_a_bound(rig):
    """What docs/link.md promises: one stranger, and all that fit in at once."""
    letters = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
    keys = ",".join(f'"{letters[i & 63]}{letters[i >> 6 & 63]}{letters[i >> 12 & 63]}{letters[i >> 18 & 63]}":1' for i in range((8 << 20) // 9 - 20))
    files = ",".join(f'"{i:0>250}":{{"fileName":"{i}{"d/" * 20}{"ж" * 200}","size":1}}' for i in range(9_999))
    known = '{"info":{"alias":"a"},"files":{'
    bodies = {
        "unknown keys": '{"x":{' + keys + "}}", "keys at the top": "{" + keys + "}", "files without sense": known + keys + "}}",
        "the longest names": known + files + "}}", "one long name": known + '"1":{"size":1,"fileName":"' + "ж/" * (2 << 20) + '"}}}',
    }
    worst = 0
    for name, body in bodies.items():
        body = body.encode()
        assert len(body) < 8 << 20, (name, len(body))
        for most, limits in (16, {}), (8, {"tries": 1000}):
            b = rig.link(f"B {name} {most}", json=8 << 20, head=15000, read=20000, answer=3000, **limits)
            before, peak, over, codes = b.memory(), 0, False, []

            def one(_):
                for _ in range(2):
                    try:
                        codes.append(post(b.port, f"{API}/prepare-upload", body, identity=who.pop() if who else None)[0])
                    except OSError:
                        codes.append(-1)
            who = [rig.identity(f"m{i}") for i in range(16)] if limits else []
            crowd = [threading.Thread(target=one, args=(i,)) for i in range(8)]
            for thread in crowd:
                thread.start()
            while any(thread.is_alive() for thread in crowd):
                peak = max(peak, b.memory())
                time.sleep(0.01)
            if not limits:
                # None of them was an offer, and after three the next is not even read.
                assert [post(b.port, f"{API}/prepare-upload", body)[0] for _ in range(4)][-1] == 429 or b.all("offer"), codes
            worst = max(worst, peak - before)
            b.kill()
            assert peak - before < 100 << 20, (name, limits, (peak - before) >> 20, codes)
    print(f"      the worst request takes {worst >> 20} MB")


def too_many_files_are_told(rig):
    a, b = rig.link("A", files=20), rig.link("B", files=10)
    for i in range(11):
        rig.file(f"many/{i}", b"1")
    parcel = a.send(a.find(b), f"{rig.folder}/many")
    assert a.get("end", parcel)[2:] == ["broken", "0", "11", "too many files"] and not b.all("offer")
    assert post(b.port, f"{API}/prepare-upload", offer(*((str(i), 1) for i in range(11))))[0] == 413


def nobody_slips_into_a_pairing(rig):
    """It is cut while the person compares, and a stranger of the same name comes at once."""
    b, good, man = rig.link("B", rest=2000), rig.identity("good"), rig.identity("man")
    own, nonce = rig_print(b), os.urandom(32)

    def ask(one, port):
        talk = Talk(b.port, one)
        return talk, talk.post(PAIR, {"step": "commit", "commit": commitment(one.print, own, nonce), "info": larchik("Denis Mac", one, port=port)})[0]
    first, code = ask(good, 1)
    assert code == 200
    first.post(PAIR, {"step": "show", "nonce": nonce.hex()})
    b.get("code")
    first.close()
    b.get("unmatched")
    begun = time.monotonic()
    while (code := ask(man, 2)[1]) != 200:
        assert code == 409
        time.sleep(0.05)
    assert time.monotonic() - begun > 1.5


def a_lost_device_can_always_be_unpaired(rig):
    b, man = rig.link("B"), rig.identity("man")
    friend(b, man=man)
    b.close()
    b = rig.link("B", home=b.home, folder=b.folder)
    who = b.get("knows", since=0)[1]

    def one(k):
        made = rig.identity(f"n{k}")
        shown = post(b.port, f"{API}/register", about("z", made, port=7), identity=made)[0]
        shutil.rmtree(f"{rig.folder}/n{k}.id")
        return shown
    with ThreadPoolExecutor(8) as crowd:
        assert sum(code == 200 for code in crowd.map(one, range(5050))) > 5000
    b.say("unpair", who)
    b.get("unpaired", who)


def one_address_does_not_fill_the_list(rig):
    b = rig.link("B")
    for k in range(12):
        one = rig.identity(f"i{k}")
        post(b.port, f"{API}/register", about(f"fake{k}", one, port=2000 + k), identity=one)
    time.sleep(0.3)
    assert len({line[1] for line in b.all("peer")}) == 5
    # Who is looked for by the person gets on it all the same.
    b.find(rig.link("A"))


def nobody_makes_us_knock_anywhere(rig):
    b = rig.link("B", visits=3)
    doors = [socket.create_server(("127.0.0.1", 0)) for _ in range(8)]
    visits = []

    def stand(door):
        while True:
            try:
                visits.append(door.accept())
            except OSError:
                return
    for door in doors:
        threading.Thread(target=stand, args=(door,), daemon=True).start()
    for door in doors:
        announce(rig.group, {**about("printer"), "fingerprint": "x", "protocol": "http", "port": door.getsockname()[1], "announce": True})
    time.sleep(1)
    assert len(visits) == 3, len(visits)
    for door in doors:
        door.close()
    printer = None
    for port in range(9100, 9110):
        try:
            printer = socket.create_server(("127.0.0.1", port))
            break
        except OSError:
            pass
    c = rig.link("C")
    announce(rig.group, {**about("printer"), "fingerprint": "x", "protocol": "http", "port": port, "announce": True})
    printer.settimeout(1)
    try:
        printer.accept()
        raise AssertionError("knocked at a printer")
    except TimeoutError:
        pass
    printer.close()
    assert not c.all("peer", None, "printer")


def parcels_do_not_share_the_same_room(rig):
    st = os.statvfs(rig.folder)
    size = 100 << 20
    b = rig.link("B", reserve=st.f_bavail * st.f_frsize - (150 << 20), read=20000, head=15000, idle=20000)
    told = []
    for k in range(2):
        one = rig.identity(f"r{k}")
        thread = threading.Thread(target=lambda: told.append(post(b.port, f"{API}/prepare-upload", offer((f"f{k}", size), info=about("s", one)), identity=one)))
        thread.start()
        if k == 0:
            b.say("accept", b.get("asks")[1])
        thread.join()
    assert [code for code, _ in told] == [200, 507]
    b.get("end", None, "room")


def a_kill_leaves_no_empty_file(rig, rounds=25):
    """Where the name has to be taken before the file can get it, as on Android 11."""
    for i in range(1500):
        rig.file(f"many/{i}", b"full")
    seen = 0
    for k in range(rounds):
        a, b = rig.link(f"A{k}"), rig.link(f"B{k}", norename=1)
        # An empty file of the person's own, and it stays.
        os.makedirs(b.folder)
        open(f"{b.folder}/mine", "w").close()
        a.send(a.find(b), f"{rig.folder}/many")
        b.say("accept", b.get("asks")[1])
        b.get("kept")
        time.sleep(random.random() * 0.2)
        b.kill()
        seen += any(data == b"" and ".larchik" not in name and name != "mine" for name, data in b.tree().items())
        # Another folder by now: the old one is cleaned up all the same.
        again = rig.link(f"B{k}", home=b.home, folder=f"{rig.folder}/other", norename=1)
        until = time.monotonic() + 3
        while (left := [name for name, data in b.tree().items() if data == b"" and name != "mine" or ".larchik" in name]) and time.monotonic() < until:
            time.sleep(0.05)
        assert not left, left
        assert "mine" in b.tree()
        a.kill()
        again.close()
        assert not [name for name in os.listdir(b.home) if name in ("link-name", "link-folders")]
        shutil.rmtree(b.folder)
    print(f"      {rounds} kills, {seen} of them left an empty file for the next start")


def a_kill_while_the_name_is_taken(rig):
    a, b = rig.link("A"), rig.link("B")
    for i in range(2000):
        rig.file(f"many/{i}", b"full")
    for _ in range(10):
        parcel = a.send(a.find(b), f"{rig.folder}/many")
        b.say("accept", b.get("asks")[1])
        b.get("kept")
        time.sleep(random.random() * 0.2)
        b.kill()
        assert not [name for name, data in b.tree().items() if data == b"" and ".larchik" not in name]
        a.get("end", parcel, "broken")
        b = rig.link("B", home=b.home, folder=b.folder)


TESTS = tests(globals(), __name__)
