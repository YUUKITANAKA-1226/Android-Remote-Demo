"""Join a single direct-surface AV1 stream across Windows, Android and SurfaceFlinger."""
import argparse
import csv
import re
from pathlib import Path
from statistics import mean


def describe(values):
    ordered = sorted(values)
    if not ordered:
        return "-"
    return f"{mean(values):.2f}/{ordered[int(.95 * len(values))]:.2f}"


def analyze(prefix, export, frequency):
    pc, log, sf = [Path(str(prefix) + ext).read_text(encoding="utf8")
                   for ext in (".pc", ".log", ".sf")]
    offsets = re.findall(r"offsetNs=(-?\d+)", log)
    if len(offsets) != 1:
        raise ValueError("Need exactly one Android session")
    offset = int(offsets[0])
    # A failed initial DXGI attempt can precede the only actual stream.
    fallback = "DXGI ddagrab produced no frames on Default; falling back to gdigrab."
    if fallback in pc and "Video unit:" not in pc.partition(fallback)[0]:
        pc = pc.partition(fallback)[2]
    gdi = "Video capture: gdigrab " in pc
    units = re.findall(r"Video unit: (UDP|TCP) id=(\d+) .*?picture=(\d+) last=True "
                       r"available=(\d+) start=(\d+) end=(\d+)", pc)
    if not units or len({u[0] for u in units}) != 1 or len(re.findall("Video capture:", pc)) != 1:
        raise ValueError("Require one capture and one transport per sample")
    udp = units[0][0] == "UDP"
    native = "NVENC trace:" in pc
    # QPC timestamps on Windows, elapsedRealtime on Android. Only compare
    # differences within a clock domain, never subtract one clock from the other.
    freq = re.search(r"(?:Video|NVENC) trace: .*?frequency=(\d+)", pc)
    if not freq and not frequency:
        raise ValueError("Provide --frequency for logs without a QPC frequency")
    ticks_ms = int(freq[1] if freq else frequency) / 1000
    captures = {int(n) + 1: int(t) for t, n in re.findall(r"ff=(\d+) .*?\] n:\s*(\d+) pts:", pc)}
    outputs = {}
    for n, t, end in re.findall(r"NVENC frame: picture=(\d+) capture=(\d+) output=(\d+)", pc):
        captures[int(n)] = int(t)
        outputs[int(n)] = int(end)
    if not native and not gdi and (not captures or not re.search(r"Session summary: .*?, dropped 0\b", pc)):
        raise ValueError("FFmpeg ordinal join requires showinfo and no host drops")
    stages = {k: {} for k in ("capture", "encoded", "start", "send", "receive", "input", "output", "display")}
    for index, (_, fid, picture, available, start, end) in enumerate(units, 1):
        i = int(fid)
        n = int(picture) if native else index
        if not native and i != index:
            raise ValueError("Non-contiguous FFmpeg frame IDs")
        if (not gdi and n not in captures) or (native and n not in outputs) or i in stages["send"]:
            raise ValueError(f"Incomplete or duplicate PC trace at frame {n}, unit {i}")
        if not gdi:
            stages["capture"][i] = captures[n] / ticks_ms
        stages["encoded"][i] = (outputs[n] if native else int(available)) / ticks_ms
        stages["start"][i] = int(start) / ticks_ms
        stages["send"][i] = int(end) / ticks_ms
    pts = {}
    for fid, stamp, wait in re.findall(r",decoder_in,(\d+),(\d+),(\d+)", log):
        i = int(fid)
        pts[int(stamp) * 1000] = i
        stages["input"][i] = int(stamp) / 1000
        # TCP has no assembly trace. Reconstruct enqueue time from decoder queue residence.
        if not udp:
            stages["receive"][i] = (int(stamp) - int(wait)) / 1000
    if udp:
        for t, fid in re.findall(r"(\d+),assembled,(\d+),", log):
            if int(fid) in stages["send"]:
                stages["receive"][int(fid)] = int(t)
    for fid, us in re.findall(r",decoder_out,(\d+),(\d+)", log):
        i = int(fid)
        if i in stages["input"]:
            stages["output"][i] = stages["input"][i] + int(us) / 1000
    for line in sf.splitlines():
        if len(line.split()) == 3:
            stamp, present, _ = map(int, line.split())
            if stamp in pts and 0 < present < 2**63 - 1:
                stages["display"][pts[stamp]] = (present + offset) / 1e6
    shown = stages["display"]
    if len(shown) < 2 or not shown.keys() <= stages["send"].keys():
        raise ValueError("No reliable SurfaceFlinger matches")
    ids = [i for i in list(stages["send"])[120:] if min(shown) <= i <= max(shown)]
    if sum(i in shown for i in ids) < 2:
        raise ValueError("Not enough presented pictures after warmup")
    if export:
        with Path(str(prefix) + ".csv").open("w", newline="", encoding="utf8") as out:
            writer = csv.writer(out)
            writer.writerow(["last_unit_id", *stages])
            writer.writerows([i, *(s.get(i, "") for s in stages.values())] for i in ids)
    return [{name: source[i] for name, source in stages.items() if i in source} for i in ids]


def summarize(label, samples):
    rows = [row for sample in samples for row in sample]
    pairs = [(a, b) for sample in samples for a, b in zip(sample, sample[1:])]
    print(label, len(rows), "pictures; intervals in ms: count mean/p95 <8 >=33 >=50")
    for stage in ("capture", "encoded", "start", "send", "receive", "input", "output", "display"):
        if stage == "capture" and not any(stage in row for row in rows):
            print("capture unavailable (gdigrab)")
            continue
        gaps = []
        for sample in samples:
            stamps = [row[stage] for row in sample if stage in row]
            gaps.extend(b - a for a, b in zip(stamps, stamps[1:]))
        if not gaps or min(gaps) < 0:
            raise ValueError(f"Missing or nonmonotonic {stage} trace")
        print(stage, sum(stage in row for row in rows), describe(gaps), sum(g < 8 for g in gaps),
              sum(g >= 33 for g in gaps), sum(g >= 50 for g in gaps))
        if stage == "display":
            print(f"fps={1000 / mean(gaps):.2f} >45={sum(g > 45 for g in gaps)} max={max(gaps):.2f}")
    for begin, end in (("input", "display"), ("capture", "send"), ("encoded", "start")):
        print(f"{begin}-{end}", describe([r[end] - r[begin] for r in rows if begin in r and end in r]))
    short = [(a, b) for a, b in pairs if "receive" in a and "receive" in b and b["receive"] - a["receive"] < 8]
    print("short at both / short arrivals", sum(b["send"] - a["send"] < 8 for a, b in short), len(short))
    missed = [(a, b) for a, b in pairs if "output" in a and "output" in b and "display" not in a]
    print("unshown followed by output <8ms / sent <8ms / comparable unshown",
          sum(b["output"] - a["output"] < 8 for a, b in missed),
          sum(b["send"] - a["send"] < 8 for a, b in missed), len(missed))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("prefix", nargs="+", type=Path)
    parser.add_argument("--csv", action="store_true")
    parser.add_argument("--frequency", type=int, help="Windows Stopwatch.Frequency for older traces")
    args = parser.parse_args()
    samples = [analyze(path, args.csv, args.frequency) for path in args.prefix]
    for path, sample in zip(args.prefix, samples):
        summarize(path, [sample])
    if len(samples) > 1:
        summarize("combined", samples)
