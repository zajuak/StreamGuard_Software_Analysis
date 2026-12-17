"""Run exact-location regression checks and ablation experiments. No third-party packages."""
import collections
import csv
import io
import re
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CMD = ["java", "-jar", "build/streamguard.jar"]


def analyze(target, *options, code=0):
    proc = subprocess.run(CMD + ["--tsv", *options, str(target)], cwd=ROOT, text=True, capture_output=True)
    assert proc.returncode == code, (proc.returncode, proc.stderr)
    assert "javacErrors=0" in proc.stderr, proc.stderr
    rows = list(csv.DictReader(io.StringIO(proc.stdout), delimiter="\t"))
    assert all(r["trace"] and int(r["column"]) > 0 for r in rows)
    return collections.Counter((int(r["line"]), r["rule"]) for r in rows)


def compare(file, options):
    expected = collections.Counter()
    for n, line in enumerate((ROOT / file).read_text().splitlines(), 1):
        for rule in re.findall(r"// (SG\d{3})", line):
            expected[n, rule] += 1
    actual = analyze(file, *options)
    tp = sum((expected & actual).values())
    fp = sum((actual - expected).values())
    fn = sum((expected - actual).values())
    print(file, " ".join(options) or "default", f"TP={tp} FP={fp} FN={fn}")
    if fp or fn:
        print("  extra", dict(actual - expected), "missing", dict(expected - actual))
    return tp, fp, fn


def main():
    cases = "tests/Cases.java"
    assert compare(cases, []) == (27, 0, 0)
    assert compare(cases, ["--no-alias"]) == (25, 1, 2)
    assert compare(cases, ["--no-guards"]) == (27, 4, 0)
    assert compare(cases, ["--no-calls"]) == (21, 0, 6)
    assert compare("tests/external/Client.java", ["--classpath", "build/test-classes"]) == (0, 0, 1)
    assert compare("tests/external/Client.java", ["--classpath", "build/test-classes", "--borrow-unknown"]) == (1, 1, 0)
    demo = analyze("examples/LogReader.java", "--fail-on-warning", code=1)
    assert demo == collections.Counter([(16, "SG001"), (27, "SG002"), (35, "SG003"), (40, "SG004")])
    with tempfile.TemporaryDirectory() as tmp:
        file = Path(tmp) / "Broken.java"
        file.write_text("class Broken {")
        result = subprocess.run(CMD + [str(file)], cwd=ROOT, capture_output=True)
        assert result.returncode == 2
        file.write_text("class Broken { Missing field; }")
        result = subprocess.run(CMD + ["--fail-on-warning", str(file)], cwd=ROOT, capture_output=True)
        assert result.returncode == 2 and b"Partial analysis" in result.stderr
    print("All checks passed.")


if __name__ == "__main__":
    main()
