"""Run from experiments/primitives. Each scenario rotates all five implementations."""
import csv
import json
from itertools import product
from math import isclose, isfinite
from pathlib import Path
from statistics import median, mean
import subprocess
import sys

names = ['My', 'Hybrid', 'Striped', 'Linked', 'Segment']
cases = [('acquire',1), ('acquire',8), ('rejected',1), ('rejected',8), ('live32',8),
         ('afterPeak',1), ('rotating',8), ('chain',1), ('fanOut',1), ('masks',1)]
columns = ['operation','threads','implementation','round','iteration','ops_sec','bytes_op']
data = Path('results.csv')
folder = Path('build/forks')


def measure():
    runtime = subprocess.check_output(['sh','../../gradlew','--no-daemon','--no-watch-fs',
        '-Pkotlin.compiler.execution.strategy=in-process','-q','runtime'],text=True)
    java, cp = runtime.strip().splitlines()[-2:]
    folder.mkdir(exist_ok=True,parents=True)
    for r in range(5):
        for i,(op,t) in enumerate(cases):
            for j in range(5):
                name = names[(i+r+j)%5]
                label = f'{op}-{t}-{name}-{r+1}'
                print(label,flush=True)
                output = folder / (label+'.json')
                target = 'bench.PrimitiveBenchmark.'+op
                with output.with_suffix('.log').open('w') as log:
                    subprocess.run([java,'-cp',cp,'org.openjdk.jmh.Main',target+'$','-p','implementation='+name,
                                    '-t',str(t),'-foe','true','-prof','gc','-rf','json','-rff',output],
                                   check=True,stdout=log,stderr=subprocess.STDOUT)
                row, = json.loads(output.read_text())
                expected = dict(benchmark=target,threads=t,forks=1,params={'implementation':name},
                                warmupIterations=3,measurementIterations=5,mode='thrpt',
                                warmupTime='300 ms',measurementTime='300 ms',jmhVersion='1.37')
                if any(row[k]!=v for k,v in expected.items()):
                    raise ValueError(label)
                metrics = []
                for metric,unit in [(row['primaryMetric'],'ops/s'),(row['secondaryMetrics']['gc.alloc.rate.norm'],'B/op')]:
                    values, = metric['rawData']
                    if len(values)!=5 or metric['scoreUnit']!=unit or not isclose(mean(values),metric['score']):
                        raise ValueError((label,unit))
                    metrics.append(values)
                for n,(rate,size) in enumerate(zip(*metrics),1):
                    yield op,t,name,r+1,n,rate,size


def report(rows):
    missing = set(product(cases,names,range(1,6),range(1,6)))
    runs = {}
    for op,t,name,r,n,rate,size in rows:
        key = ((op,int(t)),name,int(r),int(n))
        missing.remove(key)
        pair = float(rate),float(size)
        if not all(isfinite(x) and x>=0 for x in pair) or not pair[0]:
            raise ValueError(key)
        runs.setdefault(key[:3],[]).append(pair)
    if missing:
        raise ValueError(f'Missing {len(missing)} samples')
    for idx,metric in enumerate(['Million operations/s','Bytes/op']):
        print(metric)
        print(f'{"case":17s}'+''.join(f'{name:>12}' for name in names))
        for case in cases:
            values = [median(mean(x[idx] for x in runs[case,name,r]) for r in range(1,6)) for name in names]
            print(f'{case[0]+"-"+str(case[1]):17s}'+''.join(f'{x/(1e6 if idx==0 else 1):12.3f}' for x in values))


if __name__ == '__main__':
    if sys.argv[1:] == ['--verify']:
        with data.open() as f:
            reader = csv.reader(f)
            if next(reader)!=columns: raise ValueError('CSV columns')
            report(list(reader))
    elif not sys.argv[1:]:
        rows = list(measure())
        report(rows)
        with data.open('w') as f:
            writer = csv.writer(f,lineterminator='\n')
            writer.writerow(columns)
            writer.writerows(rows)
    else:
        sys.exit('Usage: python3 benchmark.py [--verify]')
