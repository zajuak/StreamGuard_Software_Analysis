import java.nio.file.*;
final class Client {
    static void transfers(Path p) throws Exception {
        Library.dispose(Files.lines(p));
    }
    static void borrows(Path p) throws Exception {
        Library.count(Files.lines(p)); // SG001
    }
}
