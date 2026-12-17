"""Compare SG002 with actual JDK execution for a finite two-input Java language."""
import csv
import io
import itertools
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "build/streamguard.jar"
GUARDS = ["x < y", "x >= y", "x == y", "y < x", "x + 1 <= y", "x <= 0", "x > 0",
          "y >= 1", "y < 0", "x == 2", "y == -2", "x > y + 1"]
UPDATES = ["", "x++;", "x = y;"]


def generate():
    methods, checks = [], []
    for i, (p, update, q) in enumerate(itertools.product(GUARDS, UPDATES, GUARDS)):
        methods.append(f"""
    static void test{i}(int x, int y) {{
        if (x < -2 || x > 2 || y < -2 || y > 2) return;
        var s = java.util.stream.IntStream.of(42);
        if ({p}) s.count();
        {update}
        if ({q}) s.sum();
    }}""")
        checks.append(f'            try {{ test{i}(x,y); }} catch (IllegalStateException e) {{'
                      f' System.out.println("test{i} " + x + " " + y); }}')
    src = "class Oracle {\n" + "\n".join(methods) + '''
    public static void main(String[] args) {
        for (int x = -2; x <= 2; ++x) for (int y = -2; y <= 2; ++y) {
''' + "\n".join(checks) + "\n        }\n    }\n}\n"
    return src, len(methods)


def run(cmd, home):
    proc = subprocess.run(cmd, check=True, capture_output=True, cwd=home, text=True)
    return proc.stdout, proc.stderr


def main():
    with tempfile.TemporaryDirectory() as tmp:
        src, count = generate()
        (Path(tmp) / "Oracle.java").write_text(src)
        run(["javac", "--release", "17", "Oracle.java"], tmp)
        stdout, _ = run(["java", "-cp", ".", "Oracle"], tmp)
        examples = [line.split() for line in stdout.splitlines()]
        truth = {name for name, x, y in examples}
        print(f"programs={count} executions={count * 25} exceptions={len(examples)} "
              f"unsafe={len(truth)} safe={count-len(truth)}")
        for flags in ([], ["--no-numeric"]):
            out, info = run(["java", "-jar", str(JAR), "--tsv", *flags, "Oracle.java"], tmp)
            assert all(s in info for s in ("javacErrors=0", "truncated=0", "unsupported=0")), info
            rows = list(csv.DictReader(io.StringIO(out), delimiter="\t"))
            assert all(r["rule"] == "SG002" for r in rows)
            found = {r["method"] for r in rows}
            tp, fp, fn = len(found & truth), len(found - truth), len(truth - found)
            print(" ".join(flags) or "default", f"TP={tp} FP={fp} FN={fn} TN={count-tp-fp-fn}")
            for key in sorted(found ^ truth)[:3]:
                print(" ", key, "FP" if key in found else "FN",
                      src.split("void " + key + "(")[1].split("}")[0].split("of(42);")[1].split())
            if not flags:
                assert not fn and not fp
            else:
                assert fp > 0 and tp == len(truth)


if __name__ == "__main__":
    main()
