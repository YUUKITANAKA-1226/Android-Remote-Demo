package io.pocketfit.remote;

import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;

/** Optional TCP receive tuning for the Android loopback leg of adb reverse. */
final class UsbQuickAck implements AutoCloseable {
    // Linux UAPI value, not exposed by OsConstants in compileSdk 35.
    private static final int TCP_QUICKACK = 12;
    private static final String TAG = "PocketFitStream";
    private ParcelFileDescriptor descriptor;

    private UsbQuickAck(ParcelFileDescriptor descriptor) {
        this.descriptor = descriptor;
    }

    static UsbQuickAck open(Socket socket) {
        // Before Android 10 fromSocket could share ownership with the live socket.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
        try {
            ParcelFileDescriptor fd = ParcelFileDescriptor.fromSocket(socket);
            return fd == null ? null : new UsbQuickAck(fd);
        } catch (UncheckedIOException | SecurityException | UnsupportedOperationException e) {
            Log.w(TAG, "USB quick ACK unavailable", e);
            return null;
        }
    }

    void afterRead() {
        if (descriptor == null) return;
        try {
            // The TCP stack may revert to delayed ACKs after the next acknowledgment.
            Os.setsockoptInt(descriptor.getFileDescriptor(), OsConstants.IPPROTO_TCP, TCP_QUICKACK, 1);
        } catch (ErrnoException | SecurityException | UnsupportedOperationException e) {
            Log.w(TAG, "USB quick ACK disabled for this connection", e);
            close();
        }
    }

    @Override public void close() {
        if (descriptor == null) return;
        try {
            descriptor.close();
        } catch (IOException e) {
            Log.w(TAG, "USB quick ACK descriptor close failed", e);
        } finally {
            descriptor = null;
        }
    }
}
