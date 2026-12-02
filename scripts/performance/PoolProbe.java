import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import javax.management.ObjectName;

public final class PoolProbe {
    public static void premain(String destination, Instrumentation instrumentation) {
        Thread.ofPlatform().daemon().name("baseline-sampler").start(() -> sample(Path.of(destination)));
    }

    private static void sample(Path destination) {
        var beans = ManagementFactory.getPlatformMBeanServer();
        var collectors = ManagementFactory.getGarbageCollectorMXBeans();
        try (var out = Files.newBufferedWriter(destination, StandardOpenOption.CREATE_NEW)) {
            var pool = new ObjectName("com.zaxxer.hikari:type=Pool (PerformanceBaseline)");
            var memory = ManagementFactory.getMemoryMXBean();
            while (!Thread.currentThread().isInterrupted()) {
                if (beans.isRegistered(pool)) {
                    out.write(System.currentTimeMillis() + "\t" + beans.getAttribute(pool, "ActiveConnections")
                            + "\t" + beans.getAttribute(pool, "ThreadsAwaitingConnection")
                            + "\t" + memory.getHeapMemoryUsage().getUsed()
                            + "\t" + collectors.stream().mapToLong(gc -> Math.max(0, gc.getCollectionCount())).sum()
                            + "\t" + collectors.stream().mapToLong(gc -> Math.max(0, gc.getCollectionTime())).sum()
                            + "\n");
                    out.flush();
                }
                Thread.sleep(200);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            System.err.println("Performance sampler failed: " + failure.getClass().getSimpleName());
        }
    }
}
