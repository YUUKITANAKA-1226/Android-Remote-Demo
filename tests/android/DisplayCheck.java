package io.pocketfit.remote;

import android.graphics.Color;
import android.graphics.PixelFormat;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import java.util.concurrent.atomic.AtomicInteger;

// Run on an API 35 emulator with the debug APK on the class path.
// Use a real EGL output surface and count frames read from it.
public final class DisplayCheck {
    public static void main(String[] args) throws Exception {
        HandlerThread consumer = new HandlerThread("DisplayCheck");
        consumer.start();
        try {
            for (int mode : new int[]{0, 2}) {
                try (var images = ImageReader.newInstance(192, 108, PixelFormat.RGBA_8888, 4)) {
                    AtomicInteger count = new AtomicInteger();
                    AtomicInteger green = new AtomicInteger();
                    images.setOnImageAvailableListener(reader -> {
                        try (var image = reader.acquireLatestImage()) {
                            if (image == null) return;
                            var plane = image.getPlanes()[0];
                            int i = plane.getRowStride() * 54 + plane.getPixelStride() * 96;
                            var buf = plane.getBuffer();
                            if ((buf.get(i+1) & 255) > (buf.get(i) & 255) + 64) green.incrementAndGet();
                            count.incrementAndGet();
                        }
                    }, new Handler(consumer.getLooper()));
                    var renderer = new GlVideoRenderer(images.getSurface(), 128, 72, mode, mode == 0, new FrameTiming());
                    try {
                        Thread.sleep(150);
                        if (renderer.framesDrawn() != 0) throw new AssertionError("draw before input");
                        var input = renderer.inputSurface();
                        for (int i = 0; i < 36; i++) {
                            var canvas = input.lockCanvas(null);
                            int luma = i < 18 ? i * 3 : 255 - (i - 18) * 3;
                            canvas.drawColor(Color.rgb(luma, luma, luma));
                            input.unlockCanvasAndPost(canvas);
                            Thread.sleep(33);
                        }
                        Thread.sleep(200);
                        System.out.println("mode=" + mode + " swaps=" + renderer.framesDrawn()
                                + " read=" + count.get() + " green=" + green.get());
                        if (count.get() == 0 || green.get() != 0) throw new AssertionError("bad display");
                    } finally {
                        renderer.release();
                        Thread.sleep(100);
                    }
                }
            }
            if (args.length == 1) checkDecoder(consumer, args[0]);
        } finally {
            consumer.quitSafely();
        }
    }

    private static void checkDecoder(HandlerThread consumer, String path) throws Exception {
        byte[] data = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path));
        var offsets = new java.util.ArrayList<Integer>();
        for (int i = 0; i + 4 < data.length; i++) {
            if (data[i] == 0 && data[i+1] == 0 && data[i+2] == 0 && data[i+3] == 1
                    && (data[i+4] & 31) == 9) offsets.add(i);
        }
        offsets.add(data.length);
        if (offsets.size() < 91) throw new AssertionError("need 90 access units with AUD");
        var tuning = new RemotePrefs.StreamTuning(3000, 1, 4, 5, 5, 1000, 15, 4, true, false, 0, true, false);
        var failure = new java.util.concurrent.atomic.AtomicReference<Exception>();
        var count = new AtomicInteger();
        var bad = new AtomicInteger();
        try (var images = ImageReader.newInstance(320, 180, PixelFormat.RGBA_8888, 4)) {
            images.setOnImageAvailableListener(reader -> {
                try (var image = reader.acquireLatestImage()) {
                    if (image == null) return;
                    var plane = image.getPlanes()[0];
                    int i = plane.getRowStride() * 90 + plane.getPixelStride() * 160;
                    var buf = plane.getBuffer();
                    if ((buf.get(i+1) & 255) > (buf.get(i) & 255) + 64) bad.incrementAndGet();
                    count.incrementAndGet();
                }
            }, new Handler(consumer.getLooper()));
            try (var media = new StreamMedia(320, 180, 30, images.getSurface(), 0, 35,
                    StreamMedia.CODEC_H264, null, false, false, 5, false, tuning, () -> {}, failure::set)) {
                int before = 0;
                for (int i = 0; i < 90; i++) {
                    // Allow the emulator one GOP for cold MediaCodec setup before injecting loss.
                    if (i == 50) {
                        media.markPacketLoss();
                        Thread.sleep(160);
                        before = count.get();
                    } else {
                        if (i == 60 && count.get() != before) throw new AssertionError("displayed broken GOP");
                        byte[] picture = java.util.Arrays.copyOfRange(data, offsets.get(i), offsets.get(i+1));
                        media.video(picture, picture.length, i+1, android.os.SystemClock.elapsedRealtime());
                    }
                    Thread.sleep(33);
                }
                Thread.sleep(200);
                if (failure.get() != null) throw failure.get();
                System.out.println("decoder before loss=" + before + " total=" + count.get() + " green=" + bad.get());
                if (before == 0 || count.get() <= before || bad.get() != 0) throw new AssertionError("decoder recovery");
            }
            Thread.sleep(150);
        }
    }
}
