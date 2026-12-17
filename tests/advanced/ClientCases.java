import java.io.IOException;
import java.nio.file.*;
import java.util.stream.Stream;

final class ClientCases {
    static long factory(Path p) throws IOException {
        return Operations.from(p).count(); // SG001
    }
    static long polymorphic(Operation op, Stream<String> s) {
        op.accept(s);
        return s.count(); // SG003
    }
    static long knownReceiver(Stream<String> s) {
        new Ignore().accept(s);
        return s.count();
    }
    static long explicitReceiver(Stream<String> s) {
        new Release().accept(s);
        return s.count(); // SG003
    }
    static long overloaded(Stream<String> s) {
        Operations.consume("unrelated");
        Operations.consume(s);
        return s.count(); // SG002
    }
    static long closeAll(Path p) throws IOException {
        try (var all = Operations.chain(Files.lines(p), Stream.of("foo"), Files.lines(p))) { // EXCEPTION
            return all.count();
        }
    }
    static long keepAll(Path p) throws IOException {
        return Operations.chain(Files.lines(p), Stream.of("foo"), Stream.of("bar")).count(); // SG001
    }
    static long later(Stream<String> s) {
        for (int i = 0; i < 5; i++) {
            if (i == 3) s.close();
        }
        return s.count(); // SG003
    }
    static void oneIteration(Stream<String> s) {
        for (int i = 0; i < 1; ++i) s.count();
    }
    static void dead(Stream<String> s, int x, int y) {
        if (x >= y) s.count();
        if (x < y) s.count();
    }
    static void transitive(Stream<String> s, int x, int y, int z) {
        if (x < y && y < z) s.count();
        if (z <= x) s.count();
    }
    static void fresh(Path p, int count) throws IOException {
        for (int i = 0; i < count; i++) {
            try (var s = Files.lines(p)) { s.count(); }
        }
    }
    static void widening(Stream<String> s) {
        for (int i = 0; i < 1000; ++i) {
            if (i == 951) s.close();
        }
        s.count(); // SG003
    }
    static void overflow(Stream<String> s, int x) {
        if (x == Integer.MAX_VALUE) {
            x++;
            if (x < 0) s.close();
            s.count(); // SG003
        }
    }
    static void explicitCatch(Path p) throws Exception {
        var s = Files.lines(p);
        try { throw new IOException(); }
        catch (RuntimeException e) { return; }
        catch (IOException e) { s.close(); }
    }
    static void exceptionalLeak(Path p) throws Exception {
        var s = Files.lines(p); // EXCEPTION
        Operations.mayThrow();
        s.close();
    }
    static void finallySafe(Path p) throws Exception {
        var s = Files.lines(p);
        try { Operations.mayThrow(); }
        finally { s.close(); }
    }
    static void caught(Path p) throws Exception {
        var s = Files.lines(p);
        try { Operations.mayThrow(); }
        catch (IOException | IllegalArgumentException e) { s.close(); return; }
        s.close();
    }
    static long switchAlias(int kind, Stream<String> s) {
        var chosen = switch (kind) {
            case 1 -> s;
            default -> { yield Stream.of("default"); }
        };
        chosen.close();
        if (kind == 1) return s.count(); // SG003
        return 0;
    }
    static void caseBreak(int kind, Stream<String> s) {
        switch (kind) {
            case 1: s.count(); break;
            default: s.count();
        }
    }
    static void caseFallThrough(int kind, Stream<String> s) {
        switch (kind) {
            case 1: s.count();
            default: s.count(); // SG002
        }
    }
    static void knownSwitch(Stream<String> s) {
        int kind = 1;
        switch (kind) {
            case 1 -> s.isParallel();
            default -> s.close();
        }
        s.count();
    }
}
