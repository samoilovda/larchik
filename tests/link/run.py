"""python3 run.py PROGRAM FOLDER [NAME…]   The program has to be built with the feature `test`."""
import shutil, sys, time, traceback

sys.dont_write_bytecode = True
import apps, hostile, pairing, transfer, weight
from rig import Rig

program, folder, *names = sys.argv[1:]
bad = 0
for module in transfer, pairing, apps, hostile, weight:
    for test in module.TESTS:
        name = f"{module.__name__}.{test.__name__}"
        if names and not any(part in name for part in names):
            continue
        rig, begun = Rig(program, f"{folder}/{test.__name__}"), time.monotonic()
        try:
            test(rig)
            print(f"ok    {name} ({time.monotonic() - begun:.1f} s)", flush=True)
        except Exception:
            bad += 1
            print(f"BAD   {name}", flush=True)
            traceback.print_exc()
        finally:
            rig.end()
            shutil.rmtree(rig.folder, ignore_errors=True)
print("all good" if not bad else f"{bad} bad")
sys.exit(bool(bad))
