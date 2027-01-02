"""Starts programs on loopback and talks to them: as the app does, in lines, and as a stranger on the network would.

The stranger is written from the text of the protocol (github.com/localsend/protocol) and docs/link.md, and shares no code
with the program. Its certificate is one the program made, since the standard library of Python cannot make any.
"""
import base64, hashlib, json, os, queue, random, re, shutil, socket, ssl, struct, subprocess, sys, threading, time

GROUP = "224.0.0.167"
API = "/api/localsend/v2"
PAIR = "/api/larchik/v1/pair"
# Short times, so that waiting for them is a matter of seconds. `group` is not the port of LocalSend: one may run here.
LIMITS = dict(head=1500, read=1500, answer=20000, idle=1500, pair=20000, reserve=1 << 20, port=0, rest=0, visits=100)


class Nothing(AssertionError):
    pass


def unescape(text):
    return re.sub(r"\\(.)", lambda m: {"n": "\n", "r": "\r", "t": "\t"}.get(m[1], m[1]), text, flags=re.S)


def escape(text):
    return text.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")


class Rig:
    """One test: its folder, its programs, all gone at the end."""

    def __init__(self, program, folder):
        self.program, self.folder, self.all = program, folder, []
        shutil.rmtree(folder, ignore_errors=True)
        os.makedirs(folder)
        self.group = random.randint(20000, 50000)

    def link(self, name, start=True, home=None, folder=None, kind="desktop", library=False, **limits):
        one = Link(self, name, home or f"{self.folder}/{name}.home", folder or f"{self.folder}/at {name}", kind, library, {**LIMITS, "group": self.group, **limits})
        self.all.append(one)
        if start:
            one.start()
        return one

    def file(self, name, data=b"", mtime=None):
        path = f"{self.folder}/{name}"
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as out:
            out.write(data)
        if mtime is not None:
            os.utime(path, (mtime, mtime))
        return path

    def identity(self, name):
        home = f"{self.folder}/{name}.id"
        subprocess.run([self.program, "forget-all", home], check=True)
        return Identity(home)

    def end(self):
        for one in self.all:
            one.kill()


class Link:
    """One program and what it said."""

    def __init__(self, rig, name, home, folder, kind, library, limits):
        self.name, self.home, self.folder, self.kind = name, home, folder, kind
        env = {**os.environ, "LARCHIK_LINK_TEST": ",".join(f"{k}={v}" for k, v in limits.items())}
        here = os.path.dirname(os.path.abspath(__file__))
        program = [sys.executable, "-B", f"{here}/host.py", f"{os.path.dirname(rig.program)}/liblink.dylib"] if library else [rig.program]
        self.process = subprocess.Popen([*program, "run", home, folder], stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env)
        self.lines, self.said, self.more = [], 0, threading.Condition()
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.process.stdout:
            fields = [unescape(field) for field in line.decode().rstrip("\n").split("\t")]
            with self.more:
                self.lines.append((time.monotonic(), fields))
                self.more.notify_all()
        with self.more:
            self.lines.append((time.monotonic(), ["(end)"]))
            self.more.notify_all()

    def say(self, *fields):
        self.process.stdin.write(("\t".join(escape(str(field)) for field in fields) + "\n").encode())
        self.process.stdin.flush()

    def start(self):
        self.say("name", self.name)
        self.say("kind", self.kind, "Model of " + self.name)
        self.say("words", "Text")
        self.say("start")
        _, self.code, port = self.get("ready")
        self.port = int(port)

    def get(self, *wanted, timeout=10, since=None):
        """The next line that begins with these fields. None fits anything. Lines before it are passed over, and looked at again with `since`."""
        end = time.monotonic() + timeout
        at = self.said if since is None else since
        with self.more:
            while True:
                while at < len(self.lines):
                    fields = self.lines[at][1]
                    at += 1
                    if len(fields) >= len(wanted) and all(want is None or str(want) == field for want, field in zip(wanted, fields)):
                        self.said = max(at, self.said)
                        return fields
                left = end - time.monotonic()
                if left <= 0:
                    raise Nothing(f"{self.name}: no {wanted} in {[fields for _, fields in self.lines[-12:]]}")
                self.more.wait(left)

    def none(self, *wanted, wait=0.5):
        try:
            found = self.get(*wanted, timeout=wait)
        except Nothing:
            return
        raise AssertionError(f"{self.name}: unexpected {found}")

    def mark(self):
        with self.more:
            return len(self.lines)

    def all(self, *wanted, since=0):
        with self.more:
            return [fields for _, fields in self.lines[since:] if all(want is None or str(want) == field for want, field in zip(wanted, fields))]

    def lines_since(self, mark):
        with self.more:
            return [fields for _, fields in self.lines[mark:]]

    def find(self, other):
        """Its name for another program."""
        port = other if isinstance(other, int) else other.port
        mark = self.mark()
        self.say("find", f"127.0.0.1:{port}")
        return self.get("peer", None, None, None, None, f"127.0.0.1:{port}", since=mark)[1]

    def send(self, peer, *paths):
        self.say("send", peer)
        for path in paths:
            self.say("+", path)
        self.say("go")
        return self.get("began", None, "out")[1]

    def close(self, timeout=5):
        self.process.stdin.close()
        return self.process.wait(timeout)

    def kill(self):
        if self.process.poll() is None:
            self.process.kill()
        self.process.wait()
        for pipe in (self.process.stdin, self.process.stdout):
            try:
                pipe.close()
            except (OSError, ValueError):
                pass

    def tree(self):
        """What lies in its folder: path to content."""
        found = {}
        for base, folders, files in os.walk(self.folder):
            for name in files + [folder for folder in folders if not os.listdir(f"{base}/{folder}")]:
                path = f"{base}/{name}"
                found[os.path.relpath(path, self.folder)] = open(path, "rb").read() if os.path.isfile(path) else None
        return found

    def give(self, token, path=None):
        """The app opens a file, or says that it cannot."""
        self.say("given", token, *([path] if path else []))

    def files(self):
        """How many it has open, sockets and all else."""
        return len(re.findall(r"^f", subprocess.run(["lsof", "-nP", "-a", "-p", str(self.process.pid), "-d", "0-9999", "-Ff"], capture_output=True, text=True).stdout, flags=re.M))

    def memory(self):
        return int(subprocess.run(["ps", "-o", "rss=", "-p", str(self.process.pid)], capture_output=True, text=True).stdout) * 1024


class Identity:
    def __init__(self, home):
        _, key, certificate, _ = open(f"{home}/link-key").read().split("\n")[:4]
        self.der = bytes.fromhex(certificate)
        self.print = hashlib.sha256(self.der).hexdigest()
        self.path = f"{home}/both.pem"
        with open(self.path, "w") as out:
            for kind, data in ("PRIVATE KEY", bytes.fromhex(key)), ("CERTIFICATE", self.der):
                out.write(f"-----BEGIN {kind}-----\n{base64.encodebytes(data).decode()}-----END {kind}-----\n")


def context(server, identity=None):
    made = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER if server else ssl.PROTOCOL_TLS_CLIENT)
    if not server:
        made.check_hostname = False
    made.verify_mode = ssl.CERT_NONE
    if identity:
        made.load_cert_chain(identity.path)
        made.maximum_version = getattr(identity, "newest", ssl.TLSVersion.MAXIMUM_SUPPORTED)
    return made


def about(name="Stranger", identity=None, **more):
    return {"alias": name, "version": "2.0", "deviceModel": "M", "deviceType": "mobile", "fingerprint": identity.print if identity else "0" * 64, "port": 1, "protocol": "https", "download": False, **more}


class Talk:
    """A connection of the stranger: raw bytes out, HTTP answers in."""

    def __init__(self, port, identity=None, timeout=8, tls=True):
        raw = socket.create_connection(("127.0.0.1", port), timeout=timeout)
        self.socket = context(False, identity).wrap_socket(raw) if tls else raw
        self.file = self.socket.makefile("rb")

    def write(self, data):
        try:
            self.socket.sendall(data.encode() if isinstance(data, str) else data)
        except OSError:
            pass
        return self

    def answer(self):
        """Code and body, or (-1, b"") for a connection that broke."""
        try:
            first = self.file.readline().split()
            if len(first) < 2:
                return -1, b""
            length = 0
            while (line := self.file.readline().strip()):
                name, _, value = line.partition(b":")
                if name.lower() == b"content-length":
                    length = int(value)
            return int(first[1]), self.file.read(length)
        except OSError:
            return -1, b""

    def post(self, path, body=b""):
        if not isinstance(body, (bytes, bytearray)):
            body = json.dumps(body).encode()
        self.write(f"POST {path} HTTP/1.1\r\nHost: x\r\nContent-Length: {len(body)}\r\n\r\n".encode() + body)
        return self.answer()

    def close(self):
        try:
            self.socket.close()
            self.file.close()
        except OSError:
            pass

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()


def raw(port, text, identity=None):
    with Talk(port, identity) as talk:
        return talk.write(text).answer()[0]


def post(port, path, body=b"", identity=None):
    with Talk(port, identity) as talk:
        return talk.post(path, body)


def offer(*files, info=None):
    """Files are (name, size) or (name, size, more fields)."""
    return {"info": info or about(), "files": {str(i): {"id": str(i), "fileName": f[0], "size": f[1], "fileType": "x/y", **(f[2] if len(f) > 2 else {})} for i, f in enumerate(files)}}


class Server:
    """A hostile receiver. `act(request, body, talk, count)` gets each request and returns (code, object or bytes), or None to hang up."""

    def __init__(self, act, identity=None):
        self.act, self.identity, self.requests = act, identity, []
        self.socket = socket.create_server(("127.0.0.1", 0))
        self.port = self.socket.getsockname()[1]
        threading.Thread(target=self._run, daemon=True).start()

    def _run(self):
        while True:
            try:
                raw, _ = self.socket.accept()
            except OSError:
                return
            threading.Thread(target=self._serve, args=(raw,), daemon=True).start()

    def _serve(self, raw):
        try:
            raw.settimeout(20)
            identity = self.identity(len(self.requests)) if callable(self.identity) else self.identity
            stream = context(True, identity).wrap_socket(raw, server_side=True) if identity else raw
            file = stream.makefile("rb")
            while (first := file.readline()):
                fields = {}
                while (line := file.readline().strip()):
                    name, _, value = line.decode().partition(":")
                    fields[name.lower()] = value.strip()
                body = file.read(int(fields.get("content-length", 0)))
                path = first.decode().split(" ")[1]
                self.requests.append((path, body))
                answer = self.act(path, body, stream, len(self.requests))
                if answer is None:
                    stream.unwrap() if identity else None
                    break
                code, text = answer
                text = text if isinstance(text, bytes) else json.dumps(text).encode()
                stream.sendall(f"HTTP/1.1 {code} X\r\nContent-Length: {len(text)}\r\n\r\n".encode() + text)
            stream.close()
        except (OSError, ValueError):
            pass
        finally:
            raw.close()

    def close(self):
        self.socket.close()


def announce(port, words, source="127.0.0.1"):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as out:
        out.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton("127.0.0.1"))
        out.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 1)
        out.bind((source, 0))
        out.sendto(words if isinstance(words, bytes) else json.dumps(words).encode(), (GROUP, port))


def ear(port):
    """Hears what programs announce on loopback."""
    made = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    made.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    made.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
    made.bind((GROUP, port))
    made.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, struct.pack("4s4s", socket.inet_aton(GROUP), socket.inet_aton("127.0.0.1")))
    made.settimeout(8)
    return made


def tests(names, module):
    """The functions of a module that take a rig and nothing else, in their order."""
    return [value for value in names.values() if getattr(value, "__module__", "") == module and callable(value) and value.__code__.co_varnames[:value.__code__.co_argcount] == ("rig",)]
