"""Exercise native and viewer CSV compatibility, abstention and one hidden spike."""
import csv,io,json,subprocess,tempfile,sys
from pathlib import Path
def run(*args):
    return subprocess.run(args,check=True,capture_output=True,text=True).stdout
def expect(b):
    if not b:raise AssertionError("scenario check failed")
with tempfile.TemporaryDirectory() as d:
    dst=Path(d)/'viewer.csv'
    run(sys.executable,'tools/convert.py','samples/synthetic-tone50.csv',dst)
    def mag(src):return json.loads(run('build/replay','mag',src))
    a=mag('samples/synthetic-tone50.csv');b=mag('samples/synthetic-alias150.csv')
    expect(a==mag(dst))
    expect(abs(a['fit50_uT']-1)<1e-9 and abs(b['fit50_uT']-1)<1e-9)
    for case in ('smooth','spike'):
        readings=json.loads(run(sys.executable,'tools/survey.py','build/replay','samples/synthetic-'+case+'.csv'))
        expect([r['estimated'] for r in readings['runs']]==[49,36])
        if case=='spike':expect(readings['runs'][0]['paired_max_error']['kriging']>24)
        else:expect(readings['runs'][0]['paired_max_error']['kriging']<.2)
    print('Passed probe-to-viewer roundtrip, alias and blocked survey scenarios.')
