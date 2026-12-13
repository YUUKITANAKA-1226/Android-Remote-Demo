"""Inspect one TCP session per prefix. Times are in ms within each clock domain."""
import argparse
import re
from pathlib import Path


def inspect(prefix, frequency):
    pc = Path(prefix + ".pc").read_text(encoding="utf8")
    log = Path(prefix + ".log").read_text(encoding="utf8")
    freq = re.search(r"Video trace: .*?frequency=(\d+)", pc)
    hz = int(freq[1]) if freq else frequency
    if not hz or hz <= 0:
        raise ValueError("Specify --frequency for older logs")
    units = re.findall(r"Video unit: TCP id=(\d+) .*?end=(\d+)", pc)
    sent = {int(i): int(t) for i, t in units}
    events = {k: {} for k in ("tcp_read", "queue_in", "queue_overflow", "decoder_in", "usb_burst")}
    for kind, fid, fields in re.findall(r"PocketFitWifiTrace: \d+,(\w+),(\d+),([^\r\n]+)", log):
        if kind in events:
            if events[kind].get(int(fid)) == fields.split(",") and kind == "tcp_read":
                continue  # Two overflow snapshots may overlap.
            if int(fid) in events[kind]:
                raise ValueError(f"Duplicate {kind} {fid}; use one session per file")
            events[kind][int(fid)] = fields.split(",")
    reads = {i: int(v[1]) for i, v in events["tcp_read"].items()}
    if not sent or len(units) != len(sent) or not all(i in sent for i in reads):
        raise ValueError("Expected matching TCP sender and receiver IDs")
    overflow = events["queue_overflow"]
    summary = re.findall(r"Video input queue: .*?overflows=(\d+)", log)
    if summary != [str(len(overflow))]:
        raise ValueError("Missing session summary or overflow events")
    print(prefix, "sent", len(sent), "traced reads", len(reads), "overflows", len(overflow))
    bursts = events["usb_burst"]
    admissions = re.findall(r"usbBurstAdmissions=(\d+)", log)
    if admissions and admissions != [str(len(bursts))]:
        raise ValueError("Incomplete USB admission trace")
    for fid, fields in bursts.items():
        now, age = map(int, fields)
        decoded = events["decoder_in"].get(fid)
        delay = f"{(int(decoded[0])*1000-now)/1e6:.3f} ms" if decoded else "not observed"
        print(f"accepted {fid}: oldest={age/1e6:.3f} ms, decision to decoder={delay}")
    for fid, fields in overflow.items():
        now, depth, first, last, age = map(int, fields)
        print(f"overflow {fid}: depth={depth} pending={first}..{last} oldest={age/1e6:.3f} ms")
        print("id  send_gap  read_gap  read_duration  read_to_queue  queue_to_decoder")
        for i in range(max(2, first - 2), fid + 1):
            if i not in reads or i-1 not in reads:
                raise ValueError("Incomplete TCP burst trace")
            values = [(sent[i] - sent[i-1]) * 1000 / hz, (reads[i] - reads[i-1]) / 1e6,
                      (reads[i] - int(events["tcp_read"][i][0])) / 1e6]
            if i in events["decoder_in"]:
                pts, wait = map(int, events["decoder_in"][i][:2])
                values.extend([((pts - wait) * 1000 - reads[i]) / 1e6, wait / 1000])
            elif i in events["queue_in"]:
                values.append((int(events["queue_in"][i][0]) - reads[i]) / 1e6)
            print(i, *(f"{v:.3f}" for v in values))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("prefix", nargs="+")
    parser.add_argument("--frequency", type=int)
    args = parser.parse_args()
    for path in args.prefix:
        inspect(path, args.frequency)
