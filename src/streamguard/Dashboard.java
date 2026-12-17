package streamguard;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Self-contained report. Embed just the source windows needed to inspect each witness. */
final class Dashboard {
    private final Map<String, String> source = new HashMap<>();
    private final Map<String, List<String>> lines = new HashMap<>();
    private final Main.Scan scan;

    private Dashboard(Main.Scan scan) { this.scan = scan; }

    static void write(Main.Scan scan, int files, Path output) throws IOException {
        if (!output.toString().endsWith(".html") || Files.isSymbolicLink(output))
            throw new IOException("Choose a regular .html output file");
        try (var in = Dashboard.class.getResourceAsStream("/report.html")) {
            if (in == null) throw new IOException("Missing report template in JAR");
            var template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            var data = new Dashboard(scan).data(files);
            Files.writeString(output, template.replace("/*STREAMGUARD_DATA*/", json(data)));
        }
    }

    private Map<String, Object> data(int files) throws IOException {
        var stats = scan.stats();
        var result = new TreeMap<String, Object>();
        result.put("files", files);
        result.put("entries", stats.methods);
        result.put("sources", stats.sources);
        result.put("truncated", stats.truncated);
        result.put("unsupported", stats.unsupported);
        result.put("errors", scan.errors());
        result.put("pruned", stats.pruned);
        result.put("cross", stats.crossCalls);
        var findings = new ArrayList<Map<String, Object>>();
        for (var hit : scan.report().findings()) {
            var row = new TreeMap<String, Object>();
            row.put("site", step(hit.site()));
            row.put("rule", hit.rule().name());
            row.put("method", hit.method());
            row.put("fix", hit.rule().fix);
            var trace = new ArrayList<Map<String, Object>>();
            for (var event : hit.path()) trace.add(step(event));
            row.put("trace", trace);
            var edit = Repair.propose(scan, hit, source.get(hit.site().file()));
            if (edit != null) {
                row.put("before", edit.original());
                row.put("after", edit.replacement());
            }
            findings.add(row);
        }
        result.put("findings", findings);
        return result;
    }

    private Map<String, Object> step(Report.Step point) throws IOException {
        var event = new TreeMap<String, Object>();
        event.put("label", point.label());
        if (point.file().isEmpty()) return event;
        if (!lines.containsKey(point.file())) {
            String text = Files.readString(Path.of(point.file()));
            source.put(point.file(), text);
            lines.put(point.file(), text.lines().toList());
        }
        var content = lines.get(point.file());
        int start = Math.max(0, Math.min(content.size(), point.line() - 5));
        event.put("file", point.file());
        event.put("line", point.line());
        event.put("col", point.column());
        event.put("start", start + 1);
        event.put("code", content.subList(start, Math.min(content.size(), point.line() + 4)));
        return event;
    }

    private static String json(Object value) {
        if (value instanceof Number) return value.toString();
        if (value instanceof List<?> list) {
            var out = new StringJoiner(",", "[", "]");
            list.forEach(v -> out.add(json(v)));
            return out.toString();
        }
        if (value instanceof Map<?, ?> map) {
            var out = new StringJoiner(",", "{", "}");
            map.forEach((k, v) -> out.add(json(k) + ":" + json(v)));
            return out.toString();
        }
        StringBuilder out = new StringBuilder("\"");
        for (char ch : value.toString().toCharArray()) {
            switch (ch) {
                case '"', '\\' -> out.append('\\').append(ch);
                case '<', '>', '&', '\u2028', '\u2029' -> out.append("\\u%04x".formatted((int) ch));
                default -> {
                    if (ch < 32) out.append("\\u%04x".formatted((int) ch));
                    else out.append(ch);
                }
            }
        }
        return out.append('"').toString();
    }
}
