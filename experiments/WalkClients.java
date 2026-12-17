import java.io.IOException;
import java.nio.file.*;
import java.util.stream.Stream;
import org.apache.commons.io.file.PathFilter;
import org.apache.commons.io.file.PathUtils;

/** Controlled clients of the unmodified Commons IO 2.17.0 factory, not upstream bugs. */
final class WalkClients {
    static final PathFilter ACCEPT = (path, attrs) -> FileVisitResult.CONTINUE;

    static Path first(Path root) throws IOException {
        return PathUtils.walk(root, ACCEPT, 2, false).findFirst().orElseThrow(); // leak
    }

    static Path managed(Path root) throws IOException {
        try (var files = PathUtils.walk(root, ACCEPT, 2, false)) {
            return files.findFirst().orElseThrow();
        }
    }

    static boolean early(Path root, boolean skip) throws IOException {
        var files = PathUtils.walk(root, ACCEPT, 2, false); // leak
        if (skip) return false;
        try (files) { return files.findAny().isPresent(); }
    }

    static boolean finallyCloses(Path root) throws IOException {
        var files = PathUtils.walk(root, ACCEPT, 2, false);
        try { return files.findAny().isPresent(); }
        finally { files.close(); }
    }

    static Path take(Stream<Path> input) { return input.findFirst().orElseThrow(); }

    static Path borrowed(Path root) throws IOException {
        return take(PathUtils.walk(root, ACCEPT, 2, false)); // leak
    }

    static Path takeAndClose(Stream<Path> input) {
        try (input) { return input.findFirst().orElseThrow(); }
    }

    static Path delegated(Path root) throws IOException {
        return takeAndClose(PathUtils.walk(root, ACCEPT, 2, false));
    }

    static boolean forgetAlias(Path root) throws IOException {
        var files = PathUtils.walk(root, ACCEPT, 2, false); // leak
        var alias = files;
        return alias.anyMatch(Files::isDirectory);
    }

    static boolean closeAlias(Path root) throws IOException {
        var files = PathUtils.walk(root, ACCEPT, 2, false);
        var alias = files;
        try (alias) { return files.anyMatch(Files::isDirectory); }
    }
}
