package io.pocketfit.remote;

import java.io.ByteArrayOutputStream;

public final class ControlSenderCheck {
    public static void main(String[] args) throws Exception {
        ControlQueue inputs = new ControlQueue();
        byte[] state = new byte[9];
        inputs.gamepad(state);
        long between = System.nanoTime();
        state[3] = 42;
        inputs.gamepad(state);
        if (inputs.poll()[8] != 0 || inputs.polledGamepadNs() > between)
            throw new AssertionError("urgent input timestamp replaced");
        if (inputs.poll()[8] != 42 || inputs.polledGamepadNs() < between)
            throw new AssertionError("analog input timestamp lost");
        for (int interval : new int[] {500, 1000}) {
            ControlQueue queue = new ControlQueue();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long[] now = {0};
            int[] sent = {0};
            ControlSender.run(queue, () -> {
                byte[] buttons = new byte[9];
                buttons[0] = (byte) ++sent[0];
                queue.gamepad(buttons);
                return queue.poll();
            }, () -> now[0] < 3L * interval, out, () -> now[0], interval, time -> {
                // A heartbeat that stalls cannot hold up the already queued button.
                if (out.size() < 14 || out.toByteArray()[out.size() - 14] != Wire.GAMEPAD)
                    throw new AssertionError("heartbeat took priority");
                now[0] += interval;
                return Wire.frame(Wire.PING, new byte[0]);
            });
            if (sent[0] != 3 || out.size() != 3 * 19) throw new AssertionError("starvation");
        }
    }
}
