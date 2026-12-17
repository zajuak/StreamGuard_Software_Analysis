import java.io.UncheckedIOException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/** Independent checks using real JDK streams. Never invoked on user-supplied programs. */
final class RuntimeCheck {
    @FunctionalInterface interface Probe { void run() throws Exception; }

    static void invalid(String name, Probe action) throws Exception {
        try {
            action.run();
        } catch (UncheckedIOException io) {
            if (!(io.getCause() instanceof ClosedChannelException)) throw io;
            System.out.println(name + " -> " + io.getCause().getClass().getSimpleName());
            return;
        } catch (IllegalStateException expected) {
            System.out.println(name + " -> " + expected.getClass().getSimpleName());
            return;
        }
        throw new AssertionError(name + " succeeded");
    }

    public static void main(String[] args) throws Exception {
        Path path = Files.createTempFile("streamguard", ".txt");
        try {
            Files.writeString(path, "INFO ok\nERROR bad\n");
            var closed = new AtomicBoolean();
            try (var stream = Files.lines(path).onClose(() -> closed.set(true))) {
                if (stream.count() != 2 || closed.get()) throw new AssertionError("count closed the stream");
            }
            if (!closed.get()) throw new AssertionError("try did not close the stream");
            System.out.println("SG001 -> count leaves close handler pending");
            invalid("SG002", () -> LogReader.reuse(path));
            invalid("SG003", () -> LogReader.afterClose(path));
            invalid("SG004", () -> LogReader.invalidReturn(path).toList());
            if (LogReader.fixed(path, true) != 0 || LogReader.fixed(path, false) != 1)
                throw new AssertionError("unexpected count");
        } finally {
            Files.deleteIfExists(path);
        }
    }
}
