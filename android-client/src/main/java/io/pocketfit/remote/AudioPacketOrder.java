package io.pocketfit.remote;

import java.util.HashMap;
import java.util.function.Consumer;

// Called under StreamAudio's playback queue lock. Java int subtraction compares nearby sequences across wrap.
final class AudioPacketOrder {
    private static final int MAX_FORWARD_PACKETS = 3;
    private static final long GAP_WAIT_MS = 4;
    private final HashMap<Integer, byte[]> ahead = new HashMap<>(4);
    private final Consumer<byte[]> play;
    private boolean started;
    private int next;
    private long deadline;
    private long audioGapWaits;
    private long audioGapTimeouts;

    AudioPacketOrder(Consumer<byte[]> play) { this.play = play; }

    void offer(int sequence, byte[] packet, long now) {
        expire(now);
        if (!started) {
            started = true;
            next = sequence;
        }
        int distance = sequence - next;
        if (distance < 0) return;
        if (distance > MAX_FORWARD_PACKETS) {
            flush();
            next = sequence;
        } else if (distance > 0) {
            ahead.putIfAbsent(sequence, packet);
            if (deadline == 0) {
                deadline = now + GAP_WAIT_MS;
                audioGapWaits++;
            }
            return;
        }
        play.accept(packet);
        next++;
        byte[] following;
        while ((following = ahead.remove(next)) != null) {
            play.accept(following);
            next++;
        }
        if (ahead.isEmpty()) deadline = 0;
    }

    void expire(long now) {
        if (deadline != 0 && now >= deadline) {
            flush();
            audioGapTimeouts++;
        }
    }

    long audioGapWaits() { return audioGapWaits; }
    long audioGapTimeouts() { return audioGapTimeouts; }

    long waitMs(long now) { return deadline == 0 ? 0 : Math.max(1, deadline - now); }

    void resetForTcp() {
        flush();
        started = false;
    }

    private void flush() {
        int start = next;
        for (int i = 0; i <= MAX_FORWARD_PACKETS && !ahead.isEmpty(); i++) {
            int sequence = start + i;
            byte[] packet = ahead.remove(sequence);
            if (packet == null) continue;
            play.accept(packet);
            next = sequence + 1;
        }
        deadline = 0;
    }
}
