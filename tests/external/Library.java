import java.util.stream.Stream;
final class Library {
    static void dispose(Stream<?> s) { s.close(); }
    static long count(Stream<?> s) { return s.count(); }
}
