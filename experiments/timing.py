"""End-to-end CLI latency with fresh JVMs. No downloads or third-party execution."""
import argparse
import csv
import os
from pathlib import Path
import re
import statistics
import subprocess
import sys
import tempfile
import time

import compare


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--taie", type=Path, help="Optional Tai-e checkout with fatJar already built")
    args = parser.parse_args()
    jars = compare.artifacts(False)
    with tempfile.TemporaryDirectory(dir=compare.WORK) as tmp:
        work = Path(tmp)
        compare.RESULTS = work  # keep coverage output separate from the tool comparison
        sources, _ = compare.extract(jars["source"], work)
        jobs = {
            "advanced": [compare.ROOT / "tests/advanced"],
            "releases": ["--classpath", os.pathsep.join(map(str, jars["cp"])), *sources],
        }
        if args.taie:
            base = args.taie.resolve()
            jobs["taie"] = ["--classpath", base / "build/tai-e-all-0.5.5-SNAPSHOT.jar",
                            base / "src/main/java/pascal"]
        series = {name: [] for name in jobs}
        header = "files entries fileSources warnings truncated unsupported javacErrors".split()
        writer = csv.writer(sys.stdout, delimiter="\t", lineterminator="\n")
        writer.writerow(["sample", "trial", "ms", *header])
        for trial in range(6):
            for name, options in jobs.items():
                command = ["java", "-Xmx1g", "-jar", compare.SG, "--tsv", *options]
                start = time.perf_counter_ns()
                run = subprocess.run(command, cwd=work, check=True, capture_output=True, text=True)
                ms = round((time.perf_counter_ns() - start) / 1e6)
                stats = dict(re.findall(r"(\w+)=(\d+)", run.stderr))
                if stats["javacErrors"] != "0":
                    raise RuntimeError(run.stderr)
                writer.writerow([name, trial, ms, *(stats[key] for key in header)])
                sys.stdout.flush()
                if trial:
                    series[name].append(ms)
        for name, times in series.items():
            print(name, "median/min/max ms", statistics.median(times), min(times), max(times), file=sys.stderr)


if __name__ == "__main__":
    main()
