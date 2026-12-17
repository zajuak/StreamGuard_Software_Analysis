import com.sun.management.UnixOperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.List;

/** Dynamic labels for the controlled clients. Runs against the published Commons IO binary. */
public final class WalkProbe {
    private static final UnixOperatingSystemMXBean OS =
            (UnixOperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    @FunctionalInterface interface Check { boolean call(Path root) throws Exception; }
    record Case(String name, Check check) {}
    public static void main(String[] args) throws Exception {
        var location = org.apache.commons.io.file.PathUtils.class.getProtectionDomain().getCodeSource().getLocation();
        if (!Files.isSameFile(Path.of(location.toURI()), Path.of(args[0])))
            throw new AssertionError("Unexpected Commons IO binary: " + location);
        var root = Files.createTempDirectory(Path.of("."), "walk");
        Files.writeString(root.resolve("sample.txt"), "record");
        var tests = List.of(
                new Case("first", p -> WalkClients.first(p).equals(p)),
                new Case("managed", p -> WalkClients.managed(p).equals(p)),
                new Case("early", p -> !WalkClients.early(p, true)),
                new Case("finallyCloses", WalkClients::finallyCloses),
                new Case("borrowed", p -> WalkClients.borrowed(p).equals(p)),
                new Case("delegated", p -> WalkClients.delegated(p).equals(p)),
                new Case("forgetAlias", WalkClients::forgetAlias),
                new Case("closeAlias", WalkClients::closeAlias));
        var collectors = ManagementFactory.getGarbageCollectorMXBeans();
        if (OS.getMaxFileDescriptorCount() - OS.getOpenFileDescriptorCount() < 96)
            throw new IllegalStateException("Insufficient FD headroom");
        for (var test : tests) {
            test.check.call(root);
            long gc = collectors.stream().mapToLong(c -> c.getCollectionCount()).sum();
            long start = OS.getOpenFileDescriptorCount();
            for (int i = 0; i < 8; ++i) if (!test.check.call(root)) throw new AssertionError(test.name);
            long delta = OS.getOpenFileDescriptorCount() - start;
            if (gc != collectors.stream().mapToLong(c -> c.getCollectionCount()).sum())
                throw new AssertionError("GC during measurement");
            System.out.println(test.name + "\t" + delta);
        }
    }
}
