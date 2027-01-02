"""After `gradlew testDebugUnitTest assembleRelease`: the promises that no test of the code itself would notice."""
import glob, os, re, subprocess, sys
from pathlib import Path

bad = []
suites = [re.search(r"<testsuite [^>]*>", Path(f).read_text()).group(0) for f in glob.glob("app/build/test-results/testDebugUnitTest/*.xml")]
count = {k: sum(int(re.search(rf'\b{k}="(\d+)"', s).group(1)) for s in suites) for k in ("tests", "skipped", "failures", "errors")}
print(count)
if not count["tests"] or count["skipped"] or count["failures"] or count["errors"]: bad.append("unit tests failed or were skipped: are the cores and build/fixtures there?")

sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk"))
aapt = max((sdk / "build-tools").glob("*/aapt2"), key=lambda p: [int(n) for n in re.findall(r"\d+", p.parent.name)])
# What neither the app nor the safe may ever ask for. The network belongs to the addon Bridge alone.
for module, forbidden in (("app", ("INTERNET", "CAMERA", "RECORD_AUDIO")), ("safe", ("INTERNET", "CAMERA", "RECORD_AUDIO"))):
    apk = f"{module}/build/outputs/apk/release/{module}-release.apk"
    asked = re.findall(r"uses-permission: name='([^']+)'", subprocess.run([aapt, "dump", "badging", apk], capture_output=True, text=True, check=True).stdout)
    size = os.path.getsize(apk)
    print(f"{module}: {size / 1e6:.2f} MB, {len(asked)} permissions")
    bad += [f"{module} asks for {p}" for p in asked if p.rsplit(".", 1)[-1] in forbidden]
    if size > 10_000_000: bad.append(f"{module} is over 10 MB")
print("\n".join(bad) or "ALL GOOD")
sys.exit(bool(bad))
