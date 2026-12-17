"""End-to-end tests for project resolution, branch/loop precision and repair validation."""
import csv
import io
import json
import re
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "build/streamguard.jar"


def scan(*args, code=0):
    proc = subprocess.run(["java", "-jar", str(JAR), "--tsv", *args], text=True, cwd=ROOT,
                          capture_output=True)
    assert proc.returncode == code, proc.stderr
    return list(csv.DictReader(io.StringIO(proc.stdout), delimiter="\t")), proc.stderr


def precision():
    expected = {}
    exceptions = {}
    for source in sorted((ROOT / "tests/advanced").glob("*.java")):
        for n, line in enumerate(source.read_text().splitlines(), 1):
            if "// EXCEPTION" in line:
                exceptions[source.name, n] = "SG001"
            if "// SG" in line:
                expected[source.name, n] = line.split("// ")[1]
    assert len(expected) == 10 and len(exceptions) == 2
    for flag, want in [("", (10, 0, 0)), ("--no-cross", (5, 0, 5)), ("--no-cha", (9, 0, 1)),
                       ("--no-numeric", (10, 7, 0)), ("--two-iterations", (7, 0, 3)),
                       ("--exceptions", (12, 0, 0))]:
        rows, info = scan("tests/advanced", *([flag] if flag else []))
        assert "javacErrors=0" in info and "unsupported=0" in info
        if flag != "--two-iterations":
            assert "truncated=0" in info
        gold = expected | exceptions if flag == "--exceptions" else expected
        hits = {(Path(r["file"]).name, int(r["line"])) for r in rows
                if gold.get((Path(r["file"]).name, int(r["line"]))) == r["rule"]}
        scores = len(hits), len(rows) - len(hits), len(gold) - len(hits)
        print("advanced", flag or "default", "TP/FP/FN", scores)
        assert scores == want, rows
        if not flag:
            assert any("Operations.java" in r["trace"] for r in rows)
            assert any("循环数值约束已放宽" in r["trace"] for r in rows)
    rows, _ = scan("tests/external")
    assert [(r["method"], r["rule"]) for r in rows] == [("borrows", "SG001")]


def repair(tmp):
    test = tmp / "Sample.java"
    # Include CRLF, a name clash, markup in a comment and an ineligible variable declaration.
    text = '''import java.nio.file.*;
class Sample {
    static int sgStream;
    static long count(Path p) throws Exception {
        // </script><tag> should stay plain text
        return Files.lines(p).filter(x -> !x.isEmpty()).count();
    }
    static void unsupported(Path p) throws Exception {
        var lines = Files.lines(p);
        lines.count();
    }
    public static void main(String[] args) throws Exception {
        System.out.println(count(Path.of(args[0])));
    }
}
'''.replace("\n", "\r\n")
    test.write_bytes(text.encode())
    out = tmp / "revised"
    html = tmp / "view.html"
    rows, info = scan("--repair-dir", out, "--html", html, test)
    assert len(rows) == 2 and "repairs=1 verified=true remaining=1" in info
    content = html.read_text()
    assert "</script><tag>" not in content
    payload = json.loads(re.search(r'<script id="data" type="application/json">(.*?)</script>', content)[1])
    assert "sgStream1" in payload["findings"][0]["after"] and "after" not in payload["findings"][1]
    assert test.read_bytes() == text.encode()
    repaired = out / "Sample.java"
    assert b"\r\n" in repaired.read_bytes() and b"sgStream1" in repaired.read_bytes()
    rows, _ = scan(repaired)
    assert [r["method"] for r in rows] == ["unsupported"]
    scan("--repair-dir", out, test, code=2)
    sample_input = tmp / "records.txt"
    sample_input.write_text("alpha\n\nbeta\n")
    for source in (test, repaired):
        subprocess.run(["javac", "-d", str(source.parent), str(source)], check=True)
        value = subprocess.check_output(["java", "-cp", str(source.parent), "Sample", str(sample_input)])
        assert value.strip() == b"2"
    # Dangerous to close before a lazy consumer or in an onClose chain.
    bad = tmp / "Skip.java"
    bad.write_text("""import java.nio.file.*;
class Skip {
    static Object lazy(Path p) throws Exception {
        return Files.lines(p).iterator();
    }
    static long handler(Path p) throws Exception {
        return Files.lines(p).onClose(() -> {}).count();
    }
}""")
    rows, info = scan("--repair-dir", tmp / "skip-out", bad)
    assert len(rows) == 2 and "repairs=0" in info and not (tmp / "skip-out").exists()
    print("repair: CRLF, fresh name, output isolation, re-scan, execution, lazy/handler exclusions passed")


def local_results(tmp):
    test = tmp / "Results.java"
    source = """import java.nio.file.*;
class Results {
    static long total(Path file, Path dir) throws Exception {
        final long n = Files.lines(file).count();
        long m;
        m = Files.list(dir).count();
        return m + n;
    }
    static long inferred(Path file) throws Exception {
        var n = Files.lines(file).count();
        return n;
    }
}
"""
    test.write_text(source)
    out = tmp / "local-results"
    rows, info = scan("--repair-dir", out, test)
    assert len(rows) == 3 and "repairs=2 verified=true remaining=1" in info, info
    revised = out / test.name
    text = revised.read_text()
    assert "final long n;" in text and "Stream<java.lang.String>" in text
    assert "Stream<java.nio.file.Path>" in text and "m = sgStream.count();" in text
    assert test.read_text() == source
    assert [r["method"] for r in scan(revised)[0]] == ["inferred"]
    subprocess.run(["javac", "--release", "17", "-d", str(out), str(revised)], check=True)
    print("repair: local assignment, final declaration scope, inferred declaration exclusion passed")


if __name__ == "__main__":
    precision()
    with tempfile.TemporaryDirectory() as tmp:
        repair(Path(tmp))
        local_results(Path(tmp))
