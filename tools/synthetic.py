"""Generate labelled software fixtures only. No measurements or learned weights."""
from pathlib import Path
from math import pi,sin,cos
out=Path(__file__).resolve().parents[1]/"samples"
out.mkdir(exist_ok=True)
for name,hz in [("tone50",50),("alias150",150)]:
    with (out/f"synthetic-{name}.csv").open("w",encoding='utf8') as f:
        print("t_ns,x_uT,y_uT,z_uT,accuracy",file=f)
        for i in range(2000):
            t=i/200;a=2*pi*hz*t
            print(f"{i*5000000},{33+cos(a):.8f},{12+sin(a):.8f},{5+t*.002:.8f},3",file=f)
for name in ("smooth","spike"):
    with (out/f"synthetic-{name}.csv").open("w",encoding='utf8') as f:
        print("x,y,value",file=f)
        for y in range(9):
            for x in range(9):
                v=38+3*sin(.6*x)+.8*cos(.73*y)+.015*x*y
                if name=="spike" and (x,y)==(4,4):v+=25
                print(f"{x},{y},{v:.8f}",file=f)
