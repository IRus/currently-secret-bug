"""Export the eight-way benchmark or verify all published benchmark data."""
import argparse
import csv
from itertools import product
import json
from math import isclose, isfinite
from pathlib import Path
from statistics import mean
import subprocess
import sys

implementations = ("MY", "GRAPH", "LAZY", "VERTEX", "HYBRID", "STRIPED", "LINKED", "SEGMENT")
times = ("afterPeak", "backlog", "fanOut", "uncontended", "rejected", "shared", "distinct", "masks")
registration = [f"{op}-{t}" for op, t in product(("compatible", "conflict"), (1, 4, 8))]
parallel = ["independent-8", "rejected-8", "rotating-8"]
cases = [*registration, "try-owners", *parallel, *times]
columns = ["scenario", "implementation", "threads", "fork", "iteration", "unit", "value",
           "error", "bytes_op", "alloc_error"]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--verify", action="store_true", help="Check the published data without rebuilding")
args = parser.parse_args()


def require(condition, detail):
    if not condition:
        raise ValueError(f"Inconsistent benchmark data: {detail}")


def measurements():
    for source in ["registration-1", "registration-4", "registration-8", "try-owners", "parallel", "operations"]:
        for run in json.loads(Path(f"build/battle/{source}.json").read_text()):
            name = run["benchmark"].split(".")[-1]
            impl = run["params"]["implementation"]
            threads = run["threads"]
            key = name
            if source == "parallel":
                key = f"{name}-{threads}"
                require(key in parallel and run["params"]["tryOwners"] == "true", name)
            elif name in ("compatible", "conflict"):
                is_try = run["params"]["tryOwners"] == "true"
                require(is_try == (source == "try-owners"), source)
                require(not is_try or name == "compatible", name)
                key = "try-owners" if is_try else f"{name}-{threads}"
            metrics = [run["primaryMetric"], run["secondaryMetrics"]["gc.alloc.rate.norm"]]
            require(run["forks"] == 2 and run["measurementIterations"] == 4, key)
            require(run["warmupIterations"] == 2 and run["measurementTime"] == run["warmupTime"] == "500 ms", key)
            require(run["jdkVersion"] == "17.0.9" and run["jmhVersion"] == "1.37", key)
            require(metrics[1]["scoreUnit"] == "B/op", key)
            for metric in metrics:
                raw = metric["rawData"]
                require(len(raw) == 2 and all(len(f) == 4 for f in raw), key)
                require(isclose(mean(v for f in raw for v in f), metric["score"]), key)
            for fork, iteration in product(range(2), range(4)):
                values = [value for m in metrics for value in (m["rawData"][fork][iteration], m["scoreError"])]
                yield [key, impl, threads, fork + 1, iteration + 1, metrics[0]["scoreUnit"], *values]


def verify_jmh(rows):
    expected = set(product(cases, implementations, (1, 2), range(1, 5)))
    errors = {}
    for case, impl, threads, fork, iteration, unit, *metrics in rows:
        key = case, impl, int(fork), int(iteration)
        require(key in expected, key)
        expected.remove(key)
        count = 1 if case in times else 8 if case == "try-owners" else int(case[-1])
        require(int(threads) == count and unit == ("ns/op" if case in times else "ops/s"), key)
        require(len(metrics) == 4 and all(isfinite(float(v)) and float(v) >= 0 for v in metrics), key)
        require(float(metrics[0]) > 0, key)
        errors.setdefault((case, impl), metrics[1::2])
        require(errors[case, impl] == metrics[1::2], key)
    require(not expected, f"missing {len(expected)} JMH measurements")
    print(f"Verified {len(rows)} JMH measurements")


def verify_queue(path):
    subprocess.run([sys.executable, "scripts/queue_matrix.py", "battle", "--verify", path], check=True)


queue = Path("docs/battle.csv")
jmh = Path("docs/jmh.csv")
if args.verify:
    verify_queue(queue)
    for experiment in ("rejection_ab", "stride_bench"):
        subprocess.run([sys.executable, f"scripts/{experiment}.py", "--verify"], check=True)
    subprocess.run([sys.executable, "scripts/stride_bench.py", "--shrink", "--verify"], check=True)
    with jmh.open() as source:
        reader = csv.reader(source)
        require(next(reader) == columns, jmh)
        verify_jmh(list(reader))
else:
    raw = Path("build/queue-battle/battle.csv")
    verify_queue(raw)
    records = list(measurements())
    verify_jmh(records)
    queue.write_bytes(raw.read_bytes())
    with jmh.open("w") as out:
        writer = csv.writer(out, lineterminator="\n")
        writer.writerow(columns)
        writer.writerows(records)
