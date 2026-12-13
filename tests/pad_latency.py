"""Match LAN A edges, XInput and displayed frames from a PadFlash session."""
import argparse
import csv
import math
import re
from pathlib import Path
from statistics import median
from frame_pipeline import analyze


def edges(records):
    previous = 0
    for row in records:
        if row[0] != previous:
            yield row
            previous = row[0]


def describe(values):
    return " / ".join(f"{n:.2f}" for n in
                      (median(values), sorted(values)[math.ceil(.95 * len(values))-1], max(values)))


def measure(prefix):
    pc, log, pad = [Path(prefix + ext).read_text(encoding="utf8") for ext in (".pc", ".log", ".pad")]
    hz = int(re.search(r"frequency,(\d+)", pad)[1])
    scale = hz / 1000
    offset = int(re.search(r"offsetNs=(\d+)", log)[1]) / 1e6
    ready = int(re.search(r"connected,\d+,True,(\d+)", pad)[1]) / scale
    if ",False," in pad:
        raise ValueError("XInput disconnected")
    events = [(int(d == "true"), int(t), int(a)/1e6) for d, t, a in
              re.findall(r"key=96 down=(true|false) eventMs=(\d+) appNs=(\d+)", log)]
    polls = list(edges((int(d), int(t)/1e6, int(w)/1e6) for w,t,d in
                       re.findall(r"padWaitNs=(\d+) pollNs=(\d+) a=([01])", log)))
    reports = list(edges((int(d), int(t)/scale, int(u)/scale) for d,t,u in
                         re.findall(r"^pad,([01]),(\d+),(\d+)", pc, re.M)))
    paints = [(int(d),int(t)/scale,int(u)/scale) for d,t,u in
              re.findall(r"edge,\d+,([01]),(\d+),(\d+)", pad)]
    levels = {int(n)+1: int(int(v)>150) for n,v in re.findall(r"\] n:\s*(\d+) .*?mean:\[(\d+)",pc)}
    frames = analyze(prefix, False, hz)
    units = re.findall(r"Video unit: UDP id=(\d+) .*?last=True .*?end=(\d+)", pc)
    by_send = {int(t)/scale:int(i) for i,t in units}
    if not units or len(by_send) != len(units) or list(by_send.values()) != list(range(1,len(units)+1)):
        raise ValueError("Need continuous whole frames")
    visible = list(edges((levels[by_send[f["send"]]], f) for f in frames if "display" in f))
    states = [x[0] for x in events]
    if any([x[0] for x in rows] != states for rows in (polls,reports)):
        raise ValueError("A event, LAN poll or host edge mismatch")
    warm = sum(r[1] < ready for r in reports)
    print("pre-connect edges", warm, "connected edges", len(states)-warm, "XInput", len(paints), "visible", len(visible))
    if not paints or any([x[0] for x in rows] != states[warm:] for rows in (paints,visible)):
        raise ValueError("Unmatched XInput or color edges; do not align by ordinal")
    # PC QPC minus Android elapsed time must lie within the ping round trip.
    sync = {int(t):int(v)/scale for t,v in re.findall(r"^sync,(\d+),(\d+)",pc,re.M)}
    bounds = [(sync[int(t)]-int(t)-int(r)-1, sync[int(t)]-int(t))
              for r,t in re.findall(r"rttMs=(\d+) pingMs=(\d+)",log) if int(t) in sync]
    lo, hi = max(x for x,y in bounds), min(y for x,y in bounds)
    print("clock bounds ms",lo,hi)
    if lo > hi:
        raise ValueError("No constant clock offset fits this session")
    shift = (lo+hi)/2
    rows = []
    for i, ((d,sample,paint),(_,f)) in enumerate(zip(paints,visible),warm):
        _,event,app = events[i]
        _,poll,wait = polls[i]
        _,receive,dispatch = reports[i]
        if not event <= app <= poll or not receive <= sample <= f["send"]:
            raise ValueError(f"Noncausal match at edge {i}")
        rows.append(dict(down=d, frame=by_send[f["send"]], event_app=app-event, wait=wait,
                         app_poll=poll-app, poll_host=receive-shift-offset-poll,
                         dispatch=dispatch-receive, host_xinput=sample-receive, refresh=paint-sample,
                         sample_capture=f["capture"]-sample, capture_send=f["send"]-f["capture"],
                         send_present=f["display"]+shift-f["send"], input_present=f["display"]-f["input"],
                         total=f["display"]-offset-event))
    if len(rows) % 2:
        raise ValueError("Incomplete press/release pair")
    with open(prefix+".edges.csv","w",newline="") as out:
        writer=csv.DictWriter(out,fieldnames=rows[0])
        writer.writeheader()
        writer.writerows(rows)
    for k in list(rows[0])[2:]:
        print(k, *(describe([r[k] for r in rows if r["down"]==d]) for d in (1,0)))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("prefix")
    measure(parser.parse_args().prefix)
