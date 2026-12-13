"""Summarize one direct-surface session from UTF-8 logcat and SurfaceFlinger samples."""
import argparse
import re
from pathlib import Path
from statistics import mean


def describe(label, values):
    if values:
        ordered = sorted(values)
        print(f"{label}: n={len(values)} mean={mean(values):.3f} "
              f"p95={ordered[int(.95 * len(values))]:.3f} max={ordered[-1]:.3f}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logcat", type=Path)
    parser.add_argument("surface", type=Path)
    args = parser.parse_args()
    log = args.logcat.read_text(encoding="utf-8")
    offsets = re.findall(r"offsetNs=(-?\d+)", log)
    if len(offsets) != 1:
        parser.error("Capture exactly one session including the initial clock offset")
    offset = int(offsets[0])
    frames = {int(pts) * 1000: int(fid) for fid, pts in
              re.findall(r",decoder_in,(\d+),(\d+)", log)}
    packets = {int(fid): int(ms) for fid, ms in re.findall(r",assembled,(\d+),(\d+)", log)}
    # The SurfaceFlinger ring overlaps across dumps. Ignore pending fences.
    shown = {}
    for line in args.surface.read_text(encoding="utf-8").splitlines():
        if len(line.split()) == 3:
            pts, present, _ = map(int, line.split())
            if pts in frames and 0 < present < 2**63 - 1:
                shown[pts] = present + offset
    if len(shown) < 2:
        parser.error("No usable PTS matches. Check the layer and direct rendering mode")
    times = sorted(shown.values())
    gaps = [(b - a) / 1e6 for a, b in zip(times, times[1:])]
    print(f"shown={len(times)} ids={frames[max(shown)] - frames[min(shown)] + 1} "
          f"fps={1000 / mean(gaps):.2f}")
    # Unit IDs may advance several times per picture with subframe transport.
    # Count actual decoder outputs and match by PTS inside the sampled window.
    decode_us = {int(fid): int(us) for fid, us in re.findall(r",decoder_out,(\d+),(\d+)", log)}
    first, last = min(shown), max(shown)
    outputs = [(pts, pts / 1000 + decode_us[fid]) for pts, fid in sorted(frames.items())
               if first <= pts <= last and fid in decode_us]
    if outputs:
        unshown = [next_us - us for (pts, us), (_, next_us) in zip(outputs, outputs[1:])
                   if pts not in shown]
        print(f"decoder outputs={len(outputs)} unshown={len(unshown)} "
              f"next output <8ms={sum(0 <= gap < 8000 for gap in unshown)}")
    describe("display intervals ms", gaps)
    describe("decoder input to present ms", [(t - pts) / 1e6 for pts, t in shown.items()])
    describe("first packet to present ms", [t / 1e6 - packets[frames[p]]
             for p, t in shown.items() if frames[p] in packets])
    for field in ("deliveryMs", "padWaitNs", "rttMs"):
        describe(field, list(map(int, re.findall(field + r"=(\d+)", log))))


if __name__ == "__main__":
    main()
