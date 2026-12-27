package dev.vertex.engine.profiler;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** {@code vertex/profiler/profiler.properties}, written with its defaults on first start. */
record ProfilerConfig(boolean enabled, boolean flightRecorder, boolean everyTick, long slowTickNanos,
                      int reportSeconds, long maxLogBytes, int maxRecordingMegabytes) {

    private static final String DEFAULTS = """
            # Vertex profiler. Restart the server after changing anything here.
            enabled=true
            # Java Flight Recorder: methods, GC pauses, locks, disk. The part with a real cost.
            flight-recorder=true
            # One line per region tick. Turn off to keep only slow ticks and the summaries.
            every-tick=true
            # A tick at least this long is logged with its full breakdown.
            slow-tick-ms=50
            report-seconds=60
            # The oldest logs are deleted once the logs together pass this size.
            max-log-mb=2048
            max-recording-mb=64
            """;

    static ProfilerConfig load(final Path directory) throws IOException {
        final Path file = directory.resolve("profiler.properties");
        if (!Files.exists(file)) {
            Files.writeString(file, DEFAULTS);
        }
        final Properties values = new Properties();
        try (Reader reader = Files.newBufferedReader(file)) {
            values.load(reader);
        }
        return new ProfilerConfig(
                flag(values, "enabled"), flag(values, "flight-recorder"), flag(values, "every-tick"),
                number(values, "slow-tick-ms", 50, 1) * 1_000_000L,
                (int) number(values, "report-seconds", 60, 10),
                number(values, "max-log-mb", 2048, 16) << 20,
                (int) number(values, "max-recording-mb", 64, 16));
    }

    private static boolean flag(final Properties values, final String key) {
        return Boolean.parseBoolean(values.getProperty(key, "true").trim());
    }

    private static long number(final Properties values, final String key, final long fallback, final long least) {
        try {
            return Math.max(least, Long.parseLong(values.getProperty(key, "").trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
