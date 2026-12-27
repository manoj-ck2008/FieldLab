#!/usr/bin/env python3
"""Extended blocked reconstruction evaluator (P09.06).
Compares median, nearest, inverse-square, and native kriging across:
- single cells
- aligned 2x2 blocks
- offset 2x2 blocks
- horizontal strips
- vertical strips
Reports paired metrics on kriging-supported targets AND per-method own coverage.
"""
import argparse, csv, io, json, math, statistics, subprocess, tempfile
from pathlib import Path

def read_grid(path):
    points = {}
    with path.open(encoding="utf-8", newline="") as stream:
        reader = csv.DictReader(stream)
        if reader.fieldnames != ["x", "y", "value"]:
            raise ValueError("need x,y,value")
        for r in reader:
            p = (int(r["x"]), int(r["y"]))
            v = float(r["value"])
            if None in r or p in points or min(p) < 0 or max(p) > 8 or not math.isfinite(v):
                raise ValueError("invalid cell")
            points[p] = v
    return points

def infer(exe, anchors):
    with tempfile.TemporaryDirectory() as d:
        p = Path(d) / "map.csv"
        p.write_text("x,y,value\n" + "".join(f"{x},{y},{z:.17g}\n" for (x, y), z in anchors.items()), encoding="utf-8")
        out = subprocess.run([str(exe.resolve()), "map", str(p)], check=True, capture_output=True, text=True).stdout
    return {(int(r["x"]), int(r["y"])): r for r in csv.DictReader(io.StringIO(out))}

def pct(vals, p):
    if not vals:
        return None
    s = sorted(vals)
    pos = p * (len(s) - 1)
    j = int(pos)
    if j + 1 >= len(s):
        return s[j]
    return s[j] + (s[j + 1] - s[j]) * (pos - j)

def partitions(points, scheme):
    bins = {}
    for x, y in points:
        if scheme == "single":
            key = (x, y)
        elif scheme == "block2_aligned":
            key = (x // 2, y // 2)
        elif scheme == "block2_offset":
            key = ((x + 1) // 2, (y + 1) // 2)
        elif scheme == "strip_row":
            key = ("row", y)
        elif scheme == "strip_col":
            key = ("col", x)
        else:
            raise ValueError(scheme)
        bins.setdefault(key, []).append((x, y))
    return list(bins.values())

def evaluate(exe, points, scheme, spike_threshold=5.0):
    paired = {k: [] for k in ("median", "nearest", "inverse_square", "kriging")}
    all_cov = {k: 0 for k in paired}
    abstentions = 0
    total_queries = 0
    spike_targets = 0
    spike_misses = {k: 0 for k in paired}

    for hidden in partitions(points, scheme):
        train = {p: z for p, z in points.items() if p not in hidden}
        if not train:
            abstentions += len(hidden)
            total_queries += len(hidden)
            continue
        estimates = infer(exe, train)
        train_med = statistics.median(train.values())
        for q in hidden:
            total_queries += 1
            actual = points[q]
            all_cov["median"] += 1
            all_cov["nearest"] += 1
            all_cov["inverse_square"] += 1
            r = estimates[q]
            if r["kind"] != "estimated":
                abstentions += 1
                continue
            all_cov["kriging"] += 1
            nearest = sorted(((q[0] - x) ** 2 + (q[1] - y) ** 2, x, y, z) for (x, y), z in train.items())
            sw = sum(1.0 / d for d, *_ in nearest)
            idw = sum(z / d for d, _, _, z in nearest) / sw
            preds = {
                "median": train_med,
                "nearest": nearest[0][-1],
                "inverse_square": idw,
                "kriging": float(r["value"]),
            }
            is_spike = abs(actual - train_med) > spike_threshold
            if is_spike:
                spike_targets += 1
            for k, v in preds.items():
                err = abs(v - actual)
                paired[k].append(err)
                if is_spike and err > spike_threshold:
                    spike_misses[k] += 1

    return {
        "scheme": scheme,
        "total_cells": total_queries,
        "estimated": len(paired["kriging"]),
        "abstentions": abstentions,
        "coverage_fraction": {k: all_cov[k] / total_queries if total_queries else 0.0 for k in paired},
        "paired_MAE": {k: statistics.mean(v) if v else None for k, v in paired.items()},
        "paired_P95": {k: pct(v, 0.95) for k, v in paired.items()},
        "paired_max": {k: max(v) if v else None for k, v in paired.items()},
        "spike_targets": spike_targets,
        "spike_misses_gt5": spike_misses,
    }

if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("exe", type=Path)
    p.add_argument("grid", type=Path)
    a = p.parse_args()
    pts = read_grid(a.grid)
    schemes = ["single", "block2_aligned", "block2_offset", "strip_row", "strip_col"]
    print(json.dumps({"input": a.grid.name, "runs": [evaluate(a.exe, pts, s) for s in schemes]}, indent=2))
