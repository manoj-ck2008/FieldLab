#!/usr/bin/env python3
"""Independent P04 boundary, precedence, large-origin and alias checks for core/fieldlab.hpp."""
import json, math, subprocess, sys, tempfile
from pathlib import Path
import numpy as np

exe = Path(sys.argv[1]).resolve()
HEADER = "t_ns,x_uT,y_uT,z_uT,accuracy\n"

def run_csv(rows):
    with tempfile.TemporaryDirectory() as d:
        p = Path(d) / "in.csv"
        p.write_text(HEADER + "\n".join(rows) + "\n", encoding="utf-8")
        r = subprocess.run([str(exe), "mag", str(p)], capture_output=True, text=True)
        return r.returncode, r.stdout.strip(), r.stderr.strip()

def tone(fs=200, secs=8, f=50.0, offset_ns=0, acc=3):
    n = int(round(fs * secs))
    rows = []
    for i in range(n):
        t = i / fs
        a = 2.0 * math.pi * f * t
        ns = offset_ns + int(round(t * 1e9))
        rows.append((ns, 25.0 + math.cos(a), -13.0 + math.sin(a), 5.0 + 0.001 * t, acc))
    return rows

def fmt(tuples):
    return [f"{ns},{x:.9g},{y:.9g},{z:.9g},{acc}" for ns, x, y, z, acc in tuples]

checks = 0
def check(cond, msg):
    global checks
    if not cond:
        raise AssertionError(msg)
    checks += 1

# 1. Exact rate boundary: 180 Hz passes, 179.5 Hz fails slow.
rc, out, _ = run_csv(fmt(tone(fs=180, secs=8)))
check(rc == 0 and json.loads(out)["gate"] == "exploratory", f"180Hz failed: {out}")
rc, out, _ = run_csv(fmt(tone(fs=179.5, secs=8)))
check(rc == 0 and json.loads(out)["gate"] == "slow" and json.loads(out)["fit50_uT"] is None, f"179.5Hz: {out}")

# 2. Accuracy 0 beats slow/gap/irregular/repeats/too_short (precedence).
combo = tone(fs=100, secs=4, acc=3)
combo[5] = (combo[5][0], combo[5][1], combo[5][2], combo[5][3], 0)
rc, out, _ = run_csv(fmt(combo))
check(rc == 0 and json.loads(out)["gate"] == "unreliable", f"precedence unreliable: {out}")

# 3. Unknown accuracy (-1) is allowed and does NOT trigger unreliable.
rc, out, _ = run_csv(fmt(tone(fs=200, secs=8, acc=-1)))
check(rc == 0 and json.loads(out)["gate"] == "exploratory", f"acc=-1: {out}")

# 4. Large time origin (~1e15 ns, >11 days uptime) preserves fit precision.
big_origin = 950_000_000_000_000
base_small = json.loads(run_csv(fmt(tone(fs=200, secs=8, offset_ns=0)))[1])
base_big = json.loads(run_csv(fmt(tone(fs=200, secs=8, offset_ns=big_origin)))[1])
check(abs(base_small["fit50_uT"] - base_big["fit50_uT"]) < 1e-12, f"large origin drift: {base_small} vs {base_big}")

# 5. Gap boundary: drop one sample (2.0x dt > 1.6) -> gap; keep all -> ok.
gapped = tone(fs=200, secs=8)
del gapped[300]
rc, out, _ = run_csv(fmt(gapped))
check(rc == 0 and json.loads(out)["gate"] == "gap", f"gap: {out}")

# 6. Irregular jitter boundary (no single gap > 1.6, P99 > 0.1000001).
jit = tone(fs=200, secs=8)
for i in range(1, len(jit), 10):
    jit[i] = (jit[i][0] + 750_000, jit[i][1], jit[i][2], jit[i][3], jit[i][4])
rc, out, _ = run_csv(fmt(jit))
check(rc == 0 and json.loads(out)["gate"] == "irregular", f"irregular: {out}")

# 7. Repeats boundary: >10% identical consecutive triples -> repeats; genuine zero preserved!
zeros = [(i * 5_000_000, 0.0, 0.0, 0.0, 3) for i in range(1600)]
rc, out, _ = run_csv(fmt(zeros))
j = json.loads(out)
check(rc == 0 and j["gate"] == "repeats" and j["total_uT"] == 0.0 and j["fit50_uT"] is None, f"zeros: {j}")

# 8. Short window (<6s) -> too_short.
rc, out, _ = run_csv(fmt(tone(fs=200, secs=5.9)))
check(rc == 0 and json.loads(out)["gate"] == "too_short", f"short: {out}")

# 9. Exact 50 Hz vs 150 Hz alias collision at 200 Hz.
t50 = json.loads(run_csv(fmt(tone(fs=200, secs=10, f=50.0)))[1])
t150 = json.loads(run_csv(fmt(tone(fs=200, secs=10, f=150.0)))[1])
check(abs(t50["fit50_uT"] - 1.0) < 1e-5 and abs(t150["fit50_uT"] - 1.0) < 1e-5, f"alias: {t50} {t150}")

# 10. Genuine zero-amplitude 50 Hz fit with non-repeating DC drift (distinct samples!).
dc = [(i * 5_000_000, 20.0 + i * 1e-4, 10.0, 5.0, 3) for i in range(1600)]
jdc = json.loads(run_csv(fmt(dc))[1])
check(jdc["gate"] == "exploratory" and jdc["fit50_uT"] < 1e-4, f"dc linear fit: {jdc}")

# 11. tools/convert.py safety checks: refuse acc=0, acc=-1, and existing destination!
with tempfile.TemporaryDirectory() as d:
    src_bad = Path(d) / "bad.csv"
    src_bad.write_text(HEADER + "\n".join(fmt(tone(fs=200, secs=8, acc=0))) + "\n")
    dst = Path(d) / "out.csv"
    r1 = subprocess.run([sys.executable, "tools/convert.py", str(src_bad), str(dst)], capture_output=True)
    check(r1.returncode != 0, "convert.py must reject accuracy 0")
    src_unk = Path(d) / "unk.csv"
    src_unk.write_text(HEADER + "\n".join(fmt(tone(fs=200, secs=8, acc=-1))) + "\n")
    r2 = subprocess.run([sys.executable, "tools/convert.py", str(src_unk), str(dst)], capture_output=True)
    check(r2.returncode != 0, "convert.py must reject accuracy -1")
    dst.write_text("existing")
    r3 = subprocess.run([sys.executable, "tools/convert.py", "samples/synthetic-tone50.csv", str(dst)], capture_output=True)
    check(r3.returncode != 0, "convert.py must refuse overwrite")

print(f"{checks} P04 boundary, precedence, alias and converter checks passed")
