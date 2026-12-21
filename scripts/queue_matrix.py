"""Run from the repository root with Python 3.9+ and the Gradle wrapper."""
import argparse
import csv
from concurrent.futures import ThreadPoolExecutor
from itertools import product
from math import isclose
from pathlib import Path
import subprocess
from time import monotonic

battle = ["MY", "GRAPH", "LAZY", "VERTEX", "HYBRID", "STRIPED", "LINKED", "SEGMENT"]
comparisons = {
    "lazy": ["MY", "GRAPH", "LAZY"],
    "striped": ["HYBRID", "STRIPED"],
    "my-striped": ["MY", "STRIPED"],
    "hybrid": ["MY", "VERTEX", "LAZY", "HYBRID"],
}
parser = argparse.ArgumentParser()
parser.add_argument("group", choices=["all", "battle", "cpu", "delay1", "delay10", "delay100", "paced", *comparisons], default="all", nargs="?")
parser.add_argument("--out", type=Path, default=None)
parser.add_argument("--rounds", type=int)
parser.add_argument("--jobs", type=int, help="Override parallelism for delays")
parser.add_argument("--resume", action="store_true", help="Keep existing cell files from an interrupted run")
parser.add_argument("--verify", type=Path, help="Validate an aggregate CSV instead of running the benchmark")
args = parser.parse_args()
if args.out is None:
    args.out = Path(f"build/queue-{args.group}" if args.group in comparisons or args.group == "battle" else "build/queue")
if any(value is not None and value < 1 for value in (args.jobs, args.rounds)):
    parser.error("--jobs and --rounds must be positive")


def validate(row):
    n, cpu, delay = (int(row[k]) for k in ("clients", "cpu_ns", "delay_ms"))
    cell = int(row["round"]), row["profile"], n, cpu, delay, row["implementation"]
    samples, completed, elapsed, allocated = (int(row[k]) for k in
                                              ("samples", "completed", "elapsed_ns", "allocated_bytes"))
    if not (elapsed >= 1_000_000_000 and samples >= max(512, 2 * n)
            and 0 <= int(row["min_entries"]) * n <= samples <= int(row["max_entries"]) * n
            and completed > 0 and abs(samples - completed) <= n and allocated > 0
            and 0 <= float(row["mean_waiting"]) <= n and float(row["mean_hold_ns"]) >= cpu
            and 0 <= int(row["p50_ns"]) <= int(row["p99_ns"])
            and isclose(float(row["ops_sec"]), completed * 1e9 / elapsed)
            and isclose(float(row["bytes_op"]), allocated / completed)):
        raise ValueError(f"Inconsistent measurements for {cell}")
    return cell


def run(cell):
    round_id, profile, n, cpu, delay, impl = cell
    path = args.out / f"{profile}-{n}-{cpu}-{delay}-{impl}-{round_id}.csv"
    cached = args.resume and path.is_file()
    command = [java, "-Xms128m", "-Xmx512m", "-cp", cp, "bench.QueueBench",
               profile, str(n), str(cpu), str(delay), impl, str(round_id)]
    if cached:
        data = path.read_text()
    else:
        print(f"{monotonic()-start:6.1f} start {path.stem}", flush=True)
        data = subprocess.check_output(command, text=True, timeout=960)
    row, = csv.DictReader(data.splitlines())
    if validate(row) != cell:
        raise ValueError(f"Unexpected parameters in {path}")
    if cached:
        return path
    tmp = path.with_suffix(".tmp")
    tmp.write_text(data)
    tmp.replace(path)
    print(f"{monotonic()-start:6.1f} done  {path.stem}", flush=True)
    return path


def matrix(delay, paced):
    durations = [0] if delay else [100, 1_000, 10_000, 100_000]
    rounds = args.rounds or (2 if delay else 3)
    profiles = ["PACED"] if paced else ["HOT", "MASKS", "KEYS"]
    levels = [64] if paced else [1024, 256, 64, 8]
    for i, (r, cpu, profile, n) in enumerate(product(range(1, rounds + 1), durations, profiles, levels)):
        if args.group == "battle":
            # Reverse round two and rotate the starting point across workloads.
            order = battle if r % 2 else battle[::-1]
            offset = ((i % (len(profiles) * len(levels) * len(durations))) + r - 1) % len(order)
            order = order[offset:] + order[:offset]
        else:
            order = ["MY", "GRAPH"] if r % 2 else ["GRAPH", "MY"]
        for impl in order:
            yield r, profile, n, cpu, delay, impl


def comparison(implementations):
    # Keep the original two-way dataset reproducible. Rotate launch order for this experiment.
    for i in range(args.rounds or 3):
        for profile in ("KEYS", "MASKS", "HOT"):
            for cpu in (10_000, 100, 1_000, 100_000, 0):
                levels = (1024, 256, 64, 8) if profile == "KEYS" and cpu == 10_000 else (1024,)
                for n, impl in product(levels, implementations):
                    yield i + 1, profile, n, cpu, 0 if cpu else 1, impl
        implementations = implementations[1:] + implementations[:1]


groups = []
if args.group in comparisons:
    groups.append((list(comparison(comparisons[args.group])), 1))
for group, delay, jobs in [("delay100", 100, 12), ("delay10", 10, 4), ("delay1", 1, 1),
                           ("cpu", 0, 1), ("paced", 0, 1)]:
    if args.group not in ("all", group) and not (args.group == "battle" and group != "paced"):
        continue
    cells = list(matrix(delay, group == "paced"))
    if delay:
        # Start longer queues first. Never run two CPU measurements simultaneously.
        cells.sort(key=lambda c: -((c[2] + max(512, 2*c[2])) / (8 if c[1] == "KEYS" else 1)))
    groups.append((cells, (args.jobs or jobs) if delay else 1))

if args.verify:
    remaining = {cell for cells, _ in groups for cell in cells}
    expected = len(remaining)
    with args.verify.open() as source:
        for row in csv.DictReader(source):
            cell = validate(row)
            if cell not in remaining:
                parser.error(f"Duplicate or unexpected run: {cell}")
            remaining.remove(cell)
    if remaining:
        parser.error(f"Missing {len(remaining)} runs, including {next(iter(remaining))}")
    print(f"Verified {expected} runs in {args.verify}")
    raise SystemExit

args.out.mkdir(parents=True, exist_ok=True)
java, cp = subprocess.check_output([
    "sh", "gradlew", "--no-watch-fs", "-Pkotlin.compiler.execution.strategy=in-process",
    "--console=plain", "-q", "queueRuntime"], text=True).strip().splitlines()[-2:]
start = monotonic()
paths = []
for cells, jobs in groups:
    with ThreadPoolExecutor(max_workers=jobs) as pool:
        paths.extend(pool.map(run, cells))
with (args.out / (args.group + ".csv")).open("w") as out:
    for i, path in enumerate(paths):
        header, data = path.read_text().splitlines()
        if not i:
            print(header, file=out)
        print(data, file=out)
