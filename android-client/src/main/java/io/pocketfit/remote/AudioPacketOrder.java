package io.pocketfit.remote;

import java.util.HashMap;
import java.util.function.Consumer;

// Called under StreamAudio's playback queue lock. Java int subtraction compares nearby sequences across wrap.
final class AudioPacketOrder {
    private final int maxForwardPackets;
    private final int gapWaitMs;
    private final HashMap<Integer, byte[]> ahead = new HashMap<>(4);
    private final Consumer<byte[]> play;
    private boolean started;
    private int next;
    private long deadline;
    private long audioGapWaits;
    private long audioGapTimeouts;

    AudioPacketOrder(Consumer<byte[]> play, int maxForwardPackets, int gapWaitMs) {
        this.play = play;
        this.maxForwardPackets = maxForwardPackets;
        this.gapWaitMs = gapWaitMs;
    }

    void offer(int sequence, byte[] packet, long now) {
        expire(now);
        if (!started) {
            started = true;
            next = sequence;
        }
        int distance = sequence - next;
        if (distance < 0) return;
        if (distance > maxForwardPackets || (distance > 0 && gapWaitMs == 0)) {
            flush();
            next = sequence;
        } else if (distance > 0) {
            ahead.putIfAbsent(sequence, packet);
            if (deadline == 0) {
                deadline = now + gapWaitMs;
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
        for (int i = 0; i <= maxForwardPackets && !ahead.isEmpty(); i++) {
            int sequence = start + i;
            byte[] packet = ahead.remove(sequence);
            if (packet == null) continue;
            play.accept(packet);
            next = sequence + 1;
        }
        deadline = 0;
    }
}
