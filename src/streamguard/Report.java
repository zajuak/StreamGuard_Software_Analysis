package streamguard;

import com.sun.source.tree.*;
import com.sun.source.util.SourcePositions;
import java.util.*;
import java.nio.file.*;

final class Report {
    enum Rule {
        SG001("文件流可能未关闭", "用 try-with-resources 覆盖早退和异常出口，或明确移交关闭责任。"),
        SG002("重复使用已消费或已连接下游的流", "合并为一次遍历，或通过工厂重新创建独立的流。"),
        SG003("使用已关闭的流", "将终结操作移到关闭之前，检查同一管道的别名和上游。"),
        SG004("返回的流已失效", "在方法内部收集结果，或把仍可用的流交给调用者关闭。");

        final String message, fix;
        Rule(String message, String fix) { this.message = message; this.fix = fix; }
    }

    record Step(String file, int line, int column, String label) {
        static Step text(String label) { return new Step("", 0, 0, label); }

        @Override public String toString() {
            return file.isEmpty() ? label : Path.of(file).getFileName() + ":" + line + " " + label;
        }
    }

    record Finding(Step site, String method, Rule rule, List<Step> path, Tree tree) {}
    private record Key(String file, int line, int column, Rule rule) {}
    private final Map<Key, Finding> warnings = new TreeMap<>(Comparator.comparing(Key::file)
            .thenComparingInt(Key::line).thenComparingInt(Key::column).thenComparing(Key::rule));
    private final Program program;
    private final SourcePositions positions;
    String method;

    Report(Program program, SourcePositions positions) {
        this.program = program;
        this.positions = positions;
    }

    Step at(Tree tree, String label) {
        var unit = program.files.get(tree);
        if (unit == null) return Step.text(label);
        long pos = positions.getStartPosition(unit, tree);
        if (tree instanceof MethodInvocationTree call && call.getMethodSelect() instanceof MemberSelectTree m) {
            long end = positions.getEndPosition(unit, m);
            if (end >= 0) pos = end - m.getIdentifier().length();
        }
        pos = Math.max(0, pos);
        var lines = unit.getLineMap();
        return new Step(unit.getSourceFile().getName(), (int) lines.getLineNumber(pos),
                (int) lines.getColumnNumber(pos), label);
    }

    void warn(Tree tree, Rule rule, List<Step> trace) {
        Step site = at(tree, rule.message);
        Key key = new Key(site.file, site.line, site.column, rule);
        var previous = warnings.get(key);
        if (previous == null || previous.path.size() > trace.size()) {
            String name = program.owners.getOrDefault(tree, method);
            warnings.put(key, new Finding(site, name, rule, List.copyOf(trace), tree));
        }
    }

    Collection<Finding> findings() { return warnings.values(); }

    int print(boolean tsv) {
        if (tsv) System.out.println("file\tline\tcolumn\tmethod\trule\tmessage\ttrace");
        for (var hit : warnings.values()) {
            Step p = hit.site;
            String trace = clean(String.join(" → ", hit.path.stream().map(Step::toString).toList()));
            String format = tsv ? "%s\t%d\t%d\t%s\t%s\t%s\t%s%n" : "%s:%d:%d %s() [%s] %s%n  %s%n";
            System.out.printf(format, clean(p.file), p.line, p.column, clean(hit.method), hit.rule, hit.rule.message, trace);
        }
        return warnings.size();
    }

    private static String clean(String s) { return s.replaceAll("[\\t\\r\\n]", " "); }
}
