"""Convert native nanosecond probe CSV into the older HTML viewer format."""
import argparse,csv,math
from pathlib import Path
def convert(src,dest):
    rows=[];start=0;prev=-1
    with src.open(newline="",encoding="utf-8") as f:
        reader=csv.reader(f)
        if next(reader,None)!=["t_ns","x_uT","y_uT","z_uT","accuracy"]:
            raise ValueError("expected a probe CSV with t_ns, axes and accuracy")
        for row in reader:
            n,x,y,z,quality=row;t=int(n)
            if int(quality) not in [1,2,3]:raise ValueError("do not drop unreliable or unknown sensor status")
            if (t<=prev or len(rows)>=8192 or
                not all(math.isfinite(float(v)) and abs(float(v))<=1e6 for v in (x,y,z))):
                raise ValueError("invalid input value, timestamp, or oversized capture")
            if not rows:start=t
            prev=t;rows.append([f"{(t-start)*1e-9:.9f}",x,y,z])
    if len(rows)<5 or prev-start>=60_000_000_000:raise ValueError("use a single short visit")
    with dest.open("x",newline="",encoding="utf-8") as f:
        writer=csv.writer(f);writer.writerow(["time_s","x_uT","y_uT","z_uT"]);writer.writerows(rows)

if __name__=="__main__":
    a=argparse.ArgumentParser(description=__doc__)
    a.add_argument("source",type=Path);a.add_argument("destination",type=Path)
    args=a.parse_args();convert(args.source,args.destination)
