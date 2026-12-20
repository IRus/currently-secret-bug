"""Compare two revisions of Striped with MyMutex in the same JMH harness."""
import argparse
import csv
from io import BytesIO
from itertools import permutations, product
import json
from math import isclose, isfinite
from pathlib import Path
from statistics import mean
import subprocess
import tempfile
from zipfile import ZipFile

baseline = "7cffd7f9abb980fec8c4c17e35d82b7a4b667ebc"
build = Path("build/rejection")
published = Path("docs/rejection.csv")
columns = ("scenario", "threads", "variant", "round", "iteration", "ns_op", "bytes_op")
variants = ("before", "after", "my")
orders = list(permutations(variants))
cases = {
    (op, t): (f"RejectionBenchmark.{op}", ("-p", "ownerSlot=0") if t == 8 else ())
    for op, t in product(("foreign", "rotating", "mixed", "compatible", "cycle", "afterMiss", "afterRotation"), (1, 8))
}
cases.update({
    ("foreignLast", 8): ("RejectionBenchmark.foreign", ("-p", "ownerSlot=7")),
    ("local", 1): ("MutexBenchmark.rejected", ()),
    ("displaced", 1): ("MutexBenchmark.displaced", ()),
    ("occasional", 1): ("MutexBenchmark.occasional", ()),
    ("queue", 8): ("RegistrationBenchmark.compatible", ()),
    ("queueMiss", 8): ("RegistrationBenchmark.conflict", ()),
    ("table", 8): ("RegistrationBenchmark.compatible", ("-p", "tryOwners=true")),
})


def runtime(directory):
    gradle = ["sh", "gradlew", "--no-daemon", "--no-watch-fs",
              "-Pkotlin.compiler.execution.strategy=in-process", "--console=plain", "-q"]
    java, cp = subprocess.check_output([*gradle, "queueRuntime"], text=True).strip().splitlines()[-2:]
    # Build the historical classes in isolation. Keep today's harness for both revisions.
    archive = subprocess.check_output(["git", "archive", "--format=zip", baseline,
                                       "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "src/main"])
    with ZipFile(BytesIO(archive)) as files:
        files.extractall(directory)
    subprocess.run([*gradle, "-p", directory, "classes"], check=True)
    old = directory / "build/classes/kotlin/main"
    if not (old / "StripedVertexMutex.class").is_file():
        raise ValueError(f"No baseline in {old}")
    return java, {"before": f"{old}:{cp}", "after": cp, "my": cp}


def measure(java, paths, resume):
    for rnd in range(1, len(orders) + 1):
        for i, ((op, threads), (target, params)) in enumerate(cases.items()):
            # Each variant takes each position twice. Vary the starting order between cases.
            for variant in orders[(rnd - 1 + i) % len(orders)]:
                label = f"{op}-{threads}-{variant}-{rnd}"
                result = build / f"{label}.json"
                impl = "MY" if variant == "my" else "STRIPED"
                if not (resume and result.is_file()):
                    print(label, flush=True)
                    tmp = result.with_suffix(".tmp")
                    with result.with_suffix(".log").open("w") as log:
                        subprocess.run([java, "-cp", paths[variant], "org.openjdk.jmh.Main", f"bench.{target}$",
                                        "-bm", "avgt", "-tu", "ns", "-t", str(threads), "-p", f"implementation={impl}",
                                        *params, "-f", "1", "-wi", "3", "-i", "5", "-w", "500ms", "-r", "500ms",
                                        "-prof", "gc", "-foe", "true", "-rf", "json", "-rff", tmp],
                                       stdout=log, stderr=subprocess.STDOUT, check=True)
                    tmp.replace(result)
                run, = json.loads(result.read_text())
                owner_slot = "7" if op == "foreignLast" else "0" if threads == 8 else "-1"
                if (run["params"]["implementation"] != impl or run["benchmark"] != f"bench.{target}"
                        or (target.startswith("RejectionBenchmark") and run["params"]["ownerSlot"] != owner_slot)
                        or run["params"].get("tryOwners", "false") != ("true" if op == "table" else "false")
                        or run["threads"] != threads or run["jdkVersion"] != "17.0.9" or run["jmhVersion"] != "1.37"
                        or run["warmupIterations"] != 3 or run["warmupTime"] != "500 ms"
                        or run["measurementIterations"] != 5 or run["measurementTime"] != "500 ms"):
                    raise ValueError(f"Unexpected JMH setup in {result}")
                values = []
                for metric, unit in [(run["primaryMetric"], "ns/op"),
                                     (run["secondaryMetrics"]["gc.alloc.rate.norm"], "B/op")]:
                    raw, = metric["rawData"]
                    if metric["scoreUnit"] != unit or len(raw) != 5 or not isclose(mean(raw), metric["score"]):
                        raise ValueError(f"Invalid {unit} in {result}")
                    values.append(raw)
                for iteration, (time, size) in enumerate(zip(*values), 1):
                    yield op, threads, variant, rnd, iteration, time, size


def verify(rows):
    missing = set(product(cases, variants, range(1, len(orders) + 1), range(1, 6)))
    for op, threads, variant, rnd, iteration, time, size in rows:
        key = (op, int(threads)), variant, int(rnd), int(iteration)
        if (key not in missing or not isfinite(float(time)) or not isfinite(float(size))
                or float(time) <= 0 or float(size) < 0):
            raise ValueError(f"Invalid result for {key}")
        missing.remove(key)
    if missing:
        raise ValueError(f"Missing {len(missing)} measurements")
    print(f"Verified {len(rows)} rejection benchmark measurements")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", action="store_true", help="Validate the published CSV without running JMH")
    parser.add_argument("--resume", action="store_true", help="Reuse completed forks of the same experiment")
    args = parser.parse_args()
    if args.verify:
        with published.open() as source:
            reader = csv.reader(source)
            if tuple(next(reader)) != columns:
                raise ValueError("Unexpected columns")
            verify(list(reader))
    else:
        build.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=build) as temp:
            rows = list(measure(*runtime(Path(temp).resolve()), args.resume))
        verify(rows)
        with published.open("w") as output:
            writer = csv.writer(output, lineterminator="\n")
            writer.writerow(columns)
            writer.writerows(rows)
