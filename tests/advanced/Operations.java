import java.io.IOException;
import java.nio.file.*;
import java.util.stream.Stream;

interface Operation {
    void accept(Stream<String> s);
}

final class Ignore implements Operation {
    public void accept(Stream<String> s) {}
}

final class Release implements Operation {
    public void accept(Stream<String> s) { s.close(); }
}

final class Operations {
    static Stream<String> from(Path p) throws IOException {
        return Files.lines(p).filter(line -> line.length() > 0);
    }

    @SafeVarargs
    static <T> Stream<T> chain(Stream<T>... inputs) {
        Stream<T> combined = Stream.empty();
        for (int i = inputs.length - 1; i >= 0; --i) {
            combined = Stream.concat(inputs[i], combined);
        }
        return combined;
    }

    static void consume(Stream<?> s) { s.count(); }
    static void consume(String s) {}
    static void mayThrow() throws IOException {
        if (System.nanoTime() % 2 == 0) throw new IOException();
    }
}
