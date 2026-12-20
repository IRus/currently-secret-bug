"""Compare slot spacing or post-peak shrinkage in isolated, counterbalanced JMH forks."""
import argparse
import csv
from hashlib import sha256
from itertools import permutations, product
import json
from math import isclose, isfinite
from pathlib import Path
from statistics import mean
import subprocess

from jmh_runtime import before_shrink, compile_mutex, harness

build = Path("build/stride")
layout = Path("docs/stride_layout.csv")
trim_layout = Path("docs/shrink_layout.csv")
layout_fields = ("stride", "iteration", "array_length", "banks", "allocated_bytes")
columns = ("scenario", "threads", "variant", "round", "iteration", "ops_sec", "bytes_op")
variants = ("1", "4", "8", "16", "32", "MY")
# Each variant occupies each position once and follows every other variant once.
orders = [tuple(variants[(i + shift) % 6] for i in (0, 1, 5, 2, 4, 3)) for shift in range(6)]
cases = [("fresh", t) for t in (8, 1, 2, 4, 16)]
cases += list(product(("drained1024", "live32", "rotating", "mixed", "live1024",
                       "drained32", "drained256", "live256"), (1, 8)))
recheck = [("fresh", 8), ("fresh", 16), ("live32", 8), ("live1024", 8)]
series = [
    (Path("docs/stride.csv"), cases, orders),
    (Path("docs/stride_check.csv"), recheck, list(permutations(("8", "16", "32")))),
]
trim_cases = list(product(("fresh", "drained32", "drained256", "drained1024", "last1024", "live8",
                           "live32", "live1024", "rotating", "mixed"), (1, 8, 16)))
trim_cases += [("burst32", 1), ("burst1024", 1)]
thresholds = ("T2", "T4", "T6", "T7")
threshold_orders = [tuple(thresholds[(i + shift) % 4] for i in (0, 1, 3, 2)) for shift in range(4)]
trim_series = [
    (Path("docs/shrink_threshold.csv"), [("fresh", t) for t in (9, 16, 12)], threshold_orders),
    (Path("docs/shrink.csv"), trim_cases, list(permutations(("32", "TRIM", "MY")))),
]


def read(file, header):
    with file.open() as source:
        reader = csv.reader(source)
        if tuple(next(reader)) != header:
            raise ValueError(f"Unexpected columns in {file}")
        return list(reader)


def write(file, header, rows):
    with file.open("w") as out:
        writer = csv.writer(out, lineterminator="\n")
        writer.writerow(header)
        writer.writerows(rows)


def runtime(shrink=False):
    java, cp = harness()
    paths = {"MY": cp, "TRIM": cp, "T7": cp}
    # Rebuild the historical, non-shrinking version even at the original stride.
    for step in (("32",) if shrink else variants[:-1]):
        paths[step] = compile_mutex(cp, build / before_shrink / step, before_shrink,
                                    ("const val STRIDE = 32", f"const val STRIDE = {step}"))
    if shrink:
        for step in thresholds[:-1]:
            paths[step] = compile_mutex(cp, build / step, change=(
                "const val TRIM_FREE = 7", f"const val TRIM_FREE = {step[1:]}"))
    return java, paths


def verify_layout(rows, steps):
    missing = set(product(steps, range(1, 6)))
    for step, iteration, length, count, allocated in rows:
        key = step, int(iteration)
        if (key not in missing or int(length) != (32 if step == "TRIM" else int(step)) * 8 or int(count) != 4096
                or int(allocated) <= int(count) * int(length) * 4):
            raise ValueError(f"Bad bank allocation sample {key}")
        missing.remove(key)
    if missing:
        raise ValueError(f"Missing bank allocation samples: {missing}")
    print(f"Verified {len(rows)} bank allocation measurements")


def measure_layout(java, paths, output, steps):
    rows = []
    for step in steps:
        cmd = [java, "-Xms512m", "-Xmx512m", "-cp", paths[step], "scripts/BankBytes.java"]
        samples = subprocess.check_output(cmd, text=True).splitlines()
        for i, sample in enumerate(csv.reader(samples), 1):
            rows.append((step, i, *sample))
    verify_layout(rows, steps)
    write(output, layout_header(output), rows)


def layout_header(file):
    return ("variant", *layout_fields[1:]) if file == trim_layout else layout_fields


def workload(case):
    if case.startswith("burst"):
        return case, 0, "LIVE"
    if case in ("rotating", "mixed"):
        return case, 32, "LIVE"
    if case == "fresh":
        return "acquire", 0, "LIVE"
    if case.startswith("drained"):
        return "acquire", int(case[7:]), "DRAINED"
    return "acquire", int(case[4:]), "LAST" if case.startswith("last") else "LIVE"


def samples(file, target, threads, params):
    run, = json.loads(file.read_text())
    expected = dict(benchmark=target, threads=threads, params=params, mode="thrpt", forks=1,
                    warmupIterations=3, measurementIterations=5, measurementTime="500 ms",
                    warmupTime="500 ms", jmhVersion="1.37", jdkVersion="17.0.9")
    if any(run[key] != value for key, value in expected.items()):
        raise ValueError(f"Unexpected JMH setup in {file}")
    values = []
    for metric, unit in [(run["primaryMetric"], "ops/s"),
                         (run["secondaryMetrics"]["gc.alloc.rate.norm"], "B/op")]:
        data, = metric["rawData"]
        if metric["scoreUnit"] != unit or len(data) != 5 or not isclose(mean(data), metric["score"]):
            raise ValueError(f"Invalid {unit} in {file}")
        values.append(data)
    return zip(*values)


def measure(java, paths, results, resume, scenarios, schedule):
    for rnd in range(1, len(schedule) + 1):
        for i, (case, threads) in enumerate(scenarios):
            method, peak, population = workload(case)
            target = f"bench.StrideBenchmark.{method}"
            for variant in schedule[(rnd - 1 + i) % len(schedule)]:
                params = dict(variant=variant, peak=str(peak), population=population)
                label = f"{case}-{threads}-{variant}-{rnd}"
                result = results / f"{label}.json"
                if not (resume and result.is_file()):
                    print(label, flush=True)
                    flags = [arg for key, value in params.items() for arg in ("-p", f"{key}={value}")]
                    temp = result.with_suffix(".tmp")
                    with result.with_suffix(".log").open("w") as log:
                        subprocess.run([java, "-cp", paths[variant], "org.openjdk.jmh.Main", target + "$",
                                        "-t", str(threads), *flags, "-prof", "gc", "-foe", "true",
                                        "-rf", "json", "-rff", temp], stdout=log, stderr=subprocess.STDOUT, check=True)
                    values = samples(temp, target, threads, params)
                    temp.replace(result)
                else:
                    values = samples(result, target, threads, params)
                for iteration, (rate, size) in enumerate(values, 1):
                    yield case, threads, variant, rnd, iteration, rate, size


def verify(rows, scenarios, schedule):
    missing = set(product(scenarios, schedule[0], range(1, len(schedule) + 1), range(1, 6)))
    for case, threads, variant, rnd, iteration, rate, size in rows:
        key = (case, int(threads)), variant, int(rnd), int(iteration)
        if (key not in missing or not isfinite(float(rate)) or not isfinite(float(size))
                or float(rate) <= 0 or float(size) < 0):
            raise ValueError(f"Invalid result for {key}")
        missing.remove(key)
    if missing:
        raise ValueError(f"Missing {len(missing)} measurements")
    print(f"Verified {len(rows)} table measurements")


def run(java, paths, resume, experiments=series):
    inputs = [Path(__file__), Path(__file__).with_name("jmh_runtime.py"),
              Path("build.gradle.kts"), Path("gradle.properties"), Path("settings.gradle.kts")]
    for root in ("src/main", "src/jmh"):
        inputs.extend(sorted(p for p in Path(root).rglob("*") if p.is_file()))
    digest = sha256(b"\0".join(p.read_bytes() for p in inputs)).hexdigest()
    for file, scenarios, schedule in experiments:
        results = build / digest / file.stem
        results.mkdir(parents=True, exist_ok=True)
        rows = list(measure(java, paths, results, resume, scenarios, schedule))
        verify(rows, scenarios, schedule)
        write(file, columns, rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--shrink", action="store_true", help="Compare shrinking and fixed tables with MyMutex")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--verify", action="store_true", help="Validate the published CSV without running JMH")
    mode.add_argument("--resume", action="store_true", help="Reuse complete forks of this build")
    args = parser.parse_args()
    output, steps, experiments = (trim_layout, ("32", "TRIM"), trim_series) if args.shrink else (
        layout, variants[:-1], series)
    if args.verify:
        verify_layout(read(output, layout_header(output)), steps)
        for file, scenarios, schedule in experiments:
            verify(read(file, columns), scenarios, schedule)
    else:
        build.mkdir(parents=True, exist_ok=True)
        java, paths = runtime(args.shrink)
        measure_layout(java, paths, output, steps)
        run(java, paths, args.resume, experiments)
