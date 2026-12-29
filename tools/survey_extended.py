#!/usr/bin/env python3
"""Extended blocked reconstruction evaluator (W13 / P09.06).
Compares training median, nearest, inverse-square, and native kriging across:
- single cells
- aligned 2x2 blocks
- offset 2x2 blocks
- horizontal row strips
- vertical column strips
- contiguous time spans (uses time_idx/t/epoch column if present, else row-major order proxy)
- entire modality dropout (empty training set; verifies complete abstention and null metrics)

Reports both paired matched-target metrics on kriging-supported targets AND per-method
achieved coverage, abstention counts/rates, own-coverage errors, spike misses, and an
uncalibrated uncertainty summary. Zero denominators always serialize as null (unavailable),
never 0 or NaN.
"""
import argparse, csv, io, json, math, statistics, subprocess, tempfile
from pathlib import Path

METHODS = ("median", "nearest", "inverse_square", "kriging")


def read_grid(path):
    points = {}
    meta = {}
    has_time = False
    with path.open(encoding="utf-8", newline="") as stream:
        reader = csv.DictReader(stream)
        fields = reader.fieldnames or []
        if fields[:3] != ["x", "y", "value"]:
            raise ValueError("need x,y,value[,time_idx]")
        has_time = "time_idx" in fields
        for order_idx, r in enumerate(reader):
            p = (int(r["x"]), int(r["y"]))
            v = float(r["value"])
            if None in r or p in points or min(p) < 0 or max(p) > 8 or not math.isfinite(v):
                raise ValueError("invalid cell")
            points[p] = v
            meta[p] = int(r["time_idx"]) if has_time else order_idx
    return points, meta, has_time


def infer(exe, anchors):
    with tempfile.TemporaryDirectory() as d:
        p = Path(d) / "map.csv"
        p.write_text(
            "x,y,value\n" + "".join(f"{x},{y},{z:.17g}\n" for (x, y), z in anchors.items()),
            encoding="utf-8",
        )
        out = subprocess.run(
            [str(exe.resolve()), "map", str(p)],
            check=True,
            capture_output=True,
            text=True,
        ).stdout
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


def rmse(vals):
    if not vals:
        return None
    return math.sqrt(sum(v * v for v in vals) / len(vals))


def safe_mean(vals):
    return statistics.mean(vals) if vals else None


def safe_max(vals):
    return max(vals) if vals else None


def safe_rate(num, den):
    return (num / den) if den else None


def partitions(points, meta, scheme, time_span_size=12):
    if scheme == "modality_dropout":
        return [list(points.keys())]
    bins = {}
    if scheme == "time_span":
        ordered = sorted(points.keys(), key=lambda p: (meta[p], p[1], p[0]))
        for idx, cell in enumerate(ordered):
            bins.setdefault(idx // time_span_size, []).append(cell)
        return list(bins.values())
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


def evaluate(exe, points, meta, has_time, scheme, room="synthetic", day="synthetic", spike_threshold=5.0):
    paired = {k: [] for k in METHODS}
    own_errors = {k: [] for k in METHODS}
    own_cov = {k: 0 for k in METHODS}
    own_abstain = {k: 0 for k in METHODS}
    support_counts = []
    total_queries = 0
    spike_targets = 0
    spike_misses = {k: 0 for k in METHODS}
    z_scores = []
    model_sds = []
    within_1sd = 0
    within_2sd = 0

    for hidden in partitions(points, meta, scheme):
        # Strictly remove all held-out targets and any derived features before fitting.
        train = {p: z for p, z in points.items() if p not in hidden}
        support_counts.append(len(train))
        if not train:
            for _ in hidden:
                total_queries += 1
                for k in METHODS:
                    own_abstain[k] += 1
            continue

        estimates = infer(exe, train)
        train_med = statistics.median(train.values())
        for q in hidden:
            total_queries += 1
            actual = points[q]
            nearest = sorted(
                ((q[0] - x) ** 2 + (q[1] - y) ** 2, x, y, z)
                for (x, y), z in train.items()
            )
            sw = sum(1.0 / d for d, *_ in nearest if d > 0)
            idw = sum(z / d for d, _, _, z in nearest if d > 0) / sw
            base_preds = {
                "median": train_med,
                "nearest": nearest[0][-1],
                "inverse_square": idw,
            }
            for k, v in base_preds.items():
                own_cov[k] += 1
                own_errors[k].append(abs(v - actual))

            r = estimates[q]
            if r["kind"] != "estimated":
                own_abstain["kriging"] += 1
                continue

            krig_val = float(r["value"])
            krig_sd = float(r["model_sd"]) if r["model_sd"] != "" else None
            if not math.isfinite(krig_val):
                own_abstain["kriging"] += 1
                continue

            own_cov["kriging"] += 1
            own_errors["kriging"].append(abs(krig_val - actual))
            preds = dict(base_preds, kriging=krig_val)
            is_spike = abs(actual - train_med) > spike_threshold
            if is_spike:
                spike_targets += 1
            for k, v in preds.items():
                err = abs(v - actual)
                paired[k].append(err)
                if is_spike and err > spike_threshold:
                    spike_misses[k] += 1

            if krig_sd is not None and math.isfinite(krig_sd) and krig_sd > 0.0:
                abs_z = abs(krig_val - actual) / krig_sd
                z_scores.append(abs_z)
                model_sds.append(krig_sd)
                if abs_z <= 1.0:
                    within_1sd += 1
                if abs_z <= 2.0:
                    within_2sd += 1

    est_n = len(paired["kriging"])
    z_n = len(z_scores)
    return {
        "room": room,
        "day": day,
        "scheme": scheme,
        "mask": scheme,
        "time_basis": (
            ("explicit_time_idx" if has_time else "row_major_order_proxy_no_timestamps")
            if scheme == "time_span"
            else None
        ),
        "sample_count": total_queries,
        "total_cells": total_queries,
        "support_summary": {
            "folds": len(support_counts),
            "min_train": min(support_counts) if support_counts else None,
            "max_train": max(support_counts) if support_counts else None,
            "mean_train": safe_mean(support_counts),
        },
        "estimated": est_n,
        "abstentions": own_abstain["kriging"],
        "own_estimated": own_cov,
        "own_abstentions": own_abstain,
        "abstention_rate": {k: safe_rate(own_abstain[k], total_queries) for k in METHODS},
        "coverage_fraction": {k: safe_rate(own_cov[k], total_queries) for k in METHODS},
        "own_MAE": {k: safe_mean(own_errors[k]) for k in METHODS},
        "own_P95": {k: pct(own_errors[k], 0.95) for k in METHODS},
        "own_max": {k: safe_max(own_errors[k]) for k in METHODS},
        "paired_MAE": {k: safe_mean(paired[k]) for k in METHODS},
        "paired_RMSE": {k: rmse(paired[k]) for k in METHODS},
        "paired_P95": {k: pct(paired[k], 0.95) for k in METHODS},
        "paired_max": {k: safe_max(paired[k]) for k in METHODS},
        "spike_targets": spike_targets,
        "spike_misses_gt5": {k: (spike_misses[k] if est_n > 0 else None) for k in METHODS},
        "spike_miss_rate": {
            k: safe_rate(spike_misses[k], spike_targets) for k in METHODS
        },
        "uncertainty_calibration": {
            "status": "uncalibrated_relative_diagnostic",
            "count": z_n,
            "mean_model_sd": safe_mean(model_sds),
            "coverage_1sd": safe_rate(within_1sd, z_n),
            "coverage_2sd": safe_rate(within_2sd, z_n),
            "mean_abs_z": safe_mean(z_scores),
            "max_abs_z": safe_max(z_scores),
        },
    }


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("exe", type=Path)
    p.add_argument("grid", type=Path)
    p.add_argument("--room", default="synthetic")
    p.add_argument("--day", default="synthetic")
    p.add_argument("--output", type=Path, default=None)
    a = p.parse_args()
    pts, meta, has_time = read_grid(a.grid)
    schemes = [
        "single",
        "block2_aligned",
        "block2_offset",
        "strip_row",
        "strip_col",
        "time_span",
        "modality_dropout",
    ]
    payload = {
        "input": a.grid.name,
        "room": a.room,
        "day": a.day,
        "runs": [evaluate(a.exe, pts, meta, has_time, s, a.room, a.day) for s in schemes],
    }
    text = json.dumps(payload, indent=2)
    if a.output is not None:
        a.output.parent.mkdir(parents=True, exist_ok=True)
        a.output.write_text(text + "\n", encoding="utf-8")
    else:
        print(text)
