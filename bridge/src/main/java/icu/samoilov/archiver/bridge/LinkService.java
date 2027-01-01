package icu.samoilov.archiver.bridge;

import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Starts the program for Larchik and gives it both ends of the talk. One talk at a time, and one life of the process: when Larchik lets
 * go, the program ends, and the process with it. Written in Java: without Kotlin's library the whole of it is a few kilobytes.
 */
public final class LinkService extends Service {
    /** The same numbers as in Link.kt. */
    private static final int START = IBinder.FIRST_CALL_TRANSACTION;
    private static final int GIVE = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final long LAST = 4000;

    private ParcelFileDescriptor lines;

    private final Binder binder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != START && code != GIVE) return super.onTransact(code, data, reply, flags);
            if (getPackageManager().checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH) throw new SecurityException();
            if (code == START) {
                ParcelFileDescriptor[] ends = start(data.readInt() != 0);
                reply.writeNoException();
                reply.writeInt(ends == null ? 0 : 1);
                if (ends != null) for (ParcelFileDescriptor end : ends) end.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            } else {
                String token = data.readString();
                give(token, data.readInt() == 0 ? null : ParcelFileDescriptor.CREATOR.createFromParcel(data));
            }
            return true;
        }
    };

    @Override
    public IBinder onBind(Intent intent) { return binder; }

    /** @return where to write commands, and where to read what the program says; null when it runs already */
    private synchronized ParcelFileDescriptor[] start(boolean forget) {
        if (lines != null) return null;
        try {
            ParcelFileDescriptor[] in = ParcelFileDescriptor.createPipe(), out = ParcelFileDescriptor.createPipe();
            lines = in[1];
            File folder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            write("home\t" + getFilesDir().getPath() + "\nfolder\t" + new File(folder, "Larchik").getPath() + "\n" + (forget ? "forget-all\n" : ""));
            int from = in[0].detachFd(), to = out[1].detachFd();
            new Thread(() -> { Program.run(from, to); end(); }, "link").start();
            return new ParcelFileDescriptor[]{in[1].dup(), out[0]};
        } catch (IOException e) {
            return null;
        }
    }

    /** One write, so that it does not mix with a line of Larchik: the system keeps short ones whole. */
    private void write(String text) throws IOException {
        try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(lines.dup())) { out.write(text.getBytes(StandardCharsets.UTF_8)); }
    }

    private synchronized void give(String token, ParcelFileDescriptor file) {
        int number = file == null ? -1 : file.detachFd();
        try {
            if (lines == null || token == null || !token.matches("[0-9A-Za-z]{1,40}")) throw new IOException();
            write("given\t" + token + (number < 0 ? "" : "\t" + number) + "\n");
        } catch (IOException e) {
            if (number >= 0) try { ParcelFileDescriptor.adoptFd(number).close(); } catch (IOException ignored) {}
        }
    }

    /** Nobody holds the other end any more. The program has a little time to put its things in order. */
    @Override
    public boolean onUnbind(Intent intent) {
        synchronized (this) {
            if (lines != null) try { lines.close(); } catch (IOException ignored) {}
        }
        new Handler(Looper.getMainLooper()).postDelayed(LinkService::end, LAST);
        return false;
    }

    private static void end() { Process.killProcess(Process.myPid()); }
}
