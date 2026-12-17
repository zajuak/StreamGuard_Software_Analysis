import com.sun.management.UnixOperatingSystemMXBean;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.GarbageCollectorMXBean;
import java.nio.file.*;
import java.util.List;
import org.apache.maven.plugins.javadoc.AbstractJavadocMojo;
import org.apache.maven.plugins.javadoc.JavadocJarMojo;
import org.apache.samza.container.TaskName;
import org.apache.samza.job.model.TaskMode;
import org.apache.samza.storage.StorageManagerUtil;
import org.codehaus.plexus.util.cli.Commandline;

/** Run just the real library methods on owned temporary fixtures. Each process exits after 36 calls. */
public final class FdProbe {
    private static final UnixOperatingSystemMXBean OS =
            (UnixOperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    @FunctionalInterface interface Action { void run() throws Exception; }

    private static Action maven(Path dir, boolean present) throws Exception {
        var mojo = new JavadocJarMojo(null, null, null, null, null, null, null, null, null);
        var cmd = new Commandline();
        cmd.setWorkingDirectory(Files.createDirectory(dir.resolve("work")).toFile());
        cmd.createArg().setValue("-quiet");
        var cache = dir.resolve("stale.txt");
        if (present) org.apache.maven.plugins.javadoc.StaleHelper.writeStaleData(cmd, cache);
        var field = AbstractJavadocMojo.class.getDeclaredField("staleDataPath");
        field.setAccessible(true);
        field.set(mojo, cache.toFile());
        var method = AbstractJavadocMojo.class.getDeclaredMethod("isUpToDate", Commandline.class);
        method.setAccessible(true);
        return () -> {
            if (!Boolean.valueOf(present).equals(method.invoke(mojo, cmd)))
                throw new AssertionError("Wrong incremental cache decision");
        };
    }

    private static Action samza(Path dir, boolean present) throws Exception {
        var util = new StorageManagerUtil();
        TaskName task = new TaskName("task");
        var checkpoint = dir.resolve("store/task-1");
        if (present) {
            Files.createDirectories(checkpoint);
            Files.createDirectory(dir.resolve("store/other-1"));
        }
        List<File> expected = present ? List.of(checkpoint.toFile()) : List.of();
        return () -> {
            var result = util.getTaskStoreCheckpointDirs(dir.toFile(), "store", task, TaskMode.Active);
            if (!expected.equals(result)) throw new AssertionError("Wrong checkpoint results: " + result);
        };
    }

    private static long collections() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
    }

    public static void main(String[] args) throws Exception {
        boolean maven = args[0].equals("maven");
        boolean present = args[1].equals("present");
        var klass = maven ? AbstractJavadocMojo.class : StorageManagerUtil.class;
        var origin = Path.of(klass.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (!Files.isSameFile(origin, Path.of(args[3]))) throw new AssertionError("Unexpected classes: " + origin);
        if (OS.getMaxFileDescriptorCount() - OS.getOpenFileDescriptorCount() < 96)
            throw new IllegalStateException("Insufficient FD headroom");
        Path dir = Files.createTempDirectory(Path.of(args[2]), args[0]);
        Action call = maven ? maven(dir, present) : samza(dir, present);
        for (int i = 0; i < 4; i++) call.run();
        collections();
        long gc = collections(), before = OS.getOpenFileDescriptorCount();
        StringBuilder history = new StringBuilder();
        for (int i = 1; i <= 32; i++) {
            call.run();
            if (i % 8 == 0) history.append(OS.getOpenFileDescriptorCount() - before).append(' ');
        }
        long difference = collections() - gc;
        System.out.println(history.toString() + difference);
    }
}
