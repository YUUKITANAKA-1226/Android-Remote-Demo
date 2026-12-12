package io.pocketfit.remote;

import java.io.IOException;
import java.io.OutputStream;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

final class ControlSender {
    // Service one queued report before a due heartbeat. Draining the entire
    // queue first would starve heartbeats during continuous input.
    static void run(Object lock, Supplier<byte[]> poll, BooleanSupplier active,
                    OutputStream out, LongSupplier clock, long intervalMs,
                    LongFunction<byte[]> ping) throws IOException, InterruptedException {
        long nextPing = 0;
        while (active.getAsBoolean()) {
            byte[] report;
            synchronized (lock) {
                while (true) {
                    if (!active.getAsBoolean()) return;
                    report = poll.get();
                    long wait = nextPing - clock.getAsLong();
                    if (report != null || wait <= 0) break;
                    lock.wait(wait);
                }
            }
            if (report != null) {
                out.write(report);
                out.flush();
            }
            long now = clock.getAsLong();
            if (now >= nextPing && active.getAsBoolean()) {
                out.write(ping.apply(now));
                out.flush();
                nextPing = now + intervalMs;
            }
        }
    }
}
