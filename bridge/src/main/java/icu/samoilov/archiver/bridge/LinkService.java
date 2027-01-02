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

    private boolean running;

    private final Binder binder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != START && code != GIVE) return super.onTransact(code, data, reply, flags);
            if (getPackageManager().checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH) throw new SecurityException();
            if (code == START) {
                ParcelFileDescriptor[] ends = start(data.readInt() != 0);
                reply.writeNoException();
                reply.writeInt(ends == null ? 0 : 1);
                // Written so, they are closed here.
                if (ends != null) for (ParcelFileDescriptor end : ends) end.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            } else {
                int number = take(ParcelFileDescriptor.CREATOR.createFromParcel(data));
                reply.writeNoException();
                reply.writeInt(number);
            }
            return true;
        }
    };

    @Override
    public IBinder onBind(Intent intent) { return binder; }

    /** @return where to write commands, and where to read what the program says; null when it runs already */
    private synchronized ParcelFileDescriptor[] start(boolean forget) {
        if (running) return null;
        try {
            ParcelFileDescriptor[] in = ParcelFileDescriptor.createPipe(), out = ParcelFileDescriptor.createPipe();
            File folder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            String first = "home\t" + getFilesDir().getPath() + "\nfolder\t" + new File(folder, "Larchik").getPath() + "\n" + (forget ? "forget-all\n" : "");
            // Larchik alone writes after this, and when it lets go the program sees the end: no copy of that pipe may stay here.
            try (OutputStream to = new ParcelFileDescriptor.AutoCloseOutputStream(in[1].dup())) { to.write(first.getBytes(StandardCharsets.UTF_8)); }
            running = true;
            int from = in[0].detachFd(), to = out[1].detachFd();
            new Thread(() -> { Program.run(from, to); end(); }, "link").start();
            return new ParcelFileDescriptor[]{in[1], out[0]};
        } catch (IOException e) {
            return null;
        }
    }

    /** @return the number the file has in this process, for Larchik to tell the program; who takes it closes it */
    private synchronized int take(ParcelFileDescriptor file) throws RemoteException {
        if (running) return file.detachFd();
        try { file.close(); } catch (IOException ignored) {}
        return -1;
    }

    /** Nobody holds the other end any more. The program has a little time to put its things in order. */
    @Override
    public boolean onUnbind(Intent intent) {
        new Handler(Looper.getMainLooper()).postDelayed(LinkService::end, LAST);
        return false;
    }

    private static void end() { Process.killProcess(Process.myPid()); }
}
