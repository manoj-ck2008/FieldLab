#!/usr/bin/env python3
"""Blocked reconstruction check for one scalar map. Uses the same native CLI as replay."""
import argparse,csv,io,math,statistics,subprocess,tempfile,json
from pathlib import Path

def read_grid(path):
    points={}
    with path.open(encoding="utf-8",newline="") as stream:
        reader=csv.DictReader(stream)
        if reader.fieldnames!=["x","y","value"]:raise ValueError("need x,y,value")
        for r in reader:
            p=int(r["x"]),int(r["y"]);v=float(r["value"])
            if None in r or p in points or min(p)<0 or max(p)>8 or not math.isfinite(v):
                raise ValueError("invalid value, duplicate cell or non-grid position")
            points[p]=v
    return points

def infer(exe,anchors):
    with tempfile.TemporaryDirectory() as d:
        p=Path(d)/"map.csv"
        p.write_text("x,y,value\n"+"".join(f"{x},{y},{z:.17g}\n" for (x,y),z in anchors.items()),encoding="utf-8")
        out=subprocess.run([str(exe.resolve()),"map",str(p)],check=True,capture_output=True,text=True).stdout
    return {(int(r["x"]),int(r["y"])):r for r in csv.DictReader(io.StringIO(out))}

def evaluate(exe,points,block):
    # Partition by coordinates BEFORE creating the prediction kernel.
    bins={}
    for x,y in points:bins.setdefault((x//block,y//block),[]).append((x,y))
    errors={k:[] for k in ("median","nearest","inverse_square","kriging")}
    refused=0
    for hidden in bins.values():
        train={p:z for p,z in points.items() if p not in hidden}
        if not train:
            refused+=len(hidden);continue
        estimates=infer(exe,train)
        for q in hidden:
            r=estimates[q]
            if r["kind"]!="estimated":
                refused+=1;continue
            actual=points[q]
            nearest=sorted(((q[0]-x)**2+(q[1]-y)**2,x,y,z) for (x,y),z in train.items())
            sw=sum(1/d for d,*_ in nearest)
            baseline=sum(z/d for d,x,y,z in nearest)/sw
            preds=[statistics.median(train.values()),nearest[0][-1],baseline,float(r["value"])]
            for k,v in zip(errors,preds):errors[k].append(abs(v-actual))
    return {"block_width":block,"cells":len(points),"estimated":len(errors["kriging"]),"abstentions":refused,
        "paired_MAE":{k:statistics.mean(v) if v else None for k,v in errors.items()},
        "paired_max_error":{k:max(v) if v else None for k,v in errors.items()}}

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("exe",type=Path);p.add_argument("grid",type=Path)
    a=p.parse_args();pts=read_grid(a.grid)
    if len(pts)<5:raise SystemExit("at least five measured points required")
    print(json.dumps({"input":a.grid.name,"runs":[evaluate(a.exe,pts,b) for b in (1,2)]},indent=2))
