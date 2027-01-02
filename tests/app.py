"""Opens and extracts archives in the app over adb and compares the files with what 7-Zip on the Mac gets.

Usage: ANDROID_SERIAL=... app.py 7ZZ ARCHIVE[=PASSWORD]...   The app must be installed and allowed to manage files.
Works only inside Download/archiver-test/run. Names are compared for the archives that declare them.
"""
import html, os, re, shutil, subprocess, sys, tempfile, time
from pathlib import Path

adb = str(Path.home() / "Library/Android/sdk/platform-tools/adb")
seven, items = Path(sys.argv[1]).resolve(), sys.argv[2:]
app, base = "icu.samoilov.archiver", "/sdcard/Download/archiver-test/run"
failed = 0


def sh(*args): return subprocess.run([adb, "shell", *args], capture_output=True, text=True).stdout


def nodes():
    sh("uiautomator dump /data/local/tmp/ui.xml")
    found = []
    for n in re.findall(r"<node [^>]*>", sh("cat /data/local/tmp/ui.xml")):
        get = lambda k: html.unescape(re.search(rf' {k}="([^"]*)"', n).group(1))
        if get("package") != app: continue  # somebody took the phone: their screen is not ours to tap
        b = list(map(int, re.findall(r"\d+", get("bounds"))))
        found.append((get("text"), get("class"), ((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)))
    return found


def wait(test, seconds=25):
    end = time.time() + seconds
    while True:
        seen = nodes()
        hit = next((n for n in seen if test(n)), None)
        if hit or time.time() > end: return hit, [n[0] for n in seen if n[0]]


def tap(text, seconds=25):
    hit, seen = wait(lambda n: n[0] == text, 4)
    if not seen: sys.exit("another app is on the screen, stopping")
    for _ in range(12):  # further down a long folder; what else is there is nobody's business
        if hit: break
        sh("input", "swipe", "500", "1500", "500", "700", "300"); hit, _ = wait(lambda n: n[0] == text, 1)
    if not hit: raise RuntimeError(f"no '{text}' on the screen")
    sh("input", "tap", *map(str, hit[2])); time.sleep(0.4)


def content(root): return {str(p.relative_to(root)): p.read_bytes() for p in Path(root).rglob("*") if p.is_file() and not p.is_symlink()}


for item in items:
    path, _, password = item.partition("=")
    path = Path(path)
    pieces = re.sub(r"\.001$", ".[0-9]*", re.sub(r"\.part0*1\.", ".part*.", path.name))
    volumes = sorted(path.parent.glob(pieces)) if pieces != path.name else [path]
    try:
        sh("rm", "-rf", base); sh("mkdir", "-p", base)
        subprocess.run([adb, "push", *map(str, volumes), base + "/"], capture_output=True, check=True)
        sh("am", "force-stop", app); sh("am", "start", "-n", app + "/.MainActivity"); time.sleep(1.2)
        for step in ("All files", "Download", "archiver-test", "run", path.name): tap(step)
        done = lambda n: n[0].startswith("Extracted") or n[0] == "Did not work"
        locked = lambda n: n[1].endswith("EditText")
        hit, seen = wait(lambda n: n[0] == "Extract" or locked(n) or done(n))
        for _ in range(3):
            if hit and locked(hit):
                sh("input", "tap", *map(str, hit[2])); sh("input", "text", password.replace(" ", "%s")); tap("Open")
            elif hit and hit[0] == "Extract": tap(hit[0])
            hit, seen = wait(lambda n, asked=hit and locked(hit): done(n) or locked(n) or asked and n[0] == "Extract")
            if hit and done(hit): break
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run([adb, "pull", base, tmp + "/phone"], capture_output=True)
            for v in volumes: (Path(tmp) / "phone" / v.name).unlink()
            Path(tmp, "mac").mkdir()
            unpack = ["tar", "-xf", str(path.resolve()), "-C", tmp + "/mac"] if ".tar." in path.name else None
            subprocess.run(unpack or [str(seven), "x", "-y", f"-p{password}", f"-o{tmp}/mac", str(path)], capture_output=True)
            phone, mac = content(tmp + "/phone"), content(tmp + "/mac")
            good = sorted(phone.values()) == sorted(mac.values()) and phone
        failed += not good
        print("ok  " if good else "FAIL", path.name, "|", " | ".join(seen[:3]))
        for name in sorted(phone)[:4]: print("      ", name)
    except Exception as e:
        failed += 1; print("FAIL", path.name, e)
sh("rm", "-rf", base)
print("FAILED" if failed else "ALL GOOD", failed)
