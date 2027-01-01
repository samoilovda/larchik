package icu.samoilov.archiver.bridge;

/** The program in Rust, link/. It takes both descriptors, returns when the first one ends, and may end the whole process. */
final class Program {
    static { System.loadLibrary("link"); }
    private Program() {}
    static native void run(int in, int out);
}
