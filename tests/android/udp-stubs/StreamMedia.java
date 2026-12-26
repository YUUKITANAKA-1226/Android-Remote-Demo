package io.pocketfit.remote;

// Compile only into the isolated JVM packet replay, never the APK.
final class StreamStats {
    static final String WIFI_DIAGNOSTICS = "test";
}

final class StreamMedia {
    interface Sink { void add(byte[] data, int length, long id, long firstMs); }
    private final Sink sink;
    StreamMedia(Sink sink) { this.sink = sink; }
    boolean video(byte[] data, int length, long id, long firstMs) {
        sink.add(data, length, id, firstMs);
        return true;
    }
    void udpAudio(int sequence, byte[] data, int offset, int length, float volume) { throw new AssertionError(); }
    void markPacketLoss(boolean gap) {}
    void noteRepairRequested(boolean extended) {}
    void noteRepairCompleted(boolean extended) {}
}
