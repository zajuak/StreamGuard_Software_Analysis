import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class Counts {
    static long records(Path path) throws IOException {
        return Files.lines(path)
                .filter(line -> !line.isBlank())
                .count();
    }
}
