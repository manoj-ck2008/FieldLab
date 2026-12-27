"""Record five runs. Resolve every operation using the median of the five per-run quantiles."""
import csv,io,json,platform,subprocess,sys
from pathlib import Path
from statistics import median
exe=Path(sys.argv[1]).resolve()
records={};sizes=''
for idx in range(5):
    proc=subprocess.run([str(exe)],text=True,capture_output=True,check=True)
    sizes=proc.stderr.strip()
    for row in csv.DictReader(io.StringIO(proc.stdout)):
        entry=records.setdefault(row["operation"],dict(batch=int(row["batch"]),runs=[]))
        entry["runs"].append([float(row[n]) for n in ["median_ns_per_op","p95_ns_per_op","p99_ns_per_op"]])
for v in records.values():v['median_across_runs']=[median(t) for t in zip(*v['runs'])]
print(json.dumps(dict(host_platform=platform.machine(),sizes=sizes,units="ns per operation, quantiles of 301 batch averages per run",columns=["p50","p95","p99"],benchmarks=records),indent=2))
