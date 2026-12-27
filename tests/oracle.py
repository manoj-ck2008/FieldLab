"""Independent FP64 references. Run with python3 tests/oracle.py build/replay."""
from pathlib import Path
from tempfile import TemporaryDirectory
import sys,subprocess,io,csv,json
import numpy as np

exe=Path(sys.argv[1]).resolve()
rng=np.random.default_rng(683075)
def invoke(mode, data, valid=True):
    with TemporaryDirectory() as d:
        p=Path(d)/'input.csv'
        p.write_text(data, encoding="utf-8")
        r=subprocess.run([str(exe),mode,str(p)],capture_output=True,text=True)
        if (r.returncode==0)!=valid: raise ValueError((r.returncode,r.stderr,data[:140]))
        return r.stdout
def check(b, msg):
    if not b: raise AssertionError(msg)

def oracle(t, v):
    t=(t-t[0])/1e9
    out=[]
    for start in range(0,10,2):
        sel=(t>=start)&(t<start+2)
        u=t[sel]-start
        X=np.stack([np.ones_like(u),u,np.cos(100*np.pi*u),np.sin(100*np.pi*u)],axis=1)
        beta=np.linalg.lstsq(X,v[sel],rcond=None)[0]
        out.append(np.sqrt(np.sum(beta[2:]**2)/2))
    return np.median(out)

mag_header='t_ns,x_uT,y_uT,z_uT,accuracy\n'
mag_errors=[];norm_errors=[]
for fs in [181,197,200,211,400]:
    for noise in [0,.001,.03]:
        for jitter in [0,0.006]:
            count=fs*10
            t=np.arange(count,dtype=float)/fs
            jittered=rng.uniform(-jitter,jitter,count)/fs
            jittered[::fs]=0
            jittered[-1]=0
            t=np.rint((t+jittered)*1e9).astype(np.int64)
            # Move the final time slightly beyond the full-block boundary tolerance.
            t[-1]+=50_000
            phase=rng.normal(size=(1,3))
            val=[29.,-10.,33.]+np.sqrt(2)*np.sin(t[:,None]*1e-9*100*np.pi+phase)*[.03,.65,1.1]
            val+=t[:,None]*1e-9*np.array([.003,.0001,.03])
            v=(val+rng.normal(size=val.shape)*noise).astype('float32').astype(float)
            data=mag_header+''.join(f'{n+95_000_000_000_000},{x:.9g},{y:.9g},{z:.9g},3\n' for n,(x,y,z) in zip(t,v))
            result=json.loads(invoke('mag',data))
            check(result['gate']=='exploratory' and result['blocks']==5,(fs,result))
            mag_errors.append(abs(result['fit50_uT']-oracle(t,v)))
            norm_errors.append(abs(result['total_uT']-np.median(np.linalg.norm(v,axis=1))))
check(max(mag_errors)<1e-9,mag_errors)
check(max(norm_errors)<1e-10,norm_errors)
header='x,y,value\n'
def cov(x,y):
    d=np.linalg.norm(x[:,None,:]-y[None,:,:],axis=2)*np.sqrt(3)/1.5
    return (1+d)*np.exp(-d)
errors=[];sds=[];checked=0
for width in [3,5,7,9]:
    pos=np.array([(x,y) for y in range(width) for x in range(width)])
    test=(pos[:,0]%2==1)&(pos[:,1]%2==1)
    pts=pos[~test];q=pos[test]
    z=rng.normal(size=len(pts))+35
    data=header+''.join(f'{x},{y},{v!r}\n' for (x,y),v in zip(pts,z.tolist()))
    rows={(int(r['x']),int(r['y'])):r for r in csv.DictReader(io.StringIO(invoke('map',data)))}
    # Compare against the augmented ordinary-kriging linear system, not C++ factorisation.
    K=cov(pts,pts)+.01*np.eye(len(pts));k=cov(pts,q)
    c=np.ones((len(pts),1));G=np.block([[K,c],[c.T,np.zeros((1,1))]])
    rhs=np.vstack([k,np.ones((1,len(q)))])
    sol=np.linalg.solve(G,rhs);pred=z@sol[:-1];sd=np.sqrt(1-(rhs*sol).sum(axis=0))
    for point,mu,std in zip(q,pred,sd):
        r=rows[tuple(point)];check(r['kind']=='estimated',r)
        errors.append(abs(mu-float(r['value'])));sds.append(abs(std-float(r['model_sd'])))
    for point,value in zip(pts,z):
        r=rows[tuple(point)];check(r['kind']=='observed' and float(r['value'])==value and r['model_sd']=='',r);checked+=1
    for point,r in rows.items():
        if max(point)>=width:check(r['kind']=='unavailable' and r['value']=='',r)
check(max(errors+sds)<1e-9,errors)
for invalid in [header,header+'2,2,5\n2,2,10\n',header+'5,-1,9\n',header+'3,4,nan\n',header+'1 2,  ,3\n']:
    invoke('map',invalid,False)
for invalid in [mag_header,mag_header+'abcd,1,1,1,1\n',mag_header+'-1,1,1,1,3\n'*10]:
    invoke('mag',invalid,False)
print(json.dumps(dict(seed=683075,magnetic_runs=len(mag_errors),max_fit_error_uT=float(max(mag_errors)),max_norm_error_uT=float(max(norm_errors)),observed_values_preserved=checked,estimated_cells=len(errors),max_kriging_mean_error=float(max(errors)),max_model_sd_error=float(max(sds)),malformed_files_rejected=8,numpy=np.__version__),indent=2))
