"""python3 host.py LIBRARY run HOME FOLDER   Stands in for the service of the addon: runs the library in a process of its own, and
makes `given TOKEN PATH` into the number of an open file."""
import ctypes, os, sys, threading

library, _, home, folder = sys.argv[1:]
# The library takes the places of stdin and stdout.
lines, out = os.fdopen(os.dup(0), "rb"), os.dup(1)
theirs, ours = os.pipe()


def pass_on():
    with os.fdopen(ours, "wb", buffering=0) as to:
        to.write(f"home\t{home}\nfolder\t{folder}\n".encode())
        for line in lines:
            fields = line.rstrip(b"\n").split(b"\t")
            if fields[0] == b"given" and len(fields) > 2 and fields[2].startswith(b"/"):
                line = b"given\t%s\t%d\n" % (fields[1], os.open(fields[2], os.O_RDONLY | os.O_NONBLOCK))
            to.write(line)


threading.Thread(target=pass_on, daemon=True).start()
ctypes.CDLL(library).Java_icu_samoilov_archiver_bridge_Program_run(None, None, theirs, out)
