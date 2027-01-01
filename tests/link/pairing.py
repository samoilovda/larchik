"""Pairing, and what it opens. The man in the middle, and the one who tries his luck, are written from docs/link.md."""
import hashlib, json, os, threading, time

from rig import API, PAIR, Server, Talk, about, offer, post, tests


def digits(a, b, nonce_a, nonce_b):
    sum = hashlib.sha256(b"larchik-code-1" + bytes.fromhex(a + b) + nonce_a + nonce_b).digest()
    return "%06d" % (int.from_bytes(sum[:8], "big") % 1_000_000)


def commitment(a, b, nonce):
    return hashlib.sha256(b"larchik-pair-1" + bytes.fromhex(a + b) + nonce).hexdigest()


def larchik(name, identity, **more):
    return about(name, identity, larchik=1, **more)


def pair(a, b):
    peer = a.find(b)
    a.say("pair", peer)
    _, _, code, who = a.get("code", peer)
    assert who == "here"
    _, other, same, who = b.get("code")
    assert who == "there"
    assert code == same and len(code) == 6
    return peer, other


def both(a, b):
    peer, other = pair(a, b)
    a.say("match", peer, "yes")
    b.say("match", other, "yes")
    a.get("paired", peer)
    b.get("paired", other)
    return peer, other


def two_say_yes(rig):
    a, b = rig.link("A"), rig.link("B")
    peer, other = both(a, b)
    a.get("peer", peer, None, None, None, None, None, "paired")
    b.get("peer", other, None, None, None, None, None, "paired")
    # From now on nobody is asked, in both directions.
    for one, to, two in (a, peer, b), (b, other, a):
        mark = two.mark()
        parcel = one.send(to, rig.file("dir/file", b"1"))
        one.get("end", parcel, "whole")
        two.get("end", None, "whole")
        said = [line[0] for line in two.lines_since(mark)]
        assert "asks" not in said and said.index("offer") < said.index("file") < said.index("began") < said.index("kept"), said
        assert two.all("offer", since=mark)[0][5] == "paired"
    # It is remembered, also for one that is not here.
    a.close()
    b.close()
    again = rig.link("A", home=a.home, folder=a.folder)
    _, who, name, code = again.get("knows", since=0)
    assert (name, code) == ("B", b.code)
    again.say("unpair", who)
    again.get("unpaired", who)
    again.close()
    assert not rig.link("A", home=a.home, folder=a.folder).all("knows")


def unpaired_is_asked_about(rig):
    a, b = rig.link("A"), rig.link("B")
    peer, other = both(a, b)
    b.say("unpair", other)
    b.get("unpaired", other)
    parcel = a.send(peer, rig.file("a", b"1"))
    number = b.get("asks")[1]
    b.say("decline", number)
    a.get("end", parcel, "declined")


def one_says_no(rig):
    a, b = rig.link("A"), rig.link("B")
    for first, second in (("no", None), (None, "no"), ("yes", "no")):
        peer, other = pair(a, b)
        if second:
            b.say("match", other, second)
        if first:
            a.say("match", peer, first)
        assert a.get("unmatched", peer)[2] in ("no", "gone")
        assert b.get("unmatched", other)[2] in ("no", "gone")
    for one in a, b:
        assert not one.all("paired") and "paired" not in {line[7] for line in one.all("peer")}
        one.none("paired", wait=0.2)
    # Three came to nothing: none until the next start.
    a.say("pair", a.find(b))
    assert a.get("unmatched")[2] == "limit"
    c = rig.link("C")
    c.say("pair", c.find(b))
    assert c.get("unmatched")[2] == "limit", "the other side does not take any either"
    b.close()
    both(rig.link("B2", home=b.home), c)


def a_no_is_good_at_any_time(rig):
    a, b = rig.link("A"), rig.link("B")
    # Before the digits.
    peer = a.find(b)
    a.say("pair", peer)
    a.say("match", peer, "no")
    assert a.get("unmatched", peer)[2] == "no"
    a.none("code", wait=0.3)
    # After a yes, on either side.
    for late, early in (a, b), (b, a):
        names = dict(zip((a, b), pair(a, b)))
        late.say("match", names[late], "yes")
        time.sleep(0.5)
        late.say("match", names[late], "no")
        assert late.get("unmatched", names[late])[2] == "no"
        early.say("match", names[early], "yes")
        assert early.get("unmatched", names[early])[2] in ("gone", "no")
    for one in a, b:
        one.none("paired", wait=0.3)
        assert len(one.all("unmatched")) <= 3


def what_was_said_last_is_done(rig):
    a, b = rig.link("A"), rig.link("B")
    peer, _ = both(a, b)
    a.say("unpair", peer)
    assert a.close(3) == 0
    assert not rig.link("A", home=a.home, folder=a.folder).all("knows")


def one_vanishes(rig):
    a, b, c = rig.link("A"), rig.link("B"), rig.link("C", pair=1500)
    peer, other = pair(a, b)
    a.say("match", peer, "yes")
    time.sleep(0.3)
    a.none("paired", wait=0.3)
    b.kill()
    assert a.get("unmatched", peer)[2] == "gone"
    peer, other = pair(a, c)
    c.say("match", other, "yes")
    assert c.get("unmatched", other)[2] == "late"
    assert a.get("unmatched", peer)[2] in ("gone", "no")
    assert not a.all("paired") and not c.all("paired")


def both_begin_at_once(rig):
    a, b = rig.link("A"), rig.link("B")
    peer, other = a.find(b), b.find(a)
    for _ in range(3):
        a.say("pair", peer)
        b.say("pair", other)
        _, _, code, _ = a.get("code", peer)
        assert b.get("code", other)[2] == code
        a.say("match", peer, "yes")
        b.say("match", other, "yes")
        a.get("paired", peer)
        b.get("paired", other)
        assert not a.all("unmatched") and not b.all("unmatched")
        a.say("unpair", peer)
        b.say("unpair", other)
        a.get("unpaired")
        b.get("unpaired")


def one_pairing_at_a_time(rig):
    a, b, c = rig.link("A"), rig.link("B"), rig.link("C")
    peer, other = pair(a, b)
    third = c.find(b)
    c.say("pair", third)
    assert c.get("unmatched", third)[2] == "busy"
    a.say("pair", a.find(c))
    assert a.get("unmatched")[2] == "busy"
    a.say("match", peer, "yes")
    b.say("match", other, "yes")
    a.get("paired")
    b.get("paired")
    one = rig.identity("one")
    server = Server(lambda *_: (200, about("LocalSend")), one)
    a.say("pair", a.find(server.port))
    a.get("trouble", "pair", "not a Larchik")


def a_man_in_the_middle(rig):
    """Takes the place of B for A and of A for B, and passes on whatever he can."""
    a, b, man = rig.link("A"), rig.link("B"), rig.identity("man")
    own = {"a": None, "b": None}
    ours = os.urandom(32)

    def act(path, body, stream, count):
        if path != PAIR:
            return 200, larchik("B", man)
        step = json.loads(body)
        if step["step"] == "commit":
            own["commit"] = step["commit"]
            with_b = own["talk"] = Talk(b.port, man)
            # The commitment of A passed on as it is would name the wrong prints, so he makes his own.
            code, answer = with_b.post(PAIR, {"step": "commit", "commit": commitment(man.print, own["print b"], ours), "info": larchik("A", man)})
            assert code == 200
            own["b"] = bytes.fromhex(json.loads(answer)["nonce"])
            return 200, {"nonce": own["b"].hex()}
        if step["step"] == "show":
            own["a"] = bytes.fromhex(step["nonce"])
            return 200 if own["talk"].post(PAIR, {"step": "show", "nonce": ours.hex()})[0] == 200 else 403, {}
        code, answer = own["talk"].post(PAIR, step)
        return code, answer
    server = Server(act, man)
    own["print b"] = rig_print(b)
    peer = a.find(server.port)
    a.say("pair", peer)
    at_a, at_b = a.get("code", peer)[2], b.get("code")[2]
    # The digits are those of two different conversations, and the people see it.
    assert at_a == digits(rig_print(a), man.print, own["a"], own["b"])
    assert at_b == digits(man.print, rig_print(b), ours, own["b"])
    assert at_a != at_b
    a.say("match", peer, "no")
    b.say("match", b.all("code")[0][1], "no")
    a.get("unmatched", peer)
    b.get("unmatched")
    assert not a.all("paired") and not b.all("paired")


def rig_print(link):
    from rig import Identity
    return Identity(link.home).print


def luck_has_three_tries(rig):
    """He learns the digits of B before B shows them, and leaves when he does not like them."""
    b, man = rig.link("B"), rig.identity("man")
    own = rig_print(b)
    nonces = set()
    for _ in range(3):
        nonce = os.urandom(32)
        with Talk(b.port, man) as talk:
            code, answer = talk.post(PAIR, {"step": "commit", "commit": commitment(man.print, own, nonce), "info": larchik("X", man)})
            assert code == 200
            nonces.add(json.loads(answer)["nonce"])
        assert b.get("unmatched")[2] == "gone"
    assert len(nonces) == 3 and not b.all("code")
    other = rig.identity("other")
    for one in man, other:
        assert post(b.port, PAIR, {"step": "commit", "commit": commitment(one.print, own, nonce), "info": larchik("X", one)}, identity=one)[0] == 429


def the_rules_are_kept(rig):
    a, b, man = rig.link("A"), rig.link("B"), rig.identity("man")
    own, nonce = rig_print(b), os.urandom(32)
    good = {"step": "commit", "commit": commitment(man.print, own, nonce), "info": larchik("X", man)}
    for bad, code in [
        ({}, 400), ({**good, "commit": "ab"}, 400), ({**good, "step": "show"}, 400), ({"step": "match"}, 400), ({"step": "wait"}, 400), ({**good, "info": about("X", man)}, 403),
        ({**good, "info": larchik("X", None)}, 403), ({**good, "info": larchik("X", None, fingerprint=own)}, 403),
    ]:
        assert post(b.port, PAIR, bad, identity=man)[0] == code, bad
    assert post(b.port, PAIR, good)[0] == 403, "without a certificate"
    assert not b.all("code") and not b.all("unmatched")
    # Another nonce than the one he is bound by.
    with Talk(b.port, man) as talk:
        assert talk.post(PAIR, good)[0] == 200
        assert talk.post(PAIR, {"step": "show", "nonce": os.urandom(32).hex()})[0] == 403
    assert b.get("unmatched")[2] == "broken"
    # Saying "match" for the other side, before anybody decided.
    with Talk(b.port, man) as talk:
        answer = json.loads(talk.post(PAIR, good)[1])
        assert talk.post(PAIR, {"step": "show", "nonce": nonce.hex()})[0] == 200
        assert b.get("code")[2] == digits(man.print, own, nonce, bytes.fromhex(answer["nonce"]))
        talk.write(f"POST {PAIR} HTTP/1.1\r\nContent-Length: 15\r\n\r\n" + '{"step":"wait"}')
        time.sleep(0.3)
        talk.write(f"POST {PAIR} HTTP/1.1\r\nContent-Length: 16\r\n\r\n" + '{"step":"match"}')
        assert b.get("unmatched")[2] == "broken"
    # Our own words sent back to us: the certificate would have to be ours too.
    assert not b.all("paired")
    told = {}

    def act(path, body, stream, count):
        if path != PAIR:
            return 200, larchik("Mirror", man)
        told.setdefault("code", post(a.port, PAIR, body, identity=man)[0])
        return 200, {"nonce": "00" * 32}
    mirror = Server(act, man)
    peer = a.find(mirror.port)
    a.say("pair", peer)
    a.get("code", peer)
    assert told["code"] in (403, 409), told


def only_the_proved_one_is_let_in(rig):
    a, b, man = rig.link("A"), rig.link("B"), rig.identity("man")
    peer, other = both(a, b)
    print_a = rig_print(a)
    claims = offer(("x", 1), info=larchik("A", None, fingerprint=print_a, port=a.port))
    # Under the print of A without its certificate, and with another one.
    thread = threading.Thread(target=post, args=(b.port, f"{API}/prepare-upload", claims))
    thread.start()
    line = b.get("offer")
    assert line[2] == "-" and line[4:6] == ["", "none"], line
    b.say("decline", b.get("asks", line[1])[1])
    thread.join()
    assert post(b.port, f"{API}/prepare-upload", claims, identity=man)[0] == 403
    assert len(b.all("offer")) == 1 and not b.all("began")
    # Neither is counted against A, nor is A held up by them.
    for _ in range(4):
        a.get("end", a.send(peer, rig.file("a", b"1")), "whole")
    assert len(b.all("asks")) == 1


TESTS = tests(globals(), __name__)
