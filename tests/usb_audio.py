"""Compare USB audio stalls in single-session PocketFitWifiTrace logs."""
import argparse
import re
from pathlib import Path


def inspect(path):
    log = path.read_text(encoding="utf8")
    mode, = re.findall(r"usbBurstEnabled=(true|false)", log)
    total, = map(int, re.findall(r"Audio stopped: .*?underruns=(\d+)", log))
    gaps = [tuple(map(int, v)) for v in re.findall(r"(\d+),audio_gap,(\d+)", log)]
    xruns = [tuple(map(int, v)) for v in re.findall(r"(\d+),audio_xrun,(\d+),(\d+),(\d+)", log)]
    bursts = [int(v) for v in re.findall(r",usb_burst,\d+,(\d+),", log)]
    admissions, = map(int, re.findall(r"usbBurstAdmissions=(\d+)", log))
    if admissions != len(bursts) or (mode == "false" and admissions):
        raise ValueError("Unexpected admission trace")
    # A counter jump can cover several underruns. Count observations separately.
    def near(times):
        return sum(any(0 <= t - previous <= 10_000_000 for previous in times)
                   for t, *_ in xruns)

    print(path.stem, mode, "admitted", admissions, "underruns", total,
          "delta sum", sum(v[1] for v in xruns), "observations", len(xruns),
          "track<1ms", sum(v[2] == 0 for v in xruns), "pending empty", sum(v[3] == 0 for v in xruns),
          "after gap", near([t for t, _ in gaps]), "after admission", near(bursts),
          "gaps>=20ms", len(gaps), ">=35ms", sum(d >= 35_000_000 for _, d in gaps),
          "max ms", round(max((d for _, d in gaps), default=0) / 1e6, 2) if gaps else "<20")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", type=Path)
    for filename in parser.parse_args().logs:
        inspect(filename)
