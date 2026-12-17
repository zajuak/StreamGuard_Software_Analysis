"""Reproduce the release-source comparison with pinned jars and no upstream build scripts."""
import argparse
import collections
import concurrent.futures
import csv
import difflib
import hashlib
import io
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
EXPERIMENTS = ROOT / "experiments"
WORK = ROOT / "build/oss"
CACHE = WORK / "artifacts"
RESULTS = WORK / "results"
TOOLS = ["SG", "EP", "PMD", "PMD-stream"]
CLIENT_TOOLS = [*TOOLS, "SG-no-cross", "EP-annotated"]
SG = ROOT / "build/streamguard.jar"
SOURCE_SITE = re.compile(r"\bFiles\.(list|lines|walk|find)\s*\(")
MIRRORS = ["https://repo.maven.apache.org/maven2/",
           "https://maven-central.storage-download.googleapis.com/maven2/"]
RELEASES = {"maven": "maven-javadoc-plugin-3.12.0", "samza": "samza-core_2.12-1.8.0"}


def artifacts(download):
    CACHE.mkdir(parents=True, exist_ok=True)
    records = [line.split() for line in (EXPERIMENTS / "maven.lock").read_text().splitlines()]

    def verify(item):
        roles, sha, coordinate = item
        path = CACHE / Path(coordinate).name
        if path.is_file() and hashlib.sha256(path.read_bytes()).hexdigest() == sha:
            return roles, path
        if not download:
            raise RuntimeError(f"Missing or mismatched {path.name}. Run with --download.")
        for mirror in MIRRORS:
            with tempfile.NamedTemporaryFile(dir=CACHE, delete=False) as tmp:
                temp = Path(tmp.name)
            try:
                code = subprocess.call(["curl", "-fsSL", "--max-time", "120", "--proto", "=https",
                                        mirror + coordinate, "-o", str(temp)])
                if code == 0 and hashlib.sha256(temp.read_bytes()).hexdigest() == sha:
                    temp.replace(path)
                    return roles, path
            finally:
                temp.unlink(missing_ok=True)
        raise RuntimeError(f"Could not obtain verified artifact {coordinate}")

    jars = collections.defaultdict(list)
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
        for roles, path in pool.map(verify, records):
            for role in roles.split(","):
                jars[role].append(path)
    return jars


def table(name, header, rows):
    with (RESULTS / name).open("w", encoding="utf-8", newline="") as out:
        writer = csv.writer(out, delimiter="\t", lineterminator="\n")
        writer.writerow(header.split())
        writer.writerows(rows)


def execute(args, cwd):
    p = subprocess.run(list(map(str, args)), cwd=cwd, capture_output=True, text=True)
    if p.returncode:
        raise RuntimeError(f"{args[0]} exited {p.returncode}\n{p.stdout[-1200:]}\n{p.stderr[:3000]}")
    return p


def extract(jars, work):
    sites, counts, selected = [], [], []
    for jar in jars:
        project = jar.name.removesuffix("-sources.jar")
        total, files, calls = 0, 0, 0
        with zipfile.ZipFile(jar) as z:
            for path in sorted(z.namelist()):
                if not path.endswith(".java"):
                    continue
                total += 1
                data = z.read(path)
                if b"Files." not in data:
                    continue
                locs = [(n, m[1]) for n, line in enumerate(data.decode().splitlines(), 1)
                        if not line.lstrip().startswith(("*", "//", "/*"))
                        for m in SOURCE_SITE.finditer(line)]
                if not locs:
                    continue
                rel = Path(project, path)
                if not (work / rel).resolve().is_relative_to(work.resolve()):
                    raise ValueError(path)
                (work / rel).parent.mkdir(parents=True, exist_ok=True)
                (work / rel).write_bytes(data)
                selected.append(str(rel))
                sites.extend((str(rel), n, api) for n, api in locs)
                files += 1
                calls += len(locs)
        counts.append((project, total, files, calls))
    table("coverage.tsv", "release java_entries input_files call_sites", counts)
    return selected, sites


def ep_command(ep, cp, sources):
    exports = "api file main model parser processing tree util code comp jvm".split()
    return ["javac", "-J-Duser.language=en",
            *[f"-J--add-exports=jdk.compiler/com.sun.tools.javac.{p}=ALL-UNNAMED" for p in exports],
            *[f"-J--add-opens=jdk.compiler/com.sun.tools.javac.{p}=ALL-UNNAMED" for p in ("code", "comp")],
            "-proc:none", "-XDcompilePolicy=simple", "--should-stop=ifError=FLOW", "--release", "17",
            "-Xmaxwarns", "10000", "-cp", cp, "-processorpath", ep,
            "-Xplugin:ErrorProne -XepDisableAllChecks -Xep:StreamResourceLeak:WARN -Xep:MustBeClosedChecker:WARN",
            "-d", "compiled", *sources]


def analyse(work, jars, sources, name, repair=False):
    cp = os.pathsep.join(map(str, jars["cp"]))
    pmd_cp = os.pathsep.join(map(str, ["harness", *jars["pmd"]]))
    commands = {
        "SG": ["java", "-jar", SG, "--tsv", "--classpath", cp,
               *(["--repair-dir", "review"] if repair else []), *sources],
        "EP": ep_command(jars["ep"][0], cp, sources),
        "PMD": ["java", "-cp", pmd_cp, "PmdRun", cp, "default", *sources],
        "PMD-stream": ["java", "-cp", pmd_cp, "PmdRun", cp, "strict", *sources],
    }
    if name == "clients":
        commands["SG-no-cross"] = [*commands["SG"], "--no-cross"]
        ep = jars["ep"][0]
        annotated_cp = os.pathsep.join([cp, str(ep)])
        commands["EP-annotated"] = ep_command(ep, annotated_cp, sources)
    commands["SG"] = [*commands["SG"], "--html", RESULTS / (name + ".html")]
    findings = []
    for tool, cmd in commands.items():
        if tool == "EP-annotated":
            factory = work / sources[0]
            original = factory.read_bytes()
            signature = b"public static Stream<Path> walk("
            if original.count(signature) != 1:
                raise AssertionError("Expected one PathUtils.walk factory")
            try:
                factory.write_bytes(original.replace(signature,
                    b"@com.google.errorprone.annotations.MustBeClosed " + signature))
                result = execute(cmd, work)
            finally:
                factory.write_bytes(original)
        else:
            result = execute(cmd, work)
        if tool.startswith("SG"):
            if "javacErrors=0" not in result.stderr:
                raise RuntimeError(result.stderr)
            stats = name if tool == "SG" else name + "-no-cross"
            (RESULTS / (stats + "-stats.txt")).write_text(result.stderr)
            if tool == "SG":
                (RESULTS / (name + "-traces.tsv")).write_text(result.stdout)
            rows = csv.DictReader(io.StringIO(result.stdout), delimiter="\t")
            hits = [(r["file"], int(r["line"]), r["rule"]) for r in rows]
        elif tool.startswith("EP"):
            hits = [(p, int(line), rule) for p, line, rule in re.findall(
                r"^(.+?\.java):(\d+): warning: \[(StreamResourceLeak|MustBeClosedChecker|MustBeClosed)\]",
                result.stderr, flags=re.M)]
            if len(hits) != len(re.findall(r"^.+?\.java:\d+: warning: \[", result.stderr, re.M)):
                raise RuntimeError(result.stderr[:1200])
        else:
            hits = [(r[0], int(r[1]), r[3]) for r in csv.reader(io.StringIO(result.stdout), delimiter="\t")]
        print(name, tool, "events", len(hits), flush=True)
        for p, line, rule in hits:
            path = Path(p)
            if path.is_absolute():
                path = path.relative_to(work)
            if str(path) not in sources:
                raise AssertionError((path, sources))
            findings.append((tool, str(path), line, rule))
    table(name + "-events.tsv", "tool file line rule", sorted(findings))
    if repair:
        with (RESULTS / "repairs.diff").open("w") as diff:
            for path in sources:
                before = (work / path).read_text().splitlines(keepends=True)
                after = (work / "review" / path).read_text().splitlines(keepends=True)
                diff.writelines(difflib.unified_diff(before, after, "a/" + path, "b/" + path))
    return findings


def release_matrix(sites, events):
    with (EXPERIMENTS / "review.tsv").open() as labels:
        review = {(r["file"], int(r["line"])): r["label"]
                  for r in csv.DictReader(labels, delimiter="\t")}
    if len(review) != len(sites) or set(review) != {(Path(p).name, n) for p, n, _ in sites}:
        raise AssertionError("Review does not cover this version of the corpus")
    markers = {(tool, path, line) for tool, path, line, rule in events
               if tool != "SG" or rule == "SG001"}
    rows = [(p, n, api, review[Path(p).name, n], *(int((t, p, n) in markers) for t in TOOLS))
            for p, n, api in sites]
    table("sites.tsv", "file line api label " + " ".join(TOOLS), rows)


def client_probe(work, jars, events):
    cp = os.pathsep.join(map(str, jars["cp"]))
    execute(["javac", "--release", "17", "-proc:none", "-cp", cp, "-d", "harness",
             "WalkClients.java", EXPERIMENTS / "WalkProbe.java"], work)
    binary = next(j for j in jars["cp"] if j.name == "commons-io-2.17.0.jar")
    readings = collections.defaultdict(list)
    for _ in range(3):
        proc = execute(["java", "-Xms128m", "-Xmx128m", "-XX:+UseSerialGC", "-cp",
                        os.pathsep.join(["harness", cp]), "WalkProbe", binary], work)
        for line in proc.stdout.splitlines():
            name, delta = line.split("\t")
            readings[name].append(int(delta))
    if len(readings) != 8 or any(len(v) != 3 or len(set(v)) != 1 or v[0] < 0
                                 for v in readings.values()):
        raise AssertionError(("Inconsistent FD measurements", readings))

    # Attribute reports to the enclosing method, including aliases on subsequent lines.
    owners = {}
    active = None
    for n, line in enumerate((work / "WalkClients.java").read_text().splitlines(), 1):
        match = re.match(r"    static (?:Path|boolean) (\w+)\(", line)
        if match:
            active = match[1]
        if active in readings:
            owners[n] = active
        if line == "    }":
            active = None
    if set(owners.values()) != set(readings):
        raise AssertionError(owners)
    hits = {(tool, owners[n]) for tool, p, n, rule in events if p == "WalkClients.java"
            and (not tool.startswith("SG") or rule == "SG001")}
    rows = [(name, *values, *(int((t, name) in hits) for t in CLIENT_TOOLS))
            for name, values in readings.items()]
    table("client-matrix.tsv", "method fd1 fd2 fd3 " + " ".join(CLIENT_TOOLS), rows)
    leaks = {name for name, values in readings.items() if values[0] > 0}
    scores = []
    for tool in CLIENT_TOOLS:
        seen = {name for t, name in hits if t == tool}
        scores.append((tool, len(seen & leaks), len(seen - leaks),
                       len(leaks - seen), len(set(readings) - leaks - seen)))
    table("scores.tsv", "tool TP FP FN TN", scores)
    print("Clients TP/FP/FN/TN", scores)


def probe(work, jars, sources):
    cp = os.pathsep.join(map(str, jars["cp"]))
    candidates = [p for p in sources if p.split("/")[0] in RELEASES.values()]
    if len(candidates) != 2:
        raise AssertionError(candidates)
    for build, prefix in [("rebuilt", ""), ("fixed", "review/")]:
        execute(["javac", "-proc:none", "--release", "17", "-cp", cp, "-d", build,
                 *(prefix + p for p in candidates)], work)
    execute(["javac", "-proc:none", "--release", "17", "-cp", cp, "-d", "harness",
             EXPERIMENTS / "FdProbe.java"], work)
    results = []
    for target, version in RELEASES.items():
        for trial in range(1, 4):
            for variant, fixture in [("release", "absent"), ("release", "present"),
                                     ("rebuilt", "present"), ("fixed", "present")]:
                binary = variant == "release"
                expected = CACHE / (version + ".jar") if binary else variant
                path = os.pathsep.join(([] if binary else [variant]) + ["harness", cp])
                proc = execute(["java", "-Xms128m", "-Xmx128m", "-XX:+UseSerialGC", "-cp", path,
                                "FdProbe", target, fixture, ".", expected], work)
                readings = list(map(int, proc.stdout.strip().splitlines()[-1].split()))
                if len(readings) != 5 or readings[-1] != 0:
                    raise AssertionError(("Invalid run or GC in measurement", target, readings))
                results.append((version, variant, fixture, trial, *readings))
    table("fd.tsv", "release variant fixture trial delta8 delta16 delta24 delta32 gc", results)
    for version in RELEASES.values():
        print(version, "delta32", [r[-2] for r in results if r[0] == version])


def main():
    global RESULTS
    parser = argparse.ArgumentParser()
    parser.add_argument("--download", action="store_true", help="Allow pinned Maven Central downloads")
    parser.add_argument("--static-only", action="store_true", help="Skip the Unix FD experiment")
    args = parser.parse_args()
    if args.static_only:
        RESULTS = WORK / "results-static"
    jars = artifacts(args.download)
    RESULTS.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=WORK) as tmp:
        work = Path(tmp)
        pmd = os.pathsep.join(map(str, jars["pmd"]))
        execute(["javac", "-proc:none", "-cp", pmd, "-d", "harness", EXPERIMENTS / "PmdRun.java"], work)
        sources, sites = extract(jars["source"], work)
        release_matrix(sites, analyse(work, jars, sources, "release", True))
        if not args.static_only:
            probe(work, jars, sources)
        shutil.copyfile(EXPERIMENTS / "WalkClients.java", work / "WalkClients.java")
        pathutils = next(f for f in sources if f.endswith("/PathUtils.java"))
        events = analyse(work, jars, [pathutils, "WalkClients.java"], "clients")
        if not args.static_only:
            client_probe(work, jars, events)
        print("Results in", RESULTS)


if __name__ == "__main__":
    main()
