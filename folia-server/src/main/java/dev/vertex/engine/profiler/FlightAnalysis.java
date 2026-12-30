package dev.vertex.engine.profiler;

import java.io.IOException;
import java.nio.file.Path;
import java.text.ParseException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.Configuration;
import jdk.jfr.FlightRecorder;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingStream;

/**
 * What the region timers cannot see: which methods burn the CPU on every thread, how long the JVM
 * stops for garbage collection, who waits for whose lock, and slow disk access.
 *
 * <p>The raw recording is kept too, so a full {@code .jfr} can be dumped after something odd.
 */
final class FlightAnalysis implements AutoCloseable {

    private static final Duration BLOCKED = Duration.ofMillis(5);

    /** Samples for one kind of thread. */
    static final class ThreadSamples {
        long samples;
        final Map<String, Long> self = new HashMap<>();
        /** Samples with the method anywhere on the stack: finds the expensive caller. */
        final Map<String, Long> total = new HashMap<>();
        final Map<String, Long> stacks = new HashMap<>();
    }

    static final class Window {
        final Map<String, ThreadSamples> threads = new HashMap<>();
        final Map<String, Long> allocatedBytes = new HashMap<>();
        /** Name to {times, nanos, longest nanos}. */
        final Map<String, long[]> pauses = new HashMap<>();
        final Map<String, long[]> locks = new HashMap<>();
        final Map<String, long[]> files = new HashMap<>();
        double machineCpu;
        double serverCpu;
        long cpuReadings;
    }

    private final RecordingStream stream;
    private final boolean cpuTimeSampling;
    private Window window = new Window();

    FlightAnalysis(final int maxMegabytes, final Path directory) throws IOException, ParseException {
        recordInto(directory, (long) maxMegabytes << 20);
        this.stream = new RecordingStream(Configuration.getConfiguration("default"));
        this.stream.setMaxAge(Duration.ofMinutes(10));
        this.stream.setMaxSize((long) maxMegabytes << 20);

        // CPU-time sampling also sees threads inside native code, which is where Oxide spends its
        // time. The older sampler skips running native frames, so it is only the fallback.
        this.cpuTimeSampling = FlightRecorder.getFlightRecorder().getEventTypes().stream()
                .anyMatch(type -> type.getName().equals("jdk.CPUTimeSample"));
        if (this.cpuTimeSampling) {
            this.stream.enable("jdk.CPUTimeSample").with("throttle", "20ms");
            this.stream.disable("jdk.ExecutionSample");
            this.stream.disable("jdk.NativeMethodSample");
            this.onEvent("jdk.CPUTimeSample", this::sample);
        } else {
            this.stream.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(20));
            this.onEvent("jdk.ExecutionSample", this::sample);
        }
        // The server counts every packet for these, by the text of the player's address.
        this.stream.disable("minecraft.PacketSent");
        this.stream.disable("minecraft.PacketReceived");
        this.stream.disable("minecraft.NetworkSummary");
        this.stream.enable("jdk.GCPhasePause").withoutThreshold();
        this.stream.enable("jdk.JavaMonitorEnter").withThreshold(BLOCKED);
        this.stream.enable("jdk.FileRead").withThreshold(BLOCKED);
        this.stream.enable("jdk.FileWrite").withThreshold(BLOCKED);
        this.stream.enable("jdk.FileForce").withThreshold(BLOCKED);
        this.stream.enable("jdk.ObjectAllocationSample").with("throttle", "150/s");
        this.stream.enable("jdk.CPULoad").withPeriod(Duration.ofSeconds(1));

        this.onEvent("jdk.GCPhasePause", event -> add(this.window.pauses, event.getString("name"), event));
        this.onEvent("jdk.JavaMonitorEnter", event -> add(this.window.locks,
                group(event.getThread()) + " waited for " + className(event, "monitorClass") + " at " + caller(event), event));
        for (final String type : List.of("jdk.FileRead", "jdk.FileWrite", "jdk.FileForce")) {
            this.onEvent(type, event -> add(this.window.files,
                    type.substring("jdk.File".length()) + " " + event.getString("path") + " on " + group(event.getThread()), event));
        }
        this.onEvent("jdk.ObjectAllocationSample", event -> this.window.allocatedBytes.merge(
                className(event, "objectClass") + " at " + caller(event), event.getLong("weight"), Long::sum));
        this.onEvent("jdk.CPULoad", event -> {
            this.window.machineCpu += event.getFloat("machineTotal");
            this.window.serverCpu += event.getFloat("jvmUser") + event.getFloat("jvmSystem");
            ++this.window.cpuReadings;
        });
    }

    /**
     * Has Java keep the recording's working files in {@code directory}. They otherwise go to the
     * temporary folder, and Java stops the whole server when that fills up; a container's is small.
     */
    private static void recordInto(final Path directory, final long bytes) throws IOException {
        java.nio.file.Files.createDirectories(directory);
        final long free = java.nio.file.Files.getFileStore(directory).getUsableSpace();
        if (free < Math.max(2L << 30, bytes * 8)) {
            throw new IOException("only " + (free >> 20) + " MB of disk free");
        }
        try {
            java.lang.management.ManagementFactory.getPlatformMBeanServer().invoke(
                    new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"), "jfrConfigure",
                    new Object[]{new String[]{"repositorypath=" + directory.toAbsolutePath()}},
                    new String[]{String[].class.getName()});
        } catch (final javax.management.JMException e) {
            throw new IOException("cannot move the recording out of the temporary folder", e);
        }
    }

    void start() {
        this.stream.startAsync();
    }

    boolean seesNativeCode() {
        return this.cpuTimeSampling;
    }

    synchronized Window drain() {
        final Window drained = this.window;
        this.window = new Window();
        return drained;
    }

    void dump(final Path file) throws IOException {
        this.stream.dump(file);
    }

    private void onEvent(final String name, final java.util.function.Consumer<RecordedEvent> action) {
        this.stream.onEvent(name, event -> {
            synchronized (this) {
                action.accept(event);
            }
        });
    }

    private void sample(final RecordedEvent event) {
        final RecordedThread thread = event.hasField("sampledThread") ? event.getThread("sampledThread") : event.getThread();
        final ThreadSamples samples = this.window.threads.computeIfAbsent(group(thread), ignored -> new ThreadSamples());
        ++samples.samples;
        final RecordedStackTrace trace = event.getStackTrace();
        if (trace == null || trace.getFrames().isEmpty()) {
            samples.self.merge("(no stack available)", 1L, Long::sum);
            return;
        }
        final List<String> names = new ArrayList<>();
        for (final RecordedFrame frame : trace.getFrames()) {
            names.add(name(frame));
        }
        samples.self.merge(names.getFirst(), 1L, Long::sum);
        for (final String name : new java.util.HashSet<>(names)) {
            samples.total.merge(name, 1L, Long::sum);
        }
        samples.stacks.merge(String.join(" < ", names.subList(0, Math.min(8, names.size()))), 1L, Long::sum);
    }

    private static void add(final Map<String, long[]> to, final String name, final RecordedEvent event) {
        final long nanos = event.getDuration().toNanos();
        final long[] sum = to.computeIfAbsent(name, ignored -> new long[3]);
        ++sum[0];
        sum[1] += nanos;
        sum[2] = Math.max(sum[2], nanos);
    }

    /** "Paper Common Worker #3" and "#4" do the same work, so count them together. */
    private static String group(final RecordedThread thread) {
        final String name = thread == null ? null : thread.getJavaName() != null ? thread.getJavaName() : thread.getOSName();
        return name == null ? "(unknown thread)" : name.replaceAll("[ #-]*\\d+", "").trim();
    }

    private static String name(final RecordedFrame frame) {
        final RecordedMethod method = frame.getMethod();
        return method == null ? "(unknown)" : method.getType().getName() + "." + method.getName()
                + (frame.getType().equals("Native") ? " [native]" : "");
    }

    private static String caller(final RecordedEvent event) {
        final RecordedStackTrace trace = event.getStackTrace();
        if (trace != null) {
            for (final RecordedFrame frame : trace.getFrames()) {
                final String name = name(frame);
                if (!name.startsWith("java.") && !name.startsWith("jdk.") && !name.startsWith("it.unimi.")) {
                    return name;
                }
            }
        }
        return "(unknown)";
    }

    private static String className(final RecordedEvent event, final String field) {
        return event.getClass(field) == null ? "(unknown)" : event.getClass(field).getName();
    }

    @Override
    public void close() {
        this.stream.close();
    }
}
