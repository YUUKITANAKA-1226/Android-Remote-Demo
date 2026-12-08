package io.pocketfit.remote;

import android.util.Log;

final class NativeAudioOutput implements AutoCloseable {
    private static final String TAG = "PocketFitStream";
    private static final int SHARING_EXCLUSIVE = 0;
    private static final int PERF_LOW_LATENCY = 12;

    private static final Object LOAD_LOCK = new Object();
    private static boolean loadAttempted;
    private static boolean libraryLoaded;

    private long handle;
    private final int sharingMode;
    private final int performanceMode;
    private final int framesPerBurst;
    private final int bufferSizeFrames;
    private final int bufferCapacityFrames;
    private final int isMMap;

    private static boolean ensureLoaded() {
        synchronized (LOAD_LOCK) {
            if (!loadAttempted) {
                loadAttempted = true;
                try {
                    System.loadLibrary("pocketfit_aaudio");
                    libraryLoaded = true;
                } catch (UnsatisfiedLinkError | SecurityException error) {
                    Log.w(TAG, "Native AAudio library unavailable; falling back to AudioTrack: " + error.getMessage());
                    libraryLoaded = false;
                }
            }
            return libraryLoaded;
        }
    }

    static NativeAudioOutput open(int sampleRate) {
        if (!ensureLoaded()) return null;
        long h;
        synchronized (LOAD_LOCK) {
            h = nativeOpen(sampleRate);
        }
        if (h == 0) return null;
        int[] info = new int[6];
        nativeGetInfo(h, info);
        var out = new NativeAudioOutput(h, info[0], info[1], info[2], info[3], info[4], info[5]);
        if (!out.isLowLatency()) {
            Log.i(TAG, "AAudio did not grant LOW_LATENCY (perf=" + info[1] + "); falling back to AudioTrack");
            out.close();
            return null;
        }
        return out;
    }

    private NativeAudioOutput(long handle, int sharingMode, int performanceMode,
                              int framesPerBurst, int bufferSizeFrames, int bufferCapacityFrames, int isMMap) {
        this.handle = handle;
        this.sharingMode = sharingMode;
        this.performanceMode = performanceMode;
        this.framesPerBurst = framesPerBurst;
        this.bufferSizeFrames = bufferSizeFrames;
        this.bufferCapacityFrames = bufferCapacityFrames;
        this.isMMap = isMMap;
    }

    boolean isExclusive() { return sharingMode == SHARING_EXCLUSIVE; }
    boolean isLowLatency() { return performanceMode == PERF_LOW_LATENCY; }
    boolean isMMap() { return isMMap == 1; }
    int framesPerBurst() { return framesPerBurst; }
    int bufferSizeFrames() { return bufferSizeFrames; }
    int bufferCapacityFrames() { return bufferCapacityFrames; }

    String backendLabel() {
        if (isMMap == 1 && isExclusive()) return "AAudio/MMAP-Excl";
        if (isMMap == 1) return "AAudio/MMAP";
        if (isExclusive()) return "AAudio/Excl";
        return "AAudio/Fast";
    }

    int write(byte[] pcm, int offset, int length) {
        long h = handle;
        return h == 0 ? -1 : nativeWrite(h, pcm, offset, length);
    }

    void setPrimed(boolean primed) {
        long h = handle;
        if (h != 0) nativeSetPrimed(h, primed);
    }

    void flush() {
        long h = handle;
        if (h != 0) nativeFlush(h);
    }

    void setVolume(float gain) {
        long h = handle;
        if (h != 0) nativeSetVolume(h, gain);
    }

    int queuedFrames() {
        long h = handle;
        return h == 0 ? 0 : nativeQueuedFrames(h);
    }

    int underrunCount() {
        long h = handle;
        return h == 0 ? 0 : nativeUnderrunCount(h);
    }

    boolean isDisconnected() {
        long h = handle;
        return h == 0 || nativeIsDisconnected(h);
    }

    int estimatedTotalLatencyMs() {
        long h = handle;
        return h == 0 ? -1 : nativeEstimatedTotalLatencyMs(h);
    }

    @Override public synchronized void close() {
        long h = handle;
        if (h != 0) {
            handle = 0;
            nativeClose(h);
        }
    }

    private static native long nativeOpen(int sampleRate);
    private static native int nativeWrite(long handle, byte[] pcm, int offset, int length);
    private static native void nativeSetPrimed(long handle, boolean primed);
    private static native void nativeFlush(long handle);
    private static native void nativeSetVolume(long handle, float gain);
    private static native int nativeQueuedFrames(long handle);
    private static native int nativeUnderrunCount(long handle);
    private static native boolean nativeIsDisconnected(long handle);
    private static native int nativeEstimatedTotalLatencyMs(long handle);
    private static native void nativeGetInfo(long handle, int[] outInfo);
    private static native void nativeClose(long handle);
}
