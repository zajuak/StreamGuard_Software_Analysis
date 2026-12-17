import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.*;
import static java.nio.file.Files.lines;

// Each SG marker is an expected diagnostic on precisely that line.
final class Cases {
    static long terminal(Path p) throws Exception {
        return Files.lines(p).count(); // SG001
    }
    static void imported(Path p) throws Exception {
        lines(p).forEach(System.out::println); // SG001
    }
    static void early(Path p, boolean skip) throws Exception {
        var s = Files.walk(p); // SG001
        if (skip) return;
        s.close();
    }
    static void abrupt(Path p) throws Exception {
        var s = Files.list(p); // SG001
        throw new IOException();
    }
    static void overwritten(Path p) throws Exception {
        var s = Files.find(p, 1, (f, a) -> true); // SG001
        s = Files.list(p);
        s.close();
    }
    static void repeated(Stream<String> s) {
        s.count();
        s.toList(); // SG002
    }
    static void aliasUse() {
        var s = Stream.of(1, 2);
        var t = s;
        t.forEach(System.out::println);
        s.count(); // SG002
    }
    static void aliasClose(List<Integer> xs) {
        var s = xs.stream();
        var t = s;
        t.close();
        s.min(Integer::compare); // SG003
    }
    static void downstream(Stream<String> s) {
        var lengths = s.mapToInt(String::length);
        s.close();
        lengths.sum(); // SG003
    }
    static void linked(Stream<String> s) {
        var t = s.filter(String::isEmpty);
        s.findAny(); // SG002
        t.count();
    }
    static void implicitClose(Path p) throws Exception {
        var s = Files.lines(p);
        try (s) { s.isParallel(); }
        s.count(); // SG003
    }
    static Stream<String> deadReturn(Path p) throws Exception {
        try (var s = Files.lines(p)) {
            return s.map(String::trim); // SG004
        }
    }
    static Stream<String> deadFinally(Stream<String> s) {
        try {
            return s; // SG004
        } finally { s.close(); }
    }
    static IntStream consumed(IntStream s) {
        s.sum();
        return s; // SG004
    }
    static void loop(List<Integer> xs) {
        var s = xs.stream();
        for (var x : xs) {
            s.count(); // SG002
        }
    }
    static void changed(boolean flag, Stream<String> s) {
        if (flag) s.count();
        flag = false;
        if (!flag) s.count(); // SG002
    }
    static void primitive() {
        var s = IntStream.range(1, 5);
        s.iterator();
        s.sum(); // SG002
    }
    static void choose(boolean b, Stream<String> s, Stream<String> t) {
        var u = b ? s : t;
        u.close();
        if (b) s.count(); // SG003
    }
    static void captured() {
        Runnable job = () -> {
            var local = Stream.of(1);
            local.count();
            local.count(); // SG002
        };
    }

    // Same-unit calls with different contexts and ownership transfers.
    static Stream<String> factory(Path p) throws Exception { return Files.lines(p).limit(3); }
    static long size(Stream<String> s) { return s.count(); }
    static void release(Stream<String> s) { s.close(); }
    static void maybe(Stream<String> s, boolean close) { if (close) s.close(); }
    static Stream<String> transform(Stream<String> s) { return s.map(String::trim); }
    static Stream<String> forward(Path p) throws Exception { return factory(p); }
    static void factoryLeak(Path p) throws Exception {
        forward(p).count(); // SG001
    }
    static void borrowedLeak(Path p) throws Exception {
        size(Files.lines(p)); // SG001
    }
    static void callReuse(Stream<String> s) {
        size(s);
        s.count(); // SG002
    }
    static void callClosed(Stream<String> s) {
        release(s);
        s.findAny(); // SG003
    }
    static void callBranch(Stream<String> s, boolean close) {
        maybe(s, close);
        s.count(); // SG003
    }
    static void twoArgs(Stream<String> s) {
        var t = transform(s);
        s.close();
        t.count(); // SG003
    }
    static void concatLeak(Path p) throws Exception {
        Stream.concat(Files.lines(p), Stream.empty()).count(); // SG001
    }
    static void concatReuse(Stream<String> s) {
        var both = Stream.concat(s, Stream.of("tail"));
        s.toList(); // SG002
        both.close();
    }

    // Negative controls: these methods must not trigger any diagnostics.
    static void aliasSafe(Path p) throws Exception {
        var s = Files.lines(p);
        var alias = s;
        alias.close();
    }
    static void resourceSafe(Path p) throws Exception {
        try (var a = Files.walk(p); var b = Files.list(p)) {
            a.count();
            b.toList();
        }
    }
    static long finallySafe(Path p) throws Exception {
        var s = Files.lines(p);
        try { return s.count(); }
        finally { s.close(); }
    }
    static void closeDerived(Path p) throws Exception {
        var s = Files.lines(p);
        var t = s.filter(String::isBlank);
        t.count();
        t.close();
    }
    static void exclusive(boolean b, Stream<String> s) {
        if (b) s.count();
        if (!b) s.toList();
    }
    static void either(boolean b, Path p) throws Exception {
        var s = Files.list(p);
        if (b) s.close();
        if (!b) s.close();
    }
    static void shortCircuit(boolean b, Stream<String> s) {
        if (b && s.count() > 0) return;
        if (!b) s.count();
    }
    static void flags(Stream<String> s) {
        s.parallel().sequential().onClose(() -> {}).count();
        s.close();
        s.close();
    }
    static void separate(Path p) throws Exception {
        var a = factory(p);
        var b = factory(p);
        release(a);
        b.count();
        b.close();
    }
    static void context(Stream<String> a, Stream<String> b) {
        maybe(a, true);
        maybe(b, false);
        b.count();
    }
    static void loopSafe(Stream<String> s) {
        while (true) { s.count(); break; }
    }
    static void closedConcat(Path p) throws Exception {
        try (var both = Stream.concat(Files.lines(p), Files.lines(p))) { both.count(); }
    }
    static void shadow(boolean b) {
        if (b) { var s = Stream.of(1); s.count(); }
        else { var s = Stream.of(2); s.count(); }
    }
    static void namesake(Path p) {
        class Files {
            static Stream<String> lines(Path file) { return Stream.of(file.toString()); }
        }
        Files.lines(p).count();
    }
}
