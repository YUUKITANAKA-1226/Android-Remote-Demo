"""Match TCP-only audio gaps to completed host writes by ordinal, checking sizes."""
import argparse
import re
from pathlib import Path


def inspect(prefix, hz):
    pc, log = [Path(prefix + ext).read_text(encoding="utf8") for ext in (".pc", ".log")]
    packets = [tuple(map(int, row)) for row in
               re.findall(r"^aud,(\d+),(\d+),(\d+),(\d+),(\d+),(\d+)", pc, re.M)]
    gaps = [tuple(map(int, row)) for row in
            re.findall(r"(\d+),audio_gap,(\d+),(\d+),(\d+)", log)]
    xruns = [tuple(map(int, row)) for row in
             re.findall(r"(\d+),audio_xrun,(\d+),(\d+),(\d+)", log)]
    total, = map(int, re.findall(r"Audio stopped: .*?underruns=(\d+)", log))
    if len(packets) < 2 or hz <= 0 or not (gaps or "quick=" in log):
        raise ValueError("Missing TCP write trace, diagnostic session or QPC frequency")
    if any(a[0] >= b[0] for a,b in zip(packets,packets[1:])):
        raise ValueError("Multiple sessions or nonmonotonic capture IDs")
    if any(i < 2 or i > len(packets) or packets[i-1][-1] != size for _,_,i,size in gaps):
        raise ValueError("TCP packet ordering or length mismatch")
    print(prefix, "writes",len(packets),"skipped",packets[-1][0]-len(packets),
          "gaps",len(gaps),"underruns",total,"observed",sum(x[1] for x in xruns))
    for label, index in (("capture",1),("enqueue",2),("write start",3),("write end",4)):
        dt = [(b[index]-a[index])*1000/hz for a,b in zip(packets,packets[1:])]
        at_gap = [dt[i-2] for _,_,i,_ in gaps]
        print(label, "max",round(max(dt),3),"ms; >=20ms",sum(t>=20 for t in dt),
              "at RX gaps",sum(t>=20 for t in at_gap),"max",round(max(at_gap),3) if gaps else "-")
    print("max queue / write ms",*(round(max(p[j+1]-p[j] for p in packets)*1000/hz,3) for j in (2,3)))
    print("max RX gap ms",round(max(d for _,d,_,_ in gaps)/1e6,3) if gaps else "<20",
          ">=35ms",sum(d>=35_000_000 for _,d,_,_ in gaps),
          "xrun observations after gap",sum(any(0<=t-g[0]<=10_000_000 for g in gaps) for t,*_ in xruns),
          "of",len(xruns))
    ping = [int(t) for t in re.findall(r"pingMs=(\d+)", log)]
    stats = [(int(t),int(u)) for t,u in re.findall(r"statsNs=(\d+),(\d+)", log)]
    reads = [(int(t),int(u),int(k)) for t,u,k in re.findall(r"readNs=(\d+),(\d+),(\d+)", log)]
    if ping:
        print("gaps ending within 120 ms after ping",
              sum(any(0 <= t/1e6-p <= 120 for p in ping) for t,*_ in gaps), "pings", len(ping))
    if stats:
        print("stats max ms", round(max(u-t for t,u in stats)/1e6,3),
              "gaps with read >15ms", sum(any(t-d <= u <= t for _,u,_ in reads) for t,d,*_ in gaps))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--frequency", type=int, required=True)
    parser.add_argument("prefix", nargs="+")
    args = parser.parse_args()
    for name in args.prefix:
        inspect(name, args.frequency)
