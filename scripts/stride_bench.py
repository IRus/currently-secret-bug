"""Recompile Striped for each slot spacing, then run isolated, counterbalanced JMH forks."""
import argparse
import csv
from hashlib import sha256
from itertools import permutations, product
import json
from math import isclose, isfinite
from pathlib import Path
from shutil import copy, copytree
from statistics import mean
import subprocess

build = Path("build/stride")
layout = Path("docs/stride_layout.csv")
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


def runtime():
    gradle = ["sh", "gradlew", "--no-daemon", "--no-watch-fs",
              "-Pkotlin.compiler.execution.strategy=in-process", "--console=plain", "-q"]
    java, cp = subprocess.check_output([*gradle, "queueRuntime"], text=True).strip().splitlines()[-2:]
    paths = {"MY": cp, "32": cp}
    for variant in variants[:-2]:
        directory = (build / f"stride-{variant}").resolve()
        directory.mkdir(parents=True, exist_ok=True)
        for file in ("build.gradle.kts", "settings.gradle.kts", "gradle.properties"):
            copy(file, directory)
        source = directory / "src/main"
        copytree("src/main", source, dirs_exist_ok=True)
        file = source / "kotlin/StripedVertexMutex.kt"
        code = file.read_text()
        pattern = "const val STRIDE = 32"
        if code.count(pattern) != 1:
            raise ValueError("Check the production slot spacing")
        file.write_text(code.replace(pattern, f"const val STRIDE = {variant}"))
        subprocess.run([*gradle, "-p", directory, "classes"], check=True)
        paths[variant] = f"{directory}/build/classes/kotlin/main:{cp}"
        print(f"Compiled STRIDE={variant}", flush=True)
    return java, paths


def verify_layout(rows):
    missing = set(product(variants[:-1], range(1, 6)))
    for step, iteration, length, count, allocated in rows:
        key = step, int(iteration)
        if (key not in missing or int(length) != int(step) * 8 or int(count) != 4096
                or int(allocated) <= int(count) * int(length) * 4):
            raise ValueError(f"Bad bank allocation sample {key}")
        missing.remove(key)
    if missing:
        raise ValueError(f"Missing bank allocation samples: {missing}")
    print(f"Verified {len(rows)} bank allocation measurements")


def measure_layout(java, paths):
    rows = []
    for step in variants[:-1]:
        cmd = [java, "-Xms512m", "-Xmx512m", "-cp", paths[step], "scripts/BankBytes.java"]
        samples = subprocess.check_output(cmd, text=True).splitlines()
        for i, sample in enumerate(csv.reader(samples), 1):
            rows.append((step, i, *sample))
    verify_layout(rows)
    write(layout, layout_fields, rows)


def workload(case):
    if case in ("rotating", "mixed"):
        return case, 32, False
    if case == "fresh":
        return "acquire", 0, False
    if case.startswith("drained"):
        return "acquire", int(case[7:]), True
    return "acquire", int(case[4:]), False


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
            method, peak, drained = workload(case)
            target = f"bench.StrideBenchmark.{method}"
            for variant in schedule[(rnd - 1 + i) % len(schedule)]:
                params = dict(variant=variant, peak=str(peak), drained=str(drained).lower())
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
    print(f"Verified {len(rows)} slot spacing measurements")


def run(java, paths, resume, experiments=series):
    inputs = [Path(__file__), Path("build.gradle.kts"), Path("gradle.properties"), Path("settings.gradle.kts")]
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
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--verify", action="store_true", help="Validate the published CSV without running JMH")
    mode.add_argument("--resume", action="store_true", help="Reuse complete forks of this build")
    args = parser.parse_args()
    if args.verify:
        verify_layout(read(layout, layout_fields))
        for file, scenarios, schedule in series:
            verify(read(file, columns), scenarios, schedule)
    else:
        build.mkdir(parents=True, exist_ok=True)
        java, paths = runtime()
        measure_layout(java, paths)
        run(java, paths, args.resume)
