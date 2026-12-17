package streamguard;

import com.sun.source.tree.*;
import com.sun.source.util.TreePath;
import javax.lang.model.element.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

/** Propose, re-typecheck and re-analyze local rewrites. Original files are never edited. */
final class Repair {
    private static final Set<String> TERMINALS = Set.of("count", "collect", "toList", "toArray",
            "forEach", "forEachOrdered", "sum", "min", "max", "average", "summaryStatistics",
            "anyMatch", "allMatch", "noneMatch", "findFirst", "findAny", "reduce");
    record Edit(int start, int end, String replacement, String original, Report.Finding finding) {
        int lineDelta() {
            return (int) (replacement.chars().filter(c -> c == '\n').count()
                    - original.chars().filter(c -> c == '\n').count());
        }
    }

    private static boolean isStream(Element symbol) {
        return symbol instanceof ExecutableElement m && m.getEnclosingElement() instanceof TypeElement t
                && t.getQualifiedName().toString().startsWith("java.util.stream.");
    }

    /** Only direct Files.* receiver chains, with no lazy result escaping the statement. */
    static Edit propose(Main.Scan scan, Report.Finding hit, String text) {
        if (hit.rule() != Report.Rule.SG001 || !(hit.tree() instanceof MethodInvocationTree source))
            return null;
        Program program = scan.program();
        if (!(program.symbols.get(source) instanceof ExecutableElement f)
                || !f.getEnclosingElement().toString().equals("java.nio.file.Files")) return null;
        var unit = program.files.get(source);
        TreePath path = TreePath.getPath(unit, source);
        if (path == null) return null;
        Tree current = source;
        String last = "";
        while (path.getParentPath() != null && path.getParentPath().getLeaf() instanceof MemberSelectTree sel
                && sel.getExpression() == current) {
            path = path.getParentPath().getParentPath();
            if (path == null || !(path.getLeaf() instanceof MethodInvocationTree call)
                    || call.getMethodSelect() != sel || !isStream(program.symbols.get(call))) return null;
            last = sel.getIdentifier().toString();
            if (last.equals("onClose")) return null;
            current = call;
        }
        if (!TERMINALS.contains(last) || path.getParentPath() == null) return null;
        path = path.getParentPath();
        Tree statement = path.getLeaf();
        if (statement instanceof AssignmentTree a && a.getExpression() == current
                && a.getVariable() instanceof IdentifierTree id
                && Protocol.local(program.symbols.get(id)) != null) {
            path = path.getParentPath();
            statement = path.getLeaf();
        }
        if (!(statement instanceof ReturnTree || statement instanceof ExpressionStatementTree
                || statement instanceof VariableTree) || !(path.getParentPath().getLeaf() instanceof BlockTree))
            return null;
        var positions = scan.positions();
        int start = (int) positions.getStartPosition(unit, statement);
        int end = (int) positions.getEndPosition(unit, statement);
        int open = (int) positions.getStartPosition(unit, source);
        int close = (int) positions.getEndPosition(unit, source);
        if (start < 0 || open < start || close < open || end < close || end > text.length()) return null;
        String indent = text.substring(text.lastIndexOf('\n', start - 1) + 1, start);
        if (!indent.isBlank() || text.substring(start, end).contains("\"\"\"")) return null;
        String name = "sgStream";
        for (int i = 1; text.contains(name); i++) name = "sgStream" + i;
        String nl = text.contains("\r\n") ? "\r\n" : "\n";
        String prefix = text.substring(start, open);
        String before = "";
        // Preserve the declaration's enclosing scope and definite assignment on normal completion.
        if (statement instanceof VariableTree local) {
            String id = local.getName().toString();
            int equals = prefix.lastIndexOf('=');
            if (local.getInitializer() != current || equals < 0 || text.charAt(end - 1) != ';'
                    || !prefix.substring(equals + 1).isBlank()) return null;
            String decl = prefix.substring(0, equals).stripTrailing();
            if (!decl.endsWith(id) || decl.matches("(?s).*\\bvar\\s+.*")
                    || decl.contains("=") || decl.contains("/*") || decl.contains("//")) return null;
            before = decl + ";" + nl + indent;
            prefix = id + " = ";
        }
        String body = prefix + name + text.substring(close, end);
        String type = f.getSimpleName().contentEquals("lines") ? "java.lang.String" : "java.nio.file.Path";
        String replacement = before + "try (java.util.stream.Stream<" + type + "> " + name
                + " = " + text.substring(open, close) + ") {" + nl
                + indent + "    " + body.replace(nl, nl + "    ") + nl + indent + "}";
        return new Edit(start, end, replacement, text.substring(start, end), hit);
    }

    private record Marker(Path file, int line, String method, Report.Rule rule) {}
    private static Map<Marker, Long> diagnostics(Main.Scan scan, Path base, Map<Path, List<Edit>> edits) {
        var marks = new ArrayList<Marker>();
        for (var hit : scan.report().findings()) {
            Path file = base.relativize(Path.of(hit.site().file()).toAbsolutePath().normalize());
            var changes = edits.getOrDefault(file, List.of());
            if (changes.stream().anyMatch(e -> e.finding() == hit)) continue;
            int line = hit.site().line();
            for (var e : changes) if (e.finding.site().line() < hit.site().line()) line += e.lineDelta();
            marks.add(new Marker(file, line, hit.method(), hit.rule()));
        }
        return marks.stream().collect(Collectors.groupingBy(m -> m, Collectors.counting()));
    }

    static void verify(Main.Scan scan, Set<Path> inputs, List<String> options, Main.Config config, Path output)
            throws IOException {
        Path target = output.toAbsolutePath().normalize();
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Output must not exist: " + target);
        Path base = inputs.iterator().next().toAbsolutePath().normalize().getParent();
        for (Path p : inputs) while (!p.toAbsolutePath().normalize().startsWith(base)) base = base.getParent();
        var opts = new ArrayList<>(options);
        int module = opts.indexOf("--patch-module") + 1;
        if (module > 0) base = Path.of(opts.get(module).split("=", 2)[1]).toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempDirectory(target.getParent(), ".sg-check-");
        try {
            if (module > 0) opts.set(module, opts.get(module).split("=", 2)[0] + "=" + temp);
            var changes = new TreeMap<Path, List<Edit>>();
            List<Path> copies = new ArrayList<>();
            int count = 0;
            for (var input : inputs) {
                Path src = input.toAbsolutePath().normalize();
                if (!src.startsWith(base)) throw new IOException("Source outside module root");
                Path rel = base.relativize(src);
                String content = Files.readString(src);
                List<Edit> edits = new ArrayList<>();
                for (var hit : scan.report().findings()) {
                    if (!src.equals(Path.of(hit.site().file()).toAbsolutePath().normalize())) continue;
                    Edit edit = propose(scan, hit, content);
                    if (edit != null) edits.add(edit);
                }
                edits.sort(Comparator.comparingInt(Edit::start).reversed());
                StringBuilder revised = new StringBuilder(content);
                int limit = content.length();
                for (var edit : edits) {
                    if (edit.end > limit) throw new IOException("Overlapping rewrites: " + rel);
                    revised.replace(edit.start, edit.end, edit.replacement);
                    limit = edit.start;
                    count++;
                }
                changes.put(rel, edits);
                Path copy = temp.resolve(rel);
                Files.createDirectories(copy.getParent());
                Files.writeString(copy, revised, StandardOpenOption.CREATE_NEW);
                copies.add(copy);
            }
            if (count == 0) {
                System.err.println("repairs=0 (no eligible statements, no files written)");
                return;
            }
            var checked = Main.scan(copies, opts, config);
            if (checked.errors() != 0 || !diagnostics(scan, base, changes).equals(diagnostics(checked, temp, Map.of()))
                    || checked.stats().truncated > scan.stats().truncated
                    || checked.stats().unsupported > scan.stats().unsupported)
                throw new IOException("Repair rejected: type checking, coverage or diagnostics changed unexpectedly");
            Files.move(temp, target);
            System.err.printf("repairs=%d verified=true remaining=%d%n", count, checked.report().findings().size());
        } finally {
            if (Files.exists(temp)) {
                try (var files = Files.walk(temp)) {
                    for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
                }
            }
        }
    }
}
