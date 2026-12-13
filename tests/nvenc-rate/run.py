"""Compare AV1 process restarts and NVENC reconfiguration with identical BGRA frames."""
import statistics
import os
import subprocess as sp
import sys
import threading
import time

ffmpeg, probe = sys.argv[1:]
source = [ffmpeg, "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=1920x1080:r=60"]
with sp.Popen(source + "-frames:v 60 -pix_fmt bgra -f rawvideo -".split(), stdout=sp.PIPE) as gen:
    clip = [gen.stdout.read(1920 * 1080 * 4) for _ in range(60)]
if gen.returncode or len(clip[-1]) != 1920 * 1080 * 4:
    raise RuntimeError("Cannot generate test clip")


def feed(pipe, count):
    try:
        with pipe:
            for i in range(count):
                pipe.write(clip[i % 60])
    except BrokenPipeError:
        pass


def measure(mode, rates):
    frames = []
    while rates:
        batch = rates if mode == "dynamic" else rates[:1]
        rate = batch[0]
        cmd = [probe, *map(str, batch)]
        if mode == "ffmpeg":
            cmd = [ffmpeg, "-v", "error", "-re", "-f", "rawvideo", "-pix_fmt", "bgra",
                   "-s", "1920x1080", "-r", "60", "-i", "-", "-c:v", "av1_nvenc",
                   "-g", "60", "-bf", "0", "-b:v", f"{rate}M", "-maxrate", f"{rate}M",
                   "-bufsize", "500k", "-rc", "cbr", "-rc-lookahead", "0", "-preset", "p1",
                   "-tune", "ull", "-zerolatency", "1", "-delay", "0", "-forced-idr", "1",
                   "-f", "ivf", "-"]
        start = len(frames)
        with sp.Popen(cmd, stdin=sp.PIPE, stdout=sp.PIPE) as p:
            writer = threading.Thread(target=feed, args=(p.stdin, 180 * len(batch)))
            writer.start()
            ivf = mode == "ffmpeg"
            if ivf:
                assert p.stdout.read(32)[:4] == b"DKIF"
            size = 0
            while header := p.stdout.read(12 if ivf else 5):
                n = int.from_bytes(header[:4], "little")
                if not 0 < n <= 4194304 or len(p.stdout.read(n)) != n:
                    raise RuntimeError("Invalid output")
                size += n
                if ivf or header[4] & 2:
                    frames.append((time.perf_counter(), size))
                    size = 0
            writer.join()
        done, partial = divmod(len(frames) - start, 180)
        if partial or not done or size:
            raise RuntimeError((cmd, p.returncode, len(frames)))
        if p.returncode == 42 and mode == "dynamic" and done < len(batch):
            print("Fallback to restart")
            mode = "fallback"
        elif p.returncode or done != len(batch):
            raise RuntimeError((cmd, p.returncode, done))
        rates = rates[done:]
    gaps = [(frames[i][0] - frames[i-1][0]) * 1000 for i in range(1, len(frames))]
    switches = gaps[179::180]
    print(mode, len(frames), "switch ms", switches, "mean/max", statistics.mean(switches),
          max(switches), ">=50ms", sum(x >= 50 for x in gaps), "Mbps (last 120 frames)",
          [round(sum(n for _, n in frames[i-119:i+1]) * 8e-6 /
                 (frames[i][0] - frames[i-120][0]), 2) for i in range(179, len(frames), 180)],
          flush=True)


for method in (("dynamic",) if os.getenv("NVENC_PROBE_FAIL") else ("dynamic", "restart", "ffmpeg")):
    measure(method, [5, 2, 5])
