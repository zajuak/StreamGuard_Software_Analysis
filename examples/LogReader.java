import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

final class LogReader {
    static Stream<String> open(Path file) throws IOException {
        return Files.lines(file).filter(line -> !line.isBlank());
    }

    static long errors(Stream<String> lines) {
        return lines.filter(line -> line.startsWith("ERROR")).count();
    }

    static long leak(Path file, boolean skip) throws IOException {
        var lines = open(file);
        if (skip) return 0;
        try (lines) {
            return errors(lines);
        }
    }

    static long reuse(Path file) throws IOException {
        try (var lines = open(file)) {
            var alias = lines;
            long count = errors(alias);
            return count + lines.count();
        }
    }

    static String afterClose(Path file) throws IOException {
        var lines = open(file);
        var trimmed = lines.map(String::trim);
        lines.close();
        return trimmed.findFirst().orElse("");
    }

    static Stream<String> invalidReturn(Path file) throws IOException {
        try (var lines = open(file)) {
            return lines.limit(10);
        }
    }

    static long fixed(Path file, boolean skip) throws IOException {
        if (skip) return 0;
        try (var lines = open(file)) {
            return errors(lines);
        }
    }
}
