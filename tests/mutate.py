"""Inject three families of faults into temporary copies of Tai-e production files."""
import argparse
import collections
import csv
import io
import re
import subprocess
import tempfile
from pathlib import Path

JAR = Path(__file__).resolve().parents[1] / "build/streamguard.jar"
# Only the single-line, single-resource pattern used by our target revision.
SITE = re.compile(r"try\s*\((?P<decl>(?:var|Stream<\w+>)\s+(?P<var>\w+)\s*=\s*"
                  r"Files\.(?:lines|walk|list|find)\(.*\))\)\s*\{")


def transform(source, rule):
    expected = []
    def change(match):
        var = match["var"]
        if rule == "SG001":
            # Keep the try/catch grammar valid even for a try with no handlers.
            line = source.count("\n", 0, match.start()) + 1
            expected.append(line)
            return "try (var sgDummy = java.util.stream.Stream.empty()) { " + match["decl"] + ";"
        use = re.search(r"\b" + re.escape(var) + r"\s*\.\s*(\w+)\s*\(", source[match.end():])
        if not use:
            raise ValueError("No following use of " + var)
        expected.append(source.count("\n", 0, match.end() + use.start(1)) + 1)
        return match[0] + " " + var + (".count();" if rule == "SG002" else ".close();")
    return SITE.sub(change, source), expected


def run(root, cp, rule, flags=()):
    expected = collections.Counter()
    with tempfile.TemporaryDirectory() as tmp:
        for src in sorted(root.rglob("*.java")):
            text = src.read_text(encoding="utf-8")
            if not SITE.search(text) and not re.search(r"Stream<[^>]+>\s*\.\.\.", text):
                continue
            dest = Path(tmp) / src.relative_to(root)
            dest.parent.mkdir(parents=True, exist_ok=True)
            if rule:
                text, lines = transform(text, rule)
                expected.update((dest.name, line, rule) for line in lines)
            dest.write_text(text, encoding="utf-8")
        proc = subprocess.run(["java", "-jar", str(JAR), "--tsv", *flags, "--classpath", cp, tmp],
                              check=True, text=True, capture_output=True)
        if "javacErrors=0" not in proc.stderr:
            raise RuntimeError(proc.stderr)
        rows = csv.DictReader(io.StringIO(proc.stdout), delimiter="\t")
        actual = collections.Counter((Path(r["file"]).name, int(r["line"]), r["rule"]) for r in rows)
        print(rule or "original", " ".join(flags) or "default", proc.stderr.strip())
        print("hits", sum((actual & expected).values()), "of", sum(expected.values()),
              "misses", dict(expected - actual), "extra", dict(actual - expected))
        if not list(Path(tmp).rglob("*.java")) or (rule and not expected):
            raise RuntimeError("No matching input sites")
        return not (actual - expected) and (bool(flags) or actual == expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("root", type=Path, help="Tai-e/src/main/java")
    parser.add_argument("classpath", help="Path to tai-e-all-*.jar")
    args = parser.parse_args()
    results = [run(args.root, args.classpath, rule) for rule in (None, "SG001", "SG002", "SG003")]
    results.append(run(args.root, args.classpath, "SG001", ["--no-cross"]))
    raise SystemExit(0 if all(results) else 1)
