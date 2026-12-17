package streamguard;

import com.sun.source.util.*;
import javax.tools.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public final class Main {
    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (IOException | IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(2);
        }
    }

    static int run(String[] args) throws IOException {
        var config = new Config();
        var paths = new TreeSet<Path>();
        Path repair = null, html = null;
        boolean tsv = false, fail = false;
        var options = new ArrayList<>(List.of("-proc:none", "-encoding", "UTF-8", "--release", "17"));
        for (int i = 0; i < args.length; ++i) {
            switch (args[i]) {
                case "--repair-dir" -> {
                    if (++i == args.length) throw new IllegalArgumentException("Missing new output directory");
                    repair = Path.of(args[i]);
                }
                case "--html" -> {
                    if (++i == args.length) throw new IllegalArgumentException("Missing HTML file");
                    html = Path.of(args[i]);
                }
                case "--no-cross" -> config.cross = false;
                case "--no-cha" -> config.cha = false;
                case "--no-numeric" -> config.numeric = false;
                case "--two-iterations" -> config.bounded = true;
                case "--exceptions" -> config.exceptions = true;
                case "--patch-module" -> {
                    if (++i == args.length) throw new IllegalArgumentException("Missing module=directory");
                    options.remove("--release");
                    options.remove("17");
                    options.addAll(List.of("--patch-module", args[i]));
                }
                case "--borrow-unknown" -> config.borrow = true;
                case "--no-calls" -> config.calls = false;
                case "--no-guards" -> config.guards = false;
                case "--no-alias" -> config.alias = false;
                case "--tsv" -> tsv = true;
                case "--fail-on-warning" -> fail = true;
                case "--classpath" -> {
                    if (++i == args.length) throw new IllegalArgumentException("Missing classpath");
                    options.addAll(List.of("-classpath", args[i]));
                }
                case "--help" -> {
                    System.out.println("""
                            java -jar build/streamguard.jar [OPTIONS] FILE_OR_DIRECTORY ...
                              --classpath PATH   --patch-module NAME=DIR
                              --tsv              --html FILE.html   --fail-on-warning
                              --repair-dir NEW_DIRECTORY
                              --exceptions       --borrow-unknown
                              --no-cross         --no-cha           --no-numeric
                              --two-iterations   --no-guards        --no-alias   --no-calls""");
                    return 0;
                }
                default -> {
                    Path p = Path.of(args[i]);
                    if (Files.isDirectory(p)) {
                        try (var files = Files.walk(p)) {
                            files.filter(Files::isRegularFile).filter(f -> f.toString().endsWith(".java"))
                                    .map(Path::normalize).forEach(paths::add);
                        }
                    } else if (Files.isRegularFile(p) && p.toString().endsWith(".java")) {
                        paths.add(p.normalize());
                    } else throw new IllegalArgumentException("Invalid Java source or directory: " + p);
                }
            }
        }
        if (paths.isEmpty()) throw new IllegalArgumentException("No Java sources. Run with --help.");
        var scan = scan(paths, options, config);
        var stats = scan.stats();
        var report = scan.report();
        long unresolved = scan.errors();
        stats.warnings = report.print(tsv);
        System.err.println(("files=%d entries=%d fileSources=%d warnings=%d truncated=%d"
                + " unsupported=%d javacErrors=%d").formatted(paths.size(), stats.methods, stats.sources,
                stats.warnings, stats.truncated, stats.unsupported, unresolved));
        System.err.println(("loopHeads=%d subsumed=%d widened=%d pruned=%d crossCalls=%d virtualTargets=%d exceptional=%d")
                .formatted(stats.loops, stats.joins, stats.widened, stats.pruned,
                        stats.crossCalls, stats.virtualCalls, stats.exceptions));
        if (repair != null) {
            if (unresolved != 0) throw new IOException("Repairs require type-correct input");
            Repair.verify(scan, paths, options, config, repair);
        }
        if (html != null) Dashboard.write(scan, paths.size(), html);
        if (fail && (unresolved > 0 || stats.truncated > 0 || stats.unsupported > 0)) return 2;
        return fail && stats.warnings > 0 ? 1 : 0;
    }

    record Scan(Program program, SourcePositions positions, Report report, Stats stats, long errors) {}

    static Scan scan(Collection<Path> paths, List<String> options, Config config) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalArgumentException("A full JDK 17+ is required.");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Stats stats = new Stats();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null)) {
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, options, null,
                    files.getJavaFileObjectsFromPaths(paths));
            var units = task.parse();
            if (errors(diagnostics) > 0) {
                diagnostics.getDiagnostics().stream().limit(5).forEach(System.err::println);
                throw new IOException("Cannot parse Java sources");
            }
            // Attribute names without generating bytecode or running annotation processors.
            task.analyze();
            long unresolved = errors(diagnostics);
            if (unresolved > 0) {
                System.err.printf("Partial analysis: %d javac errors, e.g. %s%n", unresolved,
                        diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                                .findFirst().orElseThrow().getMessage(Locale.ROOT));
            }
            var program = new Program(task, units);
            var report = new Report(program, Trees.instance(task).getSourcePositions());
            var flow = new Flow(program, report, stats, config);
            program.methods.forEach(flow::analyze);
            program.lambdas.forEach(flow::analyze);
            return new Scan(program, Trees.instance(task).getSourcePositions(), report, stats, unresolved);
        }
    }

    private static long errors(DiagnosticCollector<JavaFileObject> diagnostics) {
        return diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).count();
    }

    static final class Config {
        boolean borrow, bounded, exceptions;
        boolean cross = true, cha = true, numeric = true;
        boolean alias = true, guards = true, calls = true;
    }

    static final class Stats {
        int warnings, methods, sources, truncated, unsupported;
        int loops, joins, widened, pruned, crossCalls, virtualCalls, exceptions;
    }

}
