"""Audit an installed OpenJDK source archive without modifying it or running its code."""
from pathlib import Path
import argparse
import csv
import hashlib
import io
import re
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SAMPLE_SHA256 = "e639cd97399e05b3562cfaedf417f09cf466fb063eb992880998b2273a21983b"
CALL = re.compile(rb"\bFiles\.(list|walk|find|lines)\(")


def sites(archive):
    for name in sorted(archive.namelist()):
        if not name.endswith(".java") or name.endswith("module-info.java"):
            continue
        data = archive.read(name)
        if not CALL.search(data):
            continue
        for n, line in enumerate(data.splitlines(), 1):
            if not line.lstrip().startswith((b"//", b"*", b"/*")):
                for match in CALL.finditer(line):
                    yield name, n, match[1].decode()


def installed_zip():
    settings = subprocess.run(["java", "-XshowSettings:properties", "-version"],
                              text=True, capture_output=True, check=True).stderr
    home = re.search(r"java.home = (.*)", settings)[1]
    return Path(home) / "lib/src.zip"


def audit(source, jar):
    with (ROOT / "docs/jdk-labels.tsv").open() as f:
        labels = {(r["file"], int(r["line"]), r["api"]): r["review"]
                  for r in csv.DictReader(f, delimiter="\t")}
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(source) as archive:
        digest = hashlib.sha256()
        selected = list(sites(archive))
        known = set(selected) == labels.keys()
        print(f"files={len(set(x[0] for x in selected))} sites={len(selected)} labelsMatch={known}")
        for name in sorted({site[0] for site in selected}):
            dest = Path(tmp, name).resolve()
            if not dest.is_relative_to(Path(tmp).resolve()):
                raise ValueError("Invalid archive entry")
            dest.parent.mkdir(parents=True, exist_ok=True)
            data = archive.read(name)
            digest.update(data)
            dest.write_bytes(data)
        print("selectedSourcesSHA256=" + digest.hexdigest())
        known = known and digest.hexdigest() == SAMPLE_SHA256
        reported = set()
        verified = 0
        for mod in sorted(Path(tmp).iterdir()):
            proc = subprocess.run(["java", "-jar", str(jar.resolve()), "--tsv",
                                   "--patch-module", mod.name + "=" + mod.name, "--repair-dir", "review-" + mod.name, mod.name],
                                  text=True, capture_output=True, cwd=tmp)
            if proc.returncode != 0:
                raise RuntimeError(proc.stderr)
            print(mod.name, proc.stderr.strip().replace("\n", " "))
            if "javacErrors=0" not in proc.stderr:
                raise RuntimeError("Module attribution incomplete")
            match = re.search(r"repairs=(\d+) verified=true remaining=0", proc.stderr)
            if match:
                verified += int(match[1])
            for row in csv.DictReader(io.StringIO(proc.stdout), delimiter="\t"):
                print(" ", row["rule"], row["file"], row["line"], row["method"])
                if row["rule"] == "SG001":
                    reported.add((row["file"], int(row["line"])))
        if not known:
            print("Revision/platform differs from annotated corpus. No scores computed.")
            return
        expected = {(f, n) for (f, n, _), label in labels.items() if label == "unclosed"}
        print("unclosed", len(expected), "protected", list(labels.values()).count("managed"),
              "returned", list(labels.values()).count("returned"))
        print("SG001 matches", len(expected & reported), "missed", sorted(expected - reported),
              "extra", sorted(reported - expected))
        if reported != expected or verified != len(expected):
            raise RuntimeError("Detection or candidate repair regression on pinned sources")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=Path)
    parser.add_argument("--jar", type=Path, default=ROOT / "build/streamguard.jar")
    args = parser.parse_args()
    audit(args.source or installed_zip(), args.jar)
