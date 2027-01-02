"""Receiving and sending: what Bridge's TransferTest covers, and folders, links and names."""
import hashlib, json, os, random, shutil, socket, ssl, subprocess, threading, time

from rig import API, Server, Talk, about, announce, ear, offer, post, raw, tests


def data(size, seed=1):
    return random.Random(seed).randbytes(size)


def files_arrive_as_they_were(rig):
    a, b = rig.link("Отправитель"), rig.link("B", kind="mobile")
    big = data(3_000_000)
    paths = [rig.file("s/Отчёт 写真 👩‍🚀.bin", big, 1_000_000_000.5), rig.file("s/empty.txt"), rig.file("s/evil", data(70_000, 2)), rig.file("t/evil", data(3)), rig.file("s/и\u0306.txt", b"nfd")]
    os.makedirs(f"{rig.folder}/Фото/пусто")
    for name, text in (("a.txt", b"a"), (".git/config", b"c"), ("b/c/d/e.txt", b"e"), ("back\\slash", b"b"), (".larchik-trash/x", b"no")):
        rig.file(f"Фото/{name}", text)
    os.symlink("/etc/hosts", f"{rig.folder}/Фото/link")
    os.symlink(f"{rig.folder}/Фото", f"{rig.folder}/Фото/round")
    os.mkfifo(f"{rig.folder}/Фото/pipe")
    os.symlink(paths[0], f"{rig.folder}/chosen.bin")
    peer = a.find(b)
    parcel = a.send(peer, *paths, f"{rig.folder}/Фото", f"{rig.folder}/chosen.bin", f"{rig.folder}/not there", f"{a.home}/link-key")
    assert a.all("skipped", parcel, "5"), a.lines
    _, number, who, name, code, proved, count, size = b.get("offer")
    assert (name, code, proved, count) == ("Отправитель", a.code, "shown", "10"), (name, code, proved, count)
    total = 2 * len(big) + 70_000 + 3 + 3 + 4
    assert int(size) == total
    a.get("waits", parcel)
    b.get("asks", number)
    b.say("accept", number)
    assert b.get("began", number)[2:] == ["in", who, "10", str(total)]
    assert a.get("end", parcel) == ["end", parcel, "whole", "10", "10"]
    assert b.get("end", number) == ["end", number, "whole", "10", "10"]
    assert a.all("at", parcel)[-1][2:] == [str(total), "10"]
    assert b.all("at", number)[-1][2:] == [str(total), "10"]
    tree = b.tree()
    want = {"Отчёт 写真 👩‍🚀.bin": big, "empty.txt": b"", "evil": data(70_000, 2), "evil (1)": data(3), "й.txt": b"nfd", "chosen.bin": big,
            "Фото/a.txt": b"a", "Фото/.git/config": b"c", "Фото/b/c/d/e.txt": b"e", "Фото/back_slash": b"b"}
    assert {k: len(v) for k, v in tree.items()} == {k: len(v) for k, v in want.items()}, tree.keys()
    assert tree == want
    assert os.stat(f"{b.folder}/Отчёт 写真 👩‍🚀.bin").st_mtime == 1_000_000_000.5
    assert sorted(os.path.relpath(line[2], b.folder) for line in b.all("kept")) == sorted(want)
    # Both remember that files were exchanged, and the next one is let in right away.
    a.get("peer", peer, None, None, None, None, None, "met")
    parcel = a.send(peer, f"{rig.folder}/Фото")
    number = b.get("asks")[1]
    assert b.all("offer", number)[0][5] == "met"
    b.say("accept", number)
    a.get("end", parcel, "whole")
    b.get("end", number)
    assert b.tree()["Фото (1)/b/c/d/e.txt"] == b"e", "a folder that was there is not added to"


def nothing_arrives_without_a_yes(rig):
    a, b = rig.link("A"), rig.link("B")
    peer, path = a.find(b), rig.file("a", data(10))
    for _ in range(3):
        parcel = a.send(peer, path)
        b.say("decline", b.get("asks")[1])
        assert a.get("end", parcel) == ["end", parcel, "declined", "0", "1"]
    parcel = a.send(peer, path)
    a.get("end", parcel, "refused")
    assert len(b.all("offer")) == 3, "the fourth does not reach the screen"
    assert b.tree() == {}


def no_answer_is_no(rig):
    a, b = rig.link("A"), rig.link("B", answer=700)
    parcel = a.send(a.find(b), rig.file("a", data(10)))
    number = b.get("asks")[1]
    b.get("withdrawn", number)
    a.get("end", parcel, "declined")
    b.say("accept", number)
    b.none("began")


def another_certificate_gets_nothing(rig):
    a, one, two = rig.link("A"), rig.identity("one"), rig.identity("two")
    said = {**about("X"), "larchik": 1}
    server = Server(lambda path, *_: (200, said), one)
    peer = a.find(server.port)
    seen = len(server.requests)
    server.identity = two
    parcel = a.send(peer, rig.file("a", data(10)))
    a.get("end", parcel, "stranger")
    assert len(server.requests) == seen, "not a word was said to it"
    # And one that changes in the middle.
    server.identity = one

    def act(path, body, stream, count):
        if path.endswith("/prepare-upload"):
            return 200, {"sessionId": "s", "files": {"0": "t", "1": "t", "2": "t"}}
        if "fileId=1" in path:
            server.identity = two
            stream.sendall(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
            return None
        return 200, said
    server.act = act
    parcel = a.send(peer, *(rig.file(name, b"1") for name in "abc"))
    assert a.get("end", parcel)[2:] == ["stranger", "2", "3"]
    a.get("peer", peer, None, None, None, None, None, "met")
    # Found again with the new certificate it is another device, and the old one is gone.
    server.act = lambda path, *_: (200, said)
    assert a.find(server.port) != peer
    assert a.all("gone", peer)


def meeting_takes_the_print_from_the_certificate(rig):
    a, one, two = rig.link("A"), rig.identity("one"), rig.identity("two")
    server = Server(lambda *_: (200, about("X", two)), one)
    a.find(server.port)
    code = " ".join(one.print[:16].upper()[i:i + 4] for i in range(0, 16, 4))
    assert a.all("peer")[-1][6] == code
    mark = a.mark()
    # Words without a certificate, or with another one's print, put nobody on the list.
    for bad in ("", "zz", two.print):
        assert post(a.port, f"{API}/register", about("Liar", fingerprint=bad))[0] == 200
        assert post(a.port, f"{API}/register", about("Liar", fingerprint=bad), identity=one)[0] == 200
    time.sleep(0.5)
    assert not a.all("peer", since=mark), a.all("peer", since=mark)
    code, body = post(a.port, f"{API}/register", about("Honest", two, port=5), identity=two)
    told = json.loads(body)
    assert code == 200 and told["alias"] == "A" and told["protocol"] == "https" and told["port"] == a.port and told["larchik"] == 1
    a.get("peer", None, "Honest", "mobile", "M", "127.0.0.1:5", None, "new", "localsend")
    assert raw(a.port, f"GET {API}/info HTTP/1.1\r\n\r\n") == 200
    a.say("find", "127.0.0.1:1")
    a.get("trouble", "find")
    for bad in ("8.8.8.8", "example.com", "127.0.0.1:0", ""):
        a.say("find", bad)
        a.get("trouble", "find", "not an address of a local network")
    a.say("find", f"127.0.0.1:{a.port}")
    a.get("trouble", "find")


def sessions_do_not_mix(rig):
    b = rig.link("B", idle=1000)
    one, two = rig.identity("one"), rig.identity("two")
    with Talk(b.port, one) as first, Talk(b.port, two) as second:
        for talk, name in (first, "one"), (second, "two"):
            body = json.dumps(offer((name, 3), info=about(name))).encode()
            talk.write(f"POST {API}/prepare-upload HTTP/1.1\r\nContent-Length: {len(body)}\r\n\r\n".encode() + body)
        # The print claimed has to be the one shown.
        assert first.answer()[0] == second.answer()[0] == 403
    sessions = {}
    for identity, name in (one, "one"), (two, "two"):
        talk = Talk(b.port, identity)
        body = json.dumps(offer((name, 3), info=about(name, identity))).encode()
        talk.write(f"POST {API}/prepare-upload HTTP/1.1\r\nContent-Length: {len(body)}\r\n\r\n".encode() + body)
        number = b.get("asks")[1]
        assert post(b.port, f"{API}/prepare-upload", offer(("again", 1), info=about(name, identity)), identity=identity)[0] == 409
        sessions[name] = (identity, talk, number)
    for name, (_, _, number) in sessions.items():
        b.say("accept", number)
        b.get("began", number)
    told = {name: json.loads(talk.answer()[1]) for name, (_, talk, _) in sessions.items()}

    def path(name):
        return f"{API}/upload?sessionId={told[name]['sessionId']}&fileId=0&token={told[name]['files']['0']}"
    assert post(b.port, path("one"), b"abc", identity=two)[0] == 403, "the token of another device"
    assert post(b.port, path("one"), b"abc")[0] == 403, "without the certificate that asked"
    assert post(b.port, path("one"), b"abc", identity=one)[0] == 200
    assert b.get("end", sessions["one"][2])[2] == "whole"
    assert b.get("end", sessions["two"][2], timeout=4)[2:] == ["broken", "0", "1"], "left alone, it makes room"


def session(link, *files, accept=None):
    """An accepted session of a stranger without a certificate."""
    done = []
    thread = threading.Thread(target=lambda: done.append(post(link.port, f"{API}/prepare-upload", offer(*files))))
    thread.start()
    number = link.get("asks")[1]
    link.say("accept", number, *([accept] if accept is not None else []))
    thread.join()
    code, body = done[0]
    assert code == 200, code
    told = json.loads(body)
    return number, told["sessionId"], told["files"]


def wrong_tokens_open_nothing(rig):
    b = rig.link("B")
    number, sid, tokens = session(b, ("a", 3), ("b", 3))
    assert b.all("offer", number)[0][2:6] == ["-", "Stranger", "", "none"]
    zero, one = tokens["0"], tokens["1"]
    for query in ("", f"sessionId={sid}&fileId=0", f"sessionId={sid}&fileId=0&token=x", f"sessionId={sid}&fileId=0&token={one}", f"sessionId=x&fileId=0&token={zero}", f"sessionId={sid}&fileId=9&token={zero}", f"fileId=0&token={zero}"):
        assert post(b.port, f"{API}/upload?{query}", b"abc")[0] == 403, query
    assert b.tree() == {}
    good = f"{API}/upload?sessionId={sid}&fileId=0&token={zero}"
    assert post(b.port, good, b"abc")[0] == 200
    assert post(b.port, good, b"abc")[0] == 403, "the same file again"
    assert post(b.port, f"{API}/cancel?sessionId=x")[0] == 200, "a cancel with a wrong session does nothing"
    last = f"{API}/upload?sessionId={sid}&fileId=1&token={one}"
    assert post(b.port, last, b"abc")[0] == 200
    assert b.get("end", number)[2:] == ["whole", "2", "2"]
    assert post(b.port, last, b"abc")[0] == 403, "the session is over"


def never_more_nor_less(rig):
    b = rig.link("B")
    ten, other = data(10), data(10, 7)
    total = hashlib.sha256(ten).hexdigest()
    number, sid, tokens = session(b, *((f"f{i}", 10, {"sha256": total if i >= 5 else None}) for i in range(7)))

    def path(i):
        return f"{API}/upload?sessionId={sid}&fileId={i}&token={tokens[str(i)]}"
    assert post(b.port, path(0), data(11))[0] == 413
    assert post(b.port, path(1), data(9))[0] == 400
    with Talk(b.port) as talk:
        talk.write(f"POST {path(2)} HTTP/1.1\r\nContent-Length: 10\r\n\r\nabc")
    chunked = "HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"
    assert raw(b.port, f"POST {path(3)} {chunked}6\r\nabcdef\r\n6\r\nabcdef\r\n0\r\n\r\n") == 413
    assert raw(b.port, f"POST {path(4)} {chunked}6\r\nabcdef\r\n4;x=y\r\nabcd\r\n0\r\n\r\n") == 200
    assert post(b.port, path(5), other)[0] == 422
    with Talk(b.port) as talk:
        assert talk.post(path(6), ten)[0] == 200
        assert b.get("end", number)[2:] == ["broken", "2", "7"]
        assert talk.write(f"GET {API}/info HTTP/1.1\r\n\r\n").answer()[0] == 200, "the connection is good for more"
    assert b.tree() == {"f4": b"abcdefabcd", "f6": ten}, "nothing is left of the others"


def the_sender_cancels(rig):
    a, b = rig.link("A"), rig.link("B")
    peer = a.find(b)
    parcel = a.send(peer, rig.file("first", b"1"), rig.file("big", b"\0" * 1_500_000_000))
    number = b.get("asks")[1]
    b.say("accept", number)
    b.get("kept", number)
    a.get("at", parcel, None, "1")  # the file is kept before the sender hears of it, and it counts only what it has heard of
    a.say("cancel", parcel)
    assert a.get("end", parcel)[2:] == ["cancelled", "1", "2"]
    how = b.get("end", number)
    assert how[2] in ("cancelled", "broken") and how[3:] == ["1", "2"], how
    time.sleep(0.3)
    assert b.tree() == {"first": b"1"}
    a.say("send", peer)
    a.say("+", f"{rig.folder}/first")
    a.say("go")
    b.get("asks")
    os.remove(f"{rig.folder}/big")


def the_receiver_cancels(rig):
    a, b = rig.link("A"), rig.link("B")
    parcel = a.send(a.find(b), rig.file("big", b"\0" * 1_500_000_000))
    number = b.get("asks")[1]
    b.say("accept", number)
    b.get("at", number)
    b.say("cancel", number)
    assert b.get("end", number)[2:] == ["cancelled", "0", "1"]
    assert a.get("end", parcel)[2:] == ["cancelled", "0", "1"]
    time.sleep(0.3)
    assert b.tree() == {}
    os.remove(f"{rig.folder}/big")


def the_question_goes_with_the_one_who_asked(rig):
    a, b = rig.link("A"), rig.link("B")
    parcel = a.send(a.find(b), rig.file("a", b"1"))
    number = b.get("asks")[1]
    a.get("waits", parcel)
    a.say("cancel", parcel)
    a.get("end", parcel, "cancelled")
    b.get("withdrawn", number)
    b.say("accept", number)
    b.none("began")
    # Called off in words, with the connection still open.
    done = []
    thread = threading.Thread(target=lambda: done.append(post(b.port, f"{API}/prepare-upload", offer(("a", 1)))[0]))
    thread.start()
    number = b.get("asks")[1]
    assert post(b.port, f"{API}/cancel")[0] == 200
    b.get("withdrawn", number)
    thread.join()
    assert done == [403]


def a_changed_file_is_not_sent_as_whole(rig):
    a, b = rig.link("A"), rig.link("B")
    body = data(200_000)
    paths = [rig.file(name, body, 1_600_000_000) for name in ("grew", "shrank", "gone", "touched", "fine", "nothing")]
    open(paths[5], "w").close()
    parcel = a.send(a.find(b), *paths)
    number = b.get("asks")[1]
    with open(paths[0], "ab") as more:
        more.write(b"x")
    os.truncate(paths[1], 199_999)
    os.remove(paths[2])
    with open(paths[3], "r+b") as same:
        same.write(b"other")
    os.remove(paths[5])
    b.say("accept", number)
    assert a.get("end", parcel)[2:] == ["changed", "1", "6"]
    assert b.get("end", number)[2:] == ["broken", "1", "6"], "at once, and not after waiting for the rest"
    assert b.tree() == {"fine": body}


def too_big_for_the_disk(rig):
    b = rig.link("B")
    for _ in range(3):
        assert post(b.port, f"{API}/prepare-upload", offer(("a", 1 << 60)))[0] == 507
        number = b.get("offer")[1]
        assert b.get("end", number)[2:] == ["room", "0", "1"]
    assert not b.all("asks") and not b.all("file")
    assert post(b.port, f"{API}/prepare-upload", offer(("a", 1)))[0] == 429


def garbage_is_turned_away(rig):
    a, b = rig.link("A"), rig.link("B", json=100_000, files=50)
    many = "".join(f"a{i}: b\r\n" for i in range(200))
    for text, code in [
        ("\r\n\r\n", 400), ("GET\r\n\r\n", 400), (f"POST {API}/register SPDY/3\r\n\r\n", 400), ("POST http://x/ HTTP/1.1\r\n\r\n", 400), ("GET / HTTP/1.1\r\n\r\n", 404), (f"GET {API}/register HTTP/1.1\r\n\r\n", 405),
        (f"POST {API}/../v2/info HTTP/1.1\r\n\r\n", 404), (f"POST {API}/register HTTP/1.1\r\nContent-Length: -1\r\n\r\n", 400), (f"POST {API}/register HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n", 400),
        (f"POST {API}/register HTTP/1.1\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n", 400), (f"POST {API}/register HTTP/1.1\r\nTransfer-Encoding: gzip\r\n\r\n", 400), (f"POST {API}/register HTTP/1.1\r\nno colon\r\n\r\n", 400),
        (f"POST {API}/register HTTP/1.1\r\nContent-Length: 999999999\r\n\r\n", 413), (f"POST {API}/register HTTP/1.1\r\nContent-Length: 2\r\n\r\n[]", 400), (f"POST {API}/upload?a=%zz HTTP/1.1\r\n\r\n", 400),
        (f"POST {API}/prepare-upload HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n", 400), (f"POST {API}/prepare-upload HTTP/1.1\r\nContent-Length: 200000\r\n\r\n", 413), ("GET /" + "a" * 20_000 + " HTTP/1.1\r\n\r\n", 431),
        (f"GET / HTTP/1.1\r\n{many}\r\n", 431), ("GET / HTTP/1.1\r\na\0: b\r\n\r\n", 400), (f"POST {API}/prepare-upload HTTP/1.1\r\nContent-Length: 50000\r\n\r\n" + "[" * 50_000, 400),
        (f"POST /api/larchik/v1/pair HTTP/1.1\r\nContent-Length: 2\r\n\r\n{{}}", 403), (f"POST {API}/prepare-download HTTP/1.1\r\n\r\n", 404),
    ]:
        got = raw(b.port, text)
        assert got == code, (text[:90], got, code)
    for bad in (offer(), {"files": {}}, {**offer(("a", 1)), "info": 5}):
        assert post(b.port, f"{API}/prepare-upload", bad)[0] == 400
    # Not even TLS.
    with Talk(b.port, tls=False) as talk:
        assert talk.write("GET / HTTP/1.1\r\n\r\n").answer()[0] == -1
    assert not b.all("offer")
    parcel = a.send(a.find(b), rig.file("still here", b"1"))
    b.say("accept", b.get("asks")[1])
    a.get("end", parcel, "whole")


def slow_ones_are_cut_off(rig):
    b = rig.link("B")
    begun = time.monotonic()
    with Talk(b.port) as talk:
        # A byte now and then keeps a plain timeout from ever firing.
        talk.socket.sendall(b"GET / HTTP/1.1\r\nx: ")
        try:
            for _ in range(60):
                talk.socket.sendall(b"a")
                time.sleep(0.1)
            raise AssertionError("still listening")
        except OSError:
            pass
    with Talk(b.port, tls=False) as talk:
        assert talk.socket.recv(1) == b"", "no handshake"
    assert time.monotonic() - begun < 6
    number, sid, tokens = session(b, ("a", 1000))
    with Talk(b.port) as talk:
        talk.write(f"POST {API}/upload?sessionId={sid}&fileId=0&token={tokens['0']} HTTP/1.1\r\nContent-Length: 1000\r\n\r\nabc")
        assert b.get("end", number)[2:] == ["broken", "0", "1"]
    assert b.tree() == {}


def a_crowd_does_not_shut_the_door(rig):
    # Patient, so that on a slow machine nobody in the crowd is let go for being silent.
    a, b = rig.link("A"), rig.link("B", head=60000, read=60000)
    crowd = [socket.create_connection(("127.0.0.1", b.port)) for _ in range(40)]
    time.sleep(0.5)
    closed = 0
    for one in crowd:
        one.settimeout(0.02)
        try:
            closed += one.recv(1) == b""
        except TimeoutError:
            pass
        except OSError:
            closed += 1
    assert closed == 32, closed
    for one in crowd:
        one.close()
    time.sleep(0.3)
    a.find(b)


def a_strange_receiver(rig):
    a, one = rig.link("A"), rig.identity("one")
    said = about("X")
    server = Server(lambda *_: (200, said), one)
    peer, path = a.find(server.port), rig.file("a", data(10))
    for answer, result in [
        (b"", "silent"), (b"hello\r\n\r\n", "silent"), (b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}", "broken"), (b"HTTP/1.1 200 OK\r\nContent-Length: 9999999999\r\n\r\n", "silent"),
        (b"HTTP/1.1 200 OK\r\n\r\n" + b"[" * 50_000, "broken"), (b"HTTP/1.1 200 OK\r\n" + b"x: y\r\n" * 50_000, "silent"), (b"HTTP/1.1 302 Found\r\nLocation: http://example.com/\r\n\r\n", "broken"),
        (b'HTTP/1.1 200 OK\r\n\r\n{"sessionId":5,"files":{}}', "broken"), (b"HTTP/1.1 500 Oops\r\n\r\n", "broken"), (b'HTTP/1.1 200 OK\r\n\r\n{"sessionId":"a","files":{"zz":"t"}}', "nothing"),
        (b"HTTP/1.1 401 PIN\r\n\r\n", "declined"), (b"HTTP/1.1 403 No\r\n\r\n", "declined"), (b"HTTP/1.1 409 Busy\r\n\r\n", "busy"), (b"HTTP/1.1 429 Often\r\n\r\n", "refused"), (b"HTTP/1.1 507 Full\r\n\r\n", "room"),
        (b"HTTP/1.1 204 None\r\n\r\n", "nothing"),
    ]:
        def act(path, body, stream, count):
            stream.sendall(answer)
        server.act = act
        parcel = a.send(peer, path)
        end = a.get("end", parcel)
        assert end[2:5] == [result, "0", "1"], (answer[:60], end)
        assert b"401" not in answer[:12] or end[5] == "pin"


def the_other_side_may_take_only_some(rig):
    a, one = rig.link("A"), rig.identity("one")
    wanted, code = {"0", "2"}, [200]

    def act(path, body, stream, count):
        if path.endswith("/register"):
            return 200, about("X")
        if path.endswith("/prepare-upload"):
            return 200, {"sessionId": "s", "files": {one: "t" for one in json.loads(body)["files"] if one in wanted}}
        return code[0], b""
    server = Server(act, one)
    peer, paths = a.find(server.port), [rig.file(name, data(size)) for name, size in (("a", 10), ("b", 20), ("c", 30))]
    parcel = a.send(peer, *paths)
    assert a.get("end", parcel)[2:] == ["part", "2", "3"]
    assert a.all("at", parcel)[-1][2:] == ["40", "2"]
    code[0] = 500
    parcel = a.send(peer, *paths)
    assert a.get("end", parcel)[2:] == ["broken", "0", "3"]
    wanted.clear()
    parcel = a.send(peer, *paths)
    assert a.get("end", parcel)[2:] == ["nothing", "0", "3"]
    # And so may we.
    b = rig.link("B")
    parcel = a.send(a.find(b), *paths)
    number = b.get("asks")[1]
    assert b.all("file", number) == [["file", number, "1", "10", "a"], ["file", number, "2", "20", "b"], ["file", number, "3", "30", "c"]]
    b.say("accept", number, "3,1,77,x")
    assert b.get("began", number)[4:] == ["2", "40"]
    assert a.get("end", parcel)[2:] == ["part", "2", "3"]
    assert b.get("end", number)[2:] == ["whole", "2", "2"]
    assert set(b.tree()) == {"a", "c"}
    parcel = a.send(a.find(b), *paths)
    b.say("accept", b.get("asks")[1], "")
    a.get("end", parcel, "nothing")


def a_yes_wipes_the_slate(rig):
    a, b = rig.link("A"), rig.link("B")
    peer, path = a.find(b), rig.file("a", b"1")
    for answer in ("decline", "decline", "accept", "decline", "decline", "decline"):
        parcel = a.send(peer, path)
        b.say(answer, b.get("asks")[1])
        a.get("end", parcel, "whole" if answer == "accept" else "declined")
    a.get("end", a.send(peer, path), "refused")


def one_parcel_at_a_time(rig):
    a, b, c = rig.link("A"), rig.link("B"), rig.link("C")
    path = rig.file("a", b"1")
    to_b, to_c = a.find(b), a.find(c)
    first = a.send(to_b, path)
    a.say("send", to_b)
    a.say("+", path)
    a.say("go")
    a.get("trouble", "send", "one parcel at a time")
    # Three programs: another device, and the other direction, do not wait for it.
    second = a.send(to_c, path)
    c.say("accept", c.get("asks")[1])
    a.get("end", second, "whole")
    back = b.send(b.find(a), path)
    a.say("accept", a.get("asks")[1])
    b.get("end", back, "whole")
    b.say("accept", b.get("asks", since=0)[1])
    a.get("end", first, "whole")
    a.say("send", "999")
    a.say("go")
    a.get("trouble", "send", "no such peer")
    # What does not begin is said, and does not stand in the way.
    for paths in [], [f"{rig.folder}/none"]:
        mark = a.mark()
        a.say("send", to_b)
        for path in paths:
            a.say("+", path)
        a.say("go")
        a.get("trouble", "send", "no such path")
        assert not a.all("began", since=mark)
    os.makedirs(f"{rig.folder}/empty")
    a.get("end", a.send(to_b, f"{rig.folder}/empty"), "nothing")


def hostile_names_stay_inside(rig):
    b = rig.link("B")
    names = ["../../evil", "/etc/evil", "..\\..\\evil", "a/../../b", "con/aux.txt", "x/.larchik-link-1", ".bashrc", ".ssh/authorized_keys", "photo\u202egpj.exe", "D/x", "d/X", "d", "n\0ul\n.", "t /u. /v", "C:\\w\\z"]
    number, sid, tokens = session(b, *((name, 1, {"metadata": {"modified": "2001-09-09T01:46:40Z"}}) for name in names))
    with Talk(b.port) as talk:
        for i in range(len(names)):
            assert talk.post(f"{API}/upload?sessionId={sid}&fileId={i}&token={tokens[str(i)]}", b"x")[0] == 200
    want = {"evil", "etc/evil", "evil (1)", "a/b", "_con/_aux.txt", "x/larchik-link-1", "bashrc", "ssh/authorized_keys", "photogpj.exe", "D/x", "D/X (1)", "d (1)", "_nul", "t/u/v", "w/z"}
    assert set(b.tree()) == want, set(b.tree()) ^ want
    assert {line[4] for line in b.all("file")} == want, "what is shown is what gets saved"
    assert os.stat(f"{b.folder}/evil").st_mtime == 1_000_000_000
    assert os.listdir(rig.folder) and not os.path.exists(f"{rig.folder}/evil")


def links_are_not_followed(rig):
    b = rig.link("B")
    out = f"{rig.folder}/outside"
    os.makedirs(out)
    os.makedirs(b.folder)
    os.symlink(out, f"{b.folder}/dir")
    os.symlink(f"{out}/made", f"{b.folder}/file")
    number, sid, tokens = session(b, ("dir/a", 1), ("file", 1), ("dir/b", 1), ("dir/sub/c", 1))

    def put(i):
        return post(b.port, f"{API}/upload?sessionId={sid}&fileId={i}&token={tokens[str(i)]}", b"x")[0]
    assert put(0) == put(1) == 200
    assert os.path.exists(f"{b.folder}/dir (1)/a") and os.path.exists(f"{b.folder}/file (1)")
    # Swapped while the parcel is on its way.
    os.rename(f"{b.folder}/dir (1)", f"{rig.folder}/aside")
    os.symlink(out, f"{b.folder}/dir (1)")
    assert put(2) == put(3) == 500
    assert b.get("end", number)[2:] == ["broken", "2", "4"]
    assert os.listdir(out) == [] and not [name for name in os.listdir(b.folder) if name.startswith(".larchik-")]


def what_cannot_be_read_is_said(rig):
    a, b = rig.link("A"), rig.link("B")
    peer = a.find(b)
    rig.file("dir/a", b"1")
    os.chmod(rig.file("dir/b", b"22"), 0)
    rig.file("dir/c", b"333")
    parcel = a.send(peer, f"{rig.folder}/dir")
    b.say("accept", b.get("asks")[1])
    assert a.get("end", parcel) == ["end", parcel, "unreadable", "2", "3"]
    assert set(b.tree()) == {"dir/a", "dir/c"}
    # Nobody over there is asked about what cannot come.
    os.chmod(rig.file("locked", b"1"), 0)
    mark = b.mark()
    parcel = a.send(peer, f"{rig.folder}/locked")
    assert a.get("end", parcel) == ["end", parcel, "unreadable", "0", "1"]
    assert not b.all("offer", since=mark)


def a_file_that_hangs_holds_up_nothing(rig):
    """As it does while a Mac asks the person whether we may read it."""
    a, b = rig.link("A", opening=6000), rig.link("B")
    peer, path = a.find(b), rig.file("a", b"1")
    begun = time.monotonic()
    parcel = a.send(peer, path)
    assert time.monotonic() - begun < 0.5
    a.find(b)
    a.say("cancel", parcel)
    assert a.get("end", parcel) == ["end", parcel, "cancelled", "0", "1"]
    again = a.send(peer, path)
    assert time.monotonic() - begun < 3
    a.close()
    assert time.monotonic() - begun < 5 and not b.all("offer"), again


def only_what_is_meant_goes(rig):
    a, b = rig.link("A"), rig.link("B")
    for name in ".DS_Store", "._a", ".larchik-trash/x", "sub/.DS_Store", "sub/._b", ".hidden", "App.app/Contents/Info.plist", "и\u0306":
        rig.file(f"dir/{name}", b"1")
    os.symlink("/etc/hosts", f"{rig.folder}/dir/link")
    parcel = a.send(a.find(b), f"{rig.folder}/dir")
    a.get("skipped", parcel, "1")
    number = b.get("asks")[1]
    assert {line[4] for line in b.all("file")} == {"dir/.hidden", "dir/App.app/Contents/Info.plist", "dir/й"}
    b.say("accept", number)
    a.get("end", parcel, "whole", "3", "3")


def the_folder_is_made_when_needed(rig):
    a, b = rig.link("A"), rig.link("B")
    parcel = a.send(a.find(b), rig.file("a", b"1"))
    number = b.get("asks")[1]
    assert not os.path.exists(b.folder) and not os.path.exists(a.folder)
    b.say("accept", number)
    a.get("end", parcel, "whole")
    assert set(b.tree()) == {"a"}


def a_text_gets_a_name(rig):
    b = rig.link("B")
    for name in ("Text.txt", "Text (1).txt"):
        number, sid, tokens = session(b, ("0c1e9f.txt", 5, {"fileType": "text/plain", "preview": "hello"}))
        assert post(b.port, f"{API}/upload?sessionId={sid}&fileId=0&token={tokens['0']}", b"hello")[0] == 200
        b.get("end", number, "whole")
        assert b.tree()[name] == b"hello"


def discovery(rig):
    heard = ear(rig.group)
    a = rig.link("A")
    words = json.loads(heard.recv(4096))
    assert words["alias"] == "A" and words["announce"] is True and words["fingerprint"].startswith(a.code.replace(" ", "").lower()) and words["protocol"] == "https" and words["port"] == a.port
    b = rig.link("B")
    a.get("peer", None, "B")
    b.get("peer", None, "A")
    one, two = rig.identity("one"), rig.identity("two")
    server = Server(lambda *_: (200, about("Real")), one)
    mark = a.mark()
    # Only who can show the certificate gets on the list, with the name it gives there.
    announce(rig.group, about("Words", one, port=server.port, announce=True))
    a.get("peer", None, "Real", None, None, f"127.0.0.1:{server.port}")
    for junk in (b"", data(4000), b"[]", b"{}", about("No print", fingerprint="", announce=True), {**about("Thief", two, announce=True), "port": server.port}, about("Nobody", two, port=1, announce=True)):
        announce(rig.group, junk)
    # Encryption is not given up because a datagram says so.
    announce(rig.group, {**about("Plain", one, port=server.port, announce=True), "protocol": "http"})
    time.sleep(0.7)
    assert {line[2] for line in a.all("peer", since=mark)} == {"Real"}, a.all("peer", since=mark)
    assert not a.all("gone")
    # One without encryption is listed as such.
    plain = Server(lambda *_: (200, {**about("Open"), "protocol": "http", "fingerprint": "random"}))
    announce(rig.group, {**about("Open", port=plain.port, announce=True), "protocol": "http", "fingerprint": "random"})
    line = a.get("peer", None, "Open")
    assert line[6:] == ["", "open", "localsend"], line
    parcel = a.send(line[1], rig.file("a", b"1"))
    a.get("end", parcel, "broken")
    a.say("name", "New name")
    b.get("peer", None, "New name")


def half_way(rig, name):
    """Two programs in the middle of a big file."""
    a, b = rig.link(f"A{name}"), rig.link(f"B{name}")
    parcel = a.send(a.find(b), rig.file("big", b"\0" * 1_500_000_000))
    number = b.get("asks")[1]
    b.say("accept", number)
    b.get("at", number)
    assert [name for name in os.listdir(b.folder) if name.startswith(".larchik-link-")]
    return a, b, parcel


def a_scan_comes_to_an_end(rig):
    a = rig.link("A")
    a.say("scan")
    a.say("scan")
    a.get("trouble", "scan", "already at it")
    a.get("scanned", "0", timeout=20)


def a_taken_port_is_left_alone(rig):
    port = random.randint(20000, 50000)
    a, b = rig.link("A", port=port), rig.link("B", port=port)
    assert (a.port, b.port) == (port, port + 1)
    # The connections it closed still linger, and the next start gets the port all the same.
    raw(a.port, "GET / HTTP/1.1\r\n\r\n")
    a.close()
    assert rig.link("C", port=port).port == port


def older_devices_are_understood(rig):
    """TLS 1.2, and an RSA key as LocalSend has."""
    a, one = rig.link("A"), rig.identity("one")
    pem = f"{rig.folder}/rsa.pem"
    config = rig.file("openssl.cnf", b"[req]\ndistinguished_name=d\n[d]\n[v]\nbasicConstraints=CA:false\n").strip()
    made = subprocess.run(["openssl", "req", "-x509", "-config", config, "-extensions", "v", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=LocalSend User", "-days", "3650", "-keyout", pem, "-out", pem + ".crt"], capture_output=True)
    assert made.returncode == 0, made.stderr
    with open(pem, "a") as out:
        out.write(open(pem + ".crt").read())
    one.der = ssl.PEM_cert_to_DER_cert(open(pem + ".crt").read())
    one.path, one.print = pem, hashlib.sha256(one.der).hexdigest()
    one.newest = ssl.TLSVersion.TLSv1_2
    got = []

    def act(path, body, stream, count):
        if path.endswith("/register"):
            return 200, about("Old")
        if path.endswith("/prepare-upload"):
            return 200, {"sessionId": "s", "files": {"0": "t"}}
        got.append((stream.version(), body))
        return 200, b""
    server = Server(act, one)
    parcel = a.send(a.find(server.port), rig.file("a", b"1"))
    assert a.get("end", parcel, "whole") and got == [("TLSv1.2", b"1")], got
    assert post(a.port, f"{API}/register", about("Old", one, port=7), identity=one)[0] == 200
    a.get("peer", None, "Old", None, None, "127.0.0.1:7")


def the_end_leaves_nothing(rig):
    a, b, parcel = half_way(rig, "")
    assert b.close() == 0
    assert os.listdir(b.folder) == []
    assert a.get("end", parcel)[2] == "broken"
    try:
        socket.create_connection(("127.0.0.1", b.port), 1)
        raise AssertionError("still listening")
    except OSError:
        pass
    # And the one that sends.
    a, b, parcel = half_way(rig, "2")
    a.close()
    assert b.get("end", None, "broken")
    assert os.listdir(b.folder) == []


def nobody_listens_any_more(rig):
    """The app is gone, and stdin is still open somewhere."""
    env = {**os.environ, "LARCHIK_LINK_TEST": f"port=0,group={rig.group}"}
    process = subprocess.Popen([rig.program, "run", f"{rig.folder}/home", f"{rig.folder}/in"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env)
    process.stdin.write(b"start\n")
    process.stdin.flush()
    assert process.stdout.readline().startswith(b"ready")
    process.stdout.close()
    try:
        assert process.wait(4) == 4
    finally:
        process.kill()
        process.stdin.close()


def a_kill_is_cleaned_up_after(rig):
    a, b, parcel = half_way(rig, "")
    b.kill()
    left = os.listdir(b.folder)
    assert len(left) == 1 and left[0].startswith(".larchik-link-"), left
    assert a.get("end", parcel)[2] == "broken"
    for name in (".larchik-trash", ".larchik-link-00000000-1-1", "mine"):
        open(f"{b.folder}/{name}", "w").close()
    again = rig.link("B again", home=b.home, folder=b.folder)
    assert again.code == b.code
    for _ in range(40):
        if left[0] not in os.listdir(b.folder):
            break
        time.sleep(0.05)
    assert sorted(os.listdir(b.folder)) == [".larchik-link-00000000-1-1", ".larchik-trash", "mine"], "only its own, and not those of another"


def the_folder_may_change(rig):
    a, b = rig.link("A"), rig.link("B")
    peer, path = a.find(b), rig.file("a", b"1")
    b.say("folder", f"{rig.folder}/new/one")
    parcel = a.send(peer, path)
    b.say("accept", b.get("asks")[1])
    a.get("end", parcel, "whole")
    assert open(f"{rig.folder}/new/one/a").read() == "1"
    # Deleted by the person: made again for the next parcel.
    shutil.rmtree(f"{rig.folder}/new")
    parcel = a.send(peer, path)
    b.say("accept", b.get("asks")[1])
    a.get("end", parcel, "whole")
    assert os.listdir(f"{rig.folder}/new/one") == ["a"]
    b.say("folder", f"{path}/no")
    b.get("trouble", "folder")
    parcel = a.send(peer, path)
    number = b.get("asks")[1]
    b.say("accept", number)
    b.get("trouble", "folder")
    b.get("end", number, "broken", "0", "1")
    a.get("end", parcel, "broken")
    b.say("folder", f"{rig.folder}/new")
    parcel = a.send(peer, path)
    number = b.get("asks")[1]
    b.say("cancel", number)
    a.get("end", parcel, "declined")


def a_damaged_key_is_said(rig):
    a = rig.link("A")
    a.close()
    with open(f"{a.home}/link-key", "r+b") as key:
        key.truncate(300)
    before = open(f"{a.home}/link-key", "rb").read()
    b = rig.link("B", start=False, home=a.home)
    b.say("start")
    b.get("off", "key")
    b.none("ready")
    assert b.close() == 0
    assert open(f"{a.home}/link-key", "rb").read() == before
    subprocess.run([rig.program, "forget-all", a.home], check=True)
    c = rig.link("C", home=a.home)
    assert c.code != a.code
    assert subprocess.run([rig.program, "forget-all", a.home], stderr=subprocess.DEVNULL).returncode == 4, "not while it runs"


TESTS = tests(globals(), __name__)
